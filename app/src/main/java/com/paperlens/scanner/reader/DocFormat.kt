package com.paperlens.scanner.reader

import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile

/** File types the reader can open. [mime] is used for sharing and saving. */
enum class DocFormat(val ext: String, val label: String, val mime: String) {
    PDF("pdf", "PDF", "application/pdf"),
    DOCX("docx", "Word", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
    PPTX("pptx", "PowerPoint", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
    XLSX("xlsx", "Excel", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
    DOC("doc", "Word 97-2003", "application/msword"),
    PPT("ppt", "PowerPoint 97-2003", "application/vnd.ms-powerpoint"),
    XLS("xls", "Excel 97-2003", "application/vnd.ms-excel"),
    ODT("odt", "OpenDocument text", "application/vnd.oasis.opendocument.text"),
    ODS("ods", "OpenDocument sheet", "application/vnd.oasis.opendocument.spreadsheet"),
    ODP("odp", "OpenDocument slides", "application/vnd.oasis.opendocument.presentation"),
    RTF("rtf", "Rich text", "application/rtf"),
    EPUB("epub", "E-book", "application/epub+zip"),
    HTML("html", "Web page", "text/html"),
    MARKDOWN("md", "Markdown", "text/markdown"),
    CSV("csv", "CSV table", "text/csv"),
    TEXT("txt", "Text", "text/plain"),
    IMAGE("jpg", "Picture", "image/*");

    companion object {
        private val imageExt = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")

        /** Decides by content first, because files from chats and e-mail often carry a wrong extension. */
        fun detect(file: File, name: String): DocFormat? {
            val ext = name.substringAfterLast('.', "").lowercase()
            val head = ByteArray(4096)
            val n = file.inputStream().use { it.readFully(head) }
            if (n == 0) return null
            val ascii = String(head, 0, n, Charsets.ISO_8859_1)
            if (ascii.take(1024).contains("%PDF-")) return PDF
            if (ascii.startsWith("{\\rtf")) return RTF
            if (ascii.startsWith("PK")) return try { detectZip(file) } catch (e: java.util.zip.ZipException) {
                throw ReadException("This file is damaged or was not downloaded completely.")
            }
            if (ascii.startsWith("\u00D0\u00CF\u0011\u00E0")) return when {
                Ole(file.readBytes()).has("WordDocument") -> DOC
                Ole(file.readBytes()).let { it.has("Workbook") || it.has("Book") } -> XLS
                Ole(file.readBytes()).has("PowerPoint Document") -> PPT
                Ole(file.readBytes()).has("EncryptedPackage") ->
                    throw ReadException("This Office file is locked with a password. Remove the password in Office first, then open it here.")
                ext in setOf("doc", "xls", "ppt") -> throw ReadException("This file is damaged or was not downloaded completely.")
                else -> null
            }
            val isImage = ascii.startsWith("\u00FF\u00D8\u00FF") || ascii.startsWith("\u0089PNG") || ascii.startsWith("GIF8") ||
                (ascii.startsWith("RIFF") && ascii.startsWith("WEBP", 8)) || ascii.startsWith("BM") && ext == "bmp" ||
                (ascii.startsWith("ftyp", 4) && ext in imageExt)
            if (isImage) return IMAGE
            val start = ascii.trimStart('\u00EF', '\u00BB', '\u00BF', ' ', '\n', '\r', '\t').take(200).lowercase()
            return when {
                ext == "html" || ext == "htm" || ext == "xhtml" || start.startsWith("<!doctype html") || start.startsWith("<html") -> HTML
                ext == "md" || ext == "markdown" -> MARKDOWN
                ext == "csv" || ext == "tsv" -> CSV
                looksLikeText(head, n) -> TEXT
                else -> null
            }
        }

        private fun detectZip(file: File): DocFormat? = ZipFile(file).use { zip ->
            when {
                zip.getEntry("word/document.xml") != null -> DOCX
                zip.getEntry("ppt/presentation.xml") != null -> PPTX
                zip.getEntry("xl/workbook.xml") != null -> XLSX
                zip.getEntry("META-INF/container.xml") != null -> EPUB
                else -> {
                    val type = zip.getEntry("mimetype")?.let { e -> zip.getInputStream(e).use { String(it.readBytes()) } } ?: ""
                    when {
                        type.contains("opendocument.text") -> ODT
                        type.contains("opendocument.spreadsheet") -> ODS
                        type.contains("opendocument.presentation") -> ODP
                        type.contains("epub") -> EPUB
                        // Some programs use other part names; the content types list tells the truth.
                        else -> zip.getEntry("[Content_Types].xml")?.let { e ->
                            val ct = zip.getInputStream(e).use { String(it.readBytes()) }
                            when {
                                ct.contains("wordprocessingml.document.main") -> DOCX
                                ct.contains("presentationml.presentation.main") || ct.contains("presentationml.slideshow.main") -> PPTX
                                ct.contains("spreadsheetml.sheet.main") -> XLSX
                                else -> null
                            }
                        }
                    }
                }
            }
        }

        private fun looksLikeText(b: ByteArray, n: Int): Boolean {
            if (n >= 2 && (b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte() || b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte())) return true
            val odd = (0 until n).count { val c = b[it].toInt() and 0xFF; c < 32 && c != 9 && c != 10 && c != 13 && c != 12 }
            return odd * 100 <= n
        }
    }
}

class ReadException(message: String) : Exception(message)

/** Fills as much of [buf] as the stream has; returns the number of bytes read. */
internal fun InputStream.readFully(buf: ByteArray): Int {
    var n = 0
    while (n < buf.size) {
        val r = read(buf, n, buf.size - n)
        if (r < 0) break
        n += r
    }
    return n
}

/** A document turned into a web page for the built-in viewer. */
class WebDoc(
    val html: String,
    /** What the viewer left out, in plain words, so nothing is dropped silently. */
    val notes: List<String> = emptyList(),
    /** Opens a picture that the page refers to by its path. */
    val resource: (String) -> ByteArray? = { null },
)

object DocReader {
    /** Turns every supported format except PDF into a page. Runs on the calling thread; call it off the main thread. */
    fun open(file: File, format: DocFormat): WebDoc = when (format) {
        DocFormat.DOCX -> DocxReader(file).read()
        DocFormat.PPTX -> PptxReader(file).read()
        DocFormat.XLSX -> XlsxReader(file).read()
        DocFormat.DOC -> LegacyDoc.read(Ole(file.readBytes()))
        DocFormat.PPT -> LegacyPpt.read(Ole(file.readBytes()))
        DocFormat.XLS -> LegacyXls.read(Ole(file.readBytes()))
        DocFormat.ODT, DocFormat.ODS, DocFormat.ODP -> OdfReader(file, format).read()
        DocFormat.RTF -> RtfReader.read(file.readBytes())
        DocFormat.EPUB -> EpubReader(file).read()
        DocFormat.HTML -> TextReaders.html(file)
        DocFormat.MARKDOWN -> TextReaders.markdown(TextReaders.decode(file.readBytes()))
        DocFormat.CSV -> TextReaders.csv(TextReaders.decode(file.readBytes()))
        DocFormat.TEXT -> TextReaders.plain(TextReaders.decode(file.readBytes()))
        DocFormat.IMAGE -> WebDoc(Html.page("<img src=\"/file\" style=\"width:100%\">"), resource = { if (it == "file") file.readBytes() else null })
        DocFormat.PDF -> throw IllegalArgumentException("PDFs have their own viewer")
    }
}
