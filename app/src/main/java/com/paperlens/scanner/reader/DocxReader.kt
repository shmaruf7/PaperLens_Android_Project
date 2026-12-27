package com.paperlens.scanner.reader

import org.w3c.dom.Element
import java.io.File

/** Word (.docx) → web page: styles, lists, tables, pictures, text boxes, headers, footnotes. */
internal class DocxReader(private val file: File) {

    private data class R(
        val bold: Boolean? = null, val italic: Boolean? = null, val underline: Boolean? = null, val strike: Boolean? = null,
        val color: String? = null, val size: Float? = null, val font: String? = null, val highlight: String? = null,
        val vert: String? = null, val caps: Boolean? = null, val hidden: Boolean? = null,
    ) {
        fun over(o: R) = R(
            o.bold ?: bold, o.italic ?: italic, o.underline ?: underline, o.strike ?: strike, o.color ?: color, o.size ?: size,
            o.font ?: font, o.highlight ?: highlight, o.vert ?: vert, o.caps ?: caps, o.hidden ?: hidden,
        )
    }

    private data class P(
        val align: String? = null, val left: Int? = null, val first: Int? = null, val before: Int? = null, val after: Int? = null,
        val numId: String? = null, val level: Int? = null, val outline: Int? = null, val fill: String? = null,
        val breakBefore: Boolean? = null, val rtl: Boolean? = null,
    ) {
        fun over(o: P) = P(
            o.align ?: align, o.left ?: left, o.first ?: first, o.before ?: before, o.after ?: after,
            o.numId ?: numId, o.level ?: level, o.outline ?: outline, o.fill ?: fill, o.breakBefore ?: breakBefore, o.rtl ?: rtl,
        )
    }

    private class Style(val base: String?, val p: P, val r: R, val borders: Boolean?)
    private class Level(val fmt: String, val text: String, val start: Int, val p: P)

    private lateinit var pkg: Pkg
    private val styles = HashMap<String, Style>()
    private var defaultStyle: String? = null
    private var docP = P()
    private var docR = R()
    private val levels = HashMap<String, Map<Int, Level>>()
    private val abstractOf = HashMap<String, String>()
    private val counters = HashMap<String, IntArray>()
    private var themeMinor: String? = null
    private var themeMajor: String? = null
    private var rels: Map<String, String> = emptyMap()
    private val notes = LinkedHashSet<String>()
    private val footnotes = ArrayList<Pair<String, String>>() // part, id

    fun read(): WebDoc = Pkg(file).use { p ->
        pkg = p
        val main = p.rels("").values.firstOrNull { it.endsWith("document.xml") || it.endsWith("document2.xml") } ?: "word/document.xml"
        val doc = p.xml(main) ?: throw ReadException("This Word file is damaged.")
        val dir = main.substringBeforeLast('/', "")
        val mainRels = p.rels(main)
        p.xml("$dir/theme/theme1.xml")?.let { t ->
            themeMinor = t.find("minorFont")?.kid("latin")?.attr("typeface")
            themeMajor = t.find("majorFont")?.kid("latin")?.attr("typeface")
        }
        p.xml("$dir/styles.xml")?.let(::readStyles)
        p.xml("$dir/numbering.xml")?.let(::readNumbering)

        val body = doc.kid("body") ?: throw ReadException("This Word file is damaged.")
        val sb = StringBuilder()
        // The letterhead usually lives in the header of the first page.
        val sect = body.find("sectPr")
        fun part(tag: String, css: String) {
            val refs = sect?.kids.orEmpty().filter { it.ln == tag }
            val titlePage = sect?.kid("titlePg")?.let { on(it) } == true
            val ref = (if (titlePage) refs.firstOrNull { it.attr("type") == "first" } else null) ?: refs.firstOrNull { it.attr("type") == "default" } ?: return
            val path = mainRels[ref.rel("id")] ?: return
            rels = p.rels(path)
            val html = p.xml(path)?.let { blocks(it) } ?: return
            if (html.contains("<img") || html.replace(Regex("<[^>]+>"), "").isNotBlank()) sb.append("<div class=\"hf $css\">").append(html).append("</div>")
        }
        part("headerReference", "")
        rels = mainRels
        sb.append(blocks(body))
        val shown = footnotes.toList()
        if (shown.isNotEmpty()) {
            sb.append("<hr>")
            shown.forEachIndexed { i, (part, id) ->
                val path = "$dir/$part.xml"
                rels = p.rels(path)
                val note = p.xml(path)?.kids?.firstOrNull { it.attr("id") == id } ?: return@forEachIndexed
                sb.append("<div style=\"display:flex;font-size:.9em\"><sup>${i + 1}</sup><div>").append(blocks(note)).append("</div></div>")
            }
        }
        part("footerReference", "ft")
        WebDoc(Html.page(sb.toString()), notes.toList(), Pkg.resources(file))
    }

