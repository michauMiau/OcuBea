package com.ocubea.security

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight frame-difference motion detector.
 * Downsamples the frame to a 32x24 grayscale grid and compares to the previous
 * frame; configurable fraction of changed blocks above threshold = motion.
 */
class MotionDetector(
    sensitivity: Int = 50,
    private var minChangedFraction: Float = 0.02f
) {
    @Volatile var enabled = false

    private val gridW = 32
    private val gridH = 24
    private val differ = FrameDiffer(minChangedFraction)
    @Volatile var lastMotionTime: Long = 0
        private set
    @Volatile var motionDetected: Boolean = false
        private set
    /** Cells (32×24 grid indices) that changed in the last evaluated frame. */
    @Volatile var lastChangedCells: List<Int> = emptyList()
        private set
    /** IP-Webcam-style motion sensor: changed fraction × 1000 (0..1000). */
    @Volatile var motionScore: Int = 0
        private set
    /** 12 zones (4×3) over the grid; disabled zones never trigger motion. */
    @Volatile private var zoneMask: BooleanArray = BooleanArray(12) { true }

    /** Fired on the rising edge of motion detection. */
    var onMotionStart: (() -> Unit)? = null
    var onMotionStop: (() -> Unit)? = null

    private var threshold: Int = computeThreshold(sensitivity)

    /** Current sensitivity 0..100, kept in sync with the threshold. */
    @Volatile var sensitivity: Int = sensitivity
        private set

    fun setSensitivity(s: Int) {
        val clamped = s.coerceIn(0, 100)
        sensitivity = clamped
        threshold = computeThreshold(clamped)
    }

    /** Mask of 12 zone flags, e.g. "111111111111" (all on) or "100100100100". */
    fun setZones(mask: String) {
        val m = BooleanArray(12) { true }
        for (i in 0 until minOf(12, mask.length)) m[i] = mask[i] == '1'
        zoneMask = m
    }

    fun zonesMask(): String = zoneMask.joinToString("") { if (it) "1" else "0" }

    private fun computeThreshold(s: Int): Int = ((100 - s.coerceIn(0, 100)) * 40 / 100) + 2

    /**
     * Analyzes a JPEG; returns true while motion is considered active.
     *
     * The JPEG is decoded with inSampleSize rather than to full size. The old
     * path decoded all 1920x1080 into a Bitmap and then handed that to
     * createScaledBitmap to shrink it to 32x24, so every frame paid for
     * decoding two megapixels of JPEG only to look at 768 of them. On a Redmi
     * Note 10 Pro that ran at 91% of a single core, on the same thread CameraX
     * uses to hand over frames, and the stream fell from 15 fps to 6 fps as
     * soon as a single viewer connected.
     *
     * inSampleSize is a power of two and is chosen so the decoded image is
     * still at least GRID_W x GRID_H, because a sample size below the target
     * would make the subsequent scale an upscale, which is blurrier and no
     * cheaper.
     */
    fun processJpeg(jpeg: ByteArray): Boolean {
        if (!enabled) {
            if (motionDetected) { motionDetected = false; onMotionStop?.invoke() }
            differ.reset()
            return false
        }
        val bmp = decodeSampled(jpeg)
        if (bmp == null) return motionDetected
        return try {
            process(bmp)
        } finally {
            bmp.recycle()
        }
    }

    private fun decodeSampled(jpeg: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= gridW &&
               bounds.outHeight / (sample * 2) >= gridH
        ) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
            inScaled = false
        }
        return runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) }
            .getOrNull()
    }

    /**
     * Analyzes an already-decoded bitmap; returns true while motion is active.
     *
     * Kept for callers that already hold a Bitmap. It scales the whole frame
     * down to the grid, so the JPEG path above is preferred: it is the same
     * comparison against a fraction of the work.
     */
    fun process(bitmap: Bitmap): Boolean {
        if (!enabled) {
            if (motionDetected) { motionDetected = false; onMotionStop?.invoke() }
            differ.reset()
            return false
        }
        val small = Bitmap.createScaledBitmap(bitmap, gridW, gridH, true)
        val cur = IntArray(gridW * gridH)
        small.getPixels(cur, 0, gridW, 0, 0, gridW, gridH)
        for (i in cur.indices) {
            val c = cur[i]
            cur[i] = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
        }
        if (small !== bitmap) small.recycle()

        // One atomic swap: exactly one thread gets the predecessor, and the
        // frame a thread installs is never the frame another thread compares to.
        val prev = differ.swap(cur) ?: return motionDetected
        val changed = differ.diffCells(cur, prev, threshold, zoneMask)
        lastChangedCells = changed.toList()
        motionScore = (changed.size * 1000 / cur.size.coerceAtLeast(1)).coerceIn(0, 1000)
        val now = System.currentTimeMillis()
        val detected = changed.size.toFloat() / cur.size >= minChangedFraction
        return if (detected) {
            lastMotionTime = now
            if (!motionDetected) { motionDetected = true; onMotionStart?.invoke() }
            true
        } else {
            // 2s grace before clearing — avoids flicker
            if (motionDetected && now - lastMotionTime > 2000) {
                motionDetected = false
                onMotionStop?.invoke()
            }
            motionDetected
        }
    }
}

