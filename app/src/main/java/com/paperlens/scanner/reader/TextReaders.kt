package com.paperlens.scanner.reader

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset

internal object TextReaders {
    private const val MAX_CHARS = 3_000_000
    private const val MAX_ROWS = 5000

    fun decode(b: ByteArray): String = when {
        b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte() -> String(b, 3, b.size - 3, Charsets.UTF_8)
        b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte() -> String(b, 2, b.size - 2, Charsets.UTF_16LE)
        b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte() -> String(b, 2, b.size - 2, Charsets.UTF_16BE)
        else -> try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b)).toString()
        } catch (e: CharacterCodingException) {
            String(b, Charset.forName("windows-1252"))
        }
    }

    fun plain(text: String): WebDoc {
        val notes = if (text.length > MAX_CHARS) listOf("Only the first part of this very long text is shown.") else emptyList()
        return WebDoc(Html.page("<pre>${Html.esc(text.take(MAX_CHARS)).replace("&emsp;", "\t")}</pre>"), notes)
    }

    /** Shown as it is. The viewer runs no scripts and loads nothing from the internet. */
    fun html(file: File): WebDoc {
        val b = file.readBytes()
        val head = String(b, 0, minOf(b.size, 2048), Charsets.ISO_8859_1)
        val declared = Regex("charset=[\"']?([\\w-]+)", RegexOption.IGNORE_CASE).find(head)?.groupValues?.get(1)
        val text = declared?.let { runCatching { String(b, Charset.forName(it)) }.getOrNull() } ?: decode(b)
        val notes = if (Regex("<(img|script|link)[^>]+(src|href)=", RegexOption.IGNORE_CASE).containsMatchIn(text))
            listOf("Pictures and styles stored outside this file, and scripts, are not loaded.") else emptyList()
        return WebDoc(text, notes)
    }

    fun parseCsv(text: String): List<List<String>> {
        val firstLine = text.lineSequence().firstOrNull() ?: ""
        val sep = listOf(',', ';', '\t', '|').maxByOrNull { c -> firstLine.count { it == c } } ?: ','
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                quoted && c == '"' && text.getOrNull(i + 1) == '"' -> { cell.append('"'); i++ }
                quoted && c == '"' -> quoted = false
                quoted -> cell.append(c)
                c == '"' && cell.isEmpty() -> quoted = true
                c == sep -> { row.add(cell.toString()); cell.clear() }
                c == '\n' -> { row.add(cell.toString().removeSuffix("\r")); cell.clear(); rows.add(row); row = ArrayList() }
                else -> cell.append(c)
            }
            i++
        }
        if (cell.isNotEmpty() || row.isNotEmpty()) { row.add(cell.toString()); rows.add(row) }
        return rows
    }

    fun csv(text: String): WebDoc {
        val rows = parseCsv(text)
        val sb = StringBuilder("<div class=w><table class=sheet>")
        rows.take(MAX_ROWS).forEachIndexed { i, r ->
            sb.append("<tr><td class=n>${i + 1}</td>")
            r.forEach { sb.append("<td>").append(Html.esc(it)).append("</td>") }
            sb.append("</tr>")
        }
        sb.append("</table></div>")
        val notes = if (rows.size > MAX_ROWS) listOf("Showing the first $MAX_ROWS of ${rows.size} rows.") else emptyList()
        return WebDoc(Html.page(sb.toString()), notes)
    }

    fun markdown(text: String): WebDoc {
        val out = StringBuilder()
        var inCode = false
        var list: String? = null
        val para = ArrayList<String>()
        fun flush() { if (para.isNotEmpty()) { out.append("<p>").append(inline(para.joinToString("\n"))).append("</p>"); para.clear() } }
        fun closeList() { list?.let { out.append("</$it>") }; list = null }
        val lines = text.lines()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val t = line.trim()
            val item = Regex("^([-*+]|\\d+[.)])\\s+(.*)").find(t)
            when {
                t.startsWith("```") -> { flush(); closeList(); out.append(if (inCode) "</code></pre>" else "<pre><code>"); inCode = !inCode }
                inCode -> out.append(Html.esc(line)).append('\n')
                t.isEmpty() -> { flush(); closeList() }
                t.matches(Regex("#{1,6}\\s.*")) -> {
                    flush(); closeList()
                    val n = t.takeWhile { it == '#' }.length
                    out.append("<h$n>").append(inline(t.drop(n).trim().trimEnd('#'))).append("</h$n>")
                }
                t.matches(Regex("([-*_])\\1{2,}")) -> { flush(); closeList(); out.append("<hr>") }
                t.startsWith("|") && lines.getOrNull(i + 1)?.trim()?.matches(Regex("\\|?[\\s:|-]+\\|?")) == true -> {
                    flush(); closeList(); out.append("<div class=w><table class=g>")
                    fun cells(s: String) = s.trim().trim('|').split('|')
                    out.append("<tr>").append(cells(t).joinToString("") { "<th>${inline(it.trim())}</th>" }).append("</tr>")
                    i += 2
                    while (i < lines.size && lines[i].trim().startsWith("|")) {
                        out.append("<tr>").append(cells(lines[i]).joinToString("") { "<td>${inline(it.trim())}</td>" }).append("</tr>"); i++
                    }
                    out.append("</table></div>"); i--
                }
                item != null -> {
                    flush()
                    val tag = if (item.groupValues[1][0].isDigit()) "ol" else "ul"
                    if (list != tag) { closeList(); out.append("<$tag>"); list = tag }
                    out.append("<li>").append(inline(item.groupValues[2])).append("</li>")
                }
                t.startsWith(">") -> { flush(); closeList(); out.append("<blockquote>").append(inline(t.drop(1).trim())).append("</blockquote>") }
                else -> para += t
            }
            i++
        }
        if (inCode) out.append("</code></pre>")
        flush(); closeList()
        return WebDoc(Html.page(out.toString()))
    }

    private fun inline(s: String): String = Html.esc(s)
        .replace(Regex("`([^`]+)`"), "<code>$1</code>")
        .replace(Regex("!\\[([^\\]]*)]\\([^)]*\\)"), "<span class=miss>$1</span>")
        .replace(Regex("\\[([^\\]]+)]\\((https?://[^)\\s]+)\\)"), "<a href=\"$2\">$1</a>")
        .replace(Regex("\\*\\*(.+?)\\*\\*"), "<b>$1</b>")
        .replace(Regex("(?<![\\w*])\\*([^*\\n]+)\\*(?!\\w)"), "<i>$1</i>")
}

