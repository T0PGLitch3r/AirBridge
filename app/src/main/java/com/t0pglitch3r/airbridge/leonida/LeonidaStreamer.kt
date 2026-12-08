package com.t0pglitch3r.airbridge.leonida

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/** The newest JPEG of the phone screen, shared with the HTTP server's MJPEG endpoint. */
object LeonidaFeed {
    private val lock = Object()
    @Volatile var active = false
        private set
    private var latest: ByteArray? = null
    private var frameNo = 0L

    fun start() = synchronized(lock) { active = true; latest = null; frameNo = 0 }
    fun stop() = synchronized(lock) { active = false; lock.notifyAll() }

    fun publish(jpeg: ByteArray) = synchronized(lock) {
        latest = jpeg; frameNo++; lock.notifyAll()
    }

    /** Waits for a frame newer than [after]; returns (frameNo, jpeg) or null when streaming stopped. */
    fun next(after: Long, timeoutMs: Long = 2000): Pair<Long, ByteArray>? = synchronized(lock) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (active && frameNo <= after) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) break
            lock.wait(left)
        }
        val l = latest
        if (!active || l == null) null else frameNo to l
    }
}

/**
 * Streams the phone screen for LeonidaMenu's in-game phone: screen -> JPEG frames served as MJPEG,
 * plus a UDP beacon (port 9051) so the Leonida Web Server on the PC finds the phone by itself.
 */
class LeonidaStreamer(
    private val projection: MediaProjection,
    private val screenW: Int,
    private val screenH: Int,
    private val dpi: Int,
    private val httpPort: Int,
    private val deviceName: String,
) {
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var thread: HandlerThread? = null
    private var beacon: Thread? = null
    @Volatile private var running = false
    private var lastFrameAt = 0L

    fun start() {
        // The game's phone screen is small; ~960 px on the long side is plenty and keeps it fast.
        val scale = minOf(1.0, 960.0 / maxOf(screenW, screenH))
        val w = ((screenW * scale).toInt() / 2) * 2
        val h = ((screenH * scale).toInt() / 2) * 2
        val t = HandlerThread("leonida-capture").also { it.start() }
        thread = t
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader = r
        LeonidaFeed.start()
        running = true
        r.setOnImageAvailableListener({ ir -> onImage(ir, w, h) }, Handler(t.looper))

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stop() }
        }, Handler(t.looper))
        display = projection.createVirtualDisplay("AirBridge-Leonida", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null)

        beacon = Thread({ beaconLoop() }, "leonida-beacon").apply { isDaemon = true; start() }
    }

    private var bitmap: Bitmap? = null

    private fun onImage(ir: ImageReader, w: Int, h: Int) {
        val img = try { ir.acquireLatestImage() } catch (e: Exception) { null } ?: return
        try {
            val now = System.currentTimeMillis()
            if (!running || now - lastFrameAt < 1000 / FPS) return
            lastFrameAt = now
            val plane = img.planes[0]
            val rowPixels = plane.rowStride / plane.pixelStride
            val bmp = bitmap?.takeIf { it.width == rowPixels } ?: Bitmap.createBitmap(rowPixels, h, Bitmap.Config.ARGB_8888).also { bitmap = it }
            bmp.copyPixelsFromBuffer(plane.buffer)
            val out = ByteArrayOutputStream(64 * 1024)
            val frame = if (rowPixels == w) bmp else Bitmap.createBitmap(bmp, 0, 0, w, h)
            frame.compress(Bitmap.CompressFormat.JPEG, 72, out)
            if (frame !== bmp) frame.recycle()
            LeonidaFeed.publish(out.toByteArray())
        } catch (e: Exception) {
            Log.w("Leonida", "frame failed", e)
        } finally {
            img.close()
        }
    }

    private fun beaconLoop() {
        val msg = "AIRBRIDGE1 $httpPort ${deviceName.take(40)}".toByteArray()
        DatagramSocket().use { s ->
            s.broadcast = true
            val all = InetAddress.getByName("255.255.255.255")
            while (running) {
                runCatching { s.send(DatagramPacket(msg, msg.size, all, BEACON_PORT)) }
                try { Thread.sleep(2000) } catch (e: InterruptedException) { break }
            }
        }
    }

    fun stop() {
        if (!running) return
        running = false
        LeonidaFeed.stop()
        beacon?.interrupt()
        runCatching { display?.release() }
        runCatching { reader?.close() }
        thread?.quitSafely()
        display = null; reader = null
    }

    companion object {
        const val BEACON_PORT = 9051
        const val FPS = 15
    }
}
