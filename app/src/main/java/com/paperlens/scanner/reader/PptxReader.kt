package com.paperlens.scanner.reader

import org.w3c.dom.Element
import java.io.File
import java.util.Locale

/** PowerPoint (.pptx) → one box per slide, with text, pictures, shapes and tables at their real positions. */
internal class PptxReader(private val file: File) {

    /** Offset and scale that groups apply to the shapes inside them. */
    private class Xf(val ox: Double = 0.0, val oy: Double = 0.0, val sx: Double = 1.0, val sy: Double = 1.0)

    private class Box(val x: Double, val y: Double, val w: Double, val h: Double, val rot: Double, val flipH: Boolean, val flipV: Boolean)

    private class Part(val root: Element?, val rels: Map<String, String>) {
        val tree: Element? = root?.path("cSld", "spTree")
    }

    private lateinit var pkg: Pkg
    private var scale = 1.0
    private var theme: Map<String, String> = emptyMap()
    private var clrMap: Map<String, String> = emptyMap()
    private var fontMinor: String? = null
    private var fontMajor: String? = null
    private val notes = LinkedHashSet<String>()

    fun read(): WebDoc = Pkg(file).use { p ->
        pkg = p
        val main = p.rels("").values.firstOrNull { it.endsWith("presentation.xml") } ?: "ppt/presentation.xml"
        val pres = p.xml(main) ?: throw ReadException("This PowerPoint file is damaged.")
        val rels = p.rels(main)
        val w = pres.kid("sldSz")?.attr("cx")?.toDoubleOrNull() ?: 9144000.0
        val h = pres.kid("sldSz")?.attr("cy")?.toDoubleOrNull() ?: 6858000.0
        scale = WIDTH / w
        val sb = StringBuilder()
        val slides = pres.kid("sldIdLst")?.kids.orEmpty().mapNotNull { rels[it.rel("id")] }
        val parts = HashMap<String, Part>()
        fun part(path: String?) = path?.let { parts.getOrPut(it) { Part(p.xml(it), p.rels(it)) } }
        slides.forEachIndexed { i, path ->
            val slide = Part(p.xml(path), p.rels(path))
            if (slide.root == null) return@forEachIndexed
            val layout = part(slide.rels.values.firstOrNull { "slideLayouts/" in it })
            val master = part(layout?.rels?.values?.firstOrNull { "slideMasters/" in it })
            readTheme(master, slide, layout)
            val bg = listOf(slide, layout, master).firstNotNullOfOrNull { background(it) } ?: "background:#fff;"
            val hidden = slide.root.attr("show") == "0"
            sb.append("<div class=no>Slide ${i + 1} of ${slides.size}${if (hidden) " (hidden)" else ""}</div>")
            sb.append("<div class=slide style=\"width:${WIDTH.toInt()}px;height:${px(h)}px;$bg\">")
            val showMaster = slide.root.attr("showMasterSp") != "0"
            if (showMaster && layout?.root?.attr("showMasterSp") != "0") master?.let { shapes(it.tree, it, null, null, Xf(), sb, decoration = true) }
            if (showMaster) layout?.let { shapes(it.tree, it, null, master, Xf(), sb, decoration = true) }
            shapes(slide.tree, slide, layout, master, Xf(), sb, decoration = false)
            sb.append("</div>")
            if (slide.root.kid("timing") != null) notes += "Animations and transitions are not played."
        }
        if (slides.isEmpty()) throw ReadException("This presentation has no slides.")
        val css = "body{padding:8px;background:#e8eaed}.no{font-size:22px;color:#555;margin:14px 4px 6px}" +
            ".slide{position:relative;overflow:hidden;box-shadow:0 1px 4px #0004;line-height:1.2}" +
            ".s{position:absolute;display:flex;flex-direction:column}.slide table{border-collapse:collapse;max-width:none}.slide img{max-width:none}"
        WebDoc(Html.page(sb.toString(), css, "width=${WIDTH.toInt() + 16}"), notes.toList(), Pkg.resources(file))
    }

