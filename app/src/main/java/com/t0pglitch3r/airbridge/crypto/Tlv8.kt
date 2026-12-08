package com.t0pglitch3r.airbridge.crypto

import java.io.ByteArrayOutputStream

/** HomeKit-style TLV8: type(1) length(1) value; values over 255 bytes are split into fragments. */
object Tlv8 {
    const val METHOD = 0x00
    const val IDENTIFIER = 0x01
    const val SALT = 0x02
    const val PUBLIC_KEY = 0x03
    const val PROOF = 0x04
    const val ENCRYPTED_DATA = 0x05
    const val SEQ_NO = 0x06
    const val ERROR = 0x07
    const val SIGNATURE = 0x0A
    const val FLAGS = 0x13

    fun encode(vararg items: Pair<Int, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((type, value) in items) {
            if (value.isEmpty()) {
                out.write(type); out.write(0); continue
            }
            var off = 0
            while (off < value.size) {
                val len = minOf(255, value.size - off)
                out.write(type); out.write(len); out.write(value, off, len)
                off += len
            }
        }
        return out.toByteArray()
    }

    fun decode(data: ByteArray): Map<Int, ByteArray> {
        val result = LinkedHashMap<Int, ByteArray>()
        var i = 0
        var lastType = -1
        while (i + 1 < data.size) {
            val type = data[i].toInt() and 0xFF
            val len = data[i + 1].toInt() and 0xFF
            val value = data.copyOfRange(i + 2, minOf(data.size, i + 2 + len))
            result[type] = if (type == lastType && result.containsKey(type)) result[type]!! + value else value
            lastType = type
            i += 2 + len
        }
        return result
    }

    fun byte(v: Int) = byteArrayOf(v.toByte())
}
