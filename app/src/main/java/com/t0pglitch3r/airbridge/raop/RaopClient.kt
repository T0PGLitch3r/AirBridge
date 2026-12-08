package com.t0pglitch3r.airbridge.raop

import android.util.Base64
import android.util.Log
import com.t0pglitch3r.airbridge.App
import com.t0pglitch3r.airbridge.crypto.CredentialStore
import com.t0pglitch3r.airbridge.crypto.HapPairing
import com.t0pglitch3r.airbridge.discovery.AirPlayDevice
import com.t0pglitch3r.airbridge.net.ProtocolConnection
import java.io.Closeable
import java.io.IOException
import java.math.BigInteger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.spec.RSAPublicKeySpec
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AirPlay audio sender (RAOP: RTSP control + RTP over UDP), for AirPlay speakers,
 * AirPort Express, HomePod (when paired), shairport-sync receivers and Apple TVs.
 */
class RaopClient(private val device: AirPlayDevice) : Closeable {

    private lateinit var rtsp: ProtocolConnection
    private lateinit var url: String
    private var session: String? = null

    private val dataSock = DatagramSocket()
    private val controlSock = DatagramSocket()
    private val timingSock = DatagramSocket()
    private var serverPort = 0
    private var serverControlPort = 0

    private val rnd = SecureRandom()
    private var aesKey: ByteArray? = null
    private var aesIv: ByteArray? = null

    private val ssrc = rnd.nextInt()
    private var seq = rnd.nextInt(0xFFFF)
    private val rtp0 = rnd.nextInt().toLong() and 0xFFFFFFFFL

    private val queue = LinkedBlockingQueue<ShortArray>(40)
    private var carry = ShortArray(0)
    @Volatile private var running = false
    private val threads = mutableListOf<Thread>()

    var onError: ((String) -> Unit)? = null

    fun start(volumePercent: Int) {
        val port = device.raopPort ?: throw IOException("${device.name} doesn't accept AirPlay audio")
        RemoteControl.advertise() // so the speaker can pause / resume us (LeonidaMenu's auto pause)
        rtsp = ProtocolConnection(device.host, port, "RTSP/1.0").connect()
        CredentialStore.get(device.name)?.let { HapPairing.pairVerify(rtsp, it) }

        val local = rtsp.localAddress.hostAddress
        url = "rtsp://$local/${(rnd.nextInt() and 0x7FFFFFFF)}"

        val et = device.raopEncryptionTypes
        val encrypt = !et.contains(0) && et.contains(1)
        val sdp = buildString {
            append("v=0\r\n")
            append("o=iTunes ${rnd.nextInt() and 0x7FFFFFFF} 0 IN IP4 $local\r\n")
            append("s=iTunes\r\n")
            append("c=IN IP4 ${device.host.hostAddress}\r\n")
            append("t=0 0\r\n")
            append("m=audio 0 RTP/AVP 96\r\n")
            append("a=rtpmap:96 AppleLossless\r\n")
            append("a=fmtp:96 $FRAMES 0 16 40 10 14 2 255 0 0 44100\r\n")
            if (encrypt) {
                val key = ByteArray(16).also { rnd.nextBytes(it) }
                val iv = ByteArray(16).also { rnd.nextBytes(it) }
                aesKey = key; aesIv = iv
                append("a=rsaaeskey:${b64(rsaEncrypt(key))}\r\n")
                append("a=aesiv:${b64(iv)}\r\n")
            }
        }
        val hdr = mapOf("Client-Instance" to App.deviceId.replace(":", "") + "0000")
        expectOk(rtsp.request("OPTIONS", "*", headers = hdr), "OPTIONS", allow = setOf(200, 401, 403))
        expectOk(rtsp.request("ANNOUNCE", url, sdp.toByteArray(), "application/sdp", hdr), "ANNOUNCE")

        val setup = rtsp.request("SETUP", url, headers = hdr + mapOf(
            "Transport" to "RTP/AVP/UDP;unicast;interleaved=0-1;mode=record;" +
                    "control_port=${controlSock.localPort};timing_port=${timingSock.localPort}"
        ))
        expectOk(setup, "SETUP")
        session = setup.header("Session")?.substringBefore(';')
        val transport = setup.header("Transport") ?: ""
        fun param(name: String) = Regex("$name=(\\d+)").find(transport)?.groupValues?.get(1)?.toInt() ?: 0
        serverPort = param("server_port")
        serverControlPort = param("control_port")
        if (serverPort == 0) throw IOException("Speaker didn't give an audio port")

        val sess = session?.let { mapOf("Session" to it) } ?: emptyMap()
        expectOk(rtsp.request("RECORD", url, headers = hdr + sess + mapOf(
            "Range" to "npt=0-", "RTP-Info" to "seq=$seq;rtptime=$rtp0")), "RECORD")
        setVolume(volumePercent)

        running = true
        threads += Thread({ timingLoop() }, "raop-timing")
        threads += Thread({ sendLoop() }, "raop-send")
        threads += Thread({ keepAliveLoop() }, "raop-keepalive")
        threads.forEach { it.isDaemon = true; it.start() }
    }

