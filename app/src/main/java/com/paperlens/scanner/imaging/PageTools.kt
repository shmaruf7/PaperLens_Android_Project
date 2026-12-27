package com.paperlens.scanner.imaging

import android.graphics.Bitmap
import android.graphics.PointF
import kotlin.math.max
import kotlin.math.roundToInt

/** Where the edges of a page are in a photo: corners TL, TR, BR, BL and the middle of each side, as fractions. */
class PageOutline(val corners: FloatArray, val mids: FloatArray = PageFlattener.straightMids(corners))

/** Edge finding, flattening and glare checks for Android bitmaps. */
object PageTools {

    private class Small(val px: IntArray, val w: Int, val h: Int)

    private fun small(bmp: Bitmap, side: Int): Small {
        val scale = (side.toFloat() / max(bmp.width, bmp.height)).coerceAtMost(1f)
        val w = (bmp.width * scale).roundToInt().coerceAtLeast(1); val h = (bmp.height * scale).roundToInt().coerceAtLeast(1)
        // Halving step by step keeps thin edges and small writing.
        var cur = bmp
        while (cur.width >= w * 2 && cur.height >= h * 2) {
            val next = Bitmap.createScaledBitmap(cur, cur.width / 2, cur.height / 2, true)
            if (cur !== bmp) cur.recycle()
            cur = next
        }
        val out = Bitmap.createScaledBitmap(cur, w, h, true)
        if (cur !== bmp && cur !== out) cur.recycle()
        val px = IntArray(w * h)
        out.getPixels(px, 0, w, 0, 0, w, h)
        if (out !== bmp) out.recycle()
        return Small(px, w, h)
    }

    /** The corners of the page or card, or null when no clear outline is visible. */
    fun findCorners(bmp: Bitmap, minArea: Float = 0.12f, ratio: Float = 0f, minScore: Float = 0f): FloatArray? {
        val s = small(bmp, 400)
        return QuadDetector.find(s.px, s.w, s.h, minArea, ratio)?.takeIf { it.score >= minScore }?.corners
    }

    /** The middle of each side of a page whose edges are curved. */
    fun findMids(bmp: Bitmap, corners: FloatArray): FloatArray {
        val s = small(bmp, 400)
        return PageFlattener.curvedMids(s.px, s.w, s.h, corners)
    }

    /** Straight-sided crop. */
    fun crop(src: Bitmap, c: FloatArray): Bitmap {
        fun p(i: Int) = PointF(c[i * 2] * src.width, c[i * 2 + 1] * src.height)
        return ImageUtils.perspectiveCrop(src, p(0), p(1), p(2), p(3))
    }

    /** [levelled] is false when there was too little writing to follow, so only the outline was used. */
    class Flat(val bitmap: Bitmap, val levelled: Boolean)

    /** Flattens a bent page: first its outline, then its lines of writing. Does not change [src]. */
    fun flatten(src: Bitmap, outline: PageOutline): Flat {
        val sw = src.width; val sh = src.height
        val (ow, oh) = PageFlattener.size(outline.corners, outline.mids, sw, sh, MAX_STORED_SIDE)
        val surface = PageFlattener.surface(outline.corners, outline.mids, sw, sh)
        var pixels = IntArray(sw * sh)
        src.getPixels(pixels, 0, sw, 0, 0, sw, sh)

        // Writing is followed on a smaller copy of the page.
        val k = (1000f / max(ow, oh)).coerceAtMost(1f)
        val tw = (ow * k).roundToInt().coerceAtLeast(1); val th = (oh * k).roundToInt().coerceAtLeast(1)
        val reduced = small(src, (max(sw, sh) * k).roundToInt().coerceAtLeast(1))
        val tiny = IntArray(tw * th)
        PageFlattener.render(reduced.px, reduced.w, reduced.h, surface, tw, th) { y, rows, from -> System.arraycopy(from, 0, tiny, y * tw, rows * tw) }
        val lines = if (tw >= 200 && th >= 200) PageFlattener.straighten(tiny, tw, th) else null

        val mesh = if (lines == null) surface else PageFlattener.chain(surface, lines.mesh)
        val out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        PageFlattener.render(pixels, sw, sh, mesh, ow, oh) { y, rows, from -> out.setPixels(from, 0, ow, 0, y, ow, rows) }
        pixels = IntArray(0)
        return Flat(out, lines != null)
    }

    /** Flattens a whole picture. When it still shows the table around the page, the page is found and cut out first. */
    fun flattenPage(src: Bitmap): Flat {
        val whole = flatten(src, PageOutline(floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)))
        if (whole.levelled) return whole
        val corners = findCorners(src, minScore = 0.5f) ?: return whole
        val page = flatten(src, PageOutline(corners, findMids(src, corners)))
        (if (page.levelled) whole else page).bitmap.recycle()
        return if (page.levelled) page else whole
    }

    /** True when reflections on the page may hide some of the writing. */
    fun hasGlare(bmp: Bitmap): Boolean {
        val s = small(bmp, 800)
        return GlareCheck.share(s.px, s.w, s.h) >= GlareCheck.WORTH_A_NOTE
    }

    /** What to tell the person about [pages] (counted from 1) with reflections. */
    fun glareNote(pages: List<Int>): String {
        // Short, because Android shows only two lines.
        val which = if (pages.size == 1) "Page ${pages[0]}" else "Pages ${pages.joinToString()}"
        return "$which: strong reflection. If text is hidden, tilt the paper and scan again."
    }
}
