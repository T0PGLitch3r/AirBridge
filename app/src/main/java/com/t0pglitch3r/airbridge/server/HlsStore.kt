package com.t0pglitch3r.airbridge.server

import java.util.concurrent.ConcurrentLinkedDeque

/** In-memory live HLS playlist used for screen mirroring (a sliding window of MPEG-TS segments). */
object HlsStore {
    class Segment(val seq: Int, val duration: Double, val data: ByteArray)

    private const val WINDOW = 6
    private const val KEEP = 12
    private val segments = ConcurrentLinkedDeque<Segment>()
    @Volatile private var nextSeq = 0
    @Volatile var targetDuration = 3

    @Synchronized
    fun reset() {
        segments.clear()
        nextSeq = 0
    }

    @Synchronized
    fun add(data: ByteArray, durationSec: Double) {
        segments.addLast(Segment(nextSeq++, durationSec, data))
        while (segments.size > KEEP) segments.pollFirst()
    }

    val count: Int get() = segments.size

    @Synchronized
    fun playlist(): String {
        val live = segments.toList().takeLast(WINDOW)
        val sb = StringBuilder()
        sb.append("#EXTM3U\n#EXT-X-VERSION:3\n")
        sb.append("#EXT-X-TARGETDURATION:$targetDuration\n")
        sb.append("#EXT-X-MEDIA-SEQUENCE:${live.firstOrNull()?.seq ?: 0}\n")
        for (s in live) {
            sb.append("#EXTINF:%.3f,\n".format(java.util.Locale.US, s.duration))
            sb.append("seg${s.seq}.ts\n")
        }
        return sb.toString()
    }

    fun segment(name: String): ByteArray? {
        val seq = name.removePrefix("seg").removeSuffix(".ts").toIntOrNull() ?: return null
        return segments.firstOrNull { it.seq == seq }?.data
    }
}