    // ---------------- styles and numbering ----------------

    private fun on(e: Element) = e.attr("val").let { it == null || it !in setOf("0", "false", "off", "none") }

    private fun rPr(e: Element?): R {
        if (e == null) return R()
        var r = R()
        for (k in e.kids) r = when (k.ln) {
            "b" -> r.copy(bold = on(k))
            "i" -> r.copy(italic = on(k))
            "u" -> r.copy(underline = on(k))
            "strike", "dstrike" -> r.copy(strike = on(k))
            "color" -> r.copy(color = Html.color(k.attr("val")) ?: r.color)
            "sz" -> r.copy(size = k.attr("val")?.toFloatOrNull()?.div(2))
            "rFonts" -> r.copy(
                font = k.attr("ascii") ?: k.attr("hAnsi") ?: when {
                    k.attr("asciiTheme")?.startsWith("major") == true -> themeMajor
                    k.attr("asciiTheme") != null -> themeMinor
                    else -> null
                } ?: r.font,
            )
            "highlight" -> r.copy(highlight = k.attr("val")?.takeIf { it.matches(Regex("[A-Za-z]+")) && it != "none" })
            "shd" -> r.copy(highlight = r.highlight ?: Html.color(k.attr("fill")))
            "vertAlign" -> r.copy(vert = k.attr("val"))
            "caps", "smallCaps" -> r.copy(caps = on(k))
            "vanish" -> r.copy(hidden = on(k))
            else -> r
        }
        return r
    }

    private fun pPr(e: Element?): P {
        if (e == null) return P()
        var p = P()
        for (k in e.kids) p = when (k.ln) {
            "jc" -> p.copy(align = when (k.attr("val")) { "center" -> "center"; "right", "end" -> "right"; "both", "distribute" -> "justify"; else -> "left" })
            "ind" -> p.copy(
                left = (k.attr("left") ?: k.attr("start"))?.toIntOrNull(),
                first = k.attr("hanging")?.toIntOrNull()?.let { -it } ?: k.attr("firstLine")?.toIntOrNull(),
            )
            "spacing" -> p.copy(before = k.attr("before")?.toIntOrNull(), after = k.attr("after")?.toIntOrNull())
            "numPr" -> p.copy(numId = k.kid("numId")?.attr("val"), level = k.kid("ilvl")?.attr("val")?.toIntOrNull())
            "outlineLvl" -> p.copy(outline = k.attr("val")?.toIntOrNull())
            "shd" -> p.copy(fill = Html.color(k.attr("fill")))
            "pageBreakBefore" -> p.copy(breakBefore = on(k))
            "bidi" -> p.copy(rtl = on(k))
            else -> p
        }
        return p
    }

    private fun borders(tblPr: Element?): Boolean? = tblPr?.kid("tblBorders")?.kids?.any { it.attr("val") !in setOf("nil", "none") }

    private fun readStyles(root: Element) {
        root.kid("docDefaults")?.let { docR = rPr(it.path("rPrDefault", "rPr")); docP = pPr(it.path("pPrDefault", "pPr")) }
        root.kids.filter { it.ln == "style" }.forEach { s ->
            val id = s.attr("styleId") ?: return@forEach
            styles[id] = Style(s.kid("basedOn")?.attr("val"), pPr(s.kid("pPr")), rPr(s.kid("rPr")), borders(s.kid("tblPr")))
            if (s.attr("type") == "paragraph" && s.attr("default") in setOf("1", "true")) defaultStyle = id
        }
    }

    private fun chain(id: String?): List<Style> {
        val out = ArrayList<Style>()
        var s = styles[id]
        while (s != null && out.size < 20) { out.add(0, s); s = styles[s.base] }
        return out
    }