    private fun expectOk(r: com.t0pglitch3r.airbridge.net.Response, what: String, allow: Set<Int> = emptySet()) {
        if (r.ok || r.code in allow) return
        val hint = when (r.code) {
            401, 403, 470 -> " — the speaker wants pairing or a password"
            453 -> " — the speaker is busy with another sender"
            else -> ""
        }
        throw IOException("$what failed: ${r.code} ${r.message}$hint")
    }

    fun setVolume(percent: Int) {
        val db = if (percent <= 0) -144.0 else -30.0 + 30.0 * (percent.coerceIn(0, 100) / 100.0)
        val body = "volume: %.6f\r\n".format(java.util.Locale.US, db).toByteArray()
        val sess = session?.let { mapOf("Session" to it) } ?: emptyMap()
        runCatching { rtsp.request("SET_PARAMETER", url, body, "text/parameters", sess) }
    }

    /** Feed interleaved stereo 44.1 kHz PCM. Blocks when the buffer is full (that paces file playback). */
    fun write(pcm: ShortArray) {
        val data = if (carry.isEmpty()) pcm else carry + pcm
        var off = 0
        val chunk = FRAMES * 2
        while (data.size - off >= chunk && running) {
            queue.offer(data.copyOfRange(off, off + chunk), 2, TimeUnit.SECONDS)
            off += chunk
        }
        carry = data.copyOfRange(off, data.size)
    }

    /** Waits until everything queued has been sent (end of a song). */
    fun drain() {
        while (running && queue.isNotEmpty()) Thread.sleep(50)
    }

    private fun sendLoop() {
        val dest = InetSocketAddress(device.host, serverPort)
        val ctlDest = InetSocketAddress(device.host, if (serverControlPort != 0) serverControlPort else serverPort + 1)
        val silence = ShortArray(FRAMES * 2)
        val start = System.nanoTime()
        var n = 0L
        try {
            sendSync(ctlDest, rtp0, first = true)
            while (running) {
                val pcm = queue.poll() ?: silence
                val target = start + n * FRAMES * 1_000_000_000L / 44100
                val wait = target - System.nanoTime()
                if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
                val ts = (rtp0 + n * FRAMES) and 0xFFFFFFFFL
                val packet = rtpPacket(pcm, ts, n == 0L)
                dataSock.send(DatagramPacket(packet, packet.size, dest))
                if (n % 126 == 0L) sendSync(ctlDest, ts, first = false)
                n++
            }
        } catch (e: Exception) {
            if (running) {
                Log.w(TAG, "send loop", e)
                onError?.invoke("Audio stream stopped: ${e.message}")
            }
        }
    }

