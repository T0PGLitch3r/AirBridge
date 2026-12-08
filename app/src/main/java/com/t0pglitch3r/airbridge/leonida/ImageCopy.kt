package com.t0pglitch3r.airbridge.leonida

import android.graphics.Bitmap
import android.media.Image
import java.nio.ByteBuffer

/**
 * Copies an RGBA ImageReader frame into a Bitmap. Most phones pad every row (rowStride > width * 4) and leave the
 * last row unpadded, so the buffer is a little shorter than the Bitmap expects; copying it straight throws
 * "Buffer not large enough for pixels". This pads it out first.
 */
class ImageCopy {
    private var bitmap: Bitmap? = null
    private var tmp: ByteBuffer? = null

    /** @return a Bitmap whose left [Image.getWidth] columns hold the frame (it may be wider because of padding). */
    fun copy(img: Image): Bitmap {
        val plane = img.planes[0]
        val rowPixels = plane.rowStride / plane.pixelStride
        val h = img.height
        val bmp = bitmap?.takeIf { it.width == rowPixels && it.height == h }
            ?: Bitmap.createBitmap(rowPixels, h, Bitmap.Config.ARGB_8888).also { bitmap = it }
        val src = plane.buffer
        src.rewind()
        val need = rowPixels * h * 4
        if (src.remaining() >= need) {
            bmp.copyPixelsFromBuffer(src)
        } else {
            val t = tmp?.takeIf { it.capacity() == need } ?: ByteBuffer.allocateDirect(need).also { tmp = it }
            t.clear()
            t.put(src)
            t.rewind()
            bmp.copyPixelsFromBuffer(t)
        }
        return bmp
    }
}
