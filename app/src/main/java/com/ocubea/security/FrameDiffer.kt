package com.ocubea.security

import java.util.concurrent.atomic.AtomicReference

/**
 * The previous-frame luma grid, swapped indivisibly.
 *
 * Extracted from [MotionDetector] so the race is testable on the JVM: the
 * detector's own entry points need a real [android.graphics.Bitmap], which the
 * unit test runtime only stubs.
 *
 * The bug this exists to prevent: `previous` used to be a plain `var` written
 * as "read it, compare, then store the new one". `process()` runs on the encode
 * pool, 2-4 frames deep, so two threads read the same predecessor and both
 * stored their own frame. A frame that moved was then compared against itself
 * and reported no motion, and frames reached the recorder in a non-deterministic
 * order. `getAndSet` makes read-and-replace one operation, so every frame is
 * diffed against exactly one predecessor and each predecessor is used once.
 */
class FrameDiffer(
    private val minChangedFraction: Float = 0.02f,
) {
    private val previous = AtomicReference<IntArray?>(null)

    /**
     * Installs [cur] and returns the frame it displaced, or null when this is
     * the first frame. The returned grid must not be mutated by the caller -
     * it is the array another thread may already be reading.
     */
    fun swap(cur: IntArray): IntArray? = previous.getAndSet(cur)

    /** Drops the baseline, so the next frame is treated as the first. */
    fun reset() = previous.set(null)

    /** True when [cur] differs from [prev] by more than [threshold] in enough cells. */
    fun differs(cur: IntArray, prev: IntArray, threshold: Int): Boolean =
        diffCells(cur, prev, threshold, null).isNotEmpty() &&
            diffCells(cur, prev, threshold, null).size.toFloat() / cur.size >= minChangedFraction

    /**
     * Changed cell indices, restricted to enabled zones when [zoneMask] is
     * given (12 zones: 4 columns × 3 rows over the 32×24 grid, zone index
     * = row * 4 + column, cell zone = (x / 8, y / 8)). A null mask means
     * every zone is enabled.
     */
    fun diffCells(cur: IntArray, prev: IntArray, threshold: Int, zoneMask: BooleanArray?): IntArray {
        if (cur.size != prev.size) return IntArray(0)
        val out = ArrayList<Int>()
        for (i in cur.indices) {
            if (zoneMask != null) {
                val zone = (i / 32 / 8) * 4 + (i % 32) / 8
                if (zone >= zoneMask.size || !zoneMask[zone]) continue
            }
            if (Math.abs(cur[i] - prev[i]) > threshold) out.add(i)
        }
        return out.toIntArray()
    }
}