    private fun rtpPacket(pcm: ShortArray, ts: Long, first: Boolean): ByteArray {
        var payload = AlacRaw.encode(pcm)
        val key = aesKey
        if (key != null) {
            val encLen = payload.size / 16 * 16
            val c = Cipher.getInstance("AES/CBC/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(aesIv))
            val enc = c.doFinal(payload, 0, encLen)
            payload = enc + payload.copyOfRange(encLen, payload.size)
        }
        val p = ByteArray(12 + payload.size)
        p[0] = 0x80.toByte()
        p[1] = if (first) 0xE0.toByte() else 0x60
        seq = (seq + 1) and 0xFFFF
        p[2] = (seq shr 8).toByte(); p[3] = seq.toByte()
        putInt(p, 4, ts)
        putInt(p, 8, ssrc.toLong())
        System.arraycopy(payload, 0, p, 12, payload.size)
        return p
    }

    private fun sendSync(dest: InetSocketAddress, rtpNow: Long, first: Boolean) {
        val p = ByteArray(20)
        p[0] = if (first) 0x90.toByte() else 0x80.toByte()
        p[1] = 0xD4.toByte()
        p[2] = 0x00; p[3] = 0x07
        putInt(p, 4, (rtpNow - LATENCY) and 0xFFFFFFFFL)
        putNtp(p, 8)
        putInt(p, 16, rtpNow)
        runCatching { controlSock.send(DatagramPacket(p, p.size, dest)) }
    }

    /** Answers the receiver's clock-sync requests so it can schedule playback. */
    private fun timingLoop() {
        val buf = ByteArray(128)
        timingSock.soTimeout = 1000
        while (running) {
            val pkt = DatagramPacket(buf, buf.size)
            try { timingSock.receive(pkt) } catch (e: java.net.SocketTimeoutException) { continue } catch (e: Exception) { break }
            if (pkt.length < 32 || (buf[1].toInt() and 0x7F) != 0x52) continue
            val r = ByteArray(32)
            r[0] = 0x80.toByte(); r[1] = 0xD3.toByte(); r[2] = 0x00; r[3] = 0x07
            System.arraycopy(buf, 24, r, 8, 8)  // origin = their transmit time
            putNtp(r, 16)
            putNtp(r, 24)
            runCatching { timingSock.send(DatagramPacket(r, r.size, pkt.socketAddress)) }
        }
    }

    private fun keepAliveLoop() {
        while (running) {
            try { Thread.sleep(25_000) } catch (e: InterruptedException) { break }
            if (!running) break
            runCatching { rtsp.request("OPTIONS", "*") }
        }
    }

    override fun close() {
        if (!running && !::rtsp.isInitialized) return
        running = false
        val sess = session?.let { mapOf("Session" to it) } ?: emptyMap()
        if (::rtsp.isInitialized) {
            runCatching { rtsp.request("TEARDOWN", url, headers = sess) }
            rtsp.close()
        }
        threads.forEach { it.interrupt() }
        dataSock.close(); controlSock.close(); timingSock.close()
    }

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP or Base64.NO_PADDING)

    private fun rsaEncrypt(data: ByteArray): ByteArray {
        val mod = BigInteger(1, Base64.decode(AIRPORT_MODULUS, Base64.DEFAULT))
        val key = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(mod, BigInteger.valueOf(65537)))
        val c = Cipher.getInstance("RSA/ECB/OAEPWithSHA-1AndMGF1Padding")
        c.init(Cipher.ENCRYPT_MODE, key)
        return c.doFinal(data)
    }

    companion object {
        private const val TAG = "Raop"
        const val FRAMES = 352
        private const val LATENCY = 77175L // ~1.75 s of buffering on the speaker

        // Public RSA key used by AirPort Express-era receivers (only needed when they insist on encryption).
        private const val AIRPORT_MODULUS =
            "59dE8qLieItsH1WgjrcFRKj6eUWqi+bGLOX1HL3U3GhC/j0Qg90u3sG/1CUtwC5vOYvfDmFI6oSFXi5ELabWJmT2dKHzBJKa3k9ok+8t9ucRqMd6DZHJ2YCCLlDRKSKv6kDqnw4UwPdpOMXziC/AMj3Z/lUVX1G7WSHCAWKf1zNS1eLvqr+boEjXuBOitnZ/bDzPHrTOZz0Dew0uowxf/+sG+NCK3eQJVxqcaJ/vEHKIVd2M+5qL71yJQ+87X6oV3eaYvt3zWZYD6z5vYTcrtij2VZ9Zmni/UAaHqn9JdsBWLUEpVviYnhimNVvYFZeCXg/IdTQ+x4IRdiXNv5hEew=="

        private fun putInt(p: ByteArray, off: Int, v: Long) {
            p[off] = (v shr 24).toByte(); p[off + 1] = (v shr 16).toByte()
            p[off + 2] = (v shr 8).toByte(); p[off + 3] = v.toByte()
        }

        private fun putNtp(p: ByteArray, off: Int) {
            val ms = System.currentTimeMillis()
            val secs = ms / 1000 + 2_208_988_800L
            val frac = ((ms % 1000) shl 32) / 1000
            putInt(p, off, secs and 0xFFFFFFFFL)
            putInt(p, off + 4, frac and 0xFFFFFFFFL)
        }
    }
}
