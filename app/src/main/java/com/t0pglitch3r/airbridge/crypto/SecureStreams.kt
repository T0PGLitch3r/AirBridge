package com.t0pglitch3r.airbridge.crypto

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/**
 * The encrypted channel used after pair-verify: each frame is
 * [2-byte little-endian length][ChaCha20-Poly1305 ciphertext][16-byte tag], AAD = the length bytes,
 * nonce = per-direction 64-bit counter.
 */
class EncryptingOutputStream(private val out: OutputStream, private val key: ByteArray) : OutputStream() {
    private val pending = ByteArrayOutputStream()
    private var counter = 0L

    override fun write(b: Int) { pending.write(b) }
    override fun write(b: ByteArray, off: Int, len: Int) { pending.write(b, off, len) }

    @Synchronized
    override fun flush() {
        val data = pending.toByteArray()
        pending.reset()
        var off = 0
        while (off < data.size) {
            val len = minOf(1024, data.size - off)
            val aad = byteArrayOf((len and 0xFF).toByte(), (len shr 8).toByte())
            val sealed = CryptoUtil.chachaEncrypt(key, CryptoUtil.counterNonce(counter++), data.copyOfRange(off, off + len), aad)
            out.write(aad)
            out.write(sealed)
            off += len
        }
        out.flush()
    }

    override fun close() = out.close()
}

class DecryptingInputStream(private val input: InputStream, private val key: ByteArray) : InputStream() {
    private var buf = ByteArray(0)
    private var pos = 0
    private var counter = 0L

    private fun readFully(n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(b, off, n - off)
            if (r < 0) throw EOFException("connection closed")
            off += r
        }
        return b
    }

    private fun fill(): Boolean {
        val lenBytes = try { readFully(2) } catch (e: EOFException) { return false }
        val len = (lenBytes[0].toInt() and 0xFF) or ((lenBytes[1].toInt() and 0xFF) shl 8)
        val sealed = readFully(len + 16)
        buf = CryptoUtil.chachaDecrypt(key, CryptoUtil.counterNonce(counter++), sealed, lenBytes)
        pos = 0
        return true
    }

    override fun read(): Int {
        while (pos >= buf.size) if (!fill()) return -1
        return buf[pos++].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (pos >= buf.size) if (!fill()) return -1
        val n = minOf(len, buf.size - pos)
        System.arraycopy(buf, pos, b, off, n)
        pos += n
        return n
    }

    override fun available(): Int = buf.size - pos
    override fun close() = input.close()
}
