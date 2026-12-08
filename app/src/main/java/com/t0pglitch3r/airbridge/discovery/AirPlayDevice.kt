package com.t0pglitch3r.airbridge.discovery

import java.net.InetAddress

/**
 * One AirPlay receiver. Apple TVs advertise both an "_airplay._tcp" service (video/photos,
 * HTTP API) and a "_raop._tcp" service (audio, RTSP). Plain AirPlay speakers usually only
 * advertise "_raop._tcp".
 */
data class AirPlayDevice(
    val name: String,
    val host: InetAddress,
    val airplayPort: Int? = null,
    val raopPort: Int? = null,
    val airplayTxt: Map<String, String> = emptyMap(),
    val raopTxt: Map<String, String> = emptyMap(),
) {
    val key: String get() = name

    val model: String get() = airplayTxt["model"] ?: raopTxt["am"] ?: "AirPlay device"

    /** Feature bitfield from the "features" TXT record ("0x5A7FFFF7,0x1E" style). */
    val features: Long
        get() {
            val raw = airplayTxt["features"] ?: raopTxt["ft"] ?: return 0
            val parts = raw.split(",").map { it.trim().removePrefix("0x").removePrefix("0X") }
            return try {
                val lo = parts[0].toLong(16)
                val hi = if (parts.size > 1) parts[1].toLong(16) else 0L
                (hi shl 32) or lo
            } catch (_: NumberFormatException) { 0 }
        }

    val supportsVideo: Boolean get() = airplayPort != null && (features and 0x1L != 0L || features == 0L)
    val supportsPhotos: Boolean get() = airplayPort != null && (features and 0x2L != 0L || features == 0L)
    val supportsAudio: Boolean get() = raopPort != null || airplayPort != null

    /** Apple TV / Mac style receivers that can play a URL or HLS stream. */
    val isVideoReceiver: Boolean get() = supportsVideo

    /** RAOP encryption types the receiver accepts: 0 = none, 1 = RSA, 3 = FairPlay, 4 = MFi, 5 = FairPlay SAPv2.5 */
    val raopEncryptionTypes: Set<Int>
        get() = (raopTxt["et"] ?: "0").split(",").mapNotNull { it.trim().toIntOrNull() }.toSet()

    /** Apple's "pk" TXT value; receivers that publish one usually want HomeKit-style pairing. */
    val wantsPairing: Boolean get() = airplayTxt.containsKey("pk") || raopTxt.containsKey("pk")

    fun summary(): String {
        val caps = buildList {
            if (supportsVideo) add("video")
            if (supportsPhotos) add("photos")
            if (raopPort != null) add("audio")
        }
        return "$model · ${host.hostAddress} · ${caps.joinToString(", ")}"
    }
}