    private fun n(v: Double) = String.format(Locale.US, "%.1f", v)
    private fun px(emu: Double) = n(emu * scale)

    // ---------------- colours ----------------

    private fun readTheme(master: Part?, slide: Part, layout: Part?) {
        val t = master?.rels?.values?.firstOrNull { "theme/" in it }?.let { pkg.xml(it) }
        theme = t?.find("clrScheme")?.kids.orEmpty().mapNotNull { c ->
            val v = c.kids.firstOrNull() ?: return@mapNotNull null
            c.ln to (v.attr("lastClr") ?: v.attr("val") ?: return@mapNotNull null)
        }.toMap()
        fontMajor = t?.find("majorFont")?.kid("latin")?.attr("typeface")
        fontMinor = t?.find("minorFont")?.kid("latin")?.attr("typeface")
        val map = slide.root?.path("clrMapOvr", "overrideClrMapping") ?: layout?.root?.path("clrMapOvr", "overrideClrMapping") ?: master?.root?.kid("clrMap")
        clrMap = buildMap { map?.attributes?.let { a -> for (i in 0 until a.length) put(a.item(i).nodeName, a.item(i).nodeValue) } }
    }

    /** Reads the colour element inside [e] (solidFill, gs, fontRef…). */
    private fun color(e: Element?): String? {
        val c = e?.kids?.firstOrNull { it.ln.endsWith("Clr") } ?: return null
        val hex = when (c.ln) {
            "srgbClr" -> c.attr("val")
            "schemeClr" -> c.attr("val")?.let { v -> theme[clrMap[v] ?: v] ?: theme[mapOf("bg1" to "lt1", "tx1" to "dk1", "bg2" to "lt2", "tx2" to "dk2")[v] ?: v] }
            "sysClr" -> c.attr("lastClr")
            "prstClr" -> mapOf("black" to "000000", "white" to "FFFFFF", "red" to "FF0000", "blue" to "0000FF", "green" to "008000", "yellow" to "FFFF00")[c.attr("val")]
            else -> null
        }?.takeIf { it.matches(Regex("[0-9A-Fa-f]{6}")) } ?: return null
        var (r, g, b) = listOf(0, 2, 4).map { hex.substring(it, it + 2).toInt(16) / 255.0 }
        var alpha = 1.0
        for (m in c.kids) {
            val v = (m.attr("val")?.toDoubleOrNull() ?: continue) / 100000
            when (m.ln) {
                "lumMod", "lumOff" -> {
                    val hsl = toHsl(r, g, b)
                    hsl[2] = (if (m.ln == "lumMod") hsl[2] * v else hsl[2] + v).coerceIn(0.0, 1.0)
                    val o = toRgb(hsl); r = o[0]; g = o[1]; b = o[2]
                }
                "shade" -> { r *= v; g *= v; b *= v }
                "tint" -> { r = r * v + 1 - v; g = g * v + 1 - v; b = b * v + 1 - v }
                "alpha" -> alpha = v
            }
        }
        val i = listOf(r, g, b).map { (it.coerceIn(0.0, 1.0) * 255).toInt() }
        return if (alpha < 1) "rgba(${i[0]},${i[1]},${i[2]},${n(alpha)})" else "rgb(${i[0]},${i[1]},${i[2]})"
    }

    private fun toHsl(r: Double, g: Double, b: Double): DoubleArray {
        val max = maxOf(r, g, b); val min = minOf(r, g, b); val l = (max + min) / 2; val d = max - min
        if (d == 0.0) return doubleArrayOf(0.0, 0.0, l)
        val s = if (l > 0.5) d / (2 - max - min) else d / (max + min)
        val h = when (max) { r -> (g - b) / d + (if (g < b) 6 else 0); g -> (b - r) / d + 2; else -> (r - g) / d + 4 } / 6
        return doubleArrayOf(h, s, l)
    }

