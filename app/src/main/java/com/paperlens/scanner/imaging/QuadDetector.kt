package com.paperlens.scanner.imaging

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Finds a page or card in a small colour image. Plain Kotlin, no Android classes.
 *
 * It does not need a plain background or a card that lines up with the frame. Straight colour edges are
 * collected first, then every sensible four-sided shape made of them is scored: a real outline has an edge
 * along all four sides, the same colour change all the way along each side, and one surface inside.
 * It returns null when nothing is convincing, so callers can ask the person to place the corners.
 */
object QuadDetector {

    /** Corners as fractions of the image (0..1): TL, TR, BR, BL as x,y pairs. [score] is 0..1. */
    class Found(val corners: FloatArray, val score: Float)

    /**
     * @param rgb      pixels (0xRRGGBB) of a small picture, about 300 to 420 px on the longest side
     * @param minArea  smallest share of the picture the page may cover
     * @param ratio    long side / short side to prefer (an ID card), or 0 for any shape
     */
    fun find(rgb: IntArray, w: Int, h: Int, minArea: Float = 0.12f, ratio: Float = 0f): Found? {
        if (w < 40 || h < 40) return null
        val img = Planes(rgb, w, h)
        val lines = lines(img)
        val quads = ArrayList<Pair<FloatArray, Float>>()
        for (q in fromLines(lines, img, minArea, ratio)) quads += q to score(q, img, ratio, true)
        for (q in fromAreas(img, minArea)) if (fits(q, ratio)) quads += q to score(q, img, ratio, true)
        val best = quads.maxByOrNull { it.second } ?: return null
        val refined = refine(best.first, img, ratio, score(best.first, img, ratio))
        if (refined.second < MIN_SCORE) return null
        val q = refined.first
        return Found(FloatArray(8) { (q[it] / (if (it % 2 == 0) w - 1 else h - 1)).coerceIn(0f, 1f) }, refined.second)
    }

    /** Blurred colour planes and the strength and direction of the colour change at each pixel. */
    private class Planes(rgb: IntArray, val w: Int, val h: Int) {
        val c = Array(3) { p -> soften(FloatArray(w * h) { ((rgb[it] shr (16 - 8 * p)) and 0xFF).toFloat() }) }
        val gx = FloatArray(w * h)
        val gy = FloatArray(w * h)
        val mag = FloatArray(w * h)

        init {
            for (y in 1 until h - 1) for (x in 1 until w - 1) {
                val i = y * w + x
                for (p in c) {
                    val dx = (p[i + 1 - w] + 2 * p[i + 1] + p[i + 1 + w] - p[i - 1 - w] - 2 * p[i - 1] - p[i - 1 + w]) / 8f
                    val dy = (p[i + w - 1] + 2 * p[i + w] + p[i + w + 1] - p[i - w - 1] - 2 * p[i - w] - p[i - w + 1]) / 8f
                    val m = hypot(dx, dy)
                    if (m > mag[i]) { mag[i] = m; gx[i] = dx; gy[i] = dy }
                }
            }
        }

        private fun soften(src: FloatArray): FloatArray {
            var a = src
            repeat(2) {
                val o = FloatArray(w * h)
                for (y in 0 until h) for (x in 0 until w) {
                    var s = 0f; var n = 0
                    for (yy in max(0, y - 1)..min(h - 1, y + 1)) for (xx in max(0, x - 1)..min(w - 1, x + 1)) { s += a[yy * w + xx]; n++ }
                    o[y * w + x] = s / n
                }
                a = o
            }
            return a
        }

        fun at(p: Int, x: Float, y: Float): Float {
            val xi = x.roundToInt().coerceIn(0, w - 1); val yi = y.roundToInt().coerceIn(0, h - 1)
            return c[p][yi * w + xi]
        }
    }

    /** x*cos + y*sin = rho; [horizontal] when the line runs mostly left to right. */
    private class Line(val cos: Float, val sin: Float, val rho: Float, val votes: Float) {
        val horizontal = abs(sin) > abs(cos)
    }

