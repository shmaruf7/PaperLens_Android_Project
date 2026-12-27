package com.paperlens.scanner.imaging

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/** Largest side we keep for stored page images (keeps memory and file sizes sane). */
const val MAX_STORED_SIDE = 3500

object ImageUtils {

    /** Reads only the size of an image file. */
    fun imageSize(file: File): Pair<Int, Int> {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, o)
        return o.outWidth to o.outHeight
    }

    /** Decodes a file, downsampling so that the longest side is at most [maxSide]. */
    fun decodeFile(file: File, maxSide: Int = MAX_STORED_SIDE): Bitmap? {
        if (!file.exists()) return null
        val (w, h) = imageSize(file)
        if (w <= 0 || h <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(w, h, maxSide)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
        return scaleDownIfNeeded(decoded, maxSide)
    }

    /** Decodes an image from a content Uri, honouring its EXIF rotation. */
    fun decodeUri(context: Context, uri: Uri, maxSide: Int = MAX_STORED_SIDE): Bitmap? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, maxSide)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        val rotation = runCatching {
            resolver.openInputStream(uri)?.use { ExifInterface(it).rotationDegrees } ?: 0
        }.getOrDefault(0)
        val rotated = if (rotation != 0) rotate(bmp, rotation.toFloat()) else bmp
        return scaleDownIfNeeded(rotated, maxSide)
    }

    private fun sampleSizeFor(w: Int, h: Int, maxSide: Int): Int {
        var sample = 1
        while (max(w, h) / (sample * 2) >= maxSide) sample *= 2
        return sample
    }

    fun scaleDownIfNeeded(bmp: Bitmap, maxSide: Int): Bitmap {
        val longest = max(bmp.width, bmp.height)
        if (longest <= maxSide) return bmp
        val scale = maxSide.toFloat() / longest
        val out = Bitmap.createScaledBitmap(
            bmp, (bmp.width * scale).roundToInt().coerceAtLeast(1), (bmp.height * scale).roundToInt().coerceAtLeast(1), true
        )
        if (out !== bmp) bmp.recycle()
        return out
    }

    fun saveJpeg(bmp: Bitmap, file: File, quality: Int = 92) {
        file.parentFile?.mkdirs()
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }
    }

    fun jpegBytes(bmp: Bitmap, quality: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return out.toByteArray()
    }

    fun rotate(bmp: Bitmap, degrees: Float): Bitmap {
        val m = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
    }

    /**
     * Perspective crop: maps the quadrilateral [tl, tr, br, bl] (image pixels) to a flat rectangle.
     * This is what makes a photo of a page come out with exactly the page's borders.
     */
    fun perspectiveCrop(src: Bitmap, tl: PointF, tr: PointF, br: PointF, bl: PointF): Bitmap {
        val widthTop = hypot((tr.x - tl.x).toDouble(), (tr.y - tl.y).toDouble())
        val widthBottom = hypot((br.x - bl.x).toDouble(), (br.y - bl.y).toDouble())
        val heightLeft = hypot((bl.x - tl.x).toDouble(), (bl.y - tl.y).toDouble())
        val heightRight = hypot((br.x - tr.x).toDouble(), (br.y - tr.y).toDouble())
        val outW = max(widthTop, widthBottom).roundToInt().coerceIn(1, MAX_STORED_SIDE)
        val outH = max(heightLeft, heightRight).roundToInt().coerceIn(1, MAX_STORED_SIDE)

        val srcPts = floatArrayOf(tl.x, tl.y, tr.x, tr.y, br.x, br.y, bl.x, bl.y)
        val dstPts = floatArrayOf(0f, 0f, outW.toFloat(), 0f, outW.toFloat(), outH.toFloat(), 0f, outH.toFloat())
        val matrix = Matrix()
        matrix.setPolyToPoly(srcPts, 0, dstPts, 0, 4)

        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(src, matrix, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        return out
    }

    /** Splits a two-page book spread at [fraction] of its width (0.5 = middle). Returns left, right. */
    fun splitVertical(src: Bitmap, fraction: Float = 0.5f): Pair<Bitmap, Bitmap> {
        val cut = (src.width * fraction.coerceIn(0.1f, 0.9f)).roundToInt()
        val left = Bitmap.createBitmap(src, 0, 0, cut, src.height)
        val right = Bitmap.createBitmap(src, cut, 0, src.width - cut, src.height)
        return left to right
    }

    /**
     * Places the front and back of an ID card on one A4 page (300 dpi), each at real card size,
     * the way a photocopy of an ID card looks.
     */
    fun combineIdCard(front: Bitmap, back: Bitmap?): Bitmap {
        val pageW = 2480
        val pageH = 3508
        val page = Bitmap.createBitmap(pageW, pageH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(page)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        val cardW = 1011f * 1.25f // ID-1 card is 85.6 mm wide (~1011 px at 300 dpi); shown slightly larger
        val cards = listOfNotNull(front, back)
        val gap = 160f
        val heights = cards.map { cardW * it.height / it.width }
        var y = (pageH - (heights.sum() + gap * (cards.size - 1))) / 2f
        cards.forEachIndexed { i, card ->
            val h = heights[i]
            val x = (pageW - cardW) / 2f
            canvas.drawBitmap(card, null, android.graphics.RectF(x, y, x + cardW, y + h), paint)
            y += h + gap
        }
        return page
    }

    /** Draws a clean, typed page from text (used by "Edit text → make clean page"). */
    fun renderTextPage(text: String, widthPx: Int = 1654, heightPx: Int = 2339): Bitmap {
        val bmp = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        val margin = (widthPx * 0.08f).roundToInt()
        val paint = android.text.TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = widthPx / 42f
        }
        val layout = android.text.StaticLayout.Builder
            .obtain(text, 0, text.length, paint, widthPx - margin * 2)
            .setLineSpacing(0f, 1.25f)
            .build()
        canvas.save()
        canvas.translate(margin.toFloat(), margin.toFloat())
        canvas.clipRect(0, 0, widthPx - margin * 2, heightPx - margin * 2)
        layout.draw(canvas)
        canvas.restore()
        return bmp
    }

    /** Average colour of a small square around (x, y): used by the cleanup brush to paint "paper". */
    fun sampleColor(bmp: Bitmap, x: Int, y: Int, radius: Int = 12): Int {
        var r = 0L; var g = 0L; var b = 0L; var n = 0L
        val x0 = (x - radius).coerceIn(0, bmp.width - 1)
        val x1 = (x + radius).coerceIn(0, bmp.width - 1)
        val y0 = (y - radius).coerceIn(0, bmp.height - 1)
        val y1 = (y + radius).coerceIn(0, bmp.height - 1)
        for (yy in y0..y1 step 2) for (xx in x0..x1 step 2) {
            val c = bmp.getPixel(xx, yy)
            r += Color.red(c); g += Color.green(c); b += Color.blue(c); n++
        }
        if (n == 0L) return Color.WHITE
        return Color.rgb((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
    }
}