    private fun readNumbering(root: Element) {
        fun level(l: Element) = (l.attr("ilvl")?.toIntOrNull() ?: 0) to Level(
            l.kid("numFmt")?.attr("val") ?: "decimal", l.kid("lvlText")?.attr("val") ?: "",
            l.kid("start")?.attr("val")?.toIntOrNull() ?: 1, pPr(l.kid("pPr")),
        )
        val abs = root.kids.filter { it.ln == "abstractNum" }.associate { a ->
            a.attr("abstractNumId") to a.kids.filter { it.ln == "lvl" }.associate { level(it) }
        }
        root.kids.filter { it.ln == "num" }.forEach { n ->
            val id = n.attr("numId") ?: return@forEach
            val a = n.kid("abstractNumId")?.attr("val") ?: return@forEach
            val own = n.kids.filter { it.ln == "lvlOverride" }
            levels[id] = abs[a].orEmpty() + own.mapNotNull { o -> o.kid("lvl")?.let(::level) }
            // Lists that restart get their own counter.
            abstractOf[id] = if (own.any { it.kid("startOverride") != null }) "n$id" else a
        }
    }

    private fun label(numId: String, lvl: Int): String? {
        val defs = levels[numId] ?: return null
        val def = defs[lvl] ?: return null
        val count = counters.getOrPut(abstractOf[numId] ?: numId) { IntArray(10) { -1 } }
        count[lvl] = if (count[lvl] < 0) def.start else count[lvl] + 1
        for (i in lvl + 1 until count.size) count[i] = -1
        if (def.fmt == "none") return ""
        if (def.fmt == "bullet") return def.text.map { c ->
            when (c) { '\uF0B7', '\uF0A7', '\uF0FC', '\uF0D8', 'o', '\u00B7' -> when (c) { '\uF0A7' -> '▪'; '\uF0FC' -> '✓'; '\uF0D8' -> '➢'; 'o' -> '◦'; else -> '•' }
                in '\uE000'..'\uF8FF' -> '•'; else -> c }
        }.joinToString("")
        return Regex("%(\\d)").replace(def.text) { m ->
            val i = m.groupValues[1].toInt() - 1
            val d = defs[i]
            number(if (count[i] < 0) d?.start ?: 1 else count[i], d?.fmt ?: "decimal")
        }
    }

    // ---------------- content ----------------

    private fun blocks(parent: Element): String {
        val sb = StringBuilder()
        for (k in parent.kids) when (k.ln) {
            "p" -> sb.append(paragraph(k))
            "tbl" -> sb.append(table(k))
            "sdt" -> k.kid("sdtContent")?.let { sb.append(blocks(it)) }
            "customXml", "ins", "moveTo" -> sb.append(blocks(k))
            "AlternateContent" -> (k.kid("Choice") ?: k.kid("Fallback"))?.let { sb.append(blocks(it)) }
            "altChunk" -> notes += "This file embeds another document that isn't shown."
        }
        return sb.toString()
    }

    private class Run(val html: String?, val text: StringBuilder, val r: R, val link: String?)

    private fun paragraph(e: Element): String {
        val pr = e.kid("pPr")
        val styleId = pr?.kid("pStyle")?.attr("val") ?: defaultStyle
        val chain = chain(styleId)
        var p = docP
        var r = docR
        chain.forEach { p = p.over(it.p); r = r.over(it.r) }
        val own = pPr(pr)
        val numId = own.numId ?: p.numId
        val lvl = (own.level ?: p.level ?: 0).coerceIn(0, 8)
        if (numId != null && numId != "0") levels[numId]?.get(lvl)?.let { p = p.over(it.p) }
        p = p.over(own)

        val runs = ArrayList<Run>()
        inline(e, r, null, runs)
        val sb = StringBuilder()
        if (numId != null && numId != "0") label(numId, lvl)?.takeIf { it.isNotEmpty() }?.let { sb.append("<span style=\"display:inline-block;min-width:1.6em\">${Html.esc(it)}&nbsp;</span>") }
        runs.forEach { run -> sb.append(run.html ?: span(run)) }

        val css = StringBuilder()
        p.align?.let { if (it != "left") css.append("text-align:$it;") }
        // Word indents are wide for a phone, so they are kept in proportion but smaller.
        p.left?.takeIf { it > 0 }?.let { css.append("margin-left:${minOf(it / 24f, 90f)}px;") }
        p.first?.takeIf { it != 0 && (it > 0 || p.left ?: 0 > 0) }?.let { css.append("text-indent:${maxOf(it / 24f, -minOf((p.left ?: 0) / 24f, 90f))}px;") }
        p.before?.let { css.append("padding-top:${it / 15f}px;") }
        p.after?.let { css.append("padding-bottom:${it / 15f}px;") }
        p.fill?.let { css.append("background:$it;") }
        val level = p.outline ?: Regex("^Heading(\\d)$").find(styleId ?: "")?.groupValues?.get(1)?.toInt()?.minus(1)
        val role = if (level != null && level < 9) " role=heading aria-level=${level + 1}" else ""
        val brk = if (p.breakBefore == true) "<div class=pb></div>" else ""
        return "$brk<div$role${if (p.rtl == true) " dir=rtl" else ""} style=\"$css\">${sb.ifEmpty { "<br>" }}</div>"
    }

