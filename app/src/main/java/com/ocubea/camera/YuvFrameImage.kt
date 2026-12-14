package com.ocubea.camera

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.media.Image
import androidx.camera.core.ImageInfo
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageProxy
import androidx.camera.core.impl.TagBundle
import androidx.camera.core.impl.utils.ExifData
import androidx.camera.core.internal.utils.ImageUtil
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** YUV_420_888 buffers produced by the high-speed GL reader. */
@SuppressLint("RestrictedApi")
@OptIn(ExperimentalGetImage::class)
class YuvFrameImage(
    private val frameWidth: Int,
    private val frameHeight: Int,
    private val timestamp: Long,
    y: ByteBuffer,
    u: ByteBuffer,
    v: ByteBuffer,
    private val onClose: () -> Unit = {},
) : ImageProxy {
    private val framePlanes: Array<ImageProxy.PlaneProxy> = arrayOf(
        Plane(y, frameWidth, 1),
        Plane(u, (frameWidth + 1) / 2, 1),
        Plane(v, (frameWidth + 1) / 2, 1),
    )
    private var crop = Rect(0, 0, frameWidth, frameHeight)
    private val info = object : ImageInfo {
        override fun getTagBundle(): TagBundle = TagBundle.emptyBundle()
        override fun getTimestamp(): Long = timestamp
        override fun getRotationDegrees(): Int = 0
        override fun getSensorToBufferTransformMatrix(): Matrix = Matrix()
        override fun populateExifData(builder: ExifData.Builder) = Unit
    }

    private val closed = AtomicBoolean(false)

    override fun close() {
        if (closed.compareAndSet(false, true)) onClose()
    }
    override fun getCropRect(): Rect = crop
    override fun setCropRect(rect: Rect?) { rect?.let { crop = it } }
    override fun getFormat(): Int = ImageFormat.YUV_420_888
    override fun getHeight(): Int = frameHeight
    override fun getWidth(): Int = frameWidth
    override fun getPlanes(): Array<ImageProxy.PlaneProxy> = framePlanes
    override fun getImageInfo(): ImageInfo = info
    @OptIn(ExperimentalGetImage::class)
    @ExperimentalGetImage
    @SuppressLint("UnsafeOptInUsageError")
    override fun getImage(): Image? = null
    override fun toBitmap(): Bitmap = ImageUtil.createBitmapFromImageProxy(this)

    private class Plane(
        private val bytes: ByteBuffer,
        private val rowStride: Int,
        private val pixelStride: Int,
    ) : ImageProxy.PlaneProxy {
        override fun getBuffer(): ByteBuffer = bytes
        override fun getRowStride(): Int = rowStride
        override fun getPixelStride(): Int = pixelStride
    }
}
