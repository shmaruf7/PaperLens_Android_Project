package com.paperlens.scanner.pdf

import android.content.Context
import android.graphics.Bitmap
import com.paperlens.scanner.data.OcrLanguage
import com.paperlens.scanner.imaging.ImageUtils
import com.paperlens.scanner.ocr.OcrEngine
import com.tom_roush.pdfbox.pdmodel.PDDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.IdentityHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

enum class WordMode(val label: String, val hint: String) {
    AUTO("Automatic", "Uses the PDF's own text. Scanned pages and Bangla lines are read with text recognition."),
    OCR("Read every page again", "Use this if the automatic result has wrong letters. Slower, and loses bold and colours."),
}

/** What happened during a conversion, for an honest message to the user. */
class WordResult(val pages: Int, val ocrPages: Int, val banglaLines: Int, val emptyPages: Int)

/** Converts a PDF into an editable Word file: paragraphs, ruled tables and pictures. One page is in memory at a time. */
class PdfToWord(private val context: Context, private val ocr: OcrEngine) {

    suspend fun convert(pdf: File, out: File, mode: WordMode, language: OcrLanguage, order: List<Int>? = null, onPage: (Int, Int) -> Unit): WordResult =
        withContext(Dispatchers.IO) {
            out.parentFile?.mkdirs()
            val pages = PdfPages(pdf)
            val body = File(context.cacheDir, "word_body.xml")
            try {
                PdfFiles.load(context, pdf).use { doc ->
                    if (!doc.currentAccessPermission.canExtractContent() && mode == WordMode.AUTO)
                        throw IllegalStateException("The owner of this PDF doesn't allow copying its text.")
                    ZipOutputStream(out.outputStream().buffered()).use { zip ->
                        val w = DocxBuilder(zip, body)
                        var ocrPages = 0; var bangla = 0; var empty = 0
                        val wanted = order ?: List(doc.numberOfPages) { it }
                        wanted.forEachIndexed { n, i ->
                            coroutineContext.ensureActive()
                            onPage(n, wanted.size)
                            val r = page(doc, pages, i, mode, language, w)
                            if (r.ocr) ocrPages++
                            bangla += r.bangla
                            if (r.empty) empty++
                        }
                        w.finish()
                        WordResult(wanted.size, ocrPages, bangla, empty)
                    }
                }
            } catch (e: Throwable) {
                out.delete(); throw e
            } finally {
                body.delete(); pages.close()
            }
        }

    private class PageResult(val ocr: Boolean, val bangla: Int, val empty: Boolean)

