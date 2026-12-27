package com.paperlens.scanner.imaging

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Makes a photo of a bent, folded or curled page flat again. Plain Kotlin, no Android classes.
 *
 * Two steps, each giving a [Mesh] that says where every part of the flat page comes from in the photo:
 *  - [surface] follows the outline of the paper, with curved sides.
 *  - [straighten] follows the lines of writing (or table lines), in any script, and makes them level.
 * Pixels are only moved. Nothing is drawn or invented.
 */
object PageFlattener {

    /** Source position (0..1 of the photo) for a regular grid of points on the flat page. */
    class Mesh(val cols: Int, val rows: Int, val x: FloatArray, val y: FloatArray)

    // ---- outline ---------------------------------------------------------------------------------

    /**
     * Middle point of each side (top, right, bottom, left) when the paper curves between its corners.
     * [rgb] is a small picture; [corners] and the result are fractions of it.
     */
    fun curvedMids(rgb: IntArray, w: Int, h: Int, corners: FloatArray): FloatArray {
        val out = straightMids(corners)
        val lum = FloatArray(w * h) { luma(rgb[it]) }
        val reach = (max(w, h) * 0.055f).roundToInt()
        for (s in 0 until 4) {
            val e = (s + 1) % 4
            val x0 = corners[s * 2] * (w - 1); val y0 = corners[s * 2 + 1] * (h - 1)
            val x1 = corners[e * 2] * (w - 1); val y1 = corners[e * 2 + 1] * (h - 1)
            val len = max(1f, hypot(x1 - x0, y1 - y0))
            val nx = (y1 - y0) / len; val ny = -(x1 - x0) / len
            // Try each curve and keep the one that follows the clearest light-to-dark change.
            val n = 40
            fun strength(m: Float): Float {
                var sum = 0f; var used = 0
                for (k in 0 until n) {
                    val t = 0.04f + 0.92f * k / (n - 1)
                    val o = 4f * t * (1f - t) * m
                    val x = x0 + (x1 - x0) * t + nx * o; val y = y0 + (y1 - y0) * t + ny * o
                    if (x < 3 || y < 3 || x > w - 4 || y > h - 4) continue
                    val d = sample(lum, w, h, x - nx * 2f, y - ny * 2f) - sample(lum, w, h, x + nx * 2f, y + ny * 2f)
                    sum += min(30f, max(0f, d)); used++
                }
                return if (used < n / 2) 0f else sum / used
            }
            val straight = strength(0f)
            var best = straight; var at = 0f
            var m = -reach.toFloat()
            while (m <= reach) { val v = strength(m); if (v > best) { best = v; at = m }; m += 0.5f }
            if (best > straight * 1.12f + 0.8f) {
                out[s * 2] += nx * at / (w - 1); out[s * 2 + 1] += ny * at / (h - 1)
            }
        }
        return out
    }

    fun straightMids(c: FloatArray) = FloatArray(8) { (c[it] + c[(it + 2) % 8]) / 2f }

    /** Flat page from four corners (TL, TR, BR, BL) and the middle of each side (top, right, bottom, left). */
    fun surface(corners: FloatArray, mids: FloatArray, w: Int, h: Int): Mesh {
        val px = FloatArray(8) { corners[it] * (if (it % 2 == 0) w else h) }
        val hm = squareToQuad(px)
        val inv = invert(hm)
        fun back(i: Int): FloatArray = map(inv, mids[i * 2] * w, mids[i * 2 + 1] * h)
        val t = back(0); val r = back(1); val b = back(2); val l = back(3)
        val cols = 33; val rows = 33
        val xs = FloatArray(cols * rows); val ys = FloatArray(cols * rows)
        for (j in 0 until rows) for (i in 0 until cols) {
            val u = i / (cols - 1f); val v = j / (rows - 1f)
            val bu = 4f * u * (1f - u); val bv = 4f * v * (1f - v)
            // How far each curved side pulls this point, fading towards the opposite side.
            val uu = u + bu * ((t[0] - 0.5f) * (1 - v) + (b[0] - 0.5f) * v) + bv * (l[0] * (1 - u) + (r[0] - 1f) * u)
            val vv = v + bu * (t[1] * (1 - v) + (b[1] - 1f) * v) + bv * ((l[1] - 0.5f) * (1 - u) + (r[1] - 0.5f) * u)
            val p = map(hm, uu, vv)
            xs[j * cols + i] = p[0] / w; ys[j * cols + i] = p[1] / h
        }
        return Mesh(cols, rows, xs, ys)
    }

