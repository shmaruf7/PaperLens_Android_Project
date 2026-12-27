package com.paperlens.scanner.ui.capture

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.paperlens.scanner.imaging.ImageUtils
import com.paperlens.scanner.imaging.PageTools
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Width / height of a standard ID card (85.6 x 54 mm). */
const val CARD_RATIO = 1.586f

/** The on-screen card frame as fractions of the preview, which are also fractions of the photo. */
data class GuideFrame(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    companion object {
        /** Centred card frame for a view of the given width / height. */
        fun card(viewRatio: Float): GuideFrame {
            var w = 0.88f
            var h = w * viewRatio / CARD_RATIO
            if (h > 0.8f) { h = 0.8f; w = h * CARD_RATIO / viewRatio }
            return GuideFrame((1 - w) / 2, (1 - h) / 2, (1 + w) / 2, (1 + h) / 2)
        }
    }
}

object CaptureProcessing {

    /** Photo of an open book or single page, cropped to the paper when its edges are clear, else unchanged. */
    fun bookPages(context: Context, photo: Uri, splitSpread: Boolean): List<Bitmap> {
        val full = ImageUtils.decodeUri(context, photo) ?: error("The photo couldn't be read")
        val quad = PageTools.findCorners(full, 0.25f, minScore = 0.5f)
        val page = if (quad != null) PageTools.crop(full, quad).also { full.recycle() } else full
        // Only a wide picture can be two facing pages.
        if (!splitSpread || page.width < page.height * 1.1f) return listOf(page)
        val (l, r) = ImageUtils.splitVertical(page, 0.5f)
        page.recycle()
        return listOf(l, r)
    }

    /** [found] is false when no clear card outline was seen and [corners] are only a starting point. */
    class CardEdges(val corners: FloatArray, val found: Boolean)

    /** Finds the card in a photo. [guide] is null for a picture picked from the gallery. */
    fun findCard(photo: Bitmap, guide: GuideFrame?): CardEdges {
        if (guide != null) {
            // First around the on-screen frame, because that is where the card should be.
            val mx = (guide.right - guide.left) * 0.10f; val my = (guide.bottom - guide.top) * 0.30f
            val x0 = (max(0f, guide.left - mx) * photo.width).roundToInt(); val y0 = (max(0f, guide.top - my) * photo.height).roundToInt()
            val x1 = (min(1f, guide.right + mx) * photo.width).roundToInt(); val y1 = (min(1f, guide.bottom + my) * photo.height).roundToInt()
            val around = Bitmap.createBitmap(photo, x0, y0, x1 - x0, y1 - y0)
            val q = PageTools.findCorners(around, 0.18f, CARD_RATIO)
            if (around !== photo) around.recycle()
            if (q != null) return CardEdges(
                FloatArray(8) { if (it % 2 == 0) (x0 + q[it] * (x1 - x0)) / photo.width else (y0 + q[it] * (y1 - y0)) / photo.height }, true,
            )
        }
        PageTools.findCorners(photo, 0.06f, CARD_RATIO)?.let { return CardEdges(it, true) }
        val g = guide ?: GuideFrame(0.05f, 0.05f, 0.95f, 0.95f)
        return CardEdges(floatArrayOf(g.left, g.top, g.right, g.top, g.right, g.bottom, g.left, g.bottom), false)
    }
}