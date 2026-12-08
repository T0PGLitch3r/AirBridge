package com.t0pglitch3r.airbridge.server

import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.t0pglitch3r.airbridge.App
import com.t0pglitch3r.airbridge.leonida.LeonidaFeed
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
/** The page the PC server's browser shows in the game: the phone screen, and clicks on it go back to the phone. */
private fun leonidaPage(): String {
    val fit = com.t0pglitch3r.airbridge.leonida.PhoneControl.fit.css
    val key = com.t0pglitch3r.airbridge.leonida.PhoneControl.webKey
    return """<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,user-scalable=no">
<title>Phone screen</title>
<style>html,body{margin:0;height:100%;background:#000;overflow:hidden;touch-action:none;user-select:none}
img{display:block;width:100%;height:100%;object-fit:$fit;-webkit-user-drag:none}
#w{position:fixed;inset:0;display:flex;align-items:center;justify-content:center;color:#888;font:16px sans-serif;text-align:center;padding:24px}</style>
</head><body><div id="w">Waiting for the phone…</div>
<img id="s" alt="" draggable="false" onload="document.getElementById('w').style.display='none'"
 onerror="setTimeout(function(){location.reload()},2000)" src="/leonida/stream.mjpeg">
<script>
(function(){
var img=document.getElementById('s'),FIT='$fit',K='$key',down=false,lastMove=0;
function norm(e){var r=img.getBoundingClientRect(),iw=img.naturalWidth,ih=img.naturalHeight;if(!iw)return null;
 var x=e.clientX-r.left,y=e.clientY-r.top;
 if(FIT==='fill')return[x/r.width,y/r.height];
 var s=FIT==='cover'?Math.max(r.width/iw,r.height/ih):Math.min(r.width/iw,r.height/ih),dw=iw*s,dh=ih*s;
 var nx=(x-(r.width-dw)/2)/dw,ny=(y-(r.height-dh)/2)/dh;
 return(nx<0||ny<0||nx>1||ny>1)?null:[nx,ny];}
function send(t,p,extra){if(!p&&t!=='u')return;
 var q='/leonida/input?k='+K+'&t='+t+(p?'&x='+p[0].toFixed(4)+'&y='+p[1].toFixed(4):'')+(extra||'');
 try{fetch(q,{method:'POST',keepalive:true}).catch(function(){});}catch(_){}}
addEventListener('pointerdown',function(e){down=true;send('d',norm(e));e.preventDefault();});
addEventListener('pointermove',function(e){if(!down)return;var n=Date.now();if(n-lastMove<30)return;lastMove=n;send('m',norm(e));});
addEventListener('pointerup',function(e){if(!down)return;down=false;send('u',norm(e));});
addEventListener('pointercancel',function(){if(down){down=false;send('u',null);}});
addEventListener('wheel',function(e){var r=img.getBoundingClientRect();
 send('w',norm(e),'&dy='+(e.deltaY/r.height).toFixed(4)+'&dx='+(e.deltaX/r.width).toFixed(4));e.preventDefault();},{passive:false});
addEventListener('contextmenu',function(e){e.preventDefault();});
})();
</script>
</body></html>"""
}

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
                    path == "/leonida" || path == "/leonida/" -> sendBytes(out, 200, "text/html; charset=utf-8",
                        leonidaPage().toByteArray(), head, extra = "Cache-Control: no-cache\r\n")
                    path.startsWith("/ctrl-int/1/") -> { // AirPlay speaker -> phone: play / pause / next (DACP)
                        val ok = com.t0pglitch3r.airbridge.raop.RemoteControl.handle(path.removePrefix("/ctrl-int/1/"), headers["active-remote"])
                        out.write(("HTTP/1.1 ${if (ok) "204 No Content" else "403 Forbidden"}\r\nDAAP-Server: AirBridge/1.0\r\n" +
                                "Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray())
                        out.flush()
                    }
                    path == "/leonida/input" -> {
                        leonidaInput(parts[1].substringAfter('?', ""))
                        sendBytes(out, 200, "text/plain", "ok".toByteArray(), head)
                    }
                    path == "/leonida/stream.mjpeg" -> serveMjpeg(out, head)
                    path.startsWith("/m/") -> serveFile(out, path.removePrefix("/m/").substringBefore('.'), headers["range"], head)
                    else -> sendBytes(out, 404, "text/plain", "not found".toByteArray(), head)
                }
            } catch (e: Exception) {
                Log.d("MediaServer", "request ended: ${e.message}")
            }
        }
    }

    /** Taps / drags / scrolls from the page in the game (through the PC server) -> the phone. */
    private fun leonidaInput(query: String) {
        val q = query.split('&').mapNotNull { kv -> kv.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
        val pc = com.t0pglitch3r.airbridge.leonida.PhoneControl
        if (q["k"] != pc.webKey || !LeonidaFeed.active) return
        val p = q["x"]?.toFloatOrNull()?.let { x -> q["y"]?.toFloatOrNull()?.let { y -> android.graphics.PointF(x, y) } }
        when (q["t"]) {
            "d" -> p?.let { pc.press(it) }
            "m" -> p?.let { pc.move(it) }
            "u" -> pc.release(p)
            "w" -> p?.let { pc.wheel(it, q["dy"]?.toFloatOrNull() ?: 0f, q["dx"]?.toFloatOrNull() ?: 0f) }
        }
    }

    /** Endless multipart JPEG stream of the phone screen (an <img> in any browser plays it). */
    private fun serveMjpeg(out: OutputStream, head: Boolean) {
        if (!LeonidaFeed.active) return sendBytes(out, 404, "text/plain", "not streaming".toByteArray(), head)
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                "Cache-Control: no-cache, no-store\r\nPragma: no-cache\r\nConnection: close\r\n\r\n").toByteArray())
        out.flush()
        if (head) return
        var last = 0L
        LeonidaFeed.addWatcher()
        try {
            while (true) {
                val (n, jpeg) = LeonidaFeed.next(last) ?: break
                if (n == last) continue
                last = n
                out.write("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpeg.size}\r\n\r\n".toByteArray())
                out.write(jpeg)
                out.write("\r\n".toByteArray())
                out.flush()
            }
        } finally {
            LeonidaFeed.removeWatcher()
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