    /** Size in pixels of the flat page, from the longest sides of its outline in the photo. */
    fun size(corners: FloatArray, mids: FloatArray, w: Int, h: Int, limit: Int): Pair<Int, Int> {
        fun part(ax: Float, ay: Float, bx: Float, by: Float) = hypot((ax - bx) * w, (ay - by) * h)
        fun side(s: Int): Float {
            val e = (s + 1) % 4
            return part(corners[s * 2], corners[s * 2 + 1], mids[s * 2], mids[s * 2 + 1]) +
                part(mids[s * 2], mids[s * 2 + 1], corners[e * 2], corners[e * 2 + 1])
        }
        val a = max(side(0), side(2)); val b = max(side(1), side(3))
        val k = min(1f, limit / max(a, b))
        return (a * k).roundToInt().coerceAtLeast(1) to (b * k).roundToInt().coerceAtLeast(1)
    }

    /** Applies [second] to the page that [first] produces. */
    fun chain(first: Mesh, second: Mesh): Mesh {
        val n = second.x.size
        val xs = FloatArray(n); val ys = FloatArray(n)
        for (i in 0 until n) {
            xs[i] = at(first, first.x, second.x[i], second.y[i]); ys[i] = at(first, first.y, second.x[i], second.y[i])
        }
        return Mesh(second.cols, second.rows, xs, ys)
    }

    private fun at(m: Mesh, v: FloatArray, u: Float, w: Float): Float {
        val fx = u * (m.cols - 1); val fy = w * (m.rows - 1)
        val x = fx.toInt().coerceIn(0, m.cols - 2); val y = fy.toInt().coerceIn(0, m.rows - 2)
        val tx = fx - x; val ty = fy - y // may be slightly outside 0..1: continues the same way
        val i = y * m.cols + x
        val a = v[i] + (v[i + 1] - v[i]) * tx; val b = v[i + m.cols] + (v[i + m.cols + 1] - v[i + m.cols]) * tx
        return a + (b - a) * ty
    }

    // ---- lines of writing ------------------------------------------------------------------------

    /** [bend] is how far lines were out of level, as a share of the page height. */
    class Straightened(val mesh: Mesh, val bend: Float)