    private suspend fun page(doc: PDDocument, pages: PdfPages, index: Int, mode: WordMode, language: OcrLanguage, w: DocxBuilder): PageResult {
        val page = doc.getPage(index)
        val space = PageSpace(page)
        val reader = PdfWords()
        var words = if (mode == WordMode.OCR) emptyList() else runCatching { reader.read(doc, index) }.getOrDefault(emptyList())

        val pictures = ArrayList<PdfPicture>()
        val drawings = PdfDrawings(page) { image, x, y, pw, ph ->
            // Skip tiny decorations, and full-page scans whose text is already there.
            if (pw < 8 || ph < 8 || image.isStencil || pictures.size >= 60) return@PdfDrawings
            if (pw * ph > space.w * space.h * 0.7f) return@PdfDrawings
            runCatching { w.picture(image) }.getOrNull()?.let { pictures += PdfPicture(x, y, pw, ph, it) }
        }
        runCatching { drawings.run() }

        val letters = words.sumOf { it.text.length }
        var usedOcr = false
        var bangla = 0
        val banglaText = words.any { unsure(it) }
        if (mode == WordMode.OCR || letters < 8 || reader.unknown * 2 > letters) {
            val read = recognise(pages, index, space, language)
            if (read.isNotEmpty() || mode == WordMode.OCR) { words = read; usedOcr = true }
        } else if (banglaText || drawings.small >= 6) {
            // PDFs store the shapes of Bangla letters, not the letters, so joined letters come out wrong.
            // Those lines are read from the picture of the page; everything else keeps the exact text.
            val read = recognise(pages, index, space, OcrLanguage.entries.first { it.tessCode?.contains("ben") == true }, keepBangla = banglaText)
            val result = ArrayList<PdfWord>()
            for (line in PdfLayout.lines(words)) {
                val from = result.size
                if (line.words.any { unsure(it) }) {
                    for (group in groups(line.words)) {
                        val l = group.first().x - 2; val r = group.maxOf { it.right } + 2
                        val model = group.first()
                        if (group.none { unsure(it) }) { result += group; continue }
                        var hits = read.filter { it.midX in l..r && abs(it.midY - model.midY) < model.size * 0.55f }.sortedBy { it.x }
                        // The PDF's own letters are jumbled but mostly the right ones, so they show when the reading went wrong.
                        val own = group.joinToString("") { it.text }
                        var score = likeness(own, hits)
                        if (score < 0.8f) for (lang in listOf(OcrLanguage.BANGLA, OcrLanguage.BANGLA_ENGLISH)) {
                            val again = recogniseLine(pages, index, space, l, r, model, lang)
                            val s = likeness(own, again)
                            if (s > score + 0.02f) { hits = again; score = s }
                        }
                        if (hits.isEmpty()) result += group
                        else { hits.forEach { h -> result += h.copy(y = model.y, size = model.size, bold = model.bold, italic = model.italic, color = model.color, font = model.font) }; bangla++ }
                    }
                } else result += line.words
                if (from == result.size) result += line.words
            }
            words = addDrawn(result, read, pictures)
        }
        words = words.mapNotNull { w -> if ('\uFFFD' !in w.text) w else w.text.replace("\uFFFD", "").takeIf { it.isNotBlank() }?.let { w.copy(text = it) } }
        val blocks = PdfLayout.build(words, drawings.rules, pictures, space.w)
        // A page that is only a picture still has to appear in the result.
        if (blocks.isEmpty()) {
            pages.render(index, 1240)?.let { bmp ->
                if (!isBlank(bmp)) w.page(listOf(PdfLayout.Picture(PdfPicture(36f, 36f, space.w - 72f, space.h - 72f, w.picture(bmp)))), space.w, space.h)
                else w.page(emptyList(), space.w, space.h)
                bmp.recycle()
            }
            return PageResult(usedOcr, 0, true)
        }
        w.page(blocks, space.w, space.h)
        return PageResult(usedOcr, bangla, false)
    }

    /**
     * Adds text that the page shows but the PDF doesn't contain as text, because its letters were drawn as shapes.
     * Word does that with fonts that may not be embedded, which many older Bangla fonts are.
     */
    private fun addDrawn(words: List<PdfWord>, read: List<PdfWord>, pictures: List<PdfPicture>): List<PdfWord> {
        fun letters(l: List<PdfWord>) = l.sumOf { w -> w.text.count { it.isLetterOrDigit() } }
        val extra = read.filter { r ->
            words.none { r.midX > it.x - 2 && r.midX < it.right + 2 && abs(r.midY - it.midY) < max(r.size, it.size) * 0.7f } &&
                pictures.none { r.midX > it.x && r.midX < it.x + it.w && r.midY > it.y && r.midY < it.y + it.h }
        }
        val lines = PdfLayout.lines(words).map { it.words.toList() }.toMutableList()
        for (line in PdfLayout.lines(extra)) {
            if (letters(line.words) < 3) continue // specks and lines are often misread as single letters
            val y = line.words[0].midY; val size = line.words[0].size
            val at = lines.indexOfFirst { abs(it[0].midY - y) < size * 0.5f && it.last().right > line.left - size * 8 && it.first().x < line.right + size * 8 }
            if (at >= 0) {
                if (letters(line.words) <= letters(lines[at])) continue
                val l = minOf(line.left, lines[at].first().x) - 2; val r = max(line.right, lines[at].last().right) + 2
                lines[at] = read.filter { it.midX in l..r && abs(it.midY - y) < size * 0.5f }.sortedBy { it.x }
            } else {
                val before = lines.indexOfFirst { it[0].midY > y }
                if (before < 0) lines += line.words else lines.add(before, line.words)
            }
        }
        return lines.flatten()
    }

    /** Splits a line at wide gaps, so a table row isn't mixed up. */
    private fun groups(words: List<PdfWord>): List<List<PdfWord>> {
        val out = ArrayList<MutableList<PdfWord>>()
        words.forEachIndexed { i, w -> if (i == 0 || PdfLayout.gapBefore(words, i)) out += mutableListOf(w) else out.last() += w }
        return out
    }

    /** Bangla, or letters the PDF doesn't explain (older Bangla fonts). */
    private fun unsure(w: PdfWord) = '\uFFFD' in w.text ||
        // Bijoy fonts keep every typed letter, so their text is exact after conversion.
        (isBangla(w.text) && !com.paperlens.scanner.reader.Bijoy.isBijoyFont(w.font))

