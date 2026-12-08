package com.t0pglitch3r.airbridge.raop

/**
 * Wraps 16-bit stereo PCM in an "uncompressed" ALAC frame (the escape mode every ALAC
 * decoder supports). Bigger than real ALAC but trivial and CPU-free.
 */
object AlacRaw {
    private class BitWriter(size: Int) {
        val buf = ByteArray(size)
        private var bitPos = 0
        fun write(value: Int, bits: Int) {
            for (i in bits - 1 downTo 0) {
                if ((value ushr i) and 1 != 0) {
                    val byteIdx = bitPos ushr 3
                    buf[byteIdx] = (buf[byteIdx].toInt() or (0x80 ushr (bitPos and 7))).toByte()
                }
                bitPos++
            }
        }
        val length get() = (bitPos + 7) ushr 3
    }

    /** @param pcm interleaved L,R samples; frames = pcm.size / 2 */
    fun encode(pcm: ShortArray): ByteArray {
        val frames = pcm.size / 2
        val w = BitWriter(8 + frames * 4 + 1)
        w.write(1, 3)   // element: channel pair (stereo)
        w.write(0, 4)   // element instance tag
        w.write(0, 12)  // unused
        w.write(1, 1)   // has size
        w.write(0, 2)   // unused
        w.write(1, 1)   // not compressed
        w.write(frames ushr 16, 16)
        w.write(frames and 0xFFFF, 16)
        for (i in 0 until frames * 2) w.write(pcm[i].toInt() and 0xFFFF, 16)
        w.write(7, 3)   // end tag
        return w.buf.copyOf(w.length)
    }
}
