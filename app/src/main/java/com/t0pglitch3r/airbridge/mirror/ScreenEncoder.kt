package com.t0pglitch3r.airbridge.mirror

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Bundle
import android.util.Log
import com.t0pglitch3r.airbridge.server.HlsStore

/**
 * Screen -> H.264 (hardware encoder) -> MPEG-TS segments -> live HLS playlist on the phone.
 * The Apple TV plays that playlist, which gives "mirroring" with a few seconds of delay.
 */
class ScreenEncoder(
    private val projection: MediaProjection,
    private val screenW: Int,
    private val screenH: Int,
    private val dpi: Int,
) {
    private var codec: MediaCodec? = null
    private var display: VirtualDisplay? = null
    private var thread: Thread? = null
    @Volatile private var running = false

    fun start() {
        val (w, h) = targetSize(screenW, screenH, 1280)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 5_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000) // keep frames flowing on a static screen
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel4)
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            // Some encoders reject the High profile; fall back to defaults.
            format.removeKey(MediaFormat.KEY_PROFILE); format.removeKey(MediaFormat.KEY_LEVEL)
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        val surface = c.createInputSurface()
        c.start()
        codec = c

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stop() }
        }, null)
        display = projection.createVirtualDisplay("AirBridge", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null)

        HlsStore.reset()
        running = true
        thread = Thread({ drain(c) }, "screen-encoder").apply { start() }
    }

    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        val muxer = TsMuxer()
        var spsPps: ByteArray? = null
        var segStartUs = -1L
        var firstUs = -1L
        var lastUs = 0L
        var inSegment = false
        var lastSyncRequest = 0L

        while (running) {
            val idx = try { c.dequeueOutputBuffer(info, 100_000) } catch (e: IllegalStateException) { break }
            val now = System.currentTimeMillis()
            if (now - lastSyncRequest > 1000) {
                lastSyncRequest = now
                runCatching { c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
            }
            if (idx < 0) continue
            val buf = c.getOutputBuffer(idx)
            if (buf == null || info.size == 0) { c.releaseOutputBuffer(idx, false); continue }
            val data = ByteArray(info.size)
            buf.position(info.offset); buf.get(data, 0, info.size)
            c.releaseOutputBuffer(idx, false)

            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                spsPps = data
                continue
            }
            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
            if (firstUs < 0) {
                if (!key) continue
                firstUs = info.presentationTimeUs
            }
            val t = info.presentationTimeUs

            if (key && inSegment && t - segStartUs >= 900_000) {
                HlsStore.add(muxer.finishSegment(), (t - segStartUs) / 1_000_000.0)
                inSegment = false
            }
            if (!inSegment) {
                if (!key) continue
                muxer.startSegment()
                segStartUs = t
                inSegment = true
            }
            val pts90k = (t - firstUs) * 9 / 100 + 90_000
            muxer.writeVideo(data, pts90k, key, spsPps)
            lastUs = t
        }
        Log.d("ScreenEncoder", "encoder loop ended at $lastUs")
    }

    fun stop() {
        running = false
        thread?.join(500)
        runCatching { display?.release() }
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        display = null; codec = null
    }

    companion object {
        /** Scales the screen so its long side is at most [maxSide], with even dimensions (multiples of 16). */
        fun targetSize(w: Int, h: Int, maxSide: Int): Pair<Int, Int> {
            val scale = minOf(1.0, maxSide.toDouble() / maxOf(w, h))
            fun r(v: Double) = maxOf(16, (v / 16).toInt() * 16)
            return r(w * scale) to r(h * scale)
        }
    }
}