    private fun span(run: Run): String {
        val r = run.r
        if (r.hidden == true || run.text.isEmpty()) return ""
        val raw = run.text.toString()
        val text = Html.esc(if (Bijoy.isBijoyFont(r.font)) Bijoy.toUnicode(raw) else raw).replace("\n", "<br>")
        val css = StringBuilder()
        if (r.bold == true) css.append("font-weight:bold;")
        if (r.italic == true) css.append("font-style:italic;")
        if (r.underline == true || r.strike == true)
            css.append("text-decoration:${if (r.underline == true) "underline " else ""}${if (r.strike == true) "line-through" else ""};")
        r.color?.let { css.append("color:$it;") }
        // 11 pt body text reads well at 16 px on a phone.
        r.size?.let { css.append("font-size:${"%.1f".format(java.util.Locale.US, it * 16 / 11)}px;") }
        r.highlight?.let { css.append("background:$it;") }
        if (r.caps == true) css.append("text-transform:uppercase;")
        r.font?.let { f -> if (serif.any { f.contains(it, true) }) css.append("font-family:serif;") else if (f.contains("Courier") || f.contains("Consolas")) css.append("font-family:monospace;") }
        var h = if (css.isEmpty()) text else "<span style=\"$css\">$text</span>"
        if (r.vert == "superscript") h = "<sup>$h</sup>" else if (r.vert == "subscript") h = "<sub>$h</sub>"
        return if (run.link != null) "<a href=\"${Html.esc(run.link)}\">$h</a>" else h
    }

    private fun inline(parent: Element, base: R, link: String?, out: MutableList<Run>) {
        var fieldDepth = 0
        var inInstr = false
        fun raw(html: String) { out += Run(html, StringBuilder(), base, null) }
        fun text(s: String, r: R) {
            val last = out.lastOrNull()
            // Runs that look the same are joined, so Bijoy syllables cut in two still convert.
            if (last != null && last.html == null && last.r == r && last.link == link) last.text.append(s)
            else out += Run(null, StringBuilder(s), r, link)
        }
        fun content(k: Element, r: R) {
            when (k.ln) {
                "fldChar" -> when (k.attr("fldCharType")) {
                    "begin" -> { fieldDepth++; inInstr = true }
                    "separate" -> inInstr = false
                    "end" -> { fieldDepth--; inInstr = false }
                }
                "t" -> if (!inInstr) text(k.text, r)
                "tab", "ptab" -> text("\t", r)
                "noBreakHyphen" -> text("\u2011", r)
                "br" -> if (k.attr("type") == "page") raw("<div class=pb></div>") else text("\n", r)
                "cr" -> text("\n", r)
                "sym" -> k.attr("char")?.toIntOrNull(16)?.let { c ->
                    text(when (c) { 0xF0FC, 0xF0FE -> "✓"; 0xF0A8, 0xF06F -> "☐"; 0xF052 -> "☑"; 0xF0E0 -> "→"; in 0xE000..0xF8FF -> "•"; else -> String(Character.toChars(c)) }, r)
                }
                "drawing" -> raw(drawing(k))
                "pict", "object" -> raw(vml(k))
                "footnoteReference", "endnoteReference" -> {
                    footnotes += (if (k.ln[0] == 'f') "footnotes" else "endnotes") to (k.attr("id") ?: "")
                    raw("<sup>${footnotes.size}</sup>")
                }
                "AlternateContent" -> {
                    val choice = k.kid("Choice")
                    val use = if (choice?.find("txbxContent") != null || choice?.find("blip") != null) choice else k.kid("Fallback") ?: choice
                    use?.kids?.forEach { content(it, r) }
                }
            }
        }
        for (k in parent.kids) when (k.ln) {
            "r" -> {
                val pr = k.kid("rPr")
                var r = base
                pr?.kid("rStyle")?.attr("val")?.let { id -> chain(id).forEach { r = r.over(it.r) } }
                r = r.over(rPr(pr))
                k.kids.forEach { content(it, r) }
            }
            "hyperlink" -> {
                val target = rels[k.rel("id")]?.takeIf { it.startsWith("http") || it.startsWith("mailto:") } ?: k.attr("anchor")?.let { null }
                inline(k, base, target ?: link, out)
            }
            "ins", "moveTo", "smartTag", "customXml", "dir", "bdo" -> inline(k, base, link, out)
            "fldSimple" -> inline(k, base, link, out)
            "sdt" -> k.kid("sdtContent")?.let { inline(it, base, link, out) }
            "oMath", "oMathPara" -> raw("<i>${math(k)}</i>")
            "AlternateContent" -> (k.kid("Choice") ?: k.kid("Fallback"))?.let { inline(it, base, link, out) }
        }
    }

