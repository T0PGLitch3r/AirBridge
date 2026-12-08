package com.t0pglitch3r.airbridge.net

import com.t0pglitch3r.airbridge.App
import com.t0pglitch3r.airbridge.crypto.DecryptingInputStream
import com.t0pglitch3r.airbridge.crypto.EncryptingOutputStream
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.TreeMap

class Response(val code: Int, val message: String, val headers: Map<String, String>, val body: ByteArray) {
    val ok get() = code in 200..299
    fun header(name: String) = headers[name]
    override fun toString() = "$code $message"
}

class ProtocolException(val code: Int, msg: String) : IOException(msg)

/**
 * Minimal persistent HTTP/1.1 or RTSP/1.0 client. AirPlay receivers tie a session to the TCP
 * connection, so one connection is kept open for the life of a cast. Supports switching to the
 * HomeKit-style encrypted transport after pair-verify.
 */
class ProtocolConnection(
    val host: InetAddress,
    val port: Int,
    private val protocol: String = "HTTP/1.1",
) : Closeable {
    private val socket = Socket()
    private lateinit var input: InputStream
    private lateinit var output: OutputStream
    private var cseq = 0
    var encrypted = false
        private set
    val sessionId: String = java.util.UUID.randomUUID().toString().uppercase()

    val localAddress: InetAddress get() = socket.localAddress

    fun connect(timeoutMs: Int = 5000): ProtocolConnection {
        socket.connect(InetSocketAddress(host, port), timeoutMs)
        socket.tcpNoDelay = true
        socket.keepAlive = true
        socket.soTimeout = 30_000
        input = BufferedInputStream(socket.getInputStream())
        output = socket.getOutputStream()
        return this
    }

    fun enableEncryption(writeKey: ByteArray, readKey: ByteArray) {
        input = DecryptingInputStream(input, readKey)
        output = EncryptingOutputStream(output, writeKey)
        encrypted = true
    }

    @Synchronized
    fun request(
        method: String,
        path: String,
        body: ByteArray? = null,
        contentType: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): Response {
        val sb = StringBuilder()
        sb.append("$method $path $protocol\r\n")
        if (protocol.startsWith("RTSP")) sb.append("CSeq: ${++cseq}\r\n")
        else sb.append("Host: ${host.hostAddress}:$port\r\n")
        sb.append("User-Agent: AirPlay/320.20\r\n")
        sb.append("X-Apple-Session-ID: $sessionId\r\n")
        sb.append("X-Apple-Device-ID: 0x${App.deviceId.replace(":", "").lowercase()}\r\n")
        sb.append("DACP-ID: ${com.t0pglitch3r.airbridge.raop.RemoteControl.dacpId}\r\n")
        sb.append("Active-Remote: ${com.t0pglitch3r.airbridge.raop.RemoteControl.ACTIVE_REMOTE}\r\n")
        for ((k, v) in headers) sb.append("$k: $v\r\n")
        if (contentType != null) sb.append("Content-Type: $contentType\r\n")
        sb.append("Content-Length: ${body?.size ?: 0}\r\n\r\n")
        output.write(sb.toString().toByteArray(Charsets.UTF_8))
        if (body != null) output.write(body)
        output.flush()
        return readResponse()
    }

    private fun readLine(): String {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0) throw IOException("Connection closed by device")
            if (c == '\n'.code) break
            if (c != '\r'.code) bytes.write(c)
        }
        return bytes.toString(Charsets.UTF_8.name())
    }

    private fun readResponse(): Response {
        var status = readLine()
        while (status.isBlank()) status = readLine()
        val parts = status.split(" ", limit = 3)
        val code = parts.getOrNull(1)?.toIntOrNull() ?: throw IOException("Bad response: $status")
        val headers = TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)
        while (true) {
            val line = readLine()
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim()] = line.substring(i + 1).trim()
        }
        val len = headers["Content-Length"]?.toIntOrNull() ?: 0
        val body = ByteArray(len)
        var off = 0
        while (off < len) {
            val r = input.read(body, off, len - off)
            if (r < 0) throw IOException("Connection closed while reading body")
            off += r
        }
        return Response(code, parts.getOrElse(2) { "" }, headers, body)
    }

    fun isOpen() = socket.isConnected && !socket.isClosed

    override fun close() { runCatching { socket.close() } }
}
