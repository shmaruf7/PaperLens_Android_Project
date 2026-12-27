package com.paperlens.scanner.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import com.paperlens.scanner.imaging.ImageUtils
import com.tom_roush.pdfbox.multipdf.LayerUtility
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.util.Matrix
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Something added on top of a PDF page. Positions are in points from the top left of the page as it is shown. */
sealed class PdfMark {
    data class Stroke(val points: List<PointF>, val color: Int, val width: Float, val highlight: Boolean) : PdfMark()
    data class Text(val x: Float, val baseline: Float, val text: String, val size: Float, val color: Int, val bold: Boolean = false, val italic: Boolean = false, val serif: Boolean = false, /** 0 = no limit */ val maxWidth: Float = 0f) : PdfMark()
    data class Cover(val rect: RectF, val color: Int) : PdfMark()
    data class Signature(val rect: RectF, val strokes: List<List<PointF>>, val color: Int) : PdfMark()
    data class Picture(val rect: RectF, val bitmap: Bitmap) : PdfMark()

    /** The same drawing code is used for the screen and for the saved file, so both look alike. */
    fun draw(c: Canvas) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        when (this) {
            is Stroke -> {
                if (points.isEmpty()) return
                p.style = Paint.Style.STROKE; p.color = color; p.strokeWidth = width
                p.strokeCap = if (highlight) Paint.Cap.BUTT else Paint.Cap.ROUND; p.strokeJoin = Paint.Join.ROUND
                val path = Path().apply {
                    moveTo(points[0].x, points[0].y); points.drop(1).forEach { lineTo(it.x, it.y) }
                    if (points.size == 1) lineTo(points[0].x + 0.1f, points[0].y)
                }
                c.drawPath(path, p)
            }
            is Text -> {
                p.color = color
                p.typeface = Typeface.create(if (serif) Typeface.SERIF else Typeface.SANS_SERIF, (if (bold) Typeface.BOLD else 0) or (if (italic) Typeface.ITALIC else 0))
                p.textSize = size
                val lines = text.split('\n')
                val widest = lines.maxOf { p.measureText(it) }
                if (maxWidth > 0 && widest > maxWidth) p.textScaleX = max(0.5f, maxWidth / widest)
                lines.forEachIndexed { i, line -> c.drawText(line, x, baseline + i * size * 1.25f, p) }
            }
            is Cover -> { p.color = color; c.drawRect(rect, p) }
            is Signature -> {
                p.style = Paint.Style.STROKE; p.color = color; p.strokeWidth = max(0.8f, rect.width() * 0.012f); p.strokeCap = Paint.Cap.ROUND; p.strokeJoin = Paint.Join.ROUND
                strokes.forEach { s ->
                    if (s.isEmpty()) return@forEach
                    val path = Path().apply {
                        moveTo(rect.left + s[0].x * rect.width(), rect.top + s[0].y * rect.height())
                        s.drop(1).forEach { lineTo(rect.left + it.x * rect.width(), rect.top + it.y * rect.height()) }
                    }
                    c.drawPath(path, p)
                }
            }
            is Picture -> c.drawBitmap(bitmap, null, rect, p)
        }
    }
}

/** One page of the result when pages are arranged. */
data class PageRef(
    /** null = the PDF being edited */
    val source: File? = null,
    val index: Int = 0,
    /** Extra clockwise rotation in degrees. */
    val turn: Int = 0,
    val blank: Boolean = false,
    /** A photo that becomes a page. */
    val photo: File? = null,
    val key: Long = nextKey(),
) {
    private companion object { var last = 0L; @Synchronized fun nextKey() = ++last }
}

/** A line of text that can be tapped to change it. */
class PdfTextLine(val rect: RectF, val baseline: Float, val text: String, val size: Float, val color: Int, val bold: Boolean, val italic: Boolean, val serif: Boolean)

/** Changes PDFs without turning them into pictures: text stays text, and untouched pages stay exactly as they were. */
class PdfEditor(private val context: Context) {

    private fun openForEdit(file: File): PDDocument {
        val doc = PdfFiles.load(context, file)
        if (!doc.currentAccessPermission.canModify()) { doc.close(); throw IllegalStateException("The owner of this PDF doesn't allow changes to it.") }
        doc.isAllSecurityToBeRemoved = true
        return doc
    }

    suspend fun textLines(file: File, page: Int): List<PdfTextLine> = withContext(Dispatchers.IO) {
        PdfFiles.load(context, file).use { doc ->
            PdfLayout.lines(PdfWords().read(doc, page)).flatMap { line ->
                // Cells of a table row are separate pieces.
                val parts = ArrayList<MutableList<PdfWord>>()
                line.words.forEachIndexed { i, w -> if (i == 0 || PdfLayout.gapBefore(line.words, i)) parts += mutableListOf(w) else parts.last() += w }
                parts.map { ws ->
                    val f = ws[0]; val size = ws.maxOf { it.size }
                    PdfTextLine(
                        RectF(ws.minOf { it.x } - 1f, f.y - size * 0.95f, ws.maxOf { it.right } + 1f, f.y + size * 0.28f), f.y,
                        PdfLayout.Line(ws).text, size, Color.BLACK or f.color, f.bold, f.italic,
                        listOf("Times", "Serif", "Georgia", "Cambria", "Garamond", "Roman").any { f.font.contains(it, true) } && !f.font.contains("Sans", true),
                    )
                }
            }
        }
    }

