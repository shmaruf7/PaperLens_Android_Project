package com.paperlens.scanner.pdf

import android.content.Context
import android.net.Uri
import com.paperlens.scanner.data.Compression
import com.paperlens.scanner.data.DocType
import com.paperlens.scanner.data.DocumentStore
import com.paperlens.scanner.data.OcrWord
import com.paperlens.scanner.data.PageSize
import com.paperlens.scanner.data.ScanDocument
import com.paperlens.scanner.imaging.ImageUtils
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.state.RenderingMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.math.max
import kotlin.math.min

data class PdfOptions(
    val pageSize: PageSize,
    val compression: Compression,
    val searchable: Boolean = true,
    val password: String? = null,
)

/** Builds PDFs with PdfBox: page images + invisible OCR text (searchable) + optional AES password. */
class PdfExporter(private val context: Context) {

    suspend fun export(doc: ScanDocument, docDir: File, out: File, options: PdfOptions): File = withContext(Dispatchers.IO) {
        out.parentFile?.mkdirs()
        PDDocument().use { pdf ->
            val latinFont: PDFont by lazy { context.assets.open("fonts/NotoSans-Regular.ttf").use { PDType0Font.load(pdf, it) } }
            val bengaliFont: PDFont by lazy { context.assets.open("fonts/NotoSansBengali-Regular.ttf").use { PDType0Font.load(pdf, it) } }

            for (page in doc.pages) {
                val bmp = ImageUtils.decodeFile(File(docDir, page.rendered), options.compression.maxSide) ?: continue
                val jpeg = ImageUtils.jpegBytes(bmp, options.compression.quality)
                val imgW = bmp.width
                val imgH = bmp.height
                bmp.recycle()

                val mediaBox = when (options.pageSize) {
                    PageSize.FIT -> {
                        // Long side 842 pt (A4 height); keeps the image's own proportions.
                        val s = 842f / max(imgW, imgH)
                        PDRectangle(imgW * s, imgH * s)
                    }
                    PageSize.A4 -> PDRectangle.A4
                    PageSize.LETTER -> PDRectangle.LETTER
                    PageSize.LEGAL -> PDRectangle.LEGAL
                }
                val pdPage = PDPage(mediaBox)
                pdf.addPage(pdPage)

                val pdImage = JPEGFactory.createFromStream(pdf, ByteArrayInputStream(jpeg))
                // Fit image inside the page, centred.
                val scale = min(mediaBox.width / imgW, mediaBox.height / imgH)
                val drawW = imgW * scale
                val drawH = imgH * scale
                val offX = (mediaBox.width - drawW) / 2f
                val offY = (mediaBox.height - drawH) / 2f

                PDPageContentStream(pdf, pdPage).use { cs ->
                    cs.drawImage(pdImage, offX, offY, drawW, drawH)
                    if (options.searchable && page.text.isNotBlank()) {
                        // word boxes are in the page's stored pixel size; scale them to the drawn size
                        val refW = if (page.width > 0) page.width else imgW
                        val refH = if (page.height > 0) page.height else imgH
                        val sx = drawW / refW
                        val sy = drawH / refH
                        if (page.words.isNotEmpty() && !page.textEdited) {
                            page.words.forEach { w ->
                                addInvisibleWord(cs, w, offX, offY, drawH, sx, sy, latinFont, bengaliFont)
                            }
                        } else {
                            addInvisibleLines(cs, page.text, offX, offY, drawW, drawH, latinFont, bengaliFont)
                        }
                    }
                }
            }

            if (pdf.numberOfPages == 0) pdf.addPage(PDPage(PDRectangle.A4))

            val pw = options.password
            if (!pw.isNullOrEmpty()) {
                val policy = StandardProtectionPolicy(pw, pw, AccessPermission())
                policy.encryptionKeyLength = 256
                try {
                    pdf.protect(policy)
                } catch (e: Exception) {
                    policy.encryptionKeyLength = 128
                    pdf.protect(policy)
                }
            }
            pdf.save(out)
        }
        out
    }

    private fun isBengali(s: String) = s.any { it in '\u0980'..'\u09FF' }

    /** Removes characters the font cannot draw (PdfBox would throw). */
    private fun encodable(font: PDFont, s: String): String {
        return try {
            font.encode(s); s
        } catch (e: Exception) {
            val sb = StringBuilder()
            var i = 0
            while (i < s.length) {
                val cp = s.codePointAt(i)
                val ch = String(Character.toChars(cp))
                try { font.encode(ch); sb.append(ch) } catch (_: Exception) { }
                i += Character.charCount(cp)
            }
            sb.toString()
        }
    }

