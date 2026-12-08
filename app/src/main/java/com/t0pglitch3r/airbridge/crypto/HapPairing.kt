package com.t0pglitch3r.airbridge.crypto

import android.content.Context
import com.t0pglitch3r.airbridge.App
import com.t0pglitch3r.airbridge.net.ProtocolConnection
import com.t0pglitch3r.airbridge.net.ProtocolException
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.security.SecureRandom
import java.util.UUID

/** Long-term keys proving this phone was paired with a device. */
data class PairingCredentials(val deviceLtpk: ByteArray, val deviceId: ByteArray)

/** Our controller identity (one Ed25519 key for the whole app). */
object ControllerIdentity {
    private val prefs get() = App.instance.getSharedPreferences("airbridge", Context.MODE_PRIVATE)

    val pairingId: String by lazy {
        prefs.getString("controller_id", null) ?: UUID.randomUUID().toString().uppercase().also {
            prefs.edit().putString("controller_id", it).apply()
        }
    }

    val privateKey: Ed25519PrivateKeyParameters by lazy {
        val seedHex = prefs.getString("controller_seed", null)
        val seed = seedHex?.hexToBytes() ?: ByteArray(32).also {
            SecureRandom().nextBytes(it)
            prefs.edit().putString("controller_seed", it.toHex()).apply()
        }
        Ed25519PrivateKeyParameters(seed, 0)
    }

    val publicKey: ByteArray by lazy { privateKey.generatePublicKey().encoded }

    fun sign(data: ByteArray): ByteArray {
        val s = Ed25519Signer()
        s.init(true, privateKey)
        s.update(data, 0, data.size)
        return s.generateSignature()
    }
}

object CredentialStore {
    private val prefs get() = App.instance.getSharedPreferences("airbridge_pairings", Context.MODE_PRIVATE)

    fun get(deviceName: String): PairingCredentials? {
        val v = prefs.getString(deviceName, null) ?: return null
        val (ltpk, id) = v.split(":").takeIf { it.size == 2 } ?: return null
        return PairingCredentials(ltpk.hexToBytes(), id.hexToBytes())
    }

    fun put(deviceName: String, c: PairingCredentials) =
        prefs.edit().putString(deviceName, "${c.deviceLtpk.toHex()}:${c.deviceId.toHex()}").apply()

    fun remove(deviceName: String) = prefs.edit().remove(deviceName).apply()
}

/**
 * Apple "HAP" pairing over the AirPlay control connection:
 *   pair-setup (SRP-6a with the PIN shown on the TV) once, then pair-verify on every connection,
 *   after which the connection is encrypted with ChaCha20-Poly1305.
 */
object HapPairing {
    private val HKP = mapOf("X-Apple-HKP" to "3")
    private const val OCTET = "application/octet-stream"

    private fun post(conn: ProtocolConnection, path: String, body: ByteArray): Map<Int, ByteArray> {
        val r = conn.request("POST", path, body, OCTET, HKP)
        if (!r.ok) throw ProtocolException(r.code, "$path failed: ${r.code} ${r.message}")
        val tlv = Tlv8.decode(r.body)
        tlv[Tlv8.ERROR]?.let {
            val code = it.firstOrNull()?.toInt() ?: -1
            throw ProtocolException(r.code, if (code == 2) "Wrong PIN" else "Device returned pairing error $code")
        }
        return tlv
    }

    /** Asks the TV to show a 4-digit PIN. */
    fun startPinDisplay(conn: ProtocolConnection) {
        val r = conn.request("POST", "/pair-pin-start", null, null, emptyMap())
        if (!r.ok) throw ProtocolException(r.code, "Device refused to show a PIN (${r.code})")
    }

