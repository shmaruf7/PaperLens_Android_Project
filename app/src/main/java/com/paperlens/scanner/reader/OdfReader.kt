package com.paperlens.scanner.reader

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File

/** OpenDocument (LibreOffice) text, sheets and slides. Slides are shown as a flow of text and pictures. */
internal class OdfReader(private val file: File, private val format: DocFormat) {
    private val spans = HashMap<String, String>()
    private val paras = HashMap<String, String>()
    private val bijoy = HashSet<String>()
    private val notes = LinkedHashSet<String>()

    fun read(): WebDoc = Pkg(file).use { pkg ->
        if (pkg.bytes("META-INF/manifest.xml")?.let { String(it).contains("encryption-data") } == true)
            throw ReadException("This file is locked with a password. Remove the password first, then open it here.")
        val root = pkg.xml("content.xml") ?: throw ReadException("This OpenDocument file is damaged.")
        pkg.xml("styles.xml")?.let { s -> s.kid("styles")?.let(::styles); s.kid("automatic-styles")?.let(::styles) }
        root.kid("automatic-styles")?.let(::styles)
        val body = root.kid("body")?.kids?.firstOrNull() ?: throw ReadException("This OpenDocument file is damaged.")
        val html = when (format) {
            DocFormat.ODS -> SheetHtml.page(body.kids.filter { it.ln == "table" }.map(::sheet), notes)
            DocFormat.ODP -> {
                notes += "Slides are shown as text and pictures, without their exact layout."
                val pages = body.kids.filter { it.ln == "page" }
                Html.page(pages.mapIndexed { i, p -> "<div class=hf>Slide ${i + 1} of ${pages.size}</div>${blocks(p)}<div class=pb></div>" }.joinToString(""))
            }
            else -> Html.page(blocks(body))
        }
        WebDoc(html, notes.toList(), Pkg.resources(file))
    }

    private fun styles(root: Element) {
        for (s in root.kids.filter { it.ln == "style" }) {
            val name = s.attr("name") ?: continue
            val parent = s.attr("parent-style-name")
            val t = s.kid("text-properties")
            val css = StringBuilder(spans[parent] ?: "")
            if (t?.attr("font-weight") == "bold") css.append("font-weight:bold;")
            if (t?.attr("font-style") == "italic") css.append("font-style:italic;")
            if (t?.attr("text-underline-style") !in setOf(null, "none")) css.append("text-decoration:underline;")
            t?.attr("color")?.takeIf { it.matches(Regex("#[0-9a-fA-F]{6}")) }?.let { css.append("color:$it;") }
            t?.attr("font-size")?.removeSuffix("pt")?.toFloatOrNull()?.let { css.append("font-size:${minOf(it * 16 / 12, 40f)}px;") }
            if (Bijoy.isBijoyFont(t?.attr("font-name") ?: t?.attr("font-family")) || (parent in bijoy && t?.attr("font-name") == null)) bijoy += name
            spans[name] = css.toString()
            val p = StringBuilder(paras[parent] ?: "")
            when (s.kid("paragraph-properties")?.attr("text-align")) { "center" -> p.append("text-align:center;"); "end", "right" -> p.append("text-align:right;"); "justify" -> p.append("text-align:justify;") }
            if (s.kid("paragraph-properties")?.attr("break-before") == "page") p.append("border-top:2px dashed #ccc;margin-top:18px;padding-top:18px;")
            paras[name] = p.toString()
        }
    }

    private fun blocks(parent: Element): String {
        val sb = StringBuilder()
        for (k in parent.kids) when (k.ln) {
            "p", "h" -> {
                val st = k.attr("style-name") ?: ""
                val inner = inline(k, st in bijoy)
                val css = (paras[st] ?: "") + (spans[st] ?: "") + if (k.ln == "h" && (spans[st] ?: "").isEmpty()) "font-weight:bold;font-size:1.3em;" else ""
                sb.append("<div style=\"$css;padding:3px 0\">").append(inner.ifEmpty { "<br>" }).append("</div>")
            }
            "list" -> {
                sb.append("<ul style=\"margin:2px 0;padding-left:24px\">")
                k.kids.forEach { li -> sb.append("<li>").append(blocks(li)).append("</li>") }
                sb.append("</ul>")
            }
            "table" -> {
                sb.append("<div class=w><table class=g style=\"width:100%\">")
                rows(k).forEach { r ->
                    sb.append("<tr>")
                    r.kids.filter { it.ln == "table-cell" }.forEach { c ->
                        val n = (c.attr("number-columns-repeated")?.toIntOrNull() ?: 1).coerceAtMost(50)
                        repeat(n) {
                            sb.append("<td colspan=${c.attr("number-columns-spanned")?.toIntOrNull() ?: 1} rowspan=${c.attr("number-rows-spanned")?.toIntOrNull() ?: 1}>").append(blocks(c)).append("</td>")
                        }
                    }
                    sb.append("</tr>")
                }
                sb.append("</table></div>")
            }
            "frame", "custom-shape", "g", "rect", "a" -> sb.append(frame(k))
            "section", "text-box", "index-body", "table-of-content", "illustration-index", "alphabetical-index" -> sb.append(blocks(k))
            "notes", "sequence-decls", "tracked-changes", "forms" -> {}
        }
        return sb.toString()
    }

