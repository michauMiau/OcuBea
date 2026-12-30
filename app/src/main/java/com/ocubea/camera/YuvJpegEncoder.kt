package com.ocubea.camera

import android.graphics.ImageFormat
import android.graphics.YuvImage
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream

/**
 * JPEG from YUV planes without building an RGB Bitmap first.
 *
 * The normal path converts every pixel to ARGB, rotates it, applies effects and
 * then compresses. That is required when an effect, overlay or rotation is on,
 * but for a plain landscape frame it spends most of the high-speed budget on a
 * conversion the JPEG encoder immediately reverses.
 */
object YuvJpegEncoder {
    private val threadNv21 = object : ThreadLocal<ByteArray>() {
        override fun initialValue(): ByteArray = ByteArray(0)
    }

    fun supports(image: ImageProxy, rotation: Int, effect: String, nightVision: Boolean, overlay: Boolean, motionPreview: Boolean): Boolean =
        rotation == 0 && effect == "none" && !nightVision && !overlay && !motionPreview &&
            image.format == ImageFormat.YUV_420_888 && image.planes.size >= 3

    fun compress(image: ImageProxy, quality: Int): ByteArray? {
        val w = image.width
        val h = image.height
        if (w <= 0 || h <= 0 || image.format != ImageFormat.YUV_420_888 || image.planes.size < 3) return null
        val cw = (w + 1) / 2
        val ch = (h + 1) / 2
        val needed = w * h + 2 * cw * ch
        var out = threadNv21.get()
        if (out.size < needed) {
            out = ByteArray(needed)
            threadNv21.set(out)
        }
        val planes = image.planes
        val y = planes[0].buffer.duplicate()
        val u = planes[1].buffer.duplicate()
        val v = planes[2].buffer.duplicate()
        for (row in 0 until h) {
            y.position(row * planes[0].rowStride)
            y.get(out, row * w, w)
        }
        for (row in 0 until ch) {
            for (col in 0 until cw) {
                val uAt = row * planes[1].rowStride + col * planes[1].pixelStride
                val vAt = row * planes[2].rowStride + col * planes[2].pixelStride
                val at = w * h + (row * cw + col) * 2
                out[at] = v.get(vAt)
                out[at + 1] = u.get(uAt)
            }
        }
        val imageYuv = YuvImage(out, ImageFormat.NV21, w, h, null)
        val bos = ByteArrayOutputStream(needed / 4)
        if (!imageYuv.compressToJpeg(android.graphics.Rect(0, 0, w, h), quality.coerceIn(40, 100), bos)) return null
        return bos.toByteArray()
    }

}
