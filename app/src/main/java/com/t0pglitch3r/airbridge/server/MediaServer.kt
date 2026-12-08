package com.t0pglitch3r.airbridge.server

import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.t0pglitch3r.airbridge.App
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Tiny HTTP server on the phone. AirPlay receivers don't accept pushed video; instead we hand
 * them a URL and they download from here (with byte-range support so seeking works).
 *   /m/<token>          -> a file the user picked (content:// URI)
 *   /live/index.m3u8    -> live screen-mirroring playlist
 *   /live/segN.ts       -> live segments
 */
class MediaServer {
    private lateinit var server: ServerSocket
    private val pool = Executors.newCachedThreadPool()
    private val files = ConcurrentHashMap<String, Uri>()

    val port: Int get() = server.localPort

    fun start() {
        server = ServerSocket(0)
        Thread({
            while (!server.isClosed) {
                val s = try { server.accept() } catch (e: Exception) { break }
                pool.execute { handle(s) }
            }
        }, "media-server").apply { isDaemon = true }.start()
    }

    fun baseUrl(): String = "http://${App.localIpv4()}:$port"

    /** Makes a picked file reachable over the network and returns its URL. */
    fun publish(uri: Uri): String {
        val token = UUID.randomUUID().toString().replace("-", "").take(16)
        files[token] = uri
        val ext = guessExtension(uri)
        return "${baseUrl()}/m/$token$ext"
    }

    fun liveUrl(): String = "${baseUrl()}/live/index.m3u8"

    private fun guessExtension(uri: Uri): String {
        val type = App.instance.contentResolver.getType(uri) ?: return ""
        return when {
            type.contains("mp4") -> ".mp4"
            type.contains("quicktime") -> ".mov"
            type.contains("x-m4v") -> ".m4v"
            type.contains("mpeg") && type.startsWith("audio") -> ".mp3"
            type.contains("aac") -> ".aac"
            type.contains("m4a") || type.contains("mp4a") -> ".m4a"
            type.contains("flac") -> ".flac"
            type.contains("wav") -> ".wav"
            else -> ""
        }
    }

    private fun readLine(input: InputStream): String? {
        val b = ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0) return if (b.size() == 0) null else b.toString("UTF-8")
            if (c == '\n'.code) return b.toString("UTF-8")
            if (c != '\r'.code) b.write(c)
        }
    }

    private fun handle(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 20_000
                val input = BufferedInputStream(s.getInputStream())
                val out = s.getOutputStream()
                val requestLine = readLine(input) ?: return
                val headers = HashMap<String, String>()
                while (true) {
                    val l = readLine(input) ?: break
                    if (l.isEmpty()) break
                    val i = l.indexOf(':')
                    if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
                }
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0]
                val path = parts[1].substringBefore('?')
                val head = method == "HEAD"
                when {
                    path == "/live/index.m3u8" -> sendBytes(out, 200, "application/vnd.apple.mpegurl",
                        HlsStore.playlist().toByteArray(), head, extra = "Cache-Control: no-cache\r\n")
                    path.startsWith("/live/") -> {
                        val data = HlsStore.segment(path.removePrefix("/live/"))
                        if (data == null) sendBytes(out, 404, "text/plain", "gone".toByteArray(), head)
                        else sendBytes(out, 200, "video/mp2t", data, head)
                    }
                    path.startsWith("/m/") -> serveFile(out, path.removePrefix("/m/").substringBefore('.'), headers["range"], head)
                    else -> sendBytes(out, 404, "text/plain", "not found".toByteArray(), head)
                }
            } catch (e: Exception) {
                Log.d("MediaServer", "request ended: ${e.message}")
            }
        }
    }

    private fun sendBytes(out: OutputStream, code: Int, type: String, data: ByteArray, head: Boolean, extra: String = "") {
        val status = if (code == 200) "OK" else "Not Found"
        out.write(("HTTP/1.1 $code $status\r\nContent-Type: $type\r\nContent-Length: ${data.size}\r\n" +
                "Access-Control-Allow-Origin: *\r\n${extra}Connection: close\r\n\r\n").toByteArray())
        if (!head) out.write(data)
        out.flush()
    }

    private fun fileSize(uri: Uri): Long {
        val cr = App.instance.contentResolver
        runCatching {
            cr.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0)
            }
        }
        return runCatching { cr.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L }.getOrDefault(-1L)
    }

    private fun serveFile(out: OutputStream, token: String, range: String?, head: Boolean) {
        val uri = files[token] ?: return sendBytes(out, 404, "text/plain", "unknown".toByteArray(), head)
        val cr = App.instance.contentResolver
        val type = cr.getType(uri) ?: "application/octet-stream"
        val size = fileSize(uri)

        var start = 0L
        var end = if (size > 0) size - 1 else -1L
        var partial = false
        if (range != null && range.startsWith("bytes=") && size > 0) {
            val spec = range.removePrefix("bytes=").substringBefore(',')
            val a = spec.substringBefore('-')
            val b = spec.substringAfter('-')
            if (a.isEmpty()) { // suffix range: last N bytes
                start = maxOf(0, size - (b.toLongOrNull() ?: 0))
            } else {
                start = a.toLongOrNull() ?: 0
                if (b.isNotEmpty()) end = minOf(size - 1, b.toLongOrNull() ?: end)
            }
            partial = true
            if (start >= size) {
                out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$size\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
        }

        val sb = StringBuilder()
        sb.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        sb.append("Content-Type: $type\r\nAccept-Ranges: bytes\r\nConnection: close\r\n")
        if (size > 0) {
            sb.append("Content-Length: ${end - start + 1}\r\n")
            if (partial) sb.append("Content-Range: bytes $start-$end/$size\r\n")
        }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray())
        if (head) { out.flush(); return }

        cr.openInputStream(uri)?.use { input ->
            var skip = start
            while (skip > 0) {
                val n = input.skip(skip)
                if (n <= 0) { if (input.read() < 0) return; skip -= 1 } else skip -= n
            }
            var remaining = if (size > 0) end - start + 1 else Long.MAX_VALUE
            val buf = ByteArray(64 * 1024)
            while (remaining > 0) {
                val r = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (r < 0) break
                out.write(buf, 0, r)
                remaining -= r
            }
        }
        out.flush()
    }
}
