package com.paperlens.scanner.imaging

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import com.paperlens.scanner.data.PageFilter
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Document filters written in plain Kotlin (no OpenCV needed).
 * The key trick for "scanner" looks is background normalisation: estimate the paper colour
 * at every point (text removed by a max filter, then blurred), then divide by it. Shadows and
 * uneven light disappear and the paper becomes white.
 */
object Filters {

    fun apply(src: Bitmap, filter: PageFilter, brightness: Float, contrast: Float): Bitmap {
        val filtered = when (filter) {
            PageFilter.ORIGINAL -> src.copy(Bitmap.Config.ARGB_8888, true)
            PageFilter.AUTO_COLOR -> autoEnhance(src)
            PageFilter.GRAYSCALE -> grayscale(src)
            PageFilter.BLACK_WHITE -> blackWhite(src)
            PageFilter.WHITEBOARD -> whiteboard(src)
            PageFilter.LIGHT_TEXT -> lightText(src)
        }
        return if (brightness != 0f || contrast != 1f) adjust(filtered, brightness, contrast) else filtered
    }

    /** Brightness (-100..100) and contrast (0.5..2) via a colour matrix. */
    fun adjust(src: Bitmap, brightness: Float, contrast: Float): Bitmap {
        val t = (1f - contrast) * 127.5f + brightness * 1.5f
        val cm = ColorMatrix(
            floatArrayOf(
                contrast, 0f, 0f, 0f, t,
                0f, contrast, 0f, 0f, t,
                0f, 0f, contrast, 0f, t,
                0f, 0f, 0f, 1f, 0f,
            )
        )
        return drawWithMatrix(src, cm)
    }