    private fun toRgb(c: DoubleArray): DoubleArray {
        val (h, s, l) = c
        if (s == 0.0) return doubleArrayOf(l, l, l)
        val q = if (l < 0.5) l * (1 + s) else l + s - l * s
        val p = 2 * l - q
        fun f(t0: Double): Double { val t = (t0 + 1) % 1; return when { t < 1 / 6.0 -> p + (q - p) * 6 * t; t < .5 -> q; t < 2 / 3.0 -> p + (q - p) * (2 / 3.0 - t) * 6; else -> p } }
        return doubleArrayOf(f(h + 1 / 3.0), f(h), f(h - 1 / 3.0))
    }

    /** CSS background for a fill defined directly in [pr]; "" for "no fill"; null when nothing is said. */
    private fun fill(pr: Element?, rels: Map<String, String>): String? {
        for (k in pr?.kids.orEmpty()) when (k.ln) {
            "noFill" -> return ""
            "solidFill" -> return color(k)?.let { "background:$it;" }
            "gradFill" -> {
                val stops = k.kid("gsLst")?.kids.orEmpty().sortedBy { it.attr("pos")?.toIntOrNull() ?: 0 }
                    .mapNotNull { s -> color(s)?.let { "$it ${(s.attr("pos")?.toIntOrNull() ?: 0) / 1000}%" } }
                val angle = (k.kid("lin")?.attr("ang")?.toDoubleOrNull() ?: 5400000.0) / 60000 + 90
                if (stops.size >= 2) return "background:linear-gradient(${n(angle)}deg,${stops.joinToString(",")});"
            }
            "blipFill" -> k.kid("blip")?.rel("embed")?.let { rels[it] }?.let { if (it.substringAfterLast('.').lowercase() in DocxReader.webImages) return "background:url('${Html.url(it)}') center/100% 100%;" }
        }
        return null
    }

    private fun background(p: Part?): String? {
        val bg = p?.root?.path("cSld", "bg") ?: return null
        bg.kid("bgPr")?.let { return fill(it, p.rels) }
        return color(bg.kid("bgRef"))?.let { "background:$it;" }
    }

    // ---------------- shapes ----------------

    private fun box(xfrm: Element?, xf: Xf): Box? {
        val off = xfrm?.kid("off") ?: return null
        val ext = xfrm.kid("ext") ?: return null
        fun d(e: Element, a: String) = e.attr(a)?.toDoubleOrNull() ?: 0.0
        return Box(
            xf.ox + d(off, "x") * xf.sx, xf.oy + d(off, "y") * xf.sy, d(ext, "cx") * xf.sx, d(ext, "cy") * xf.sy,
            (xfrm.attr("rot")?.toDoubleOrNull() ?: 0.0) / 60000, xfrm.attr("flipH") == "1", xfrm.attr("flipV") == "1",
        )
    }

    private fun placeholder(sp: Element): Element? = sp.kids.firstOrNull { it.ln.startsWith("nv") }?.path("nvPr", "ph")

    private fun matching(tree: Element?, type: String, idx: String?): Element? {
        val all = tree?.kids.orEmpty().filter { it.ln == "sp" || it.ln == "pic" }.mapNotNull { s -> placeholder(s)?.let { it to s } }
        fun norm(t: String) = when (t) { "ctrTitle" -> "title"; "subTitle", "obj", "" -> "body"; else -> t }
        return (if (idx != null) all.firstOrNull { it.first.attr("idx") == idx && norm(it.first.attr("type") ?: "") == norm(type) } else null)?.second
            ?: all.firstOrNull { (it.first.attr("type") ?: "") == type }?.second
            ?: all.firstOrNull { norm(it.first.attr("type") ?: "") == norm(type) }?.second
    }