    private fun rows(t: Element): List<Element> = t.kids.flatMap { k ->
        when (k.ln) { "table-row" -> listOf(k); "table-header-rows", "table-rows", "table-row-group" -> rows(k); else -> emptyList() }
    }

    private fun frame(f: Element): String {
        val sb = StringBuilder()
        for (k in f.kids) when (k.ln) {
            "image" -> {
                val path = k.attr("href")?.removePrefix("./") ?: continue
                if (path.substringAfterLast('.').lowercase() in DocxReader.webImages) return "<img src=\"${Html.url(path)}\">"
                notes += "Some pictures are in a format that can't be shown."
            }
            "text-box" -> sb.append("<div>").append(blocks(k)).append("</div>")
            "object" -> notes += "Charts and embedded objects are not drawn."
            "p", "list" -> return sb.append(blocks(f)).toString()
            "frame", "custom-shape", "g" -> sb.append(frame(k))
        }
        return sb.toString()
    }

    private fun inline(e: Element, isBijoy: Boolean): String {
        val sb = StringBuilder()
        var n: Node? = e.firstChild
        while (n != null) {
            if (n.nodeType == Node.TEXT_NODE) {
                val t = n.nodeValue.replace(Regex("\\s+"), " ")
                sb.append(Html.esc(if (isBijoy) Bijoy.toUnicode(t) else t))
            } else if (n is Element) when (n.ln) {
                "span" -> {
                    val st = n.attr("style-name") ?: ""
                    val css = spans[st] ?: ""
                    sb.append("<span style=\"$css\">")
                    if (st in bijoy && n.kids.isEmpty()) {
                        // Neighbouring pieces that look the same are joined, so syllables cut in two still convert.
                        val text = StringBuilder(n.text)
                        while (true) {
                            val next = n!!.nextSibling as? Element ?: break
                            val ns = next.attr("style-name") ?: ""
                            if (next.ln != "span" || next.kids.isNotEmpty() || ns !in bijoy || (spans[ns] ?: "") != css) break
                            text.append(next.text)
                            n = next
                        }
                        sb.append(Html.esc(Bijoy.toUnicode(text.toString())))
                    } else sb.append(inline(n, st in bijoy || isBijoy))
                    sb.append("</span>")
                }
                "a" -> { val h = n.attr("href") ?: ""; sb.append(if (h.startsWith("http")) "<a href=\"${Html.esc(h)}\">${inline(n, isBijoy)}</a>" else inline(n, isBijoy)) }
                "s" -> sb.append("&nbsp;".repeat((n.attr("c")?.toIntOrNull() ?: 1).coerceAtMost(200)))
                "tab" -> sb.append("&emsp;")
                "line-break" -> sb.append("<br>")
                "note" -> n.find("note-body")?.let { sb.append(" <small>[").append(blocks(it).replace(Regex("</?div[^>]*>"), "")).append("]</small>") }
                "frame", "custom-shape", "g" -> sb.append(frame(n))
                "annotation", "bookmark", "bookmark-start", "bookmark-end", "soft-page-break" -> {}
                else -> sb.append(inline(n, isBijoy))
            }
            n = n.nextSibling
        }
        return sb.toString()
    }

    private fun sheet(t: Element): SheetData {
        val out = SheetData(t.attr("name") ?: "Sheet")
        var r = 0
        for (row in rows(t)) {
            val times = row.attr("number-rows-repeated")?.toIntOrNull() ?: 1
            var c = 0
            val cells = java.util.TreeMap<Int, SheetCell>()
            for (cell in row.kids) {
                val rep = cell.attr("number-columns-repeated")?.toIntOrNull() ?: 1
                val text = cell.kids.filter { it.ln == "p" }.joinToString("\n") { it.text }
                if (text.isNotEmpty() && c < SheetHtml.MAX_COLS) {
                    val st = cell.attr("style-name") ?: ""
                    val right = cell.attr("value-type") in setOf("float", "percentage", "currency", "date", "time")
                    repeat(rep.coerceAtMost(SheetHtml.MAX_COLS - c)) { cells[c + it] = SheetCell(if (st in bijoy) Bijoy.toUnicode(text) else text, right, (spans[st] ?: "").replace(Regex("font-size:[^;]*;"), "")) }
                    val cs = cell.attr("number-columns-spanned")?.toIntOrNull() ?: 1; val rs = cell.attr("number-rows-spanned")?.toIntOrNull() ?: 1
                    if (cs > 1 || rs > 1) out.merges += intArrayOf(r, c, r + rs - 1, c + cs - 1)
                }
                c += rep
            }
            if (cells.isNotEmpty()) {
                if (out.rows.size + times > SheetHtml.MAX_ROWS) { out.cut = true; break }
                repeat(times) { out.rows[r + it] = cells }
            }
            r += times
        }
        return out
    }
}