/** RTF: text, bold/italic/underline, sizes, tables as rows, Unicode. Pictures are skipped. */
internal object RtfReader {
    private class St(
        var b: Boolean = false, var i: Boolean = false, var u: Boolean = false, var fs: Int = 24, var font: Int = -1,
        var skip: Boolean = false, var uc: Int = 1, var dest: String = "",
    ) { fun copy() = St(b, i, u, fs, font, skip, uc, dest) }

    private val skipDest = setOf(
        "stylesheet", "colortbl", "info", "pict", "header", "footer", "headerl", "headerr", "headerf", "footerl", "footerr", "footerf",
        "themedata", "colorschememapping", "latentstyles", "datastore", "listtable", "listoverridetable", "rsidtbl", "generator",
        "xmlnstbl", "mmathPr", "fldinst", "object", "filetbl", "revtbl", "pntext", "bkmkstart", "bkmkend", "annotation",
    )

    fun read(bytes: ByteArray): WebDoc {
        val s = String(bytes, Charsets.ISO_8859_1)
        val body = StringBuilder()
        val para = StringBuilder()
        val run = StringBuilder()
        val fonts = HashMap<Int, String>()
        val fontName = StringBuilder()
        var align = ""
        var hasPicture = false
        var charset: Charset = Charset.forName("windows-1252")
        val stack = ArrayDeque<St>()
        var st = St()
        var inRow = false
        val row = StringBuilder()
        val pendingBytes = java.io.ByteArrayOutputStream()

        // Text is collected until its look changes, because RTF cuts words into many small groups.
        var look = st
        fun emit() {
            if (run.isEmpty()) return
            val raw = run.toString(); run.clear()
            val t = Html.esc(if (Bijoy.isBijoyFont(fonts[look.font])) Bijoy.toUnicode(raw) else raw).replace("\n", "<br>")
            val css = StringBuilder("font-size:${look.fs / 24f}em")
            if (look.b) css.append(";font-weight:bold")
            if (look.i) css.append(";font-style:italic")
            if (look.u) css.append(";text-decoration:underline")
            para.append("<span style=\"$css\">$t</span>")
        }
        fun add(t: String) {
            if (st.dest == "fonttbl") { fontName.append(t); return }
            if (st.skip) return
            if (run.isNotEmpty() && (look.b != st.b || look.i != st.i || look.u != st.u || look.fs != st.fs || look.font != st.font)) emit()
            if (run.isEmpty()) look = st.copy()
            run.append(t)
        }
        fun flushRun() {
            if (pendingBytes.size() > 0) { val t = String(pendingBytes.toByteArray(), charset); pendingBytes.reset(); add(t) }
        }
        fun endPara() {
            flushRun(); emit()
            val html = "<div${if (align.isEmpty()) "" else " style=\"text-align:$align\""}>${para.ifEmpty { "<br>" }}</div>"
            para.clear()
            if (inRow) row.append(html) else body.append(html)
        }
        fun text(c: Char) { flushRun(); add(c.toString()) }