    private fun shapes(tree: Element?, part: Part, layout: Part?, master: Part?, xf: Xf, sb: StringBuilder, decoration: Boolean) {
        for (s in tree?.kids.orEmpty()) {
            if (s.kids.firstOrNull { it.ln.startsWith("nv") }?.kid("cNvPr")?.attr("hidden") == "1") continue
            when (s.ln) {
                "sp" -> if (!(decoration && placeholder(s) != null)) shape(s, part, layout, master, xf, sb)
                "pic" -> if (!(decoration && placeholder(s) != null)) picture(s, part, layout, xf, sb)
                "cxnSp" -> line(s, xf, sb)
                "graphicFrame" -> frame(s, part, layout, xf, sb)
                "grpSp" -> {
                    val x = s.path("grpSpPr", "xfrm")
                    val b = box(x, xf)
                    val co = x?.kid("chOff"); val ce = x?.kid("chExt")
                    val inner = if (b == null || co == null || ce == null) xf else {
                        fun d(e: Element, a: String) = e.attr(a)?.toDoubleOrNull() ?: 0.0
                        val sx = b.w / d(ce, "cx").coerceAtLeast(1.0); val sy = b.h / d(ce, "cy").coerceAtLeast(1.0)
                        Xf(b.x - d(co, "x") * sx, b.y - d(co, "y") * sy, sx, sy)
                    }
                    shapes(s, part, layout, master, inner, sb, decoration)
                }
                "AlternateContent" -> shapes(s.kid("Choice")?.takeIf { it.find("spPr") != null } ?: s.kid("Fallback"), part, layout, master, xf, sb, decoration)
            }
        }
    }

    private fun place(b: Box) = "left:${px(b.x)}px;top:${px(b.y)}px;width:${px(b.w)}px;height:${px(b.h)}px;" +
        if (b.rot != 0.0) "transform:rotate(${n(b.rot)}deg);" else ""

    private fun border(pr: Element?, style: Element?): String {
        val ln = pr?.kid("ln")
        if (ln?.kid("noFill") != null) return ""
        val c = color(ln?.kid("solidFill")) ?: style?.kid("lnRef")?.takeIf { it.attr("idx") != "0" }?.let { color(it) } ?: return ""
        val w = ((ln?.attr("w")?.toDoubleOrNull() ?: 9525.0) * scale).coerceAtLeast(1.0)
        return "border:${n(w)}px ${if (ln?.kid("prstDash")?.attr("val") in setOf(null, "solid")) "solid" else "dashed"} $c;"
    }

