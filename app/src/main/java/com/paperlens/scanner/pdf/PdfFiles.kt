package com.paperlens.scanner.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.PointF
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.paperlens.scanner.reader.Bijoy
import com.tom_roush.pdfbox.contentstream.PDFGraphicsStreamEngine
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingColor
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingColorN
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingColorSpace
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingDeviceCMYKColor
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingDeviceGrayColor
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingDeviceRGBColor
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.font.PDSimpleFont
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImage
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import com.tom_roush.pdfbox.util.Vector
import com.tom_roush.pdfbox.util.Matrix as PdfMatrix
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.StringWriter
import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Thrown when a PDF needs a password, or the given one is wrong. */
class PdfLockedException : Exception("This PDF is locked with a password.")

/** Draws pages one at a time, so the length of the PDF doesn't matter. */
class PdfPages(file: File) : Closeable {
    private val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = try {
        PdfRenderer(fd)
    } catch (e: SecurityException) {
        fd.close(); throw PdfLockedException()
    } catch (e: Exception) {
        fd.close(); throw e
    }
    private val lock = Mutex()
    private var closed = false
    val count: Int = renderer.pageCount
    private val sizes = arrayOfNulls<PointF>(count)

    /** Page size in points, as it is shown (after rotation). Null once closed. */
    suspend fun size(index: Int): PointF? = sizes[index] ?: withContext(Dispatchers.IO) {
        lock.withLock {
            if (closed) null else renderer.openPage(index).use { PointF(it.width.toFloat(), it.height.toFloat()) }.also { sizes[index] = it }
        }
    }

    suspend fun render(index: Int, width: Int): Bitmap? = withContext(Dispatchers.IO) {
        lock.withLock {
            if (closed || index !in 0 until count) return@withContext null
            renderer.openPage(index).use { page ->
                sizes[index] = PointF(page.width.toFloat(), page.height.toFloat())
                var w = width.coerceAtLeast(1)
                var h = (w.toLong() * page.height / page.width.coerceAtLeast(1)).toInt().coerceAtLeast(1)
                // Very long pages (receipts, web pages saved as PDF) would need too much memory.
                if (w.toLong() * h > MAX_PIXELS) { val s = kotlin.math.sqrt(MAX_PIXELS.toDouble() / (w.toDouble() * h)); w = max(1, (w * s).toInt()); h = max(1, (h * s).toInt()) }
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                    it.eraseColor(Color.WHITE)
                    page.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                }
            }
        }
    }

    override fun close() {
        // Called from the main thread, possibly while a page is being drawn; the drawing finishes first.
        Thread {
            kotlinx.coroutines.runBlocking { lock.withLock { if (!closed) { closed = true; renderer.close(); fd.close() } } }
        }.start()
    }

    private companion object { const val MAX_PIXELS = 12_000_000L }
}

object PdfFiles {
    fun load(context: Context, file: File, password: String = ""): PDDocument = try {
        val temp = File(context.cacheDir, "pdfbox").apply { mkdirs() }
        PDDocument.load(file, password, MemoryUsageSetting.setupMixed(24L * 1024 * 1024).setTempDir(temp))
    } catch (e: InvalidPasswordException) {
        throw PdfLockedException()
    }

    /** Makes an unlocked working copy for the viewer. */
    fun unlock(context: Context, file: File, password: String, out: File) {
        load(context, file, password).use { doc ->
            doc.isAllSecurityToBeRemoved = true
            out.parentFile?.mkdirs()
            doc.save(out)
        }
    }

    fun text(doc: PDDocument, page: Int): String =
        PDFTextStripper().apply { sortByPosition = true; startPage = page + 1; endPage = page + 1 }.getText(doc)
            .lines().joinToString("\n") { it.trimEnd() }.trim()

    /** Pages whose text contains [query], reported as they are found. */
    fun search(doc: PDDocument, query: String, isActive: () -> Boolean, onHit: (Int) -> Unit) {
        val q = query.trim().replace(Regex("\\s+"), " ")
        for (i in 0 until doc.numberOfPages) {
            if (!isActive()) return
            val t = runCatching { text(doc, i) }.getOrDefault("").replace(Regex("\\s+"), " ")
            if (t.contains(q, ignoreCase = true)) onHit(i)
        }
    }
}

/** Turns a position in the PDF's own coordinates into points from the top left of the page as it is shown. */
internal class PageSpace(page: PDPage) {
    private val box = page.cropBox
    val rotation = ((page.rotation % 360) + 360) % 360
    val w = if (rotation % 180 == 0) box.width else box.height
    val h = if (rotation % 180 == 0) box.height else box.width

