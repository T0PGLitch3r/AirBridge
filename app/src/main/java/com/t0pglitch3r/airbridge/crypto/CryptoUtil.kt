package com.t0pglitch3r.airbridge.crypto

import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.security.MessageDigest

object CryptoUtil {
    fun sha512(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-512")
        parts.forEach { md.update(it) }
        return md.digest()
    }

    fun hkdf(ikm: ByteArray, salt: String, info: String, len: Int = 32): ByteArray {
        val gen = HKDFBytesGenerator(SHA512Digest())
        gen.init(HKDFParameters(ikm, salt.toByteArray(), info.toByteArray()))
        return ByteArray(len).also { gen.generateBytes(it, 0, len) }
    }

    /** 12-byte nonce: 4 zero bytes followed by an 8-byte ASCII label such as "PS-Msg05". */
    fun labelNonce(label: String): ByteArray {
        val l = label.toByteArray()
        return ByteArray(12 - l.size) + l
    }

    /** 12-byte nonce: 4 zero bytes followed by a 64-bit little-endian counter. */
    fun counterNonce(counter: Long): ByteArray {
        val n = ByteArray(12)
        for (i in 0 until 8) n[4 + i] = (counter ushr (8 * i)).toByte()
        return n
    }

    fun chachaEncrypt(key: ByteArray, nonce: ByteArray, plain: ByteArray, aad: ByteArray? = null): ByteArray {
        val c = ChaCha20Poly1305()
        c.init(true, AEADParameters(KeyParameter(key), 128, nonce, aad))
        val out = ByteArray(c.getOutputSize(plain.size))
        val n = c.processBytes(plain, 0, plain.size, out, 0)
        c.doFinal(out, n)
        return out
    }

    fun chachaDecrypt(key: ByteArray, nonce: ByteArray, cipherAndTag: ByteArray, aad: ByteArray? = null): ByteArray {
        val c = ChaCha20Poly1305()
        c.init(false, AEADParameters(KeyParameter(key), 128, nonce, aad))
        val out = ByteArray(c.getOutputSize(cipherAndTag.size))
        val n = c.processBytes(cipherAndTag, 0, cipherAndTag.size, out, 0)
        c.doFinal(out, n)
        return out
    }
}