        var p = 0
        var skipChars = 0
        var lastWord = ""
        while (p < s.length) {
            val c = s[p]
            when (c) {
                '{' -> { flushRun(); stack.addLast(st.copy()); p++ }
                '}' -> {
                    flushRun()
                    if (stack.isNotEmpty()) st = stack.removeLast()
                    p++
                }
                '\\' -> {
                    val n = s.getOrNull(p + 1) ?: break
                    if (n == '\'') {
                        val v = s.substring(p + 2, minOf(p + 4, s.length)).toIntOrNull(16)
                        p += 4
                        if (skipChars > 0) skipChars-- else if (v != null) pendingBytes.write(v)
                    } else if (!n.isLetter()) {
                        p += 2
                        when (n) {
                            '~' -> text('\u00A0')
                            '_' -> text('-')
                            '*' -> { flushRun(); st.skip = true }
                            '\n', '\r' -> endPara()
                            '\\', '{', '}' -> text(n)
                        }
                    } else {
                        var q = p + 1
                        while (q < s.length && s[q].isLetter()) q++
                        val word = s.substring(p + 1, q)
                        val numStart = q
                        if (q < s.length && s[q] == '-') q++
                        while (q < s.length && s[q].isDigit()) q++
                        val num = s.substring(numStart, q).toIntOrNull()
                        if (q < s.length && s[q] == ' ') q++
                        p = q
                        if (word == "bin") { p += num ?: 0; continue }
                        if (word != "u") flushRun()
                        when (word) {
                            "u" -> { flushRun(); text(((num ?: 0) and 0xFFFF).toChar()); skipChars = st.uc; continue }
                            "uc" -> st.uc = num ?: 1
                            "ansicpg" -> num?.let { cp -> runCatching { charset = Charset.forName("windows-$cp") } }
                            "fonttbl" -> { flushRun(); st.dest = "fonttbl" }
                            "f" -> if (lastWord == "dbch" && st.dest != "fonttbl") {} else { flushRun(); st.font = num ?: -1; if (st.dest == "fonttbl") fontName.clear() }
                            "b" -> { flushRun(); st.b = num != 0 }
                            "i" -> { flushRun(); st.i = num != 0 }
                            "ul" -> { flushRun(); st.u = num != 0 }
                            "ulnone" -> { flushRun(); st.u = false }
                            "fs" -> { flushRun(); st.fs = (num ?: 24).coerceIn(8, 200) }
                            "plain" -> { flushRun(); st.b = false; st.i = false; st.u = false; st.fs = 24 }
                            "pard" -> { align = ""; }
                            "qc" -> align = "center"
                            "qr" -> align = "right"
                            "qj" -> align = "justify"
                            "intbl" -> inRow = true
                            "par", "sect" -> if (!st.skip) endPara()
                            "page" -> if (!st.skip) { endPara(); body.append("<div class=pb></div>") }
                            "line" -> add("\n")
                            "tab" -> text('\t')
                            "cell" -> { endPara(); row.append("</td><td>") }
                            "row" -> {
                                body.append("<table class=g style=\"width:100%\"><tr><td>")
                                    .append(row.toString().removeSuffix("<td>").removeSuffix("</td>")).append("</td></tr></table>")
                                row.clear(); inRow = false
                            }
                            "emdash" -> text('—'); "endash" -> text('–'); "bullet" -> text('•')
                            "lquote" -> text('‘'); "rquote" -> text('’'); "ldblquote" -> text('“'); "rdblquote" -> text('”')
                            "shppict" -> st.skip = false
                            "pict" -> { flushRun(); hasPicture = true; st.skip = true }
                            in skipDest -> { flushRun(); st.skip = true }
                        }
                        lastWord = word
                    }
                }
                '\r', '\n' -> p++
                else -> {
                    if (skipChars > 0) skipChars--
                    else if (st.dest == "fonttbl" && c == ';') { flushRun(); fonts[st.font] = fontName.toString().trim(); fontName.clear() }
                    else text(c)
                    p++
                }
            }
            if (skipChars > 0 && p < s.length && (s[p] == '{' || s[p] == '}' || (s[p] == '\\' && s.getOrNull(p + 1) != '\''))) skipChars = 0
        }
        if (run.isNotEmpty() || para.isNotEmpty() || pendingBytes.size() > 0) endPara()
        val html = body.toString().replace("</table><table class=g style=\"width:100%\">", "")
        return WebDoc(Html.page(html), if (hasPicture) listOf("Pictures in RTF files are not shown.") else emptyList())
    }
}