    fun toShown(x: Float, y: Float): PointF = when (rotation) {
        90 -> PointF(y - box.lowerLeftY, x - box.lowerLeftX)
        180 -> PointF(box.upperRightX - x, y - box.lowerLeftY)
        270 -> PointF(box.upperRightY - y, box.upperRightX - x)
        else -> PointF(x - box.lowerLeftX, box.upperRightY - y)
    }

    /** Matrix that places an upright overlay (origin bottom left, [overlayH] tall) onto the page. */
    fun overlay(overlayH: Float): FloatArray {
        val s = h - overlayH
        return when (rotation) {
            90 -> floatArrayOf(0f, 1f, -1f, 0f, box.upperRightX - s, box.lowerLeftY)
            180 -> floatArrayOf(-1f, 0f, 0f, -1f, box.upperRightX, box.upperRightY - s)
            270 -> floatArrayOf(0f, -1f, 1f, 0f, box.lowerLeftX + s, box.upperRightY)
            else -> floatArrayOf(1f, 0f, 0f, 1f, box.lowerLeftX, box.lowerLeftY + s)
        }
    }
}

/** Reads the words of one page with position, size, font and colour. */
internal class PdfWords : PDFTextStripper() {
    private val colors = IdentityHashMap<TextPosition, Int>()
    private val out = ArrayList<PdfWord>()
    /** Letters the file doesn't explain; many of them mean its text can't be trusted. */
    var unknown = 0
        private set

    init {
        addOperator(SetNonStrokingColor()); addOperator(SetNonStrokingColorN()); addOperator(SetNonStrokingColorSpace())
        addOperator(SetNonStrokingDeviceGrayColor()); addOperator(SetNonStrokingDeviceRGBColor()); addOperator(SetNonStrokingDeviceCMYKColor())
        sortByPosition = false
    }

    fun read(doc: PDDocument, page: Int): List<PdfWord> {
        out.clear(); colors.clear(); unknown = 0
        startPage = page + 1; endPage = page + 1
        writeText(doc, StringWriter())
        return out.toList()
    }

    /** PdfBox leaves out letters that the file doesn't explain. They are kept here as U+FFFD, so nothing disappears unnoticed. */
    override fun showGlyph(m: PdfMatrix, font: PDFont, code: Int, unicode: String?, displacement: Vector) {
        super.showGlyph(m, font, code, unicode, displacement)
        if (font is PDSimpleFont || font.toUnicode(code) != null) return
        runCatching {
            val text = graphicsState.textState
            val move = PdfMatrix.getTranslateInstance(displacement.x * text.fontSize * text.horizontalScaling / 100f, 0f)
                .multiply(textMatrix).multiply(graphicsState.currentTransformationMatrix)
            val box = currentPage.cropBox
            val at = if (box.lowerLeftX == 0f && box.lowerLeftY == 0f) m else PdfMatrix.getTranslateInstance(-box.lowerLeftX, -box.lowerLeftY).let { m.multiply(it) }
            processTextPosition(
                TextPosition(
                    currentPage.rotation, box.width, box.height, at, move.translateX - box.lowerLeftX, move.translateY - box.lowerLeftY,
                    m.scalingFactorY * 0.6f, move.translateX - m.translateX, m.scalingFactorX * 0.25f,
                    "\uFFFD", intArrayOf(code), font, text.fontSize, (text.fontSize * textMatrix.scalingFactorX).toInt(),
                ),
            )
        }
    }

    override fun processTextPosition(text: TextPosition) {
        colors[text] = runCatching { graphicsState.nonStrokingColor.toRGB() and 0xFFFFFF }.getOrDefault(0)
        super.processTextPosition(text)
    }

    override fun writeString(text: String, positions: MutableList<TextPosition>) {
        var from = 0
        fun key(p: TextPosition) = Triple(p.font?.name, p.yScale, colors[p] ?: 0)
        while (from < positions.size) {
            var to = from + 1
            while (to < positions.size && key(positions[to]) == key(positions[from])) to++
            val part = positions.subList(from, to)
            val raw = (if (from == 0 && to == positions.size) text else part.joinToString("") { it.unicode ?: "" }).map { symbols[it] ?: it }.joinToString("")
            unknown += raw.count { it == '\uFFFD' || it in '\uE000'..'\uF8FF' }
            val first = part.first(); val last = part.last()
            val name = (first.font?.name ?: "").substringAfter('+')
            val d = first.font?.fontDescriptor
            val t = (if (Bijoy.isBijoyFont(name)) Bijoy.toUnicode(raw) else raw).filter { it >= ' ' }.trim()
            if (t.isNotBlank()) out += PdfWord(
                t, first.x, first.y, last.x + last.width - first.x, abs(first.yScale).coerceIn(1f, 400f),
                bold = name.contains("Bold", true) || name.contains("Black") || (d?.isForceBold ?: false) || (d?.fontWeight ?: 0f) >= 600f,
                italic = name.contains("Italic", true) || name.contains("Oblique", true) || (d?.isItalic ?: false),
                // "1." and the text after its tab arrive together, but there is a gap between them on the page.
                font = name, color = colors[first] ?: 0, glued = from > 0 && !raw[0].isWhitespace() && positions[from - 1].let { first.x - it.x - it.width } < abs(first.yScale) * 0.15f && !positions[from - 1].unicode.isNullOrBlank(),
            )
            from = to
        }
    }
}