    private fun isBangla(s: String) = s.any { it in '\u0980'..'\u09FF' }

    /** How many letters two readings share, 0..1. Order doesn't count, because PDFs store Bangla vowel signs out of order. */
    private fun likeness(own: String, hits: List<PdfWord>): Float {
        val a = own.filter { !it.isWhitespace() }; val b = hits.joinToString("") { it.text }.filter { !it.isWhitespace() }
        if (b.isEmpty()) return 0f
        val left = HashMap<Char, Int>()
        a.forEach { left[it] = (left[it] ?: 0) + 1 }
        var same = 0
        b.forEach { c -> val n = left[c] ?: 0; if (n > 0) { same++; left[c] = n - 1 } }
        // Every unexplained letter may stand for any one letter.
        same = minOf(b.length, same + (left['\uFFFD'] ?: 0))
        return same.toFloat() / max(a.length, b.length)
    }

    /** Reads one line again, enlarged and on its own. */
    private suspend fun recogniseLine(pages: PdfPages, index: Int, space: PageSpace, l: Float, r: Float, model: PdfWord, language: OcrLanguage): List<PdfWord> {
        val full = pages.render(index, 2800) ?: return emptyList()
        val s = full.width / space.w
        val pad = model.size * 0.5f
        val x = ((l - pad) * s).toInt().coerceIn(0, full.width - 2); val y = ((model.y - model.size * 1.15f) * s).toInt().coerceIn(0, full.height - 2)
        val cut = Bitmap.createBitmap(full, x, y, ((r - l + 2 * pad) * s).toInt().coerceIn(1, full.width - x), (model.size * 1.65f * s).toInt().coerceIn(1, full.height - y))
        if (cut !== full) full.recycle()
        // White space around the line helps the recognition.
        val m = (model.size * s).toInt()
        val framed = Bitmap.createBitmap(cut.width + 2 * m, cut.height + 2 * m, Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(framed).apply { drawColor(android.graphics.Color.WHITE); drawBitmap(cut, m.toFloat(), m.toFloat(), null) }
        cut.recycle()
        return try {
            ocr.recognize(framed, language, keepBangla = true).words.map { PdfWord(it.text, (it.left - m + x) / s, model.y, (it.right - it.left) / s, model.size) }.sortedBy { it.x }
        } finally { framed.recycle() }
    }

    private fun isBlank(b: Bitmap): Boolean {
        for (y in 0 until b.height step 12) for (x in 0 until b.width step 12) {
            val p = b.getPixel(x, y)
            if ((p shr 8 and 0xFF) < 200) return false
        }
        return true
    }

    private suspend fun recognise(pages: PdfPages, index: Int, space: PageSpace, language: OcrLanguage, keepBangla: Boolean = false): List<PdfWord> {
        // About 230 dpi on A4, which is what the recognition models like best.
        val bmp = pages.render(index, if (space.w > space.h) 2200 else (2200 * space.w / space.h).toInt().coerceIn(600, 2200)) ?: return emptyList()
        try {
            val s = space.w / bmp.width
            val found = ocr.recognize(bmp, language, keepBangla).words
            if (found.isEmpty()) return emptyList()
            // Word boxes hug the letters; a line's typical height gives a steadier font size.
            val raw = found.map { PdfWord(it.text, it.left * s, it.bottom * s, (it.right - it.left) * s, (it.bottom - it.top) * s) }
            val lines = PdfLayout.lines(raw).map { line ->
                val h = line.words.map { it.size }.sorted()[line.words.size / 2]
                val base = line.words.map { it.y }.sorted()[line.words.size / 2]
                // Latin word boxes leave out most of the font's height, Bangla ones hardly any.
                val size = h * if (isBangla(line.text)) 0.95f else 1.3f
                Triple(line, size, base - h * 0.12f)
            }
            // Boxes vary from line to line; lines of nearly the usual size are the usual size.
            val usual = lines.map { it.second }.sorted()[lines.size / 2]
            return lines.flatMap { (line, size, base) ->
                val fit = if (size in usual * 0.75f..usual * 1.3f) usual else size
                val half = ((fit * 2).roundToInt() / 2f).coerceIn(6f, 60f)
                line.words.map { it.copy(size = half, y = base) }
            }
        } finally {
            bmp.recycle()
        }
    }
}

/** Writes the parts of a .docx file while pages are being converted. */
private class DocxBuilder(private val zip: ZipOutputStream, private val bodyFile: File) {
    private val body = bodyFile.bufferedWriter()
    private val rels = StringBuilder()
    private val known = IdentityHashMap<Any, Int>()
    private var images = 0
    private var drawings = 0
    private var firstPage = true
    private var size: Pair<Int, Int>? = null
    private var margin = 1134