    private fun shape(s: Element, part: Part, layout: Part?, master: Part?, xf: Xf, sb: StringBuilder) {
        val ph = placeholder(s)
        val type = ph?.attr("type") ?: ""
        val fromLayout = if (ph != null) matching(layout?.tree, type, ph.attr("idx")) else null
        val fromMaster = if (ph != null) matching(master?.tree, type.ifEmpty { "body" }, null) else null
        val chain = listOfNotNull(s, fromLayout, fromMaster)
        val b = box(s.path("spPr", "xfrm"), xf) ?: chain.drop(1).firstNotNullOfOrNull { box(it.path("spPr", "xfrm"), Xf()) } ?: return
        val pr = s.kid("spPr")
        val style = s.kid("style")
        val css = StringBuilder(place(b))
        val bg = chain.firstNotNullOfOrNull { fill(it.kid("spPr"), part.rels) }
            ?: style?.kid("fillRef")?.takeIf { it.attr("idx") != "0" }?.let { color(it) }?.let { "background:$it;" } ?: ""
        css.append(bg).append(border(pr, style))
        when (val g = pr?.kid("prstGeom")?.attr("prst")) {
            "ellipse", "donut", "pie" -> css.append("border-radius:50%;")
            "roundRect", "flowChartAlternateProcess", "wedgeRoundRectCallout" -> css.append("border-radius:${n(minOf(b.w, b.h) * scale / 6)}px;")
            "line" -> { line(s, xf, sb); return }
            "triangle", "rtTriangle", "diamond", "parallelogram", "hexagon", "chevron", "homePlate", "rightArrow", "leftArrow", "upArrow", "downArrow" -> css.append(polygon(g))
            null -> if (pr?.kid("custGeom") != null && bg.isNotEmpty()) notes += "Free-form shapes are shown as plain boxes."
            "rect", "textBox" -> {}
            else -> if (bg.isNotEmpty()) notes += "Some special shapes are shown as plain boxes."
        }
        val body = s.kid("txBody")
        sb.append("<div class=s style=\"")
        if (body != null) {
            val bp = chain.mapNotNull { it.path("txBody", "bodyPr") }
            fun a(name: String) = bp.firstNotNullOfOrNull { it.attr(name) }
            fun inset(name: String, d: Double) = px(a(name)?.toDoubleOrNull() ?: d)
            css.append("padding:${inset("tIns", 45720.0)}px ${inset("rIns", 91440.0)}px ${inset("bIns", 45720.0)}px ${inset("lIns", 91440.0)}px;")
            css.append("justify-content:${when (a("anchor")) { "ctr" -> "center"; "b" -> "flex-end"; else -> "flex-start" }};")
            if (a("wrap") == "none") css.append("white-space:nowrap;")
            if (a("vert") in setOf("vert", "eaVert")) css.append("writing-mode:vertical-rl;")
            val shrink = (bp.firstOrNull()?.kid("normAutofit")?.attr("fontScale")?.toDoubleOrNull() ?: 100000.0) / 100000
            val masterStyle = master?.root?.kid("txStyles")?.kid(when (type) { "title", "ctrTitle" -> "titleStyle"; "" -> if (ph != null) "bodyStyle" else "otherStyle"; "body", "subTitle", "obj" -> "bodyStyle"; else -> "otherStyle" })
            val lists = chain.mapNotNull { it.path("txBody", "lstStyle") } + listOfNotNull(masterStyle)
            sb.append(css).append("\">").append(text(body, lists, part.rels, shrink, color(style?.kid("fontRef")), type.contains("itle")))
        } else sb.append(css).append("\">")
        sb.append("</div>")
    }

    private fun polygon(g: String): String = "border:0;clip-path:polygon(" + when (g) {
        "triangle" -> "50% 0,100% 100%,0 100%"
        "rtTriangle" -> "0 0,100% 100%,0 100%"
        "diamond" -> "50% 0,100% 50%,50% 100%,0 50%"
        "parallelogram" -> "20% 0,100% 0,80% 100%,0 100%"
        "hexagon" -> "20% 0,80% 0,100% 50%,80% 100%,20% 100%,0 50%"
        "chevron" -> "0 0,80% 0,100% 50%,80% 100%,0 100%,20% 50%"
        "homePlate" -> "0 0,80% 0,100% 50%,80% 100%,0 100%"
        "rightArrow" -> "0 25%,65% 25%,65% 0,100% 50%,65% 100%,65% 75%,0 75%"
        "leftArrow" -> "100% 25%,35% 25%,35% 0,0 50%,35% 100%,35% 75%,100% 75%"
        "upArrow" -> "25% 100%,25% 35%,0 35%,50% 0,100% 35%,75% 35%,75% 100%"
        else -> "25% 0,25% 65%,0 65%,50% 100%,100% 65%,75% 65%,75% 0"
    } + ");"

    private fun line(s: Element, xf: Xf, sb: StringBuilder) {
        val b = box(s.path("spPr", "xfrm"), xf) ?: return
        val ln = s.path("spPr", "ln")
        val c = color(ln?.kid("solidFill")) ?: color(s.path("style", "lnRef")) ?: "#444"
        val w = ((ln?.attr("w")?.toDoubleOrNull() ?: 9525.0) * scale).coerceAtLeast(1.0)
        val pw = b.w * scale; val ph = b.h * scale
        val (y1, y2) = if (b.flipV != b.flipH) ph to 0.0 else 0.0 to ph
        sb.append("<svg class=s style=\"${place(b)}overflow:visible\"><line x1=0 y1=${n(y1)} x2=${n(pw)} y2=${n(y2)} stroke=\"$c\" stroke-width=${n(w)} /></svg>")
    }

