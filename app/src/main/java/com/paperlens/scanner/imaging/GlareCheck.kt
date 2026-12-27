package com.paperlens.scanner.imaging

import kotlin.math.max
import kotlin.math.min

/** Looks for reflections (laminated or glossy paper) that may hide writing. Plain Kotlin, no Android classes. */
object GlareCheck {

    /** Share of the page covered by strong reflections, 0..1. [rgb] is the untouched page at about 800 px. */
    fun share(rgb: IntArray, w: Int, h: Int): Float {
        val lum = IntArray(w * h) { val c = rgb[it]; (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8 }
        val hist = IntArray(256)
        lum.forEach { hist[it]++ }
        var acc = 0; var paper = 255
        for (v in 0..255) { acc += hist[v]; if (acc >= lum.size * 0.6f) { paper = v; break } }
        // On a bright page white is just paper, so a reflection can't be told apart.
        if (paper > 195) return 0f
        val limit = max(205, paper + 45)
        // Compared with the neighbourhood, so a page that is lit from one side doesn't count.
        val cell = max(8, max(w, h) / 40)
        var spots = 0
        for (cy in 0 until h step cell) for (cx in 0 until w step cell) {
            val local = IntArray(256); var n = 0
            for (y in max(0, cy - cell) until min(h, cy + 2 * cell) step 2) for (x in max(0, cx - cell) until min(w, cx + 2 * cell) step 2) { local[lum[y * w + x]]++; n++ }
            var a = 0; var middle = 0
            for (v in 0..255) { a += local[v]; if (a >= n / 2) { middle = v; break } }
            if (middle < paper * 0.7f) continue // table, cloth or a picture
            for (y in cy until min(h, cy + cell)) for (x in cx until min(w, cx + cell)) {
                val c = rgb[y * w + x]
                val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
                if (lum[y * w + x] >= max(limit, middle + 40) && max(r, max(g, b)) - min(r, min(g, b)) < 40) spots++
            }
        }
        return spots.toFloat() / (w * h)
    }

    /** From this share on it is worth telling the person. */
    const val WORTH_A_NOTE = 0.0008f
}