    private fun tw(pt: Float) = (pt * 20).roundToInt()

    fun picture(image: com.tom_roush.pdfbox.pdmodel.graphics.image.PDImage): Int? {
        known[image.cosObject]?.let { return it }
        val bmp = image.image ?: return null
        return picture(bmp).also { known[image.cosObject] = it; bmp.recycle() }
    }

    fun picture(source: Bitmap): Int {
        val longest = max(source.width, source.height)
        val bmp = if (longest > 1800) Bitmap.createScaledBitmap(source, max(1, source.width * 1800 / longest), max(1, source.height * 1800 / longest), true) else source
        val n = ++images
        val png = bmp.hasAlpha() && hasClear(bmp)
        val data = if (png) ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray() else ImageUtils.jpegBytes(bmp, 88)
        if (bmp !== source) bmp.recycle()
        val name = "image$n.${if (png) "png" else "jpg"}"
        put("word/media/$name", data)
        rels.append("<Relationship Id=\"img$n\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"media/$name\"/>")
        return n
    }

    private fun hasClear(b: Bitmap): Boolean {
        for (y in 0 until b.height step max(1, b.height / 40)) for (x in 0 until b.width step max(1, b.width / 40)) if (b.getPixel(x, y) ushr 24 < 250) return true
        return false
    }

    private fun put(name: String, data: ByteArray) { zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry() }

