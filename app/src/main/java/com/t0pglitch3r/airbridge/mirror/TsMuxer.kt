package com.t0pglitch3r.airbridge.mirror

import java.io.ByteArrayOutputStream

/**
 * Minimal MPEG-2 Transport Stream writer for one H.264 video stream — enough for HLS.
 * Each segment starts with PAT + PMT, and every access unit becomes one PES packet.
 */
class TsMuxer {
    private val ccPat = Counter()
    private val ccPmt = Counter()
    private val ccVideo = Counter()
    private var out = ByteArrayOutputStream()

    private class Counter { var v = 0; fun next(): Int { val c = v; v = (v + 1) and 0x0F; return c } }

    fun startSegment() {
        out = ByteArrayOutputStream()
        writePsi(PAT_PID, ccPat, PAT)
        writePsi(PMT_PID, ccPmt, PMT)
    }

    fun finishSegment(): ByteArray = out.toByteArray()

    /**
     * @param annexB H.264 access unit with start codes (as MediaCodec outputs it)
     * @param pts90k presentation time in 90 kHz units
     */
    fun writeVideo(annexB: ByteArray, pts90k: Long, keyFrame: Boolean, spsPps: ByteArray?) {
        val es = ByteArrayOutputStream()
        es.write(AUD)
        if (keyFrame && spsPps != null) es.write(spsPps)
        es.write(annexB)
        val payload = es.toByteArray()

        val pes = ByteArrayOutputStream()
        pes.write(byteArrayOf(0, 0, 1, 0xE0.toByte(), 0, 0, 0x80.toByte(), 0x80.toByte(), 5))
        pes.write(ptsBytes(pts90k))
        pes.write(payload)
        val data = pes.toByteArray()

        var off = 0
        var first = true
        while (off < data.size) {
            val pcr = if (first) maxOf(0L, pts90k - 9000) else null
            off += writePacket(VIDEO_PID, ccVideo, first, pcr, first && keyFrame, data, off)
            first = false
        }
    }

    private fun writePacket(pid: Int, cc: Counter, start: Boolean, pcr: Long?, randomAccess: Boolean,
                            data: ByteArray, offset: Int): Int {
        val remaining = data.size - offset
        var afLen = if (pcr != null) 8 else 0 // bytes incl. the length byte
        val payloadLen = minOf(184 - afLen, remaining)
        val stuffing = 184 - afLen - payloadLen
        afLen += stuffing

        val p = ByteArray(188)
        p[0] = 0x47
        p[1] = ((if (start) 0x40 else 0) or ((pid shr 8) and 0x1F)).toByte()
        p[2] = (pid and 0xFF).toByte()
        p[3] = ((if (afLen > 0) 0x30 else 0x10) or cc.next()).toByte()
        var i = 4
        if (afLen > 0) {
            p[i++] = (afLen - 1).toByte()
            if (afLen > 1) {
                var flags = 0
                if (randomAccess) flags = flags or 0x40
                if (pcr != null) flags = flags or 0x10
                p[i++] = flags.toByte()
                if (pcr != null) {
                    p[i++] = (pcr shr 25).toByte()
                    p[i++] = (pcr shr 17).toByte()
                    p[i++] = (pcr shr 9).toByte()
                    p[i++] = (pcr shr 1).toByte()
                    p[i++] = (((pcr and 1) shl 7) or 0x7E).toByte()
                    p[i++] = 0
                }
                while (i < 4 + afLen) p[i++] = 0xFF.toByte()
            }
        }
        System.arraycopy(data, offset, p, i, payloadLen)
        out.write(p)
        return payloadLen
    }

    private fun writePsi(pid: Int, cc: Counter, section: ByteArray) {
        val p = ByteArray(188) { 0xFF.toByte() }
        p[0] = 0x47
        p[1] = (0x40 or ((pid shr 8) and 0x1F)).toByte()
        p[2] = (pid and 0xFF).toByte()
        p[3] = (0x10 or cc.next()).toByte()
        p[4] = 0 // pointer field
        System.arraycopy(section, 0, p, 5, section.size)
        out.write(p)
    }

    companion object {
        const val PAT_PID = 0x0000
        const val PMT_PID = 0x1000
        const val VIDEO_PID = 0x0100

        private val AUD = byteArrayOf(0, 0, 0, 1, 0x09, 0xF0.toByte())

        private val PAT = withCrc(byteArrayOf(
            0x00, 0xB0.toByte(), 0x0D, 0x00, 0x01, 0xC1.toByte(), 0x00, 0x00,
            0x00, 0x01, (0xE0 or (PMT_PID shr 8)).toByte(), (PMT_PID and 0xFF).toByte()
        ))

        private val PMT = withCrc(byteArrayOf(
            0x02, 0xB0.toByte(), 0x12, 0x00, 0x01, 0xC1.toByte(), 0x00, 0x00,
            (0xE0 or (VIDEO_PID shr 8)).toByte(), (VIDEO_PID and 0xFF).toByte(), // PCR PID
            0xF0.toByte(), 0x00,                                                   // program info length
            0x1B, (0xE0 or (VIDEO_PID shr 8)).toByte(), (VIDEO_PID and 0xFF).toByte(), 0xF0.toByte(), 0x00 // H.264
        ))

        private fun ptsBytes(pts: Long): ByteArray = byteArrayOf(
            (0x20 or ((pts shr 29) and 0x0E).toInt() or 1).toByte(),
            (pts shr 22).toByte(),
            (((pts shr 14) and 0xFE) or 1).toByte(),
            (pts shr 7).toByte(),
            (((pts shl 1) and 0xFE) or 1).toByte(),
        )

        private fun withCrc(section: ByteArray): ByteArray {
            var crc = 0xFFFFFFFF.toInt()
            for (b in section) {
                crc = crc xor ((b.toInt() and 0xFF) shl 24)
                repeat(8) { crc = if (crc and 0x80000000.toInt() != 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
            }
            return section + byteArrayOf((crc ushr 24).toByte(), (crc ushr 16).toByte(), (crc ushr 8).toByte(), crc.toByte())
        }
    }
}