    private fun addInvisibleWord(
        cs: PDPageContentStream, w: OcrWord, offX: Float, offY: Float, drawH: Float,
        sx: Float, sy: Float, latin: PDFont, bengali: PDFont,
    ) {
        val font = if (isBengali(w.text)) bengali else latin
        val text = encodable(font, w.text)
        if (text.isBlank()) return
        val boxW = (w.right - w.left) * sx
        val boxH = (w.bottom - w.top) * sy
        if (boxW <= 0f || boxH <= 0f) return
        val fontSize = max(1f, boxH * 0.85f)
        val textW = font.getStringWidth(text) / 1000f * fontSize
        val hScale = if (textW > 0f) (boxW / textW * 100f).coerceIn(10f, 500f) else 100f
        val x = offX + w.left * sx
        // PDF y-axis goes up from the bottom of the page
        val y = offY + drawH - w.bottom * sy + boxH * 0.15f
        cs.beginText()
        cs.setRenderingMode(RenderingMode.NEITHER)
        cs.setFont(font, fontSize)
        cs.setHorizontalScaling(hScale)
        cs.newLineAtOffset(x, y)
        cs.showText(text)
        cs.endText()
    }

    /** When text was edited (no word positions), spread its lines down the page so search/copy still work. */
    private fun addInvisibleLines(
        cs: PDPageContentStream, text: String, offX: Float, offY: Float, drawW: Float, drawH: Float,
        latin: PDFont, bengali: PDFont,
    ) {
        val lines = text.lines().filter { it.isNotBlank() }
        if (lines.isEmpty()) return
        val lineH = drawH / max(lines.size, 1)
        val fontSize = min(14f, lineH * 0.8f).coerceAtLeast(1f)
        lines.forEachIndexed { i, line ->
            val font = if (isBengali(line)) bengali else latin
            val t = encodable(font, line)
            if (t.isBlank()) return@forEachIndexed
            val textW = font.getStringWidth(t) / 1000f * fontSize
            val hScale = if (textW > drawW) (drawW / textW * 100f).coerceAtLeast(10f) else 100f
            cs.beginText()
            cs.setRenderingMode(RenderingMode.NEITHER)
            cs.setFont(font, fontSize)
            cs.setHorizontalScaling(hScale)
            cs.newLineAtOffset(offX + 4f, offY + drawH - (i + 1) * lineH)
            cs.showText(t)
            cs.endText()
        }
    }
}

/** Turns the pages of a PDF into scan pages, one after the other, so its length doesn't matter. */
object PdfImporter {
    suspend fun import(context: Context, store: DocumentStore, uri: Uri, name: String?, onPage: (Int, Int) -> Unit): ScanDocument {
        val tmp = File(context.cacheDir, "import_${System.nanoTime()}.pdf")
        try {
            withContext(Dispatchers.IO) {
                (context.contentResolver.openInputStream(uri) ?: throw IllegalStateException("the file can't be read")).use { i -> tmp.outputStream().use { i.copyTo(it) } }
            }
            return import(store, tmp, name, onPage)
        } finally { tmp.delete() }
    }

    suspend fun import(store: DocumentStore, file: File, name: String?, onPage: (Int, Int) -> Unit): ScanDocument {
        val pages = withContext(Dispatchers.IO) { PdfPages(file) }
        var id: String? = null
        try {
            check(pages.count > 0) { "it has no pages" }
            for (i in 0 until pages.count) {
                currentCoroutineContext().ensureActive()
                onPage(i, pages.count)
                val size = pages.size(i) ?: throw IllegalStateException("page ${i + 1} can't be drawn")
                // 200 dpi, but never more than 3000 pixels on the long side
                val scale = min(200f / 72f, 3000f / max(size.x, size.y))
                val bmp = pages.render(i, (size.x * scale).toInt()) ?: throw IllegalStateException("page ${i + 1} can't be drawn")
                val doc = id
                if (doc == null) id = store.createDocument(DocType.IMPORTED, listOf(bmp), name = name).id else store.addPages(doc, listOf(bmp))
            }
            return store.setSource(id!!, file)!!
        } catch (e: Throwable) {
            // Half a PDF would look complete, so nothing is kept.
            id?.let { withContext(NonCancellable) { store.delete(it) } }
            throw e
        } finally { pages.close() }
    }
}