    private fun drawing(e: Element): String {
        val sb = StringBuilder()
        val ext = e.find("extent")
        e.findAll("txbxContent").forEach { sb.append("<div class=box>").append(blocks(it)).append("</div>") }
        val blips = e.findAll("blip")
        blips.forEach { b ->
            val target = rels[b.rel("embed")] ?: return@forEach
            sb.append(image(target, if (blips.size == 1) ext?.attr("cx")?.toLongOrNull()?.div(9525) else null))
        }
        if (sb.isEmpty()) {
            val uri = e.find("graphicData")?.attr("uri") ?: ""
            val what = when { uri.endsWith("chart") -> "Chart"; uri.endsWith("diagram") -> "SmartArt diagram"; else -> null }
            if (what != null) { notes += "Charts and SmartArt diagrams are not drawn."; sb.append("<span class=miss>$what (not shown)</span>") }
        }
        return sb.toString()
    }

    private fun vml(e: Element): String {
        val sb = StringBuilder()
        e.findAll("txbxContent").forEach { sb.append("<div class=box>").append(blocks(it)).append("</div>") }
        e.findAll("imagedata").forEach { i -> rels[i.rel("id")]?.let { sb.append(image(it, null)) } }
        return sb.toString()
    }

    private fun image(path: String, width: Long?): String {
        val ext = path.substringAfterLast('.').lowercase()
        if (ext !in webImages) {
            notes += "Pictures in Windows drawing formats (EMF, WMF, TIFF) are not shown."
            return "<span class=miss>Picture (${Html.esc(ext.uppercase())}, not shown)</span>"
        }
        return "<img src=\"${Html.url(path)}\"${if (width != null && width > 0) " style=\"width:${width}px\"" else ""}>"
    }

    private fun math(e: Element): String {
        val sb = StringBuilder()
        for (k in e.kids) when (k.ln) {
            "t" -> sb.append(Html.esc(k.text))
            "f" -> sb.append("(${math(k.kid("num") ?: continue)})/(${math(k.kid("den") ?: continue)})")
            "sSup" -> sb.append(k.kid("e")?.let(::math) ?: "").append("<sup>${k.kid("sup")?.let(::math) ?: ""}</sup>")
            "sSub" -> sb.append(k.kid("e")?.let(::math) ?: "").append("<sub>${k.kid("sub")?.let(::math) ?: ""}</sub>")
            "sSubSup" -> sb.append(k.kid("e")?.let(::math) ?: "").append("<sub>${k.kid("sub")?.let(::math) ?: ""}</sub><sup>${k.kid("sup")?.let(::math) ?: ""}</sup>")
            "rad" -> sb.append("√(${k.kid("e")?.let(::math) ?: ""})")
            "nary" -> sb.append(k.path("naryPr", "chr")?.attr("val")?.let(Html::esc) ?: "∫")
                .append("<sub>${k.kid("sub")?.let(::math) ?: ""}</sub><sup>${k.kid("sup")?.let(::math) ?: ""}</sup>${k.kid("e")?.let(::math) ?: ""}")
            "d" -> sb.append("(").append(k.kids.filter { it.ln == "e" }.joinToString(", ") { math(it) }).append(")")
            else -> sb.append(math(k))
        }
        return sb.toString()
    }

    private class Cell(val e: Element, val col: Int, val span: Int, val merge: String?)

    private fun table(t: Element): String {
        val pr = t.kid("tblPr")
        val lined = borders(pr) ?: chain(pr?.kid("tblStyle")?.attr("val")).mapNotNull { it.borders }.lastOrNull() ?: false
        val grid = t.kid("tblGrid")?.kids.orEmpty().map { it.attr("w")?.toIntOrNull() ?: 0 }
        val total = grid.sum().coerceAtLeast(1)
        fun rowsOf(e: Element): List<Element> = e.kids.flatMap { k ->
            when (k.ln) { "tr" -> listOf(k); "sdt" -> k.kid("sdtContent")?.let(::rowsOf).orEmpty(); "customXml", "ins" -> rowsOf(k); else -> emptyList() }
        }
        fun cellsOf(e: Element): List<Element> = e.kids.flatMap { k ->
            when (k.ln) { "tc" -> listOf(k); "sdt" -> k.kid("sdtContent")?.let(::cellsOf).orEmpty(); "customXml" -> cellsOf(k); else -> emptyList() }
        }
        val rows = rowsOf(t).map { tr ->
            var col = tr.path("trPr", "gridBefore")?.attr("val")?.toIntOrNull() ?: 0
            cellsOf(tr).map { tc ->
                val p = tc.kid("tcPr")
                val span = p?.kid("gridSpan")?.attr("val")?.toIntOrNull()?.coerceIn(1, 100) ?: 1
                val merge = p?.kid("vMerge")?.let { it.attr("val") ?: "continue" }
                Cell(tc, col, span, merge).also { col += span }
            }
        }
        val sb = StringBuilder("<div class=w><table${if (lined) " class=g" else ""} style=\"width:100%;margin:4px 0\">")
        rows.forEachIndexed { i, cells ->
            sb.append("<tr>")
            var col = 0
            for (c in cells) {
                if (c.col > col) sb.append("<td colspan=${c.col - col} style=\"border:0\"></td>")
                col = c.col + c.span
                if (c.merge == "continue") continue
                var down = 1
                if (c.merge == "restart") while (rows.getOrNull(i + down)?.any { it.col == c.col && it.merge == "continue" } == true) down++
                val p = c.e.kid("tcPr")
                val css = StringBuilder()
                Html.color(p?.kid("shd")?.attr("fill"))?.let { css.append("background:$it;") }
                when (p?.kid("vAlign")?.attr("val")) { "center" -> css.append("vertical-align:middle;"); "bottom" -> css.append("vertical-align:bottom;") }
                p?.kid("tcBorders")?.kids?.forEach { b ->
                    val side = when (b.ln) { "start" -> "left"; "end" -> "right"; "top", "left", "right", "bottom" -> b.ln; else -> return@forEach }
                    css.append("border-$side:${if (b.attr("val") in setOf("nil", "none")) "0" else "1px solid #888"};")
                }
                if (i == 0 || c.span == 1) grid.drop(c.col).take(c.span).sum().takeIf { it > 0 }?.let { css.append("width:${it * 100 / total}%;") }
                sb.append("<td${if (c.span > 1) " colspan=${c.span}" else ""}${if (down > 1) " rowspan=$down" else ""} style=\"$css\">")
                    .append(blocks(c.e)).append("</td>")
            }
            sb.append("</tr>")
        }
        return sb.append("</table></div>").toString()
    }

    companion object {
        private val serif = listOf("Times", "Cambria", "Georgia", "Garamond", "Serif", "Book Antiqua")
        val webImages = setOf("png", "jpg", "jpeg", "jfif", "gif", "bmp", "webp", "svg")

        fun number(n: Int, fmt: String): String = when (fmt) {
            "lowerLetter" -> letters(n)
            "upperLetter" -> letters(n).uppercase()
            "lowerRoman" -> roman(n).lowercase()
            "upperRoman" -> roman(n)
            "decimalZero" -> n.toString().padStart(2, '0')
            else -> n.toString()
        }

        private fun letters(n: Int): String = if (n < 1) "" else ('a' + (n - 1) % 26).toString().repeat((n - 1) / 26 + 1)

        private fun roman(n: Int): String {
            var v = n
            val sb = StringBuilder()
            for ((x, s) in listOf(1000 to "M", 900 to "CM", 500 to "D", 400 to "CD", 100 to "C", 90 to "XC", 50 to "L", 40 to "XL", 10 to "X", 9 to "IX", 5 to "V", 4 to "IV", 1 to "I"))
                while (v >= x) { sb.append(s); v -= x }
            return sb.toString()
        }
    }
}