    private fun lines(img: Planes): List<Line> {
        val w = img.w; val h = img.h
        // Weak edges count too (a white card on a pale table), but strong ones cannot drown them out.
        val sorted = img.mag.sortedArray()
        val floor = max(2.0f, sorted[(sorted.size * 0.72f).toInt()])
        val angles = 180
        val cs = FloatArray(angles) { cos(it * PI / angles).toFloat() }
        val sn = FloatArray(angles) { sin(it * PI / angles).toFloat() }
        val diag = hypot(w.toFloat(), h.toFloat()).toInt() + 2
        val rhos = 2 * diag + 1
        val acc = Array(angles) { FloatArray(rhos) }
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            val m = img.mag[i]
            if (m < floor) continue
            val weight = min(1f, sqrt(m / 24f))
            val a = ((kotlin.math.atan2(img.gy[i], img.gx[i]) * angles / PI).roundToInt() + 2 * angles) % angles
            for (d in -4..4) {
                val t = (a + d + angles) % angles
                acc[t][(x * cs[t] + y * sn[t]).roundToInt() + diag] += weight
            }
        }
        val wanted = min(w, h) * 0.10f
        val peaks = ArrayList<Triple<Int, Int, Float>>()
        for (t in 0 until angles) for (r in 2 until rhos - 2) {
            val v = acc[t][r - 1] + acc[t][r] + acc[t][r + 1]
            if (v > wanted) peaks += Triple(t, r, v)
        }
        peaks.sortByDescending { it.third }
        val out = ArrayList<Line>()
        val counts = IntArray(2)
        for ((t, r, v) in peaks) {
            val l = Line(cs[t], sn[t], (r - diag).toFloat(), v)
            val group = if (l.horizontal) 0 else 1
            if (counts[group] >= MAX_LINES) continue
            val same = out.any { o ->
                val dot = o.cos * l.cos + o.sin * l.sin
                abs(dot) > 0.9986f && abs(o.rho * (if (dot < 0) -1 else 1) - l.rho) < 5f || nearlySame(o, l, w, h)
            }
            if (same) continue
            out += l; counts[group]++
            if (counts[0] >= MAX_LINES && counts[1] >= MAX_LINES) break
        }
        return out
    }

    /** Two lines that stay within a few pixels of each other across the whole picture. */
    private fun nearlySame(a: Line, b: Line, w: Int, h: Int): Boolean {
        if (a.horizontal != b.horizontal) return false
        return if (a.horizontal) {
            abs(yAt(a, w * 0.15f) - yAt(b, w * 0.15f)) < 4f && abs(yAt(a, w * 0.85f) - yAt(b, w * 0.85f)) < 4f
        } else {
            abs(xAt(a, h * 0.15f) - xAt(b, h * 0.15f)) < 4f && abs(xAt(a, h * 0.85f) - xAt(b, h * 0.85f)) < 4f
        }
    }

    private fun yAt(l: Line, x: Float) = (l.rho - x * l.cos) / l.sin
    private fun xAt(l: Line, y: Float) = (l.rho - y * l.sin) / l.cos

    private fun meet(a: Line, b: Line): FloatArray? {
        val d = a.cos * b.sin - a.sin * b.cos
        if (abs(d) < 0.3f) return null
        return floatArrayOf((a.rho * b.sin - b.rho * a.sin) / d, (a.cos * b.rho - b.cos * a.rho) / d)
    }

    private fun fromLines(lines: List<Line>, img: Planes, minArea: Float, ratio: Float): List<FloatArray> {
        val w = img.w; val h = img.h
        // Large pages often run out of the picture, so its borders are possible sides too.
        val border = listOf(Line(0f, 1f, 0f, 0f), Line(0f, 1f, h - 1f, 0f), Line(1f, 0f, 0f, 0f), Line(1f, 0f, w - 1f, 0f))
        val all = if (ratio > 0f) lines else lines + border
        val across = all.filter { it.horizontal }.sortedBy { yAt(it, w / 2f) }
        val down = all.filter { !it.horizontal }.sortedBy { xAt(it, h / 2f) }
        val slack = 0.04f * max(w, h)
        val rough = ArrayList<Pair<FloatArray, Float>>()
        for (i in across.indices) for (j in i + 1 until across.size) {
            val t = across[i]; val b = across[j]
            if (yAt(b, w / 2f) - yAt(t, w / 2f) < h * 0.12f) continue
            for (k in down.indices) for (m in k + 1 until down.size) {
                val l = down[k]; val r = down[m]
                if (xAt(r, h / 2f) - xAt(l, h / 2f) < w * 0.12f) continue
                val tl = meet(t, l) ?: continue
                val tr = meet(t, r) ?: continue
                val br = meet(b, r) ?: continue
                val bl = meet(b, l) ?: continue
                val q = floatArrayOf(tl[0], tl[1], tr[0], tr[1], br[0], br[1], bl[0], bl[1])
                var inside = true
                for (p in 0 until 4) if (q[p * 2] < -slack || q[p * 2] > w + slack || q[p * 2 + 1] < -slack || q[p * 2 + 1] > h + slack) inside = false
                if (!inside) continue
                val a = area(q)
                if (a < w * h * minArea || a > w * h * 0.97f || !plausible(q) || !fits(q, ratio)) continue
                rough += q to support(q, img, 14)
            }
        }
        return rough.sortedByDescending { it.second }.take(400).map { it.first }
    }

    private fun fits(q: FloatArray, ratio: Float): Boolean {
        if (ratio <= 0f) return true
        val r = shape(q)
        return r > ratio * 0.76f && r < ratio * 1.28f
    }

    private fun shape(q: FloatArray): Float {
        val a = side(q, 0, 1) + side(q, 3, 2); val b = side(q, 0, 3) + side(q, 1, 2)
        return max(a, b) / max(1f, min(a, b))
    }

    /** Cheap first look: how much of the outline lies on an edge that runs the same way. */
    private fun support(q: FloatArray, img: Planes, samples: Int): Float {
        var total = 0f; var worst = 1f
        for (s in 0 until 4) {
            val v = sideSupport(q, s, img, samples)
            total += v; worst = min(worst, v)
        }
        return (total / 4f + worst) * sqrt(area(q) / (img.w * img.h)).let { 0.6f + 0.4f * it }
    }

    private fun sideSupport(q: FloatArray, s: Int, img: Planes, samples: Int): Float {
        val e = (s + 1) % 4
        val x0 = q[s * 2]; val y0 = q[s * 2 + 1]; val x1 = q[e * 2]; val y1 = q[e * 2 + 1]
        val len = max(1f, hypot(x1 - x0, y1 - y0))
        val nx = (y1 - y0) / len; val ny = -(x1 - x0) / len
        var hit = 0f
        if (outside(q, s, img)) return CUT_OFF
        for (k in 0 until samples) {
            val t = 0.08f + 0.84f * k / (samples - 1)
            val x = x0 + (x1 - x0) * t; val y = y0 + (y1 - y0) * t
            var best = 0f
            for (o in -2..2) {
                val xi = (x + nx * o).roundToInt(); val yi = (y + ny * o).roundToInt()
                if (xi < 0 || yi < 0 || xi >= img.w || yi >= img.h) continue
                val i = yi * img.w + xi
                best = max(best, abs(img.gx[i] * nx + img.gy[i] * ny))
            }
            hit += ((best - 1.2f) / 4f).coerceIn(0f, 1f)
        }
        return hit / samples
    }

    /** 0..1: edge along each side, one steady colour change per side, and a similar surface inside each side. */
    /** [ranking] also marks down page sides that have more of the same paper behind them, which are folds. */
    private fun score(q: FloatArray, img: Planes, ratio: Float, ranking: Boolean = false): Float {
        val n = 26
        val a = area(q)
        val step = max(3f, sqrt(a) * 0.022f)
        var sum = 0f; var worst = 1f
        val body = if (ranking && ratio <= 0f) typical(q, img) else null
        val inner = Array(4) { FloatArray(3) }
        for (s in 0 until 4) {
            val e = (s + 1) % 4
            val x0 = q[s * 2]; val y0 = q[s * 2 + 1]; val x1 = q[e * 2]; val y1 = q[e * 2 + 1]
            val len = max(1f, hypot(x1 - x0, y1 - y0))
            val nx = (y1 - y0) / len; val ny = -(x1 - x0) / len // points out of the shape
            val mean = FloatArray(3); var size = 0f; var used = 0; var bright = 0f
            for (k in 0 until n) {
                val t = 0.08f + 0.84f * k / (n - 1)
                val x = x0 + (x1 - x0) * t; val y = y0 + (y1 - y0) * t
                var d2 = 0f
                val ox = x + nx * step; val oy = y + ny * step
                if (ox < 0 || oy < 0 || ox > img.w - 1 || oy > img.h - 1) continue
                for (p in 0 until 3) {
                    val inV = img.at(p, x - nx * step, y - ny * step)
                    val d = inV - img.at(p, ox, oy)
                    mean[p] += d; inner[s][p] += inV; d2 += d * d
                    bright += d
                }
                size += sqrt(d2); used++
            }
            // A side outside the picture cannot be checked, so it counts a little.
            if (used < n / 2) { sum += CUT_OFF; worst = min(worst, CUT_OFF); for (p in 0 until 3) inner[s][p] = Float.NaN; continue }
            for (p in 0 until 3) { mean[p] /= used; inner[s][p] /= used }
            size /= used
            val m = sqrt(mean[0] * mean[0] + mean[1] * mean[1] + mean[2] * mean[2])
            val steady = m / (size + 4f)
            val clear = (m / 40f).coerceIn(0f, 1f) // folds and table lines change the colour far less than a page edge
            val edge = sideSupport(q, s, img, n)
            // Paper and cards are nearly always lighter than what they lie on.
            val lighter = if (bright / used > -6f) 1f else 0.82f
            val fold = body != null && samePaper(q, s, nx, ny, step * 2.2f, img, body)
            val v = (if (fold) 0.35f else 1f) * edge * (0.4f + 0.6f * steady) * (0.25f + 0.75f * clear) * lighter
            sum += v; worst = min(worst, v)
        }
        var spread = 0f
        for (p in 0 until 3) {
            val v = (0 until 4).map { inner[it][p] }.filter { !it.isNaN() }
            if (v.size > 1) spread = max(spread, v.max() - v.min())
        }
        val same = 1f - 0.18f * ((spread - 35f) / 90f).coerceIn(0f, 1f)
        val share = (a / (img.w * img.h)).coerceIn(0f, 1f)
        val big = 0.80f + 0.20f * sqrt(min(1f, share / 0.6f))
        val shaped = if (ratio > 0f) 1f - 0.7f * abs(shape(q) / ratio - 1f) else 1f
        return (0.55f * sum / 4f + 0.45f * worst) * same * big * shaped
    }

    /** Middle colour of the shape, from a grid of points. */
    private fun typical(q: FloatArray, img: Planes): FloatArray {
        val v = Array(3) { FloatArray(81) }
        for (k in 0 until 81) {
            val a = 0.1f + 0.1f * (k % 9); val b = 0.1f + 0.1f * (k / 9)
            val x = (q[0] * (1 - a) + q[2] * a) * (1 - b) + (q[6] * (1 - a) + q[4] * a) * b
            val y = (q[1] * (1 - a) + q[3] * a) * (1 - b) + (q[7] * (1 - a) + q[5] * a) * b
            for (p in 0 until 3) v[p][k] = img.at(p, x, y)
        }
        return FloatArray(3) { v[it].sort(); v[it][48] }
    }

    private fun samePaper(q: FloatArray, s: Int, nx: Float, ny: Float, step: Float, img: Planes, body: FloatArray): Boolean {
        val e = (s + 1) % 4
        var same = 0; var used = 0
        for (k in 0 until 20) {
            val t = 0.08f + 0.84f * k / 19
            val x = q[s * 2] + (q[e * 2] - q[s * 2]) * t + nx * step; val y = q[s * 2 + 1] + (q[e * 2 + 1] - q[s * 2 + 1]) * t + ny * step
            if (x < 0 || y < 0 || x > img.w - 1 || y > img.h - 1) continue
            used++
            val r = img.at(0, x, y) / max(8f, body[0]); val g = img.at(1, x, y) / max(8f, body[1]); val b = img.at(2, x, y) / max(8f, body[2])
            val hi = max(r, max(g, b)); val lo = min(r, min(g, b))
            if (g > 0.72f && g < 1.9f && hi - lo < 0.15f * hi) same++
        }
        return used > 8 && same > used * 0.6f
    }

    private fun outside(q: FloatArray, s: Int, img: Planes): Boolean {
        val e = (s + 1) % 4
        fun near(x: Float, y: Float) = x < 2.5f || y < 2.5f || x > img.w - 3.5f || y > img.h - 3.5f
        return near(q[s * 2], q[s * 2 + 1]) && near(q[e * 2], q[e * 2 + 1]) &&
            near((q[s * 2] + q[e * 2]) / 2, (q[s * 2 + 1] + q[e * 2 + 1]) / 2)
    }

    /** Fits each side to the strongest colour change close to it, to a fraction of a pixel. */
    private fun refine(q: FloatArray, img: Planes, ratio: Float, start: Float): Pair<FloatArray, Float> {
        var best = q; var score = start
        for (reach in intArrayOf(6, 4, 3)) {
            val sides = (0 until 4).map { fitSide(best, it, img, reach) }
            val t = FloatArray(8)
            for (i in 0 until 4) {
                val p = meet(sides[(i + 3) % 4], sides[i]) ?: return best to score
                t[i * 2] = p[0]; t[i * 2 + 1] = p[1]
            }
            val moved = (0 until 8).maxOf { abs(t[it] - best[it]) }
            if (moved > 14f || !plausible(t) || !fits(t, ratio)) break
            val v = score(t, img, ratio)
            if (v < score - 0.05f) break
            best = t; score = v
        }
        return best to score
    }

    private fun fitSide(q: FloatArray, s: Int, img: Planes, reach: Int): Line {
        val e = (s + 1) % 4
        val x0 = q[s * 2]; val y0 = q[s * 2 + 1]; val x1 = q[e * 2]; val y1 = q[e * 2 + 1]
        val len = max(1f, hypot(x1 - x0, y1 - y0))
        val nx = (y1 - y0) / len; val ny = -(x1 - x0) / len
        val same = Line(nx, ny, x0 * nx + y0 * ny, 0f)
        if (outside(q, s, img)) return same
        val n = 40
        val off = FloatArray(n); val weight = FloatArray(n); val along = FloatArray(n)
        val v = FloatArray(2 * reach + 1)
        for (k in 0 until n) {
            val t = 0.10f + 0.80f * k / (n - 1)
            along[k] = t * len
            var at = -1
            for (o in -reach..reach) {
                val x = x0 + (x1 - x0) * t + nx * o; val y = y0 + (y1 - y0) * t + ny * o
                v[o + reach] = slope(img, x, y, nx, ny) * (1f - 0.05f * abs(o))
                if (at < 0 || v[o + reach] > v[at]) at = o + reach
            }
            if (v[at] < 1.5f) continue
            var fine = 0f
            if (at in 1 until 2 * reach) {
                val d = v[at - 1] - 2 * v[at] + v[at + 1]
                if (d < 0f) fine = 0.5f * (v[at - 1] - v[at + 1]) / d
            }
            off[k] = at - reach + fine; weight[k] = min(12f, v[at])
        }
        if (weight.count { it > 0f } < n / 3) return same
        var a = 0f; var b = 0f
        val w = weight.copyOf()
        repeat(6) { // each round trusts points far from the line less
            var sw = 0f; var sx = 0f; var sy = 0f; var sxx = 0f; var sxy = 0f
            for (k in 0 until n) { sw += w[k]; sx += w[k] * along[k]; sy += w[k] * off[k]; sxx += w[k] * along[k] * along[k]; sxy += w[k] * along[k] * off[k] }
            val d = sw * sxx - sx * sx
            if (abs(d) < 1e-3f) return same
            b = (sw * sxy - sx * sy) / d; a = (sy - b * sx) / sw
            for (k in 0 until n) { val r = off[k] - a - b * along[k]; w[k] = weight[k] / (1f + r * r * 1.5f) }
        }
        val ax = x0 + nx * a; val ay = y0 + ny * a
        val bx = x1 + nx * (a + b * len); val by = y1 + ny * (a + b * len)
        val l = max(1f, hypot(bx - ax, by - ay))
        val mx = (by - ay) / l; val my = -(bx - ax) / l
        return Line(mx, my, ax * mx + ay * my, 0f)
    }

    private fun slope(img: Planes, x: Float, y: Float, nx: Float, ny: Float): Float {
        if (x < 0f || y < 0f || x > img.w - 2f || y > img.h - 2f) return 0f
        val xi = x.toInt(); val yi = y.toInt(); val fx = x - xi; val fy = y - yi
        var s = 0f
        for (c in 0 until 4) {
            val i = (yi + c / 2) * img.w + xi + c % 2
            val k = (if (c % 2 == 0) 1 - fx else fx) * (if (c / 2 == 0) 1 - fy else fy)
            s += k * abs(img.gx[i] * nx + img.gy[i] * ny)
        }
        return s
    }
    // ---- outlines of evenly coloured areas -------------------------------------------------------

    /** Outlines of areas that are lighter or darker than the rest: helps when an edge is soft or curved. */
    private fun fromAreas(img: Planes, minArea: Float): List<FloatArray> {
        val n = img.w * img.h
        val lum = IntArray(n) { (img.c[0][it] * 0.299f + img.c[1][it] * 0.587f + img.c[2][it] * 0.114f).toInt().coerceIn(0, 255) }
        val sat = IntArray(n) {
            val hi = max(img.c[0][it], max(img.c[1][it], img.c[2][it])); val lo = min(img.c[0][it], min(img.c[1][it], img.c[2][it]))
            (255f * (hi - lo) / max(30f, hi)).toInt().coerceIn(0, 255)
        }
        val out = ArrayList<FloatArray>()
        for (plane in listOf(lum, sat)) {
            val t = otsu(plane)
            for (shift in intArrayOf(-18, 0, 18)) for (above in booleanArrayOf(true, false)) {
                candidate(BooleanArray(n) { (plane[it] > t + shift) == above }, img.w, img.h, minArea)?.let { out += it }
            }
        }
        return out
    }

    private fun otsu(v: IntArray): Int {
        val hist = IntArray(256)
        v.forEach { hist[it]++ }
        var total = 0.0
        for (i in 0..255) total += i.toDouble() * hist[i]
        var below = 0; var sumBelow = 0.0; var best = -1.0; var at = 127
        for (i in 0..255) {
            below += hist[i]
            if (below == 0) continue
            val above = v.size - below
            if (above == 0) break
            sumBelow += i.toDouble() * hist[i]
            val d = sumBelow / below - (total - sumBelow) / above
            val score = below.toDouble() * above * d * d
            if (score > best) { best = score; at = i }
        }
        return at
    }

    /** The largest connected area of [mask] as a quadrilateral, or null. */
    private fun candidate(mask: BooleanArray, w: Int, h: Int, minArea: Float): FloatArray? {
        val label = IntArray(w * h)
        val queue = IntArray(w * h)
        var bestLabel = 0; var bestSize = 0; var next = 0
        for (s in mask.indices) {
            if (!mask[s] || label[s] != 0) continue
            next++
            var head = 0; var tail = 0
            queue[tail++] = s; label[s] = next
            while (head < tail) {
                val c = queue[head++]
                val x = c % w; val y = c / w
                if (x > 0 && mask[c - 1] && label[c - 1] == 0) { label[c - 1] = next; queue[tail++] = c - 1 }
                if (x < w - 1 && mask[c + 1] && label[c + 1] == 0) { label[c + 1] = next; queue[tail++] = c + 1 }
                if (y > 0 && mask[c - w] && label[c - w] == 0) { label[c - w] = next; queue[tail++] = c - w }
                if (y < h - 1 && mask[c + w] && label[c + w] == 0) { label[c + w] = next; queue[tail++] = c + w }
            }
            if (tail > bestSize) { bestSize = tail; bestLabel = next }
        }
        val imageArea = (w - 1f) * (h - 1f)
        if (bestSize < imageArea * minArea * 0.7f) return null

        // Only the first and last pixel of each row can be on the outline.
        val pts = ArrayList<FloatArray>()
        for (y in 0 until h) {
            var a = -1; var b = -1
            for (x in 0 until w) if (label[y * w + x] == bestLabel) { if (a < 0) a = x; b = x }
            if (a >= 0) { pts += floatArrayOf(a.toFloat(), y.toFloat()); if (b != a) pts += floatArrayOf(b.toFloat(), y.toFloat()) }
        }
        val hull = hull(pts)
        if (hull.size < 4) return null
        val q = order(largestQuad(hull) ?: return null)
        val a = area(q)
        // Nearly the whole picture means there is no visible background to crop away.
        if (a < imageArea * minArea || a > imageArea * 0.97f) return null
        val hullArea = area(FloatArray(hull.size * 2) { hull[it / 2][it % 2] })
        if (a / hullArea < 0.85f || bestSize / a < 0.6f || !plausible(q)) return null
        return q
    }

    private fun cross(o: FloatArray, a: FloatArray, b: FloatArray) =
        (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0])

    private fun hull(points: List<FloatArray>): List<FloatArray> {
        val p = points.sortedWith(compareBy({ it[0] }, { it[1] }))
        if (p.size < 3) return p
        fun half(list: List<FloatArray>): MutableList<FloatArray> {
            val s = ArrayList<FloatArray>()
            for (q in list) {
                while (s.size >= 2 && cross(s[s.size - 2], s[s.size - 1], q) <= 0f) s.removeAt(s.size - 1)
                s.add(q)
            }
            s.removeAt(s.size - 1)
            return s
        }
        return half(p) + half(p.reversed())
    }

    private fun largestQuad(hull: List<FloatArray>): List<FloatArray>? {
        val n = hull.size
        var best = 0f; var result: List<FloatArray>? = null
        for (i in 0 until n) for (k in i + 2 until n) {
            var j = -1; var ja = 0f
            for (m in i + 1 until k) { val a = abs(cross(hull[i], hull[k], hull[m])); if (a > ja) { ja = a; j = m } }
            var l = -1; var la = 0f
            for (m in (k + 1 until n) + (0 until i)) { val a = abs(cross(hull[i], hull[k], hull[m])); if (a > la) { la = a; l = m } }
            if (j >= 0 && l >= 0 && ja + la > best) { best = ja + la; result = listOf(hull[i], hull[j], hull[k], hull[l]) }
        }
        return result
    }

    /** Clockwise on screen, starting at the corner closest to the top left. */
    private fun order(q: List<FloatArray>): FloatArray {
        val signed = (0 until 4).sumOf { i -> val a = q[i]; val b = q[(i + 1) % 4]; (a[0] * b[1] - a[1] * b[0]).toDouble() }
        val clockwise = if (signed > 0) q else q.reversed()
        val start = clockwise.indices.minByOrNull { clockwise[it][0] + clockwise[it][1] } ?: 0
        return FloatArray(8) { clockwise[(start + it / 2) % 4][it % 2] }
    }

    private fun side(q: FloatArray, a: Int, b: Int) = hypot(q[a * 2] - q[b * 2], q[a * 2 + 1] - q[b * 2 + 1])

    private fun area(q: FloatArray): Float {
        val n = q.size / 2
        var s = 0f
        for (i in 0 until n) { val j = (i + 1) % n; s += q[i * 2] * q[j * 2 + 1] - q[i * 2 + 1] * q[j * 2] }
        return abs(s) / 2f
    }

    private fun plausible(q: FloatArray): Boolean {
        for (i in 0 until 4) {
            val p = (i + 3) % 4; val n = (i + 1) % 4
            val ax = q[p * 2] - q[i * 2]; val ay = q[p * 2 + 1] - q[i * 2 + 1]
            val bx = q[n * 2] - q[i * 2]; val by = q[n * 2 + 1] - q[i * 2 + 1]
            val cos = (ax * bx + ay * by) / max(0.001f, hypot(ax, ay) * hypot(bx, by))
            if (abs(cos) > 0.5f) return false // corners between 60 and 120 degrees
        }
        val top = side(q, 0, 1); val bottom = side(q, 3, 2); val left = side(q, 0, 3); val right = side(q, 1, 2)
        return min(top, bottom) > max(top, bottom) * 0.55f && min(left, right) > max(left, right) * 0.55f
    }

    private const val MAX_LINES = 26
    private const val MIN_SCORE = 0.40f

    /** Value of a side that is cut off by the edge of the picture. */
    private const val CUT_OFF = 0.42f
}