    /**
     * Finds how the lines of writing rise and fall and returns the mesh that makes them level, or null when
     * there is too little writing to follow. [rgb] is the page at about 1000 px on its longest side.
     */
    fun straighten(rgb: IntArray, w: Int, h: Int): Straightened? {
        val ink = ink(FloatArray(w * h) { luma(rgb[it]) }, w, h)
        val turned = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) turned[x * h + y] = ink[y * w + x]
        val level = shifts(ink, w, h); val upright = shifts(turned, h, w)
        // Writing on a page lying on its side runs up and down.
        val sideways = upright.quality > level.quality * 1.15f
        if (max(level.quality, upright.quality) < 0.12f) return null
        return if (sideways) {
            val d = follow(turned, h, w, upright) ?: return null
            val m = mesh(d, w)
            val xs = FloatArray(COLS * ROWS); val ys = FloatArray(COLS * ROWS) // turn the grid back
            for (j in 0 until COLS) for (i in 0 until ROWS) { xs[j * ROWS + i] = m.y[i * COLS + j]; ys[j * ROWS + i] = m.x[i * COLS + j] }
            Straightened(Mesh(ROWS, COLS, xs, ys), bend(d) / w)
        } else {
            val d = follow(ink, w, h, level) ?: return null
            Straightened(mesh(d, h), bend(d) / h)
        }
    }

    private fun mesh(d: FloatArray, h: Int) = Mesh(
        COLS, ROWS,
        FloatArray(COLS * ROWS) { (it % COLS) / (COLS - 1f) },
        FloatArray(COLS * ROWS) { (it / COLS) / (ROWS - 1f) + d[it] / h },
    )

    private fun bend(d: FloatArray): Float {
        val a = FloatArray(d.size) { abs(d[it]) }.also { it.sort() }
        return a[(a.size * 0.9f).toInt()]
    }

    /** Strokes darker than what is around them, 0..1. Shadows and folds are soft, so they disappear. */
    private fun ink(lum: FloatArray, w: Int, h: Int): FloatArray {
        val r = max(6, max(w, h) / 70)
        val mean = boxMean(lum, w, h, r)
        val m = r + 3 // the picture border and the paper's own edge are not writing
        return FloatArray(w * h) {
            val x = it % w; val y = it / w
            if (x < m || y < m || x >= w - m || y >= h - m) 0f
            else ((mean[it] - lum[it]) / max(24f, mean[it]) - 0.07f).coerceIn(0f, 0.25f) * 4f
        }
    }

    private class Shifts(val shift: FloatArray, val weight: FloatArray, val quality: Float)

    /** For each grid cell: how many pixels the writing moves down from one column to the next. */
    private fun shifts(ink: FloatArray, w: Int, h: Int): Shifts {
        val step = (w - 1f) / (COLS - 1)
        val half = max(3, (step * 0.8f).roundToInt())
        val profile = Array(COLS) { c ->
            val x = (c * step).roundToInt()
            val a = max(0, x - half); val b = min(w - 1, x + half)
            FloatArray(h) { y -> var s = 0f; for (k in a..b) s += ink[y * w + k]; s / (b - a + 1) }
        }
        val window = max(12, h / 22)
        val limit = max(3, (step * 0.30f).roundToInt()) // steeper than about 17 degrees is not a page
        val shift = FloatArray((COLS - 1) * ROWS); val weight = FloatArray((COLS - 1) * ROWS)
        var quality = 0f; var written = 0
        for (c in 0 until COLS - 1) for (j in 0 until ROWS) {
            val y = (j * (h - 1f) / (ROWS - 1)).roundToInt()
            var best = -1f; var at = 0
            val score = FloatArray(2 * limit + 1)
            for (s in -limit..limit) { score[s + limit] = alike(profile[c], profile[c + 1], y, window, s, h); if (score[s + limit] > best) { best = score[s + limit]; at = s } }
            if (best < 0f) continue
            written++
            var fine = 0f
            if (at > -limit && at < limit) {
                val a = score[at + limit - 1]; val b = score[at + limit]; val d = score[at + limit + 1]
                val k = a - 2 * b + d
                if (k < -1e-5f) fine = (0.5f * (a - d) / k).coerceIn(-0.5f, 0.5f)
            }
            val i = j * (COLS - 1) + c
            // A clear peak counts, a flat one says little.
            val low = score.min()
            val trust = if (abs(at) == limit) 0f else max(0f, best - 0.35f) * max(0f, best - low)
            shift[i] = at + fine; weight[i] = trust
            quality += trust
        }
        val enough = written.toFloat() / shift.size
        return Shifts(shift, weight, if (written == 0 || enough < 0.10f) 0f else quality / written)
    }

    /** Correlation of two ink profiles around row [y], the second moved by [s]. -1 where nothing is written. */
    private fun alike(a: FloatArray, b: FloatArray, y: Int, window: Int, s: Int, h: Int): Float {
        var n = 0; var sa = 0f; var sb = 0f; var aa = 0f; var bb = 0f; var ab = 0f
        for (k in -window..window) {
            val p = y + k; val q = p + s
            if (p < 0 || q < 0 || p >= h || q >= h) continue
            val u = a[p]; val v = b[q]
            n++; sa += u; sb += v; aa += u * u; bb += v * v; ab += u * v
        }
        if (n < window) return -1f
        val va = aa - sa * sa / n; val vb = bb - sb * sb / n
        if (va < 0.02f || vb < 0.02f) return -1f
        return (ab - sa * sb / n) / sqrt(va * vb)
    }

    /** Displacement of each grid point (pixels down). Measures, corrects, and measures again on the corrected page. */
    private fun follow(ink: FloatArray, w: Int, h: Int, first: Shifts): FloatArray? {
        val total = FloatArray(COLS * ROWS)
        var now = first
        var before = first.quality
        repeat(4) { round ->
            val d = solve(now)
            val trial = FloatArray(total.size)
            // d belongs to the corrected page, so look up the earlier displacement at the moved place.
            for (j in 0 until ROWS) for (i in 0 until COLS) {
                val row = (j + d[j * COLS + i] * (ROWS - 1) / (h - 1f)).coerceIn(0f, ROWS - 1f)
                val a = row.toInt().coerceAtMost(ROWS - 2); val t = row - a
                trial[j * COLS + i] = d[j * COLS + i] + total[a * COLS + i] * (1 - t) + total[(a + 1) * COLS + i] * t
            }
            keepOrder(trial, h)
            val next = shifts(moved(ink, w, h, trial), w, h)
            if (next.quality < before * 0.97f) return if (round == 0) null else total
            trial.copyInto(total)
            before = next.quality; now = next
        }
        return total
    }

    /** Rows of the page may be squeezed or stretched, but never swap places. */
    private fun keepOrder(d: FloatArray, h: Int) {
        val gap = (h - 1f) / (ROWS - 1)
        for (i in 0 until COLS) for (j in 1 until ROWS) {
            val k = j * COLS + i
            d[k] = d[k].coerceIn(d[k - COLS] - gap * 0.6f, d[k - COLS] + gap * 0.8f)
        }
    }

    private fun moved(src: FloatArray, w: Int, h: Int, d: FloatArray): FloatArray {
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val fx = x * (COLS - 1f) / (w - 1); val fy = y * (ROWS - 1f) / (h - 1)
            val i = min(COLS - 2, fx.toInt()); val j = min(ROWS - 2, fy.toInt()); val tx = fx - i; val ty = fy - j
            val k = j * COLS + i
            val v = (d[k] * (1 - tx) + d[k + 1] * tx) * (1 - ty) + (d[k + COLS] * (1 - tx) + d[k + COLS + 1] * tx) * ty
            val sy = y + v
            if (sy < 0f || sy > h - 1f) continue
            val a = min(h - 2, sy.toInt()); val t = sy - a
            out[y * w + x] = src[a * w + x] * (1 - t) + src[(a + 1) * w + x] * t
        }
        return out
    }

    /** Smoothest displacement that agrees with the measured shifts, ignoring the odd wrong one. */
    private fun solve(s: Shifts): FloatArray {
        val d = FloatArray(COLS * ROWS)
        val w = s.weight.copyOf()
        val smoothX = 0.10f; val smoothY = 0.16f
        repeat(4) {
            repeat(260) {
                for (j in 0 until ROWS) for (i in 0 until COLS) {
                    val k = j * COLS + i
                    var num = 0f; var den = 1e-4f
                    if (i > 0) { val e = j * (COLS - 1) + i - 1; num += w[e] * (d[k - 1] + s.shift[e]); den += w[e] }
                    if (i < COLS - 1) { val e = j * (COLS - 1) + i; num += w[e] * (d[k + 1] - s.shift[e]); den += w[e] }
                    if (i in 1 until COLS - 1) { num += smoothX * (d[k - 1] + d[k + 1]) / 2; den += smoothX }
                    else { val a = if (i == 0) 2 * d[k + 1] - d[k + 2] else 2 * d[k - 1] - d[k - 2]; num += smoothX * 0.3f * a; den += smoothX * 0.3f }
                    if (j > 0) { num += smoothY * d[k - COLS]; den += smoothY }
                    if (j < ROWS - 1) { num += smoothY * d[k + COLS]; den += smoothY }
                    d[k] += 1.0f * (num / den - d[k])
                }
            }
            for (j in 0 until ROWS) for (i in 0 until COLS - 1) {
                val e = j * (COLS - 1) + i; val k = j * COLS + i
                val r = d[k + 1] - d[k] - s.shift[e]
                w[e] = s.weight[e] / (1f + r * r * 0.8f)
            }
        }
        // Each row keeps its average height: only the unevenness is removed.
        for (j in 0 until ROWS) {
            var m = 0f
            for (i in 0 until COLS) m += d[j * COLS + i]
            m /= COLS
            for (i in 0 until COLS) d[j * COLS + i] -= m
        }
        return d
    }

    // ---- drawing ---------------------------------------------------------------------------------

    /** Draws the flat page in strips. [src] holds the whole photo. */
    fun render(src: IntArray, sw: Int, sh: Int, m: Mesh, ow: Int, oh: Int, write: (y: Int, rows: Int, from: IntArray) -> Unit) {
        val strip = 64
        val out = IntArray(ow * strip)
        val rx = FloatArray(m.cols); val ry = FloatArray(m.cols)
        var y0 = 0
        while (y0 < oh) {
            val rows = min(strip, oh - y0)
            for (yy in 0 until rows) {
                val fy = (y0 + yy + 0.5f) / oh * (m.rows - 1)
                val j = min(m.rows - 2, fy.toInt()); val ty = fy - j
                for (i in 0 until m.cols) {
                    val k = j * m.cols + i
                    rx[i] = (m.x[k] + (m.x[k + m.cols] - m.x[k]) * ty) * sw - 0.5f
                    ry[i] = (m.y[k] + (m.y[k + m.cols] - m.y[k]) * ty) * sh - 0.5f
                }
                for (x in 0 until ow) {
                    val fx = (x + 0.5f) / ow * (m.cols - 1)
                    val i = min(m.cols - 2, fx.toInt()); val tx = fx - i
                    val sx = (rx[i] + (rx[i + 1] - rx[i]) * tx).coerceIn(0f, sw - 1.001f)
                    val sy = (ry[i] + (ry[i + 1] - ry[i]) * tx).coerceIn(0f, sh - 1.001f)
                    val a = sx.toInt(); val b = sy.toInt()
                    val u = ((sx - a) * 256).toInt(); val v = ((sy - b) * 256).toInt()
                    val p = b * sw + a
                    val right = min(a + 1, sw - 1) - a; val down = (min(b + 1, sh - 1) - b) * sw
                    out[yy * ow + x] = mix(mix(src[p], src[p + right], u), mix(src[p + down], src[p + down + right], u), v)
                }
            }
            write(y0, rows, out)
            y0 += rows
        }
    }

    private fun mix(a: Int, b: Int, t: Int): Int {
        val rb = (((a and 0xFF00FF) * (256 - t) + (b and 0xFF00FF) * t) ushr 8) and 0xFF00FF
        val g = (((a ushr 8 and 0xFF) * (256 - t) + (b ushr 8 and 0xFF) * t) ushr 8) and 0xFF
        return (0xFF shl 24) or rb or (g shl 8)
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private fun luma(c: Int) = ((c shr 16) and 0xFF) * 0.299f + ((c shr 8) and 0xFF) * 0.587f + (c and 0xFF) * 0.114f

    private fun sample(v: FloatArray, w: Int, h: Int, x: Float, y: Float): Float {
        val a = x.toInt().coerceIn(0, w - 2); val b = y.toInt().coerceIn(0, h - 2)
        val t = (x - a).coerceIn(0f, 1f); val u = (y - b).coerceIn(0f, 1f); val i = b * w + a
        return (v[i] * (1 - t) + v[i + 1] * t) * (1 - u) + (v[i + w] * (1 - t) + v[i + w + 1] * t) * u
    }

    private fun boxMean(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(w * h); val out = FloatArray(w * h)
        for (y in 0 until h) {
            var s = 0f; var n = 0
            for (x in 0 until min(r, w)) { s += src[y * w + x]; n++ }
            for (x in 0 until w) {
                if (x + r < w) { s += src[y * w + x + r]; n++ }
                if (x - r - 1 >= 0) { s -= src[y * w + x - r - 1]; n-- }
                tmp[y * w + x] = s / n
            }
        }
        for (x in 0 until w) {
            var s = 0f; var n = 0
            for (y in 0 until min(r, h)) { s += tmp[y * w + x]; n++ }
            for (y in 0 until h) {
                if (y + r < h) { s += tmp[(y + r) * w + x]; n++ }
                if (y - r - 1 >= 0) { s -= tmp[(y - r - 1) * w + x]; n-- }
                out[y * w + x] = s / n
            }
        }
        return out
    }

    /** Perspective from the unit square to a quadrilateral. */
    private fun squareToQuad(q: FloatArray): FloatArray {
        val dx1 = q[2] - q[4]; val dx2 = q[6] - q[4]; val sx = q[0] - q[2] + q[4] - q[6]
        val dy1 = q[3] - q[5]; val dy2 = q[7] - q[5]; val sy = q[1] - q[3] + q[5] - q[7]
        val den = (dx1 * dy2 - dx2 * dy1).let { if (abs(it) < 1e-6f) 1e-6f else it }
        val g = (sx * dy2 - dx2 * sy) / den; val hh = (dx1 * sy - sx * dy1) / den
        return floatArrayOf(
            q[2] - q[0] + g * q[2], q[6] - q[0] + hh * q[6], q[0],
            q[3] - q[1] + g * q[3], q[7] - q[1] + hh * q[7], q[1],
            g, hh, 1f,
        )
    }

    private fun map(m: FloatArray, x: Float, y: Float): FloatArray {
        val w = m[6] * x + m[7] * y + m[8]
        return floatArrayOf((m[0] * x + m[1] * y + m[2]) / w, (m[3] * x + m[4] * y + m[5]) / w)
    }

    private fun invert(m: FloatArray): FloatArray = floatArrayOf(
        m[4] * m[8] - m[5] * m[7], m[2] * m[7] - m[1] * m[8], m[1] * m[5] - m[2] * m[4],
        m[5] * m[6] - m[3] * m[8], m[0] * m[8] - m[2] * m[6], m[2] * m[3] - m[0] * m[5],
        m[3] * m[7] - m[4] * m[6], m[1] * m[6] - m[0] * m[7], m[0] * m[4] - m[1] * m[3],
    )

    private const val COLS = 25
    private const val ROWS = 33
}