    private fun picture(s: Element, part: Part, layout: Part?, xf: Xf, sb: StringBuilder) {
        val ph = placeholder(s)
        val b = box(s.path("spPr", "xfrm"), xf) ?: ph?.let { box(matching(layout?.tree, it.attr("type") ?: "", it.attr("idx"))?.path("spPr", "xfrm"), Xf()) } ?: return
        val path = part.rels[s.path("blipFill", "blip")?.rel("embed")] ?: return
        val ext = path.substringAfterLast('.').lowercase()
        if (ext !in DocxReader.webImages) {
            notes += "Pictures in Windows drawing formats (EMF, WMF, TIFF) are not shown."
            sb.append("<div class=s style=\"${place(b)}border:1px dashed #999;color:#666;font-size:14px\">Picture (${Html.esc(ext.uppercase())}, not shown)</div>")
            return
        }
        // Cropping: enlarge the picture and move it so only the visible part is inside the box.
        val crop = s.path("blipFill", "srcRect")
        fun c(a: String) = (crop?.attr(a)?.toDoubleOrNull() ?: 0.0) / 100000
        val vw = (1 - c("l") - c("r")).coerceAtLeast(0.01); val vh = (1 - c("t") - c("b")).coerceAtLeast(0.01)
        val flip = if (b.flipH || b.flipV) "transform:scale(${if (b.flipH) -1 else 1},${if (b.flipV) -1 else 1});" else ""
        val round = if (s.path("spPr", "prstGeom")?.attr("prst") == "ellipse") "border-radius:50%;" else ""
        sb.append("<div class=s style=\"${place(b)}overflow:hidden;$round${border(s.kid("spPr"), null)}\"><img src=\"${Html.url(path)}\" style=\"position:absolute;")
            .append("width:${n(100 / vw)}%;height:${n(100 / vh)}%;left:${n(-c("l") / vw * 100)}%;top:${n(-c("t") / vh * 100)}%;$flip\"></div>")
    }

    private fun frame(s: Element, part: Part, layout: Part?, xf: Xf, sb: StringBuilder) {
        val b = box(s.kid("xfrm"), xf) ?: placeholder(s)?.let { box(matching(layout?.tree, it.attr("type") ?: "", it.attr("idx"))?.path("spPr", "xfrm"), Xf()) } ?: return
        val tbl = s.find("tbl")
        if (tbl == null) {
            val uri = s.path("graphic", "graphicData")?.attr("uri") ?: ""
            val what = when { "chart" in uri -> "Chart"; "diagram" in uri -> "SmartArt diagram"; else -> "Embedded object" }
            notes += "Charts, SmartArt and embedded objects are not drawn."
            sb.append("<div class=s style=\"${place(b)}border:2px dashed #999;color:#666;justify-content:center;text-align:center;font-size:20px;background:#fff8\">$what (not shown)</div>")
            return
        }
        val firstRow = tbl.kid("tblPr")?.attr("firstRow") == "1"
        val banded = tbl.kid("tblPr")?.attr("bandRow") == "1"
        val accent = theme["accent1"]?.let { Html.color(it) } ?: "#4472c4"
        sb.append("<div class=s style=\"${place(b)}\"><table style=\"width:100%;table-layout:fixed\"><colgroup>")
        tbl.kid("tblGrid")?.kids.orEmpty().forEach { sb.append("<col style=\"width:${px(it.attr("w")?.toDoubleOrNull() ?: 0.0)}px\">") }
        sb.append("</colgroup>")
        tbl.kids.filter { it.ln == "tr" }.forEachIndexed { ri, tr ->
            sb.append("<tr style=\"height:${px(tr.attr("h")?.toDoubleOrNull() ?: 0.0)}px\">")
            val head = firstRow && ri == 0
            for (tc in tr.kids.filter { it.ln == "tc" }) {
                if (tc.attr("hMerge") == "1" || tc.attr("vMerge") == "1") continue
                val bg = fill(tc.kid("tcPr"), part.rels) ?: if (head) "background:$accent;" else if (banded && ri % 2 == 1) "background:#0000000d;" else ""
                val span = tc.attr("gridSpan")?.let { " colspan=${it.toIntOrNull() ?: 1}" } ?: ""
                val down = tc.attr("rowSpan")?.let { " rowspan=${it.toIntOrNull() ?: 1}" } ?: ""
                sb.append("<td$span$down style=\"border:1px solid #bbb;$bg${if (head) "font-weight:bold;" else ""}\">")
                tc.kid("txBody")?.let { sb.append(text(it, emptyList(), part.rels, 1.0, if (head) "#fff" else null, false)) }
                sb.append("</td>")
            }
            sb.append("</tr>")
        }
        sb.append("</table></div>")
    }

