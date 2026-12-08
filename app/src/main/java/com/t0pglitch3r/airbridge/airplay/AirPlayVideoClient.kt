package com.t0pglitch3r.airbridge.airplay

import com.dd.plist.BinaryPropertyListWriter
import com.dd.plist.NSDictionary
import com.dd.plist.NSNumber
import com.dd.plist.PropertyListParser
import com.t0pglitch3r.airbridge.crypto.CredentialStore
import com.t0pglitch3r.airbridge.crypto.HapPairing
import com.t0pglitch3r.airbridge.discovery.AirPlayDevice
import com.t0pglitch3r.airbridge.net.ProtocolConnection
import com.t0pglitch3r.airbridge.net.ProtocolException
import com.t0pglitch3r.airbridge.net.Response
import java.io.Closeable
import java.io.IOException
import java.util.UUID

class NeedsPairingException(msg: String = "This device needs to be paired first") : IOException(msg)

data class PlaybackInfo(val duration: Double, val position: Double, val rate: Double, val readyToPlay: Boolean)

/**
 * The AirPlay "video" HTTP API (Apple TV, Macs, many smart TVs):
 *   POST /play, /rate, /scrub, /stop, GET /playback-info, PUT /photo.
 * The receiver fetches the media itself from the URL we give it.
 */
class AirPlayVideoClient(val device: AirPlayDevice) : Closeable {

    private var conn: ProtocolConnection? = null

    @Synchronized
    fun connect() {
        if (conn?.isOpen() == true) return
        val port = device.airplayPort ?: throw IOException("${device.name} doesn't accept video")
        val c = ProtocolConnection(device.host, port).connect()
        CredentialStore.get(device.name)?.let { creds ->
            try {
                HapPairing.pairVerify(c, creds)
            } catch (e: ProtocolException) {
                c.close()
                CredentialStore.remove(device.name)
                throw NeedsPairingException("Pairing expired — please pair again")
            }
        }
        conn = c
    }

    private fun call(method: String, path: String, body: ByteArray? = null, type: String? = null,
                     headers: Map<String, String> = emptyMap()): Response {
        connect()
        val r = try {
            conn!!.request(method, path, body, type, headers)
        } catch (e: IOException) {
            // The TV may have dropped an idle connection; retry once on a fresh one.
            close(); connect()
            conn!!.request(method, path, body, type, headers)
        }
        if (r.code == 401 || r.code == 403 || r.code == 470) {
            throw NeedsPairingException(
                if (CredentialStore.get(device.name) == null) "${device.name} asked for pairing. Tap \"Pair with this device\"."
                else "${device.name} refused the request (${r.code})."
            )
        }
        return r
    }

    fun play(url: String, startPosition: Double = 0.0) {
        val dict = NSDictionary()
        dict.put("Content-Location", url)
        dict.put("Start-Position", startPosition)
        dict.put("X-Apple-Session-ID", conn?.sessionId ?: UUID.randomUUID().toString())
        dict.put("uuid", UUID.randomUUID().toString().uppercase())
        dict.put("Rate", 1.0)
        val r = call("POST", "/play", BinaryPropertyListWriter.writeToArray(dict), "application/x-apple-binary-plist")
        if (r.ok) return
        // Older receivers only understand the text/parameters form.
        val text = "Content-Location: $url\nStart-Position: $startPosition\n".toByteArray()
        val r2 = call("POST", "/play", text, "text/parameters")
        if (!r2.ok) throw IOException("Device refused to play (${r2.code} ${r2.message})")
    }

    fun setRate(rate: Double) { call("POST", "/rate?value=$rate") }
    fun pause() = setRate(0.0)
    fun resume() = setRate(1.0)
    fun seek(seconds: Double) { call("POST", "/scrub?position=$seconds") }
    fun stop() { runCatching { call("POST", "/stop") } }

    fun playbackInfo(): PlaybackInfo? {
        val r = call("GET", "/playback-info")
        if (!r.ok || r.body.isEmpty()) return null
        val d = runCatching { PropertyListParser.parse(r.body) as? NSDictionary }.getOrNull() ?: return null
        fun num(k: String) = (d[k] as? NSNumber)?.doubleValue() ?: 0.0
        return PlaybackInfo(num("duration"), num("position"), num("rate"),
            (d["readyToPlay"] as? NSNumber)?.boolValue() ?: (num("duration") > 0))
    }

    /** Shows a JPEG full-screen on the receiver. */
    fun showPhoto(jpeg: ByteArray) {
        val r = call("PUT", "/photo", jpeg, "image/jpeg", mapOf(
            "X-Apple-AssetKey" to UUID.randomUUID().toString().uppercase(),
            "X-Apple-Transition" to "Dissolve",
        ))
        if (!r.ok) throw IOException("Device refused the photo (${r.code})")
    }

    /** Pair-setup: asks the TV to show a PIN; call [finishPairing] with what the user types. */
    fun beginPairing(): ProtocolConnection {
        val port = device.airplayPort ?: device.raopPort ?: throw IOException("Nothing to pair with")
        val c = ProtocolConnection(device.host, port).connect()
        HapPairing.startPinDisplay(c)
        return c
    }

    fun finishPairing(c: ProtocolConnection, pin: String) {
        try {
            val creds = HapPairing.pairSetup(c, pin.trim())
            CredentialStore.put(device.name, creds)
        } finally {
            c.close()
        }
        close()
    }

    @Synchronized
    override fun close() {
        conn?.close()
        conn = null
    }
}