    /**
     * Draws [marks] (page index → marks) onto the PDF.
     * @param erase turns pages that have covers into pictures, so the covered text is really gone from the file
     */
    suspend fun applyMarks(file: File, marks: Map<Int, List<PdfMark>>, erase: Boolean, out: File) = withContext(Dispatchers.IO) {
        val overlay = File(context.cacheDir, "overlay.pdf")
        val closers = ArrayList<Closeable>()
        try {
            openForEdit(file).use { doc ->
                val used = marks.filter { it.value.isNotEmpty() && it.key < doc.numberOfPages }.toSortedMap()
                // Android writes the overlay, because it shapes Bangla correctly; PdfBox alone would not.
                val pdf = PdfDocument()
                used.entries.forEachIndexed { n, (index, list) ->
                    val s = PageSpace(doc.getPage(index))
                    val page = pdf.startPage(PdfDocument.PageInfo.Builder(ceil(s.w).toInt(), ceil(s.h).toInt(), n + 1).create())
                    list.forEach { it.draw(page.canvas) }
                    pdf.finishPage(page)
                }
                overlay.outputStream().use { pdf.writeTo(it) }
                pdf.close()
                val over = PDDocument.load(overlay).also { closers += it }
                val layers = LayerUtility(doc)
                used.keys.forEachIndexed { n, index ->
                    val page = doc.getPage(index)
                    val form = layers.importPageAsForm(over, n)
                    val m = PageSpace(page).overlay(over.getPage(n).mediaBox.height)
                    PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
                        cs.transform(Matrix(m[0], m[1], m[2], m[3], m[4], m[5]))
                        cs.drawForm(form)
                    }
                }
                doc.save(out)
            }
            val covered = if (erase) marks.filter { e -> e.value.any { it is PdfMark.Cover } }.keys else emptySet()
            if (covered.isNotEmpty()) flatten(out, covered)
        } finally {
            closers.forEach { runCatching { it.close() } }
            overlay.delete()
        }
    }

    /** Replaces pages by pictures of themselves at 200 dpi. */
    private suspend fun flatten(file: File, indexes: Set<Int>) {
        val tmp = File(file.path + ".flat")
        val pages = PdfPages(file)
        try {
            PdfFiles.load(context, file).use { doc ->
                for (i in indexes) {
                    val old = doc.getPage(i)
                    val s = PageSpace(old)
                    val bmp = pages.render(i, (s.w * 200 / 72).toInt().coerceIn(600, 3000)) ?: throw IllegalStateException("Page ${i + 1} couldn't be drawn")
                    val fresh = PDPage(PDRectangle(s.w, s.h))
                    val image = JPEGFactory.createFromStream(doc, ByteArrayInputStream(ImageUtils.jpegBytes(bmp, 88)))
                    bmp.recycle()
                    PDPageContentStream(doc, fresh).use { it.drawImage(image, 0f, 0f, s.w, s.h) }
                    doc.pages.insertAfter(fresh, old)
                    doc.pages.remove(old)
                }
                // Loading and saving again leaves out everything that no page uses any more.
                doc.save(tmp)
            }
        } finally { pages.close() }
        tmp.copyTo(file, overwrite = true); tmp.delete()
    }

    /** Builds a PDF from [refs]: reorder, rotate, delete, insert other PDFs, blank pages and photos. */
    suspend fun arrange(file: File, refs: List<PageRef>, out: File) = withContext(Dispatchers.IO) {
        require(refs.isNotEmpty()) { "A PDF needs at least one page." }
        val others = HashMap<File, PDDocument>()
        try {
            openForEdit(file).use { doc ->
                val own = doc.pages.toList()
                own.forEach { p ->
                    // Pages can inherit these from their group; that link breaks when they move.
                    p.resources = p.resources; p.mediaBox = p.mediaBox; p.cropBox = p.cropBox; p.rotation = p.rotation
                }
                own.forEach { doc.pages.remove(it) }
                val used = HashSet<Int>()
                var last = own.firstOrNull()?.let { PageSpace(it).let { s -> PDRectangle(s.w, s.h) } } ?: PDRectangle.A4
                for (r in refs) {
                    val page: PDPage = when {
                        r.blank -> PDPage(last).also { doc.addPage(it) }
                        r.photo != null -> photoPage(doc, r.photo) ?: continue
                        r.source != null -> doc.importPage(others.getOrPut(r.source) { PdfFiles.load(context, r.source) }.getPage(r.index))
                        used.add(r.index) -> own[r.index].also { doc.addPage(it) }
                        else -> doc.importPage(own[r.index]) // the same page a second time
                    }
                    if (r.turn != 0) page.rotation = ((page.rotation + r.turn) % 360 + 360) % 360
                    val s = PageSpace(page); last = PDRectangle(s.w, s.h)
                }
                doc.save(out)
            }
        } finally {
            others.values.forEach { runCatching { it.close() } }
        }
    }

    private fun photoPage(doc: PDDocument, photo: File): PDPage? {
        val bmp = ImageUtils.decodeFile(photo, 2400) ?: return null
        val a4 = if (bmp.width > bmp.height) PDRectangle(842f, 595f) else PDRectangle(595f, 842f)
        val s = min(a4.width / bmp.width, a4.height / bmp.height)
        val w = bmp.width * s; val h = bmp.height * s
        val image = JPEGFactory.createFromStream(doc, ByteArrayInputStream(ImageUtils.jpegBytes(bmp, 88)))
        bmp.recycle()
        val page = PDPage(a4)
        doc.addPage(page)
        PDPageContentStream(doc, page).use { it.drawImage(image, (a4.width - w) / 2, (a4.height - h) / 2, w, h) }
        return page
    }
}