    // ---------------- text ----------------

    private fun text(body: Element, lists: List<Element>, rels: Map<String, String>, shrink: Double, base: String?, title: Boolean): String {
        val sb = StringBuilder()
        val counters = IntArray(10)
        for (p in body.kids.filter { it.ln == "p" }) {
            val pPr = p.kid("pPr")
            val lvl = (pPr?.attr("lvl")?.toIntOrNull() ?: 0).coerceIn(0, 8)
            val levels = listOfNotNull(pPr) + lists.mapNotNull { it.kid("lvl${lvl + 1}pPr") }
            fun a(name: String) = levels.firstNotNullOfOrNull { it.attr(name) }
            val defs = lists.mapNotNull { it.path("lvl${lvl + 1}pPr", "defRPr") }
            val align = when (a("algn")) { "ctr" -> "center"; "r" -> "right"; "just" -> "justify"; else -> null }
            val left = (a("marL")?.toDoubleOrNull() ?: 0.0) * scale
            val indent = (a("indent")?.toDoubleOrNull() ?: 0.0) * scale
            val css = StringBuilder("padding-left:${n(left)}px;text-indent:${n(maxOf(indent, -left))}px;")
            align?.let { css.append("text-align:$it;") }
            levels.firstNotNullOfOrNull { it.kid("spcBef") }?.kid("spcPts")?.attr("val")?.toDoubleOrNull()?.let { css.append("margin-top:${n(it / 100 * 12700 * scale)}px;") }

            val runs = StringBuilder()
            var pendingText = StringBuilder(); var pendingPr: Element? = null
            fun flush() {
                if (pendingText.isNotEmpty()) runs.append(run(pendingText.toString(), listOfNotNull(pendingPr) + defs, rels, shrink, base, title))
                pendingText = StringBuilder()
            }
            for (k in p.kids) when (k.ln) {
                "r", "fld" -> {
                    val pr = k.kid("rPr")
                    if (pendingText.isNotEmpty() && key(pr) != key(pendingPr)) flush()
                    pendingPr = pr
                    pendingText.append(k.kid("t")?.text ?: "")
                }
                "br" -> { flush(); runs.append("<br>") }
            }
            flush()
            val hasText = runs.isNotEmpty()
            val bullet = levels.firstNotNullOfOrNull { l -> l.kids.firstOrNull { it.ln in setOf("buNone", "buChar", "buAutoNum", "buBlip") } }
            if (bullet?.ln == "buAutoNum") { counters[lvl] = if (counters[lvl] == 0) bullet.attr("startAt")?.toIntOrNull() ?: 1 else counters[lvl] + 1 } else counters[lvl] = 0
            for (i in lvl + 1 until counters.size) counters[i] = 0
            val mark = if (!hasText) null else when (bullet?.ln) {
                "buChar" -> (bullet.attr("char") ?: "•").map { if (it in '\uE000'..'\uF8FF' || it == '§') '▪' else it }.joinToString("")
                "buBlip" -> "•"
                "buAutoNum" -> {
                    val t = bullet.attr("type") ?: "arabicPeriod"
                    val v = DocxReader.number(counters[lvl], when { t.startsWith("alphaLc") -> "lowerLetter"; t.startsWith("alphaUc") -> "upperLetter"; t.startsWith("romanLc") -> "lowerRoman"; t.startsWith("romanUc") -> "upperRoman"; else -> "decimal" })
                    if (t.endsWith("ParenBoth")) "($v)" else if (t.endsWith("ParenR")) "$v)" else "$v."
                }
                else -> null
            }
            val size = n(size(listOfNotNull(p.kids.firstOrNull { it.ln == "r" }?.kid("rPr") ?: p.kid("endParaRPr")) + defs, shrink))
            sb.append("<div style=\"$css\">")
            if (mark != null) sb.append("<span style=\"display:inline-block;text-indent:0;min-width:${n(maxOf(-indent, 0.0))}px;font-size:${size}px\">${Html.esc(mark)}${if (indent >= 0) "&nbsp;" else ""}</span>")
            sb.append(if (hasText) runs else "<span style=\"font-size:${size}px\">&nbsp;</span>").append("</div>")
        }
        return sb.toString()
    }

