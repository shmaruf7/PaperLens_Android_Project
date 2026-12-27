package com.paperlens.scanner.imaging

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * "Auto enhance" for photographed pages. Plain Kotlin on ARGB rows (no Android classes), so it can be
 * tested on a computer, and it works in strips, so it never holds a second full-size pixel array.
 *
 * 1. The page is divided into small cells. Each cell gives its paper colour, and how much fine detail it has.
 * 2. Paper is followed outwards from the brightest cells. Shadows change gradually and keep the paper's
 *    tint, so they count as paper. Pictures, stamps and coloured boxes start abruptly or have another
 *    tint, so they count as content and are left alone.
 * 3. Dividing by the paper colour removes shadows, uneven light and colour casts.
 * 4. Cells with fine detail (text, lines, in any script) are sharpened and get darker ink. Empty paper is
 *    only cleaned, so noise and leftover shadow are not turned into dark spots.
 *
 * If there is not enough paper (an ordinary photo), only a very gentle contrast fix is applied.
 */
class DocumentEnhancer(
    private val w: Int,
    private val h: Int,
    /** Reads `rows` full rows starting at `y` into the array. */
    private val read: (y: Int, rows: Int, into: IntArray) -> Unit,
) {
    private val side = max(w, h)
    private val cell = max(4, (side + 219) / 220)
    private val gw = (w + cell - 1) / cell
    private val gh = (h + cell - 1) / cell
    private val n = gw * gh

    // Paper colour per cell, 0..255
    private var bgR = FloatArray(n)
    private var bgG = FloatArray(n)
    private var bgB = FloatArray(n)
    private val detail = FloatArray(n)      // strength of fine edges, 0..255
    private val darkest = FloatArray(n)     // darkest tone in the cell, 0..255
    private var paper = FloatArray(n)       // 1 = paper, 0 = picture / coloured content
    private var text = FloatArray(n)        // 1 = text or lines, 0 = empty

    fun process(write: (y: Int, rows: Int, from: IntArray) -> Unit) {
        measureCells()
        val share = findPaper()
        if (share < MIN_PAPER_SHARE) {
            gentle(write)
        } else {
            val ink = findText()
            render(ink, write)
        }
    }

    // ---- 1. measure ------------------------------------------------------------------------------

    private fun measureCells() {
        val buf = IntArray(w * cell)
        val lum = IntArray(w * cell)
        val d = max(1, side / 1400)
        val hist = IntArray(256)
        val edges = IntArray(256)
        for (gy in 0 until gh) {
            val y0 = gy * cell
            val rows = min(cell, h - y0)
            read(y0, rows, buf)
            for (i in 0 until w * rows) lum[i] = luma(buf[i])
            for (gx in 0 until gw) {
                val x0 = gx * cell
                val x1 = min(w, x0 + cell)
                hist.fill(0); edges.fill(0)
                var edgeCount = 0
                for (y in 0 until rows) {
                    val row = y * w
                    for (x in x0 until x1) {
                        val l = lum[row + x]
                        hist[l]++
                        var e = if (x + d < w) abs(l - lum[row + x + d]) else 0
                        if (y + d < rows) e = max(e, abs(l - lum[row + d * w + x]))
                        edges[e]++; edgeCount++
                    }
                }
                val count = (x1 - x0) * rows
                val bright = percentile(hist, count, 0.80f)
                var r = 0L; var g = 0L; var b = 0L; var k = 0
                for (y in 0 until rows) for (x in x0 until x1) {
                    if (lum[y * w + x] >= bright) {
                        val c = buf[y * w + x]
                        r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF; k++
                    }
                }
                val i = gy * gw + gx
                bgR[i] = r.toFloat() / k; bgG[i] = g.toFloat() / k; bgB[i] = b.toFloat() / k
                darkest[i] = percentile(hist, count, 0.03f).toFloat()
                detail[i] = percentile(edges, edgeCount, 0.97f).toFloat()
            }
        }
    }

    // ---- 2. paper --------------------------------------------------------------------------------

    /** Fills [paper] and turns bgR/G/B into a smooth map of the light on the paper. Returns the paper share. */
    private fun findPaper(): Float {
        // Closing (max, then min) lifts text out of the paper colour without moving shadow edges.
        // A small window follows creases and dents closely. Where it still sees ink, the wide one is used.
        val fineR = close(bgR, 1); val fineG = close(bgG, 1); val fineB = close(bgB, 1)
        bgR = close(bgR, CLOSE_RADIUS); bgG = close(bgG, CLOSE_RADIUS); bgB = close(bgB, CLOSE_RADIUS)
        for (i in 0 until n) {
            val r = fineR[i] / max(1f, bgR[i]); val g = fineG[i] / max(1f, bgG[i]); val b = fineB[i] / max(1f, bgB[i])
            // Shade darkens all colours alike; ink is darker or tinted.
            val k = smooth(0.58f, 0.70f, min(r, min(g, b))) * (1f - smooth(0.06f, 0.12f, max(r, max(g, b)) - min(r, min(g, b))))
            bgR[i] += (fineR[i] - bgR[i]) * k; bgG[i] += (fineG[i] - bgG[i]) * k; bgB[i] += (fineB[i] - bgB[i]) * k
        }
        dimGlare()
        val lum = FloatArray(n) { bgR[it] * 0.299f + bgG[it] * 0.587f + bgB[it] * 0.114f }
        val ref = lum.sortedArray()[((n - 1) * 0.90f).toInt()]
        if (ref < 40f) return 0f

        val tintR = FloatArray(n) { bgR[it] / max(1f, lum[it]) }
        val tintB = FloatArray(n) { bgB[it] / max(1f, lum[it]) }
        val brightCells = (0 until n).filter { lum[it] >= ref * 0.85f }
        val refR = brightCells.map { tintR[it] }.sorted()[brightCells.size / 2]
        val refB = brightCells.map { tintB[it] }.sorted()[brightCells.size / 2]
        // A strongly coloured "paper" is a photo, not a page.
        if (abs(refR - 1f) > 0.45f || abs(refB - 1f) > 0.55f) return 0f

        val isPaper = BooleanArray(n)
        val queue = IntArray(n)
        var head = 0; var tail = 0
        for (i in brightCells) {
            if (abs(tintR[i] - refR) < 0.07f && abs(tintB[i] - refB) < 0.09f) { isPaper[i] = true; queue[tail++] = i }
        }
        while (head < tail) {
            val c = queue[head++]
            val cx = c % gw; val cy = c / gw
            for (k in 0 until 4) {
                val x = cx + DX[k]; val y = cy + DY[k]
                if (x < 0 || y < 0 || x >= gw || y >= gh) continue
                val i = y * gw + x
                if (isPaper[i]) continue
                val gradual = lum[i] >= lum[c] * MAX_SHADOW_STEP && lum[i] >= ref * 0.16f
                val sameTint = abs(tintR[i] - tintR[c]) < 0.06f && abs(tintB[i] - tintB[c]) < 0.07f &&
                    abs(tintR[i] - refR) < 0.18f && abs(tintB[i] - refB) < 0.24f
                if (gradual && sameTint) { isPaper[i] = true; queue[tail++] = i }
            }
        }
        val share = tail.toFloat() / n
        if (share < MIN_PAPER_SHARE) return share

        bgR = blur(fill(bgR, isPaper), 1); bgG = blur(fill(bgG, isPaper), 1); bgB = blur(fill(bgB, isPaper), 1)
        paper = blur(FloatArray(n) { if (isPaper[it]) 1f else 0f }, 1)
        return share
    }

    /**
     * Narrow reflections on plastic or glossy paper are brighter than the paper itself. Taken as the paper
     * colour they would make the page around them look dirty, so the paper beside them is used instead.
     */
    private fun dimGlare() {
        val lum = FloatArray(n) { bgR[it] * 0.299f + bgG[it] * 0.587f + bgB[it] * 0.114f }
        val level = lum.sortedArray()[((n - 1) * 0.70f).toInt()]
        fun open(v: FloatArray) = extreme(extreme(v, GLARE_RADIUS, false), GLARE_RADIUS, true)
        val r = open(bgR); val g = open(bgG); val b = open(bgB)
        for (i in 0 until n) {
            val beside = r[i] * 0.299f + g[i] * 0.587f + b[i] * 0.114f
            if (beside < level * 0.60f) continue // a lit strip between dark things, not a reflection
            val k = smooth(1.12f, 1.30f, lum[i] / max(1f, beside))
            bgR[i] += (r[i] * 1.06f - bgR[i]) * k; bgG[i] += (g[i] * 1.06f - bgG[i]) * k; bgB[i] += (b[i] * 1.06f - bgB[i]) * k
        }
    }

    private fun close(src: FloatArray, r: Int): FloatArray =
        extreme(extreme(src, r, true), r, false)

    private fun extreme(src: FloatArray, r: Int, highest: Boolean): FloatArray {
        val tmp = FloatArray(n); val out = FloatArray(n)
        for (y in 0 until gh) for (x in 0 until gw) {
            var m = src[y * gw + x]
            for (k in max(0, x - r)..min(gw - 1, x + r)) {
                val v = src[y * gw + k]
                if (if (highest) v > m else v < m) m = v
            }
            tmp[y * gw + x] = m
        }
        for (y in 0 until gh) for (x in 0 until gw) {
            var m = tmp[y * gw + x]
            for (k in max(0, y - r)..min(gh - 1, y + r)) {
                val v = tmp[k * gw + x]
                if (if (highest) v > m else v < m) m = v
            }
            out[y * gw + x] = m
        }
        return out
    }

    /** Continues the light on the paper underneath content cells. */
    private fun fill(src: FloatArray, known: BooleanArray): FloatArray {
        val v = src.copyOf()
        val seen = known.copyOf()
        val queue = IntArray(n)
        var head = 0; var tail = 0
        for (i in 0 until n) if (known[i]) queue[tail++] = i
        while (head < tail) {
            val c = queue[head++]
            for (k in 0 until 4) {
                val x = c % gw + DX[k]; val y = c / gw + DY[k]
                if (x < 0 || y < 0 || x >= gw || y >= gh) continue
                val i = y * gw + x
                if (!seen[i]) { seen[i] = true; v[i] = v[c]; queue[tail++] = i }
            }
        }
        repeat(60) {
            for (y in 0 until gh) for (x in 0 until gw) {
                val i = y * gw + x
                if (known[i]) continue
                val l = v[y * gw + max(0, x - 1)]; val r = v[y * gw + min(gw - 1, x + 1)]
                val u = v[max(0, y - 1) * gw + x]; val d = v[min(gh - 1, y + 1) * gw + x]
                v[i] = (l + r + u + d) / 4f
            }
        }
        return v
    }

    private fun blur(src: FloatArray, r: Int): FloatArray {
        val tmp = FloatArray(n); val out = FloatArray(n)
        for (y in 0 until gh) for (x in 0 until gw) {
            var s = 0f; var c = 0
            for (k in max(0, x - r)..min(gw - 1, x + r)) { s += src[y * gw + k]; c++ }
            tmp[y * gw + x] = s / c
        }
        for (y in 0 until gh) for (x in 0 until gw) {
            var s = 0f; var c = 0
            for (k in max(0, y - r)..min(gh - 1, y + r)) { s += tmp[k * gw + x]; c++ }
            out[y * gw + x] = s / c
        }
        return out
    }

    // ---- 3. text --------------------------------------------------------------------------------

    /** Fills [text] and returns the typical ink darkness (0..1, relative to the paper). */
    private fun findText(): Float {
        // Camera noise looks like detail in dark shadows, so it is subtracted before comparing with the paper.
        val noise = min(12f, detail.sortedArray()[(n - 1) / 5]) * 1.4f
        val raw = FloatArray(n) {
            val light = bgR[it] * 0.299f + bgG[it] * 0.587f + bgB[it] * 0.114f
            smooth(0.05f, 0.10f, (detail[it] - noise) / max(20f, light))
        }
        text = blur(extreme(raw, 1, true), 1)

        val inks = (0 until n).filter { raw[it] > 0.8f && paper[it] > 0.9f }
            .map { darkest[it] / max(1f, bgR[it] * 0.299f + bgG[it] * 0.587f + bgB[it] * 0.114f) }.sorted()
        if (inks.isEmpty()) return 0f
        return inks[inks.size / 4]
    }

    // ---- 4. render ------------------------------------------------------------------------------

    private fun render(ink: Float, write: (Int, Int, IntArray) -> Unit) {
        val r = if (side >= 1800) 2 else 1                       // sharpening radius
        val black = (ink * 0.8f).coerceIn(0f, 0.32f)
        val strip = 96
        val buf = IntArray(w * (strip + 2 * r))
        val out = IntArray(w * strip)
        val lum = IntArray(w * (strip + 2 * r))
        val colSum = IntArray(w)
        val rowMaps = Array(5) { FloatArray(gw) }
        val maps = arrayOf(bgR, bgG, bgB, paper, text)

        // Horizontal interpolation positions are the same for every row.
        val gx0 = IntArray(w); val gx1 = IntArray(w); val gxt = FloatArray(w)
        for (x in 0 until w) {
            val f = ((x + 0.5f) / cell - 0.5f).coerceIn(0f, (gw - 1).toFloat())
            gx0[x] = f.toInt(); gx1[x] = min(gx0[x] + 1, gw - 1); gxt[x] = f - gx0[x]
        }

        var y0 = 0
        while (y0 < h) {
            val rows = min(strip, h - y0)
            val first = max(0, y0 - r)
            val last = min(h, y0 + rows + r)
            read(first, last - first, buf)
            for (i in 0 until w * (last - first)) lum[i] = luma(buf[i])

            for (yy in 0 until rows) {
                val y = y0 + yy
                val fy = ((y + 0.5f) / cell - 0.5f).coerceIn(0f, (gh - 1).toFloat())
                val gy0 = fy.toInt(); val gy1 = min(gy0 + 1, gh - 1); val ty = fy - gy0
                for (m in maps.indices) for (gx in 0 until gw) {
                    val a = maps[m][gy0 * gw + gx]
                    rowMaps[m][gx] = a + (maps[m][gy1 * gw + gx] - a) * ty
                }
                val top = max(first, y - r); val bottom = min(last - 1, y + r)
                colSum.fill(0)
                for (k in top..bottom) { val o = (k - first) * w; for (x in 0 until w) colSum[x] += lum[o + x] }
                val colRows = bottom - top + 1

                val row = (y - first) * w
                var sum = 0; var cols = 0
                for (x in 0 until min(r, w)) { sum += colSum[x]; cols++ }
                for (x in 0 until w) {
                    if (x + r < w) { sum += colSum[x + r]; cols++ }
                    if (x - r - 1 >= 0) { sum -= colSum[x - r - 1]; cols-- }

                    val a = gx0[x]; val b = gx1[x]; val t = gxt[x]
                    val pr = max(20f, lerp(rowMaps[0][a], rowMaps[0][b], t))
                    val pg = max(20f, lerp(rowMaps[1][a], rowMaps[1][b], t))
                    val pb = max(20f, lerp(rowMaps[2][a], rowMaps[2][b], t))
                    val isPaper = lerp(rowMaps[3][a], rowMaps[3][b], t)
                    val isText = lerp(rowMaps[4][a], rowMaps[4][b], t)

                    val c = buf[row + x]
                    // 1.0 is clean paper
                    val nr = ((c shr 16) and 0xFF) / pr
                    val ng = ((c shr 8) and 0xFF) / pg
                    val nb = (c and 0xFF) / pb
                    val l = nr * 0.299f + ng * 0.587f + nb * 0.114f

                    // Sharpen only where there is something to read.
                    val pl = pr * 0.299f + pg * 0.587f + pb * 0.114f
                    // (a reflection next to the pixel must not make it look darker than it is)
                    val fine = (lum[row + x] - min(sum.toFloat() / (cols * colRows), pl * 1.05f)) / pl
                    val sharp = max(0f, l + fine * 0.8f * isText)

                    val asText = ((sharp - black) / (0.90f - black)).coerceIn(0f, 1f)
                    val asEmpty = ((l - fine) / 0.80f).coerceIn(0f, 1f) // l - fine is the local average: no grain
                    val asPicture = min(1f, l + fine * 0.3f * isText)
                    val onPaper = asEmpty + (asText - asEmpty) * isText
                    val target = asPicture + (onPaper - asPicture) * isPaper

                    // Ink and paper become neutral; coloured ink, stamps and pictures keep their colour.
                    val chroma = max(nr, max(ng, nb)) - min(nr, min(ng, nb))
                    val keep = 1f - isPaper * (1f - smooth(0.05f, 0.14f, chroma))
                    val fade = if (target >= 0.999f && isPaper > 0.5f) keep * 0.9f else keep
                    out[yy * w + x] = (0xFF shl 24) or
                        (byte(target + (nr - l) * fade) shl 16) or
                        (byte(target + (ng - l) * fade) shl 8) or
                        byte(target + (nb - l) * fade)
                }
            }
            write(y0, rows, out)
            y0 += rows
        }
    }

    /** Ordinary photo: a small, limited contrast fix that cannot crush dark areas. */
    private fun gentle(write: (Int, Int, IntArray) -> Unit) {
        val strip = 96
        val buf = IntArray(w * strip)
        val hist = IntArray(256)
        forStrips(strip) { y, rows -> read(y, rows, buf); for (i in 0 until w * rows) hist[luma(buf[i])]++ }
        val lo = min(24, percentile(hist, w * h, 0.002f))
        val hi = max(215, percentile(hist, w * h, 0.995f))
        val lut = IntArray(256) { ((it - lo) * 255f / (hi - lo)).toInt().coerceIn(0, 255) }
        forStrips(strip) { y, rows ->
            read(y, rows, buf)
            for (i in 0 until w * rows) {
                val c = buf[i]
                buf[i] = (0xFF shl 24) or (lut[(c shr 16) and 0xFF] shl 16) or (lut[(c shr 8) and 0xFF] shl 8) or lut[c and 0xFF]
            }
            write(y, rows, buf)
        }
    }

    private inline fun forStrips(strip: Int, block: (Int, Int) -> Unit) {
        var y = 0
        while (y < h) { val rows = min(strip, h - y); block(y, rows); y += rows }
    }

    private fun percentile(hist: IntArray, count: Int, p: Float): Int {
        val target = max(1, (count * p).toInt())
        var acc = 0
        for (v in 0..255) { acc += hist[v]; if (acc >= target) return v }
        return 255
    }

    private fun luma(c: Int): Int =
        (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

    private fun smooth(lo: Float, hi: Float, v: Float): Float {
        val t = ((v - lo) / (hi - lo)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun byte(v: Float): Int = (v * 255f + 0.5f).toInt().coerceIn(0, 255)

    private companion object {
        const val MIN_PAPER_SHARE = 0.30f
        const val MAX_SHADOW_STEP = 0.74f
        const val CLOSE_RADIUS = 3
        const val GLARE_RADIUS = 4
        val DX = intArrayOf(1, -1, 0, 0)
        val DY = intArrayOf(0, 0, 1, -1)
    }
}