    private fun section(type: Boolean) = size!!.let { (w, h) ->
        "<w:sectPr>${if (type) "<w:type w:val=\"nextPage\"/>" else ""}<w:pgSz w:w=\"$w\" w:h=\"$h\"${if (w > h) " w:orient=\"landscape\"" else ""}/>" +
            "<w:pgMar w:top=\"720\" w:right=\"${minOf(margin, 1134)}\" w:bottom=\"500\" w:left=\"$margin\" w:header=\"300\" w:footer=\"300\" w:gutter=\"0\"/></w:sectPr>"
    }

    fun page(blocks: List<PdfLayout.Block>, w: Float, h: Float) {
        // Word refuses pages larger than 22 inches.
        val next = tw(w).coerceIn(1440, 31680) to tw(h).coerceIn(1440, 31680)
        var breakBefore = !firstPage
        if (size != null && size != next) {
            body.write("<w:p><w:pPr>${section(true)}</w:pPr></w:p>")
            breakBefore = false
        }
        val left = blocks.minOfOrNull { b -> when (b) { is PdfLayout.Para -> b.words.minOf { it.x } - 0f; is PdfLayout.Table -> b.left + 5f; is PdfLayout.Picture -> b.pic.x } } ?: 57f
        if (size != next) margin = tw(left).coerceIn(400, 1800)
        size = next
        firstPage = false
        if (breakBefore && blocks.firstOrNull() !is PdfLayout.Para) {
            body.write("<w:p><w:pPr><w:pageBreakBefore/><w:spacing w:before=\"0\" w:after=\"0\" w:line=\"20\" w:lineRule=\"exact\"/></w:pPr></w:p>")
            breakBefore = false
        }
        var bottom = Float.NaN
        blocks.forEachIndexed { i, b ->
            when (b) {
                is PdfLayout.Para -> {
                    val gap = if (bottom.isNaN() || b.top < bottom) 0f else b.top - bottom
                    paragraph(b, gap.coerceAtMost(200f), breakBefore && i == 0)
                    bottom = b.bottom
                }
                is PdfLayout.Table -> { table(b); bottom = b.bottom }
                is PdfLayout.Picture -> {
                    val room = (next.first - margin - 600) / 20f
                    val s = minOf(1f, room / b.pic.w, (next.second / 20f - 90f) / b.pic.h)
                    val pw = b.pic.w * s
                    val centred = abs((b.pic.x + b.pic.w / 2) - w / 2) < w * 0.04f && b.pic.w < w * 0.8f
                    body.write("<w:p><w:pPr><w:spacing w:before=\"60\" w:after=\"60\"/>${if (centred) "<w:jc w:val=\"center\"/>" else ""}</w:pPr>${drawing(b.pic.id, pw, b.pic.h * s)}</w:p>")
                    bottom = b.pic.y + b.pic.h
                }
            }
        }
    }

    private fun paragraph(p: PdfLayout.Para, gap: Float, pageBreak: Boolean) {
        val pr = StringBuilder()
        if (pageBreak) pr.append("<w:pageBreakBefore/>")
        if (p.tabs.isNotEmpty()) pr.append("<w:tabs>").append(p.tabs.joinToString("") { "<w:tab w:val=\"left\" w:pos=\"${tw(it).coerceIn(1, 31000)}\"/>" }).append("</w:tabs>")
        // The font's own line height is a bit larger than the letters, so a little less space is needed.
        pr.append("<w:spacing w:before=\"${tw((gap - p.size * 0.1f).coerceAtLeast(0f))}\" w:after=\"0\"/>")
        if (p.indent > 3f) pr.append("<w:ind w:left=\"${tw(p.indent)}\"/>")
        if (p.align != "left") pr.append("<w:jc w:val=\"${p.align}\"/>")
        body.write("<w:p><w:pPr>$pr</w:pPr>")
        var i = 0
        while (i < p.words.size) {
            val first = p.words[i]
            val sb = StringBuilder()
            fun look(w: PdfWord) = listOf(w.bold, w.italic, w.color, (w.size * 2).roundToInt(), family(w.font), isBangla(w.text))
            while (i < p.words.size && look(p.words[i]) == look(first)) {
                if (i > 0 && !p.words[i].glued) sb.append(if (PdfLayout.gapBefore(p.words, i)) '\t' else ' ')
                sb.append(p.words[i].text); i++
            }
            run(sb.toString(), first)
        }
        body.write("</w:p>")
    }

    private fun isBangla(s: String) = s.any { it in '\u0980'..'\u09FF' }

    private fun run(text: String, w: PdfWord) {
        val half = (w.size * 2).roundToInt().coerceIn(2, 800)
        val f = esc(family(w.font))
        val pr = StringBuilder("<w:rFonts w:ascii=\"$f\" w:hAnsi=\"$f\" w:cs=\"Nirmala UI\"/>")
        if (w.bold) pr.append("<w:b/><w:bCs/>")
        if (w.italic) pr.append("<w:i/><w:iCs/>")
        // White text stood on a coloured box, which isn't carried over; on white paper it would vanish.
        val pale = (w.color shr 16 and 0xFF) > 0xD8 && (w.color shr 8 and 0xFF) > 0xD8 && (w.color and 0xFF) > 0xD8
        if (w.color != 0 && !pale) pr.append("<w:color w:val=\"%06X\"/>".format(w.color))
        pr.append("<w:sz w:val=\"$half\"/><w:szCs w:val=\"$half\"/>")
        if (isBangla(text)) pr.append("<w:lang w:bidi=\"bn-BD\"/>")
        body.write("<w:r><w:rPr>$pr</w:rPr>")
        text.split('\t').forEachIndexed { i, part ->
            if (i > 0) body.write("<w:tab/>")
            if (part.isNotEmpty()) body.write("<w:t xml:space=\"preserve\">${esc(part)}</w:t>")
        }
        body.write("</w:r>")
    }

    /** "ABCDEF+TimesNewRomanPS-BoldMT" → "Times New Roman". */
    private fun family(name: String): String {
        val n = name.substringBefore('-').substringBefore(',').removeSuffix("MT").removeSuffix("PS")
        return when {
            // Symbol fonts would turn the bullet into an empty box.
            n.isBlank() || n.startsWith("Symbol") || n.startsWith("Wingdings") || com.paperlens.scanner.reader.Bijoy.isBijoyFont(name) -> "Calibri"
            n.startsWith("TimesNewRoman") || n == "Times" -> "Times New Roman"
            n.startsWith("Arial") || n.startsWith("Helvetica") || n.startsWith("Liberation Sans") -> "Arial"
            n.startsWith("CourierNew") || n == "Courier" -> "Courier New"
            else -> n.replace(Regex("(?<=[a-z])(?=[A-Z])"), " ").filter { it.isLetterOrDigit() || it == ' ' }.ifBlank { "Calibri" }
        }
    }

    private fun table(t: PdfLayout.Table) {
        val total = t.widths.sum()
        val room = size!!.first / 20f - margin / 20f - 20f
        val s = minOf(1f, room / total)
        val line = listOf("top", "left", "bottom", "right", "insideH", "insideV").joinToString("") { "<w:$it w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"auto\"/>" }
        body.write("<w:tbl><w:tblPr><w:tblW w:w=\"${tw(total * s)}\" w:type=\"dxa\"/><w:tblBorders>$line</w:tblBorders><w:tblLayout w:type=\"fixed\"/><w:tblCellMar><w:left w:w=\"70\" w:type=\"dxa\"/><w:right w:w=\"40\" w:type=\"dxa\"/></w:tblCellMar></w:tblPr><w:tblGrid>")
        t.widths.forEach { body.write("<w:gridCol w:w=\"${tw(it * s)}\"/>") }
        body.write("</w:tblGrid>")
        for (row in t.rows) {
            body.write("<w:tr>")
            var c = 0
            for (cell in row) {
                val cw = t.widths.subList(c, c + cell.span).sum() * s
                c += cell.span
                body.write("<w:tc><w:tcPr><w:tcW w:w=\"${tw(cw)}\" w:type=\"dxa\"/>${if (cell.span > 1) "<w:gridSpan w:val=\"${cell.span}\"/>" else ""}${cell.merge?.let { "<w:vMerge w:val=\"$it\"/>" } ?: ""}</w:tcPr>")
                if (cell.paras.isEmpty()) body.write("<w:p><w:pPr><w:spacing w:before=\"0\" w:after=\"0\"/></w:pPr></w:p>")
                cell.paras.forEach { paragraph(it, it.before.coerceAtMost(40f), false) }
                body.write("</w:tc>")
            }
            body.write("</w:tr>")
        }
        // Word joins two tables that touch, so a thin paragraph keeps them apart.
        body.write("</w:tbl><w:p><w:pPr><w:spacing w:before=\"0\" w:after=\"0\" w:line=\"60\" w:lineRule=\"exact\"/></w:pPr></w:p>")
    }

    private fun drawing(id: Int, w: Float, h: Float): String {
        val cx = (w * 12700).toLong().coerceAtLeast(1); val cy = (h * 12700).toLong().coerceAtLeast(1)
        val n = ++drawings
        return "<w:r><w:drawing><wp:inline distT=\"0\" distB=\"0\" distL=\"0\" distR=\"0\"><wp:extent cx=\"$cx\" cy=\"$cy\"/><wp:docPr id=\"$n\" name=\"Picture $n\"/>" +
            "<a:graphic><a:graphicData uri=\"http://schemas.openxmlformats.org/drawingml/2006/picture\"><pic:pic><pic:nvPicPr><pic:cNvPr id=\"$n\" name=\"Picture $n\"/><pic:cNvPicPr/></pic:nvPicPr>" +
            "<pic:blipFill><a:blip r:embed=\"img$id\"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill><pic:spPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"$cx\" cy=\"$cy\"/></a:xfrm>" +
            "<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></pic:spPr></pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r>"
    }

    private fun esc(s: String) = buildString {
        for (c in s) when {
            c == '&' -> append("&amp;"); c == '<' -> append("&lt;"); c == '>' -> append("&gt;"); c == '"' -> append("&quot;")
            c < ' ' || c == '\uFFFE' || c == '\uFFFF' || c.isSurrogate() -> {}
            else -> append(c)
        }
    }

    fun finish() {
        if (size == null) size = 11906 to 16838
        body.write(section(false))
        body.close()
        zip.putNextEntry(ZipEntry("word/document.xml"))
        zip.write(
            ("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?><w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" " +
                "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\" xmlns:wp=\"http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing\" " +
                "xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" xmlns:pic=\"http://schemas.openxmlformats.org/drawingml/2006/picture\"><w:body>").toByteArray(),
        )
        bodyFile.inputStream().use { it.copyTo(zip) }
        zip.write("</w:body></w:document>".toByteArray())
        zip.closeEntry()
        put("word/_rels/document.xml.rels", "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?><Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">$rels</Relationships>".toByteArray())
        put(
            "[Content_Types].xml",
            ("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?><Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
                "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
                "<Default Extension=\"jpg\" ContentType=\"image/jpeg\"/><Default Extension=\"png\" ContentType=\"image/png\"/>" +
                "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/></Types>").toByteArray(),
        )
        put(
            "_rels/.rels",
            ("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?><Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
                "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/></Relationships>").toByteArray(),
        )
    }
}
