package com.paperlens.scanner.imaging

import kotlin.math.abs

/**
 * Decides when the Book camera should take a photo by itself: the picture must hold still for a moment.
 * Feed it a tiny brightness image per camera frame. It fires once, then stays quiet until [arm] is called.
 */
class SteadyDetector(
    private val holdMs: Long = 1200,
    private val maxMotion: Float = 3.5f,
    private val minContrast: Float = 8f,
) {
    private var armed = false
    private var previous: IntArray? = null
    private var steadySince = -1L

    @Synchronized
    fun arm() { armed = true; previous = null; steadySince = -1L }

    @Synchronized
    fun disarm() { armed = false }

    /** Returns true exactly once, when it is time to take the photo. */
    @Synchronized
    fun onFrame(frame: IntArray, timeMs: Long): Boolean {
        if (!armed) return false
        val last = previous
        previous = frame
        if (last == null || last.size != frame.size) { steadySince = -1L; return false }
        // A plain dark or empty view (camera face down, lens covered) is not a page.
        if (motion(last, frame) > maxMotion || contrast(frame) < minContrast) { steadySince = -1L; return false }
        if (steadySince < 0) steadySince = timeMs
        if (timeMs - steadySince < holdMs) return false
        armed = false
        return true
    }

    private fun motion(a: IntArray, b: IntArray): Float {
        var s = 0L
        for (i in a.indices) s += abs(a[i] - b[i])
        return s.toFloat() / a.size
    }

    private fun contrast(a: IntArray): Float {
        val mean = a.average()
        return a.sumOf { abs(it - mean) }.toFloat() / a.size
    }
}
