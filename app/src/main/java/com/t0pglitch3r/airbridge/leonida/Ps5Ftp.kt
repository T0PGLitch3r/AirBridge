package com.t0pglitch3r.airbridge.leonida

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/** Puts one file on the PS5 over FTP (the same way as copying MP3s), e.g. /data/leonida/webrender.cfg. */
object Ps5Ftp {
    fun put(host: String, port: Int, path: String, data: ByteArray) {
        Socket().use { s ->
            s.connect(InetSocketAddress(host, port), 5000)
            s.soTimeout = 10_000
            val r = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
            val w = s.getOutputStream()
            fun reply(): Pair<Int, String> {
                var line = r.readLine() ?: throw IOException("FTP server closed the connection")
                val code = line.take(3)
                if (line.length > 3 && line[3] == '-') {
                    while (true) {
                        line = r.readLine() ?: throw IOException("FTP server closed the connection")
                        if (line.startsWith("$code ")) break
                    }
                }
                return (code.toIntOrNull() ?: 0) to line
            }
            fun cmd(c: String): Pair<Int, String> { w.write("$c\r\n".toByteArray()); w.flush(); return reply() }
            fun need(rp: Pair<Int, String>, vararg ok: Int): Pair<Int, String> {
                if (rp.first !in ok) throw IOException("FTP: ${rp.second}")
                return rp
            }
            need(reply(), 220)
            val u = cmd("USER anonymous")
            if (u.first == 331) need(cmd("PASS anonymous"), 230, 202) else need(u, 230)
            need(cmd("TYPE I"), 200)
            val dir = path.substringBeforeLast('/')
            if (dir.isNotEmpty()) cmd("MKD $dir") // fine if it exists
            val pasv = need(cmd("PASV"), 227).second
            val nums = Regex("(\\d+),(\\d+),(\\d+),(\\d+),(\\d+),(\\d+)").find(pasv)?.groupValues
                ?: throw IOException("FTP: bad PASV reply")
            val dataPort = nums[5].toInt() * 256 + nums[6].toInt()
            Socket().use { d ->
                d.connect(InetSocketAddress(host, dataPort), 5000) // the PS5's own address, not the one in the reply
                need(cmd("STOR $path"), 125, 150)
                val o: OutputStream = d.getOutputStream()
                o.write(data); o.flush()
            }
            need(reply(), 226, 250)
            runCatching { cmd("QUIT") }
        }
    }
}