    /** Runs with the same look are joined before converting Bijoy text. */
    private fun key(e: Element?): String = e?.let { r ->
        listOf("b", "i", "u", "sz").joinToString { r.attr(it) ?: "" } + color(r.kid("solidFill")) + r.kid("latin")?.attr("typeface") + r.kid("hlinkClick")?.rel("id")
    } ?: ""

    private fun size(chain: List<Element>, shrink: Double) =
        (chain.firstNotNullOfOrNull { it.attr("sz")?.toDoubleOrNull() } ?: 1800.0) / 100 * 12700 * scale * shrink

    private fun run(raw: String, chain: List<Element>, rels: Map<String, String>, shrink: Double, base: String?, title: Boolean): String {
        fun a(name: String) = chain.firstNotNullOfOrNull { it.attr(name) }
        val font = when (val f = chain.firstNotNullOfOrNull { it.kid("latin")?.attr("typeface") }) {
            null -> if (title) fontMajor else fontMinor
            "+mj-lt" -> fontMajor
            "+mn-lt" -> fontMinor
            else -> f
        }
        val text = Html.esc(if (Bijoy.isBijoyFont(font)) Bijoy.toUnicode(raw) else raw)
        val css = StringBuilder("font-size:${n(size(chain, shrink))}px;")
        if (a("b") == "1") css.append("font-weight:bold;")
        if (a("i") == "1") css.append("font-style:italic;")
        val deco = listOfNotNull("underline".takeIf { a("u") !in setOf(null, "none") }, "line-through".takeIf { a("strike") !in setOf(null, "noStrike") })
        if (deco.isNotEmpty()) css.append("text-decoration:${deco.joinToString(" ")};")
        (chain.firstOrNull()?.let { color(it.kid("solidFill")) } ?: base ?: chain.firstNotNullOfOrNull { color(it.kid("solidFill")) })?.let { css.append("color:$it;") }
        if (a("cap") == "all") css.append("text-transform:uppercase;")
        if (font != null && listOf("Times", "Cambria", "Georgia", "Garamond").any { font.contains(it) }) css.append("font-family:serif;")
        var h = "<span style=\"$css\">$text</span>"
        a("baseline")?.toIntOrNull()?.let { if (it > 0) h = "<sup>$h</sup>" else if (it < 0) h = "<sub>$h</sub>" }
        val link = chain.firstOrNull()?.kid("hlinkClick")?.rel("id")?.let { rels[it] }?.takeIf { it.startsWith("http") || it.startsWith("mailto:") }
        return if (link != null) "<a href=\"${Html.esc(link)}\">$h</a>" else h
    }

    companion object { private const val WIDTH = 960.0 }
}
