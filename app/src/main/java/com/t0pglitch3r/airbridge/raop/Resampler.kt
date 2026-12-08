package com.t0pglitch3r.airbridge.raop

/** Streaming linear resampler to 44.1 kHz stereo 16-bit (what AirPlay audio uses). */
class Resampler(private val inRate: Int, private val inCh: Int) {
    private val step = inRate.toDouble() / OUT_RATE
    private var pos = 0.0
    private var prevL = 0
    private var prevR = 0

    fun process(input: ShortArray): ShortArray {
        val frames = input.size / inCh
        if (frames == 0) return ShortArray(0)
        if (inRate == OUT_RATE && inCh == 2) return input
        fun l(i: Int) = if (i < 0) prevL else input[i * inCh].toInt()
        fun r(i: Int) = if (i < 0) prevR else if (inCh > 1) input[i * inCh + 1].toInt() else input[i * inCh].toInt()

        val out = ShortArray(((frames / step) + 4).toInt() * 2)
        var o = 0
        while (pos < frames - 1 && o + 1 < out.size) {
            val i = Math.floor(pos).toInt()
            val f = pos - i
            out[o++] = (l(i) + (l(i + 1) - l(i)) * f).toInt().toShort()
            out[o++] = (r(i) + (r(i + 1) - r(i)) * f).toInt().toShort()
            pos += step
        }
        prevL = l(frames - 1); prevR = r(frames - 1)
        pos -= frames
        return out.copyOf(o)
    }

    companion object { const val OUT_RATE = 44100 }
}