    fun pairSetup(conn: ProtocolConnection, pin: String): PairingCredentials {
        // M1 -> M2
        val m2 = post(conn, "/pair-setup", Tlv8.encode(Tlv8.METHOD to Tlv8.byte(0), Tlv8.SEQ_NO to Tlv8.byte(1)))
        val salt = m2[Tlv8.SALT] ?: error("No salt from device")
        val serverPub = m2[Tlv8.PUBLIC_KEY] ?: error("No SRP key from device")

        // M3 -> M4
        val srp = Srp6a("Pair-Setup", pin)
        val (a, proof) = srp.process(salt, serverPub)
        val m4 = post(conn, "/pair-setup", Tlv8.encode(Tlv8.SEQ_NO to Tlv8.byte(3), Tlv8.PUBLIC_KEY to a, Tlv8.PROOF to proof))
        val serverProof = m4[Tlv8.PROOF] ?: error("No proof from device")
        if (!srp.verifyServerProof(serverProof)) error("Device proof did not match (wrong PIN?)")

        // M5 -> M6
        val k = srp.sessionKey
        val encKey = CryptoUtil.hkdf(k, "Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info")
        val x = CryptoUtil.hkdf(k, "Pair-Setup-Controller-Sign-Salt", "Pair-Setup-Controller-Sign-Info")
        val id = ControllerIdentity.pairingId.toByteArray()
        val sig = ControllerIdentity.sign(x + id + ControllerIdentity.publicKey)
        val sub = Tlv8.encode(Tlv8.IDENTIFIER to id, Tlv8.PUBLIC_KEY to ControllerIdentity.publicKey, Tlv8.SIGNATURE to sig)
        val enc = CryptoUtil.chachaEncrypt(encKey, CryptoUtil.labelNonce("PS-Msg05"), sub)
        val m6 = post(conn, "/pair-setup", Tlv8.encode(Tlv8.SEQ_NO to Tlv8.byte(5), Tlv8.ENCRYPTED_DATA to enc))

        val dec = CryptoUtil.chachaDecrypt(encKey, CryptoUtil.labelNonce("PS-Msg06"), m6[Tlv8.ENCRYPTED_DATA] ?: error("No M6 data"))
        val inner = Tlv8.decode(dec)
        return PairingCredentials(
            deviceLtpk = inner[Tlv8.PUBLIC_KEY] ?: error("No device key"),
            deviceId = inner[Tlv8.IDENTIFIER] ?: ByteArray(0),
        )
    }

    /** Runs pair-verify and switches the connection to the encrypted transport. */
    fun pairVerify(conn: ProtocolConnection, creds: PairingCredentials) {
        val eph = X25519PrivateKeyParameters(SecureRandom())
        val ourPub = eph.generatePublicKey().encoded

        val m2 = post(conn, "/pair-verify", Tlv8.encode(Tlv8.SEQ_NO to Tlv8.byte(1), Tlv8.PUBLIC_KEY to ourPub))
        val devPub = m2[Tlv8.PUBLIC_KEY] ?: error("No verify key from device")
        val shared = ByteArray(32)
        X25519Agreement().apply { init(eph) }.calculateAgreement(X25519PublicKeyParameters(devPub, 0), shared, 0)

        val sessKey = CryptoUtil.hkdf(shared, "Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info")
        val dec = CryptoUtil.chachaDecrypt(sessKey, CryptoUtil.labelNonce("PV-Msg02"), m2[Tlv8.ENCRYPTED_DATA] ?: error("No M2 data"))
        val inner = Tlv8.decode(dec)
        val devId = inner[Tlv8.IDENTIFIER] ?: ByteArray(0)
        val devSig = inner[Tlv8.SIGNATURE] ?: error("No device signature")
        val verifier = Ed25519Signer().apply { init(false, Ed25519PublicKeyParameters(creds.deviceLtpk, 0)) }
        val signed = devPub + devId + ourPub
        verifier.update(signed, 0, signed.size)
        if (!verifier.verifySignature(devSig)) error("Device identity changed — please pair again")

        val id = ControllerIdentity.pairingId.toByteArray()
        val sig = ControllerIdentity.sign(ourPub + id + devPub)
        val enc = CryptoUtil.chachaEncrypt(sessKey, CryptoUtil.labelNonce("PV-Msg03"),
            Tlv8.encode(Tlv8.IDENTIFIER to id, Tlv8.SIGNATURE to sig))
        post(conn, "/pair-verify", Tlv8.encode(Tlv8.SEQ_NO to Tlv8.byte(3), Tlv8.ENCRYPTED_DATA to enc))

        val writeKey = CryptoUtil.hkdf(shared, "Control-Salt", "Control-Write-Encryption-Key")
        val readKey = CryptoUtil.hkdf(shared, "Control-Salt", "Control-Read-Encryption-Key")
        conn.enableEncryption(writeKey, readKey)
    }
}

fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
fun String.hexToBytes(): ByteArray = ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
