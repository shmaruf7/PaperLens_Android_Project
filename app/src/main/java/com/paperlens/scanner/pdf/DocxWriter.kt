package com.paperlens.scanner.pdf

import com.paperlens.scanner.data.ScanDocument
import com.paperlens.scanner.imaging.ImageUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Writes a Word (.docx) file without any library: a .docx is a ZIP of a few XML files.
 * Each scanned page becomes its recognised text (editable in Word), optionally preceded by the page image.
 */
object DocxWriter {

    suspend fun write(doc: ScanDocument, docDir: File, out: File, includeImages: Boolean): File = withContext(Dispatchers.IO) {
        out.parentFile?.mkdirs()
        val body = StringBuilder()
        val rels = StringBuilder()
        val images = mutableListOf<Pair<String, ByteArray>>()

        doc.pages.forEachIndexed { index, page ->
            if (includeImages) {
                val bmp = ImageUtils.decodeFile(File(docDir, page.rendered), 1600)
                if (bmp != null) {
                    val bytes = ImageUtils.jpegBytes(bmp, 80)
                    val name = "image${index + 1}.jpg"
                    val rid = "rIdImg${index + 1}"
                    images += name to bytes
                    rels.append("<Relationship Id=\"$rid\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"media/$name\"/>")
                    // Fit to 6 inches wide (EMU: 914400 per inch)
                    val cx = 6L * 914400L
                    val cy = cx * bmp.height / bmp.width
                    body.append(imageParagraph(rid, index + 1, cx, cy))
                    bmp.recycle()
                }
            }
            val text = page.text.ifBlank { if (includeImages) "" else "(No text recognised on page ${index + 1})" }
            text.lines().forEach { line -> body.append(paragraph(line)) }
            if (index < doc.pages.lastIndex) body.append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>")
        }

        val documentXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture"><w:body>$body<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1134" w:right="1134" w:bottom="1134" w:left="1134" w:header="708" w:footer="708" w:gutter="0"/></w:sectPr></w:body></w:document>"""

        val contentTypes = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Default Extension="jpg" ContentType="image/jpeg"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>"""

        val rootRels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>"""

        val docRels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">$rels</Relationships>"""

        ZipOutputStream(FileOutputStream(out)).use { zip ->
            fun put(name: String, data: ByteArray) {
                zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry()
            }
            put("[Content_Types].xml", contentTypes.toByteArray())
            put("_rels/.rels", rootRels.toByteArray())
            put("word/document.xml", documentXml.toByteArray())
            put("word/_rels/document.xml.rels", docRels.toByteArray())
            images.forEach { (name, bytes) -> put("word/media/$name", bytes) }
        }
        out
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .filter { it == '\t' || it >= ' ' }

    private fun paragraph(text: String): String =
        "<w:p><w:r><w:rPr><w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\" w:cs=\"Nirmala UI\"/></w:rPr>" +
            "<w:t xml:space=\"preserve\">${esc(text)}</w:t></w:r></w:p>"

    private fun imageParagraph(rid: String, n: Int, cx: Long, cy: Long): String =
        "<w:p><w:r><w:drawing><wp:inline distT=\"0\" distB=\"0\" distL=\"0\" distR=\"0\">" +
            "<wp:extent cx=\"$cx\" cy=\"$cy\"/><wp:docPr id=\"$n\" name=\"Page $n\"/>" +
            "<wp:cNvGraphicFramePr><a:graphicFrameLocks noChangeAspect=\"1\"/></wp:cNvGraphicFramePr>" +
            "<a:graphic><a:graphicData uri=\"http://schemas.openxmlformats.org/drawingml/2006/picture\">" +
            "<pic:pic><pic:nvPicPr><pic:cNvPr id=\"$n\" name=\"image$n.jpg\"/><pic:cNvPicPr/></pic:nvPicPr>" +
            "<pic:blipFill><a:blip r:embed=\"$rid\"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill>" +
            "<pic:spPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"$cx\" cy=\"$cy\"/></a:xfrm>" +
            "<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></pic:spPr></pic:pic>" +
            "</a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>"

    suspend fun writeText(doc: ScanDocument, out: File): File = withContext(Dispatchers.IO) {
        out.parentFile?.mkdirs()
        out.writeText(doc.pages.mapIndexed { i, p -> "--- Page ${i + 1} ---\n${p.text}" }.joinToString("\n\n"))
        out
    }
}