    private fun drawWithMatrix(src: Bitmap, cm: ColorMatrix): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = ColorMatrixColorFilter(cm) }
        Canvas(out).drawBitmap(src, 0f, 0f, paint)
        return out
    }

    fun grayscale(src: Bitmap): Bitmap {
        val cm = ColorMatrix().apply { setSaturation(0f) }
        val gray = drawWithMatrix(src, cm)
        return stretch(gray, saturationBoost = 1f)
    }

    /** Finds paper, text and pictures, removes shadows and keeps text sharp. See [DocumentEnhancer]. */
    fun autoEnhance(src: Bitmap): Bitmap {
        val w = src.width
        val out = Bitmap.createBitmap(w, src.height, Bitmap.Config.ARGB_8888)
        DocumentEnhancer(w, src.height) { y, rows, into -> src.getPixels(into, 0, w, 0, y, w, rows) }
            .process { y, rows, from -> out.setPixels(from, 0, w, 0, y, w, rows) }
        return out
    }

    /** Per-channel contrast stretch (1st..99th percentile), optionally with more saturation. */
    private fun stretch(src: Bitmap, saturationBoost: Float): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        val histR = IntArray(256); val histG = IntArray(256); val histB = IntArray(256)
        val step = max(1, pixels.size / 250_000)
        var count = 0
        var i = 0
        while (i < pixels.size) {
            val c = pixels[i]
            histR[(c shr 16) and 0xFF]++; histG[(c shr 8) and 0xFF]++; histB[c and 0xFF]++
            count++
            i += step
        }
        fun bounds(hist: IntArray): Pair<Int, Int> {
            val lowTarget = count * 0.01; val highTarget = count * 0.99
            var acc = 0; var lo = 0; var hi = 255
            for (v in 0..255) { acc += hist[v]; if (acc >= lowTarget) { lo = v; break } }
            acc = 0
            for (v in 0..255) { acc += hist[v]; if (acc >= highTarget) { hi = v; break } }
            if (hi - lo < 20) return 0 to 255
            return lo to hi
        }
        val (rl, rh) = bounds(histR); val (gl, gh) = bounds(histG); val (bl, bh) = bounds(histB)
        val lutR = lut(rl, rh); val lutG = lut(gl, gh); val lutB = lut(bl, bh)
        for (p in pixels.indices) {
            val c = pixels[p]
            var r = lutR[(c shr 16) and 0xFF]
            var g = lutG[(c shr 8) and 0xFF]
            var b = lutB[c and 0xFF]
            if (saturationBoost != 1f) {
                val l = (r * 0.299f + g * 0.587f + b * 0.114f)
                r = clamp(l + (r - l) * saturationBoost)
                g = clamp(l + (g - l) * saturationBoost)
                b = clamp(l + (b - l) * saturationBoost)
            }
            pixels[p] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    private fun lut(lo: Int, hi: Int): IntArray = IntArray(256) { v ->
        clamp((v - lo) * 255f / (hi - lo).coerceAtLeast(1))
    }

    /** Clean black text on pure white paper. */
    fun blackWhite(src: Bitmap): Bitmap = normalized(src) { r, g, b, bg ->
        val lum = (r * 0.299f + g * 0.587f + b * 0.114f)
        val n = lum / bg * 255f
        val v = clamp((n - 150f) * 255f / 70f)
        Triple(v, v, v)
    }

    /** Whiteboard: white background, vivid marker colours, glare removed. */
    fun whiteboard(src: Bitmap): Bitmap = normalized(src) { r, g, b, bg ->
        val k = 255f / bg
        var nr = r * k; var ng = g * k; var nb = b * k
        val l = nr * 0.299f + ng * 0.587f + nb * 0.114f
        nr = l + (nr - l) * 1.6f; ng = l + (ng - l) * 1.6f; nb = l + (nb - l) * 1.6f
        // push near-white to white
        val lift = if (l > 215f) 1.25f else 1f
        Triple(clamp(nr * lift), clamp(ng * lift), clamp(nb * lift))
    }

    /** Faint pencil / light print: whiten paper and darken strokes. */
    fun lightText(src: Bitmap): Bitmap = normalized(src) { r, g, b, bg ->
        val k = 255f / bg
        Triple(darken(r, k), darken(g, k), darken(b, k))
    }

    private fun darken(v: Int, k: Float): Int {
        val n = (v * k / 255f).coerceIn(0f, 1f)
        return clamp(Math.pow(n.toDouble(), 2.2).toFloat() * 255f)
    }

    /**
     * Runs [op] for every pixel with the estimated local paper brightness `bg` (1..255).
     */
    private inline fun normalized(src: Bitmap, op: (Int, Int, Int, Float) -> Triple<Int, Int, Int>): Bitmap {
        val w = src.width
        val h = src.height
        val bgW = 160
        val bgH = max(1, (h * bgW.toFloat() / w).roundToInt())
        val bg = estimateBackground(src, bgW, bgH)
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        val sx = (bgW - 1).toFloat() / max(1, w - 1)
        val sy = (bgH - 1).toFloat() / max(1, h - 1)
        for (y in 0 until h) {
            val fy = y * sy
            val y0 = fy.toInt(); val y1 = min(y0 + 1, bgH - 1); val ty = fy - y0
            val row = y * w
            for (x in 0 until w) {
                val fx = x * sx
                val x0 = fx.toInt(); val x1 = min(x0 + 1, bgW - 1); val tx = fx - x0
                val a = bg[y0 * bgW + x0]; val b2 = bg[y0 * bgW + x1]
                val c2 = bg[y1 * bgW + x0]; val d = bg[y1 * bgW + x1]
                val top = a + (b2 - a) * tx
                val bottom = c2 + (d - c2) * tx
                val bgv = max(1f, top + (bottom - top) * ty)
                val c = pixels[row + x]
                val (nr, ng, nb) = op((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF, bgv)
                pixels[row + x] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    /** Paper brightness map at low resolution: max filter (removes text) then box blur. */
    private fun estimateBackground(src: Bitmap, bw: Int, bh: Int): FloatArray {
        val small = Bitmap.createScaledBitmap(src, bw, bh, true)
        val px = IntArray(bw * bh)
        small.getPixels(px, 0, bw, 0, 0, bw, bh)
        if (small !== src) small.recycle()
        val lum = FloatArray(bw * bh) { i ->
            val c = px[i]
            ((c shr 16) and 0xFF) * 0.299f + ((c shr 8) and 0xFF) * 0.587f + (c and 0xFF) * 0.114f
        }
        val maxed = maxFilter(lum, bw, bh, 3)
        return boxBlur(maxed, bw, bh, 5)
    }

    private fun maxFilter(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(src.size)
        for (y in 0 until h) for (x in 0 until w) {
            var m = 0f
            for (k in max(0, x - r)..min(w - 1, x + r)) m = max(m, src[y * w + k])
            tmp[y * w + x] = m
        }
        val out = FloatArray(src.size)
        for (y in 0 until h) for (x in 0 until w) {
            var m = 0f
            for (k in max(0, y - r)..min(h - 1, y + r)) m = max(m, tmp[k * w + x])
            out[y * w + x] = m
        }
        return out
    }

    private fun boxBlur(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(src.size)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f; var n = 0
            for (k in max(0, x - r)..min(w - 1, x + r)) { s += src[y * w + k]; n++ }
            tmp[y * w + x] = s / n
        }
        val out = FloatArray(src.size)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f; var n = 0
            for (k in max(0, y - r)..min(h - 1, y + r)) { s += tmp[k * w + x]; n++ }
            out[y * w + x] = s / n
        }
        return out
    }

    private fun clamp(v: Float): Int = v.roundToInt().coerceIn(0, 255)
}