/** EPUB: all chapters in reading order, with pictures. */
internal class EpubReader(private val file: File) {
    fun read(): WebDoc = Pkg(file).use { pkg ->
        val opfPath = pkg.xml("META-INF/container.xml")?.find("rootfile")?.attr("full-path")
            ?: throw ReadException("This e-book is damaged.")
        if (pkg.has("META-INF/encryption.xml") && pkg.has("META-INF/rights.xml")) throw ReadException("This e-book is copy-protected (DRM) and can't be opened here.")
        val opf = pkg.xml(opfPath) ?: throw ReadException("This e-book is damaged.")
        val dir = opfPath.substringBeforeLast('/', "")
        val items = opf.kid("manifest")?.kids.orEmpty().associate { it.attr("id") to java.net.URLDecoder.decode(it.attr("href") ?: "", "UTF-8") }
        val body = StringBuilder()
        opf.kid("spine")?.kids.orEmpty().forEach { ref ->
            val path = Pkg.resolve(dir, items[ref.attr("idref")] ?: return@forEach)
            val text = pkg.bytes(path)?.let { TextReaders.decode(it) } ?: return@forEach
            val inner = Regex("<body[^>]*>(.*)</body>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)).find(text)?.groupValues?.get(1) ?: return@forEach
            val base = path.substringBeforeLast('/', "")
            body.append(
                inner.replace(Regex("(src|xlink:href)=\"([^\"#:]+)\"")) { m ->
                    m.groupValues[1] + "=\"" + Html.url(Pkg.resolve(base, java.net.URLDecoder.decode(m.groupValues[2].replace("+", "%2B"), "UTF-8"))) + "\""
                }.replace(Regex("href=\"[^\"]*?#([^\"]+)\""), "href=\"#$1\""),
            ).append("<div class=pb></div>")
        }
        if (body.isEmpty()) throw ReadException("This e-book has no readable chapters.")
        WebDoc(Html.page(body.toString()), resource = Pkg.resources(file))
    }
}
