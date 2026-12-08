package com.t0pglitch3r.airbridge.crypto

import java.math.BigInteger
import java.security.SecureRandom

/**
 * SRP-6a client as used by Apple's HomeKit-style pair-setup:
 * 3072-bit group (RFC 5054), generator 5, SHA-512, username "Pair-Setup".
 */
class Srp6a(private val username: String, private val password: String) {

    private val a: BigInteger = BigInteger(1, ByteArray(32).also { SecureRandom().nextBytes(it) })
    val publicA: BigInteger = G.modPow(a, N)
    lateinit var sessionKey: ByteArray
        private set
    private lateinit var m1: ByteArray
    private lateinit var aBytes: ByteArray

    /** Returns (A, M1) given the receiver's salt and public value B. */
    fun process(salt: ByteArray, bBytes: ByteArray): Pair<ByteArray, ByteArray> {
        val b = BigInteger(1, bBytes)
        require(b.mod(N) != BigInteger.ZERO) { "Bad SRP public value from device" }
        aBytes = unsigned(publicA)

        val k = BigInteger(1, CryptoUtil.sha512(unsigned(N), pad(G)))
        val u = BigInteger(1, CryptoUtil.sha512(pad(publicA), pad(b)))
        val inner = CryptoUtil.sha512("$username:$password".toByteArray())
        val x = BigInteger(1, CryptoUtil.sha512(salt, inner))

        val gx = G.modPow(x, N)
        var base = b.subtract(k.multiply(gx)).mod(N)
        if (base.signum() < 0) base = base.add(N)
        val s = base.modPow(a.add(u.multiply(x)), N)
        sessionKey = CryptoUtil.sha512(unsigned(s))

        val hN = CryptoUtil.sha512(unsigned(N))
        val hG = CryptoUtil.sha512(unsigned(G))
        val hXor = ByteArray(hN.size) { (hN[it].toInt() xor hG[it].toInt()).toByte() }
        val hI = CryptoUtil.sha512(username.toByteArray())
        m1 = CryptoUtil.sha512(hXor, hI, salt, aBytes, unsigned(b), sessionKey)
        return aBytes to m1
    }

    /** Checks the receiver's proof M2 = H(A | M1 | K). */
    fun verifyServerProof(m2: ByteArray): Boolean =
        CryptoUtil.sha512(aBytes, m1, sessionKey).contentEquals(m2)

    companion object {
        private val N = BigInteger(
            ("FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A0879" +
                    "8E3404DDEF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B" +
                    "0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF0598DA4836" +
                    "1C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB9ED529077096966D670C354E4ABC9804" +
                    "F1746C08CA18217C32905E462E36CE3BE39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF6" +
                    "955817183995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64" +
                    "ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7ABF5AE8CDB0933D71E8C94E04A25619DCEE3D226" +
                    "1AD2EE6BF12FFA06D98A0864D87602733EC86A64521F2B18177B200CBBE117577A615D6C770988C0BAD946E2" +
                    "08E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF"), 16
        )
        private val G = BigInteger.valueOf(5)
        private const val N_LEN = 384

        fun unsigned(v: BigInteger): ByteArray {
            val b = v.toByteArray()
            return if (b.size > 1 && b[0].toInt() == 0) b.copyOfRange(1, b.size) else b
        }

        fun pad(v: BigInteger): ByteArray {
            val b = unsigned(v)
            return if (b.size >= N_LEN) b else ByteArray(N_LEN - b.size) + b
        }
    }
}