/** Bullets and ticks from the Symbol and Wingdings fonts. */
private val symbols = mapOf('\uF0B7' to '•', '\uF0A7' to '▪', '\uF0A8' to '▫', '\uF06F' to '○', '\uF0D8' to '➢', '\uF0FC' to '✓', '\uF076' to '❖', '\uF02D' to '-', '\uF020' to ' ')

/** Finds table lines and pictures on a page. */
internal class PdfDrawings(page: PDPage, private val onImage: (PDImage, Float, Float, Float, Float) -> Unit) : PDFGraphicsStreamEngine(page) {
    private val space = PageSpace(page)
    val rules = ArrayList<PdfRule>()
    private val subs = ArrayList<ArrayList<PointF>>()
    private var curved = false
    /** Small shapes and pictures. Many of them usually are letters that were drawn instead of written. */
    var small = 0
        private set

    fun run() = processPage(page)

    private fun add(x: Float, y: Float, start: Boolean) {
        val p = space.toShown(x, y)
        if (start || subs.isEmpty()) subs += arrayListOf(p) else subs.last() += p
    }

    override fun appendRectangle(p0: PointF, p1: PointF, p2: PointF, p3: PointF) {
        add(p0.x, p0.y, true); add(p1.x, p1.y, false); add(p2.x, p2.y, false); add(p3.x, p3.y, false); add(p0.x, p0.y, false)
    }
    override fun moveTo(x: Float, y: Float) = add(x, y, true)
    override fun lineTo(x: Float, y: Float) = add(x, y, false)
    override fun curveTo(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) { curved = true; add(x3, y3, false) }
    override fun getCurrentPoint(): PointF = PointF(0f, 0f)
    override fun closePath() { subs.lastOrNull()?.let { if (it.size > 2) it += it[0] } }
    override fun endPath() { subs.clear(); curved = false }
    override fun clip(windingRule: Path.FillType) {}
    override fun shadingFill(shadingName: COSName) {}

    override fun strokePath() {
        if (!curved) for (s in subs) for (i in 1 until s.size) {
            val a = s[i - 1]; val b = s[i]
            if (abs(a.y - b.y) < 1f && abs(a.x - b.x) > 2f) rules += PdfRule(min(a.x, b.x), a.y, max(a.x, b.x), a.y)
            else if (abs(a.x - b.x) < 1f && abs(a.y - b.y) > 2f) rules += PdfRule(a.x, min(a.y, b.y), a.x, max(a.y, b.y))
        }
        endPath()
    }

    override fun fillPath(windingRule: Path.FillType) {
        if (curved && subs.isNotEmpty()) {
            val all = subs.flatten()
            if (all.maxOf { it.y } - all.minOf { it.y } < 40f && all.maxOf { it.x } - all.minOf { it.x } < 600f) small += subs.size
        }
        // Word draws table borders as very thin filled boxes.
        if (!curved) for (s in subs) {
            val l = s.minOf { it.x }; val r = s.maxOf { it.x }; val t = s.minOf { it.y }; val b = s.maxOf { it.y }
            if (b - t < 3f && r - l > 3f) rules += PdfRule(l, (t + b) / 2, r, (t + b) / 2)
            else if (r - l < 3f && b - t > 3f) rules += PdfRule((l + r) / 2, t, (l + r) / 2, b)
        }
        endPath()
    }

    override fun fillAndStrokePath(windingRule: Path.FillType) = strokePath()

    override fun drawImage(image: PDImage) {
        val m = graphicsState.currentTransformationMatrix
        val pts = listOf(0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f).map { (x, y) -> m.transformPoint(x, y).let { space.toShown(it.x, it.y) } }
        val l = pts.minOf { it.x }; val t = pts.minOf { it.y }
        if (pts.maxOf { it.y } - t < 40f) small++
        onImage(image, l, t, pts.maxOf { it.x } - l, pts.maxOf { it.y } - t)
    }
}
