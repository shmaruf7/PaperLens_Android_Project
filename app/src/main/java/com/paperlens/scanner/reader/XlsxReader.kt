package com.paperlens.scanner.reader

import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import javax.xml.parsers.SAXParserFactory

/** One cell ready to show. */
internal class SheetCell(val text: String, val right: Boolean = false, val css: String = "")

internal class SheetData(val name: String) {
    val rows = java.util.TreeMap<Int, java.util.TreeMap<Int, SheetCell>>()
    val merges = ArrayList<IntArray>() // row1, col1, row2, col2
    var cut = false
}

/** Shared by the xlsx, xls and ods readers. */
internal object SheetHtml {
    const val MAX_ROWS = 3000
    const val MAX_COLS = 100

    fun colName(c: Int): String { var n = c; var s = ""; while (n >= 0) { s = ('A' + n % 26) + s; n = n / 26 - 1 }; return s }

    fun page(sheets: List<SheetData>, notes: MutableCollection<String>): String {
        val sb = StringBuilder()
        if (sheets.size > 1) sb.append(sheets.mapIndexed { i, s -> "<a href=\"#s$i\">${Html.esc(s.name)}</a>" }.joinToString(" · ", "<p>", "</p>"))
        sheets.forEachIndexed { i, s ->
            sb.append("<h3 id=s$i>${Html.esc(s.name)}</h3>")
            if (s.rows.isEmpty()) { sb.append("<p style=\"color:#666\">This sheet is empty.</p>"); return@forEachIndexed }
            if (s.cut) notes += "Sheet \"${s.name}\" is very large. Only its first $MAX_ROWS rows and $MAX_COLS columns are shown."
            val cols = s.rows.values.maxOf { it.lastKey() }
            val starts = s.merges.associateBy { it[0] to it[1] }
            val covered = HashSet<Pair<Int, Int>>()
            s.merges.forEach { m -> for (r in m[0]..minOf(m[2], m[0] + MAX_ROWS)) for (c in m[1]..minOf(m[3], cols)) if (r != m[0] || c != m[1]) covered += r to c }
            sb.append("<table class=sheet><tr><td class=n></td>")
            for (c in 0..cols) sb.append("<td class=n>${colName(c)}</td>")
            sb.append("</tr>")
            var last = s.rows.firstKey() - 1
            for ((r, row) in s.rows) {
                // Short gaps are kept as empty rows, long ones are skipped; row numbers show it.
                if (r - last <= 5) for (e in last + 1 until r) sb.append("<tr><td class=n>${e + 1}</td><td colspan=${cols + 1}>&nbsp;</td></tr>")
                last = r
                sb.append("<tr><td class=n>${r + 1}</td>")
                for (c in 0..cols) {
                    if ((r to c) in covered) continue
                    val m = starts[r to c]
                    val span = if (m != null) " colspan=${minOf(m[3], cols) - m[1] + 1} rowspan=${m[2] - m[0] + 1}" else ""
                    val cell = row[c]
                    if (cell == null) sb.append("<td$span></td>")
                    else sb.append("<td$span${if (cell.right) " class=r" else ""}${if (cell.css.isEmpty()) "" else " style=\"${cell.css}\""}>${Html.esc(cell.text)}</td>")
                }
                sb.append("</tr>")
            }
            sb.append("</table>")
        }
        return Html.page(sb.toString(), viewport = "width=device-width, minimum-scale=0.25")
    }
}

/** Excel number formats, as far as people commonly use them. */
internal object NumFmt {
    private val builtin = mapOf(
        1 to "0", 2 to "0.00", 3 to "#,##0", 4 to "#,##0.00", 9 to "0%", 10 to "0.00%", 11 to "0.00E+00", 14 to "dd/mm/yyyy", 15 to "d-mmm-yy",
        16 to "d-mmm", 17 to "mmm-yy", 18 to "h:mm AM/PM", 19 to "h:mm:ss AM/PM", 20 to "h:mm", 21 to "h:mm:ss", 22 to "dd/mm/yyyy h:mm",
        37 to "#,##0", 38 to "#,##0", 39 to "#,##0.00", 40 to "#,##0.00", 41 to "#,##0", 42 to "#,##0", 43 to "#,##0.00", 44 to "#,##0.00",
        45 to "mm:ss", 46 to "h:mm:ss", 47 to "mm:ss", 49 to "@",
    )

    fun code(id: Int, custom: Map<Int, String>): String = custom[id] ?: builtin[id] ?: "General"

    fun format(v: Double, code: String, date1904: Boolean): String {
        if (code == "General" || code == "@" || code.isBlank()) return general(v)
        val sections = split(code)
        var section = sections[0]
        var value = v
        if (sections.size > 1 && v < 0) { section = sections[1]; value = -v } else if (sections.size > 2 && v == 0.0) section = sections[2]
        section = section.replace(Regex("\\[\\$([^\\]-]*)[^\\]]*]"), "\"$1\"").replace(Regex("\\[(?!h|m|s)[^\\]]*]", RegexOption.IGNORE_CASE), "")
        val plain = section.replace(Regex("\"[^\"]*\""), "").replace(Regex("\\\\."), "")
        if (plain.contains(Regex("[ymdhs]", RegexOption.IGNORE_CASE)) && !plain.contains(Regex("[0#]\\.?[0#]*[^s]*$"))) return date(v, section, date1904)
        return number(value, section)
    }

    private fun split(code: String): List<String> {
        val out = ArrayList<String>(); val sb = StringBuilder(); var q = false
        code.forEachIndexed { i, c -> if (c == '"') q = !q; if (c == ';' && !q && code.getOrNull(i - 1) != '\\') { out += sb.toString(); sb.clear() } else sb.append(c) }
        return out + sb.toString()
    }

    fun general(v: Double): String {
        if (v.isNaN() || v.isInfinite()) return v.toString()
        if (v == Math.rint(v) && Math.abs(v) < 1e15) return v.toLong().toString()
        val abs = Math.abs(v)
        if (abs >= 1e11 || abs < 1e-9) return String.format(Locale.US, "%.5E", v)
        return BigDecimal(v).round(java.math.MathContext(10)).stripTrailingZeros().toPlainString()
    }

    private fun number(v: Double, section: String): String {
        val sb = StringBuilder(); var pattern = StringBuilder(); var done = false; var percent = false
        fun flush() {
            if (pattern.isEmpty() || done) return
            done = true
            val p = pattern.toString().replace('?', '#')
            var x = if (percent || section.replace(Regex("\"[^\"]*\""), "").contains('%')) v * 100 else v
            val trailing = p.length - p.trimEnd(',').length
            repeat(trailing) { x /= 1000 }
            val body = p.trimEnd(',')
            sb.append(
                try {
                    if (body.contains("E")) DecimalFormat(body.replace("E+", "E"), DecimalFormatSymbols(Locale.US)).format(x)
                    else DecimalFormat(body, DecimalFormatSymbols(Locale.US)).apply { roundingMode = RoundingMode.HALF_UP }.format(BigDecimal.valueOf(x))
                } catch (e: IllegalArgumentException) { general(x) },
            )
        }
        var i = 0
        while (i < section.length) {
            when (val c = section[i]) {
                '"' -> { flush(); val e = section.indexOf('"', i + 1).let { if (it < 0) section.length else it }; sb.append(section, i + 1, e); i = e }
                '\\' -> { flush(); section.getOrNull(i + 1)?.let { sb.append(it) }; i++ }
                '_' -> { flush(); i++ }
                '*' -> { flush(); i++ }
                '0', '#', '?', '.', ',' -> if (done) {} else pattern.append(c)
                'E', 'e' -> if (pattern.isNotEmpty() && section.getOrNull(i + 1) in setOf('+', '-')) { pattern.append("E+"); i++ } else { flush(); sb.append(c) }
                '%' -> { percent = true; flush(); sb.append('%') }
                '@' -> { flush(); sb.append(general(v)) }
                else -> if (section.startsWith("General", i)) { flush(); sb.append(general(v)); i += 6 } else { flush(); sb.append(c) }
            }
            i++
        }
        flush()
        return sb.toString().trim()
    }

    private val months = listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")
    private val days = listOf("Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday")

    private fun date(v: Double, section: String, date1904: Boolean): String {
        if (v < 0) return general(v)
        val cal = GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.US)
        cal.clear()
        // Excel wrongly counts 29 Feb 1900, so days before March 1900 are one off.
        if (date1904) cal.set(1904, 0, 1) else cal.set(1899, 11, if (v < 60) 31 else 30)
        cal.add(Calendar.DAY_OF_MONTH, v.toInt())
        val secs = Math.round((v - Math.floor(v)) * 86400).toInt()
        cal.add(Calendar.SECOND, secs)
        val pm = section.contains("AM/PM", true) || section.contains("A/P", true)
        val sb = StringBuilder()
        var i = 0
        var afterHour = false
        while (i < section.length) {
            val c = section[i]
            when {
                section.startsWith("AM/PM", i, true) -> { sb.append(if (cal.get(Calendar.AM_PM) == Calendar.AM) "AM" else "PM"); i += 5; continue }
                section.startsWith("A/P", i, true) -> { sb.append(if (cal.get(Calendar.AM_PM) == Calendar.AM) "A" else "P"); i += 3; continue }
                c == '"' -> { val e = section.indexOf('"', i + 1).let { if (it < 0) section.length else it }; sb.append(section, i + 1, e); i = e + 1; continue }
                c == '\\' -> { section.getOrNull(i + 1)?.let { sb.append(it) }; i += 2; continue }
                c == '_' || c == '*' -> { i += 2; continue }
                c == '[' -> {
                    val e = section.indexOf(']', i)
                    if (e > 0) { sb.append(when (section[i + 1].lowercaseChar()) { 'h' -> (v * 24).toLong(); 'm' -> (v * 1440).toLong(); else -> (v * 86400).toLong() }); afterHour = true; i = e + 1; continue }
                }
            }
            val low = c.lowercaseChar()
            if (low in "ymdhs") {
                var n = 1
                while (i + n < section.length && section[i + n].lowercaseChar() == low) n++
                fun pad(x: Int) = if (n >= 2) x.toString().padStart(2, '0') else x.toString()
                when (low) {
                    'y' -> sb.append(if (n <= 2) (cal.get(Calendar.YEAR) % 100).toString().padStart(2, '0') else cal.get(Calendar.YEAR).toString())
                    'd' -> { val d = days[cal.get(Calendar.DAY_OF_WEEK) - 1]; sb.append(when { n >= 4 -> d; n == 3 -> d.take(3); else -> pad(cal.get(Calendar.DAY_OF_MONTH)) }) }
                    'h' -> { sb.append(pad(if (pm) cal.get(Calendar.HOUR).let { if (it == 0) 12 else it } else cal.get(Calendar.HOUR_OF_DAY))); afterHour = true }
                    's' -> sb.append(pad(cal.get(Calendar.SECOND)))
                    'm' -> {
                        // "m" is minutes after an hour or before seconds, otherwise it is the month
                        val next = section.substring(i + n).firstOrNull { it.isLetter() }?.lowercaseChar()
                        if (n <= 2 && (afterHour || next == 's')) sb.append(pad(cal.get(Calendar.MINUTE)))
                        else { val m = cal.get(Calendar.MONTH); sb.append(when { n >= 4 -> months[m]; n == 3 -> months[m].take(3); else -> pad(m + 1) }) }
                    }
                }
                if (low != 'h' && low != 'm') afterHour = false
                i += n
            } else { sb.append(c); i++ }
        }
        return sb.toString().trim()
    }
}

/** Excel (.xlsx) → tables. Sheets are read as a stream, because they can be huge. */
internal class XlsxReader(private val file: File) {
    private class Look(val css: String, val fmt: String, val bijoy: Boolean, val align: String?)

    fun read(): WebDoc = Pkg(file).use { pkg ->
        val main = pkg.rels("").values.firstOrNull { it.endsWith("workbook.xml") } ?: "xl/workbook.xml"
        val book = pkg.xml(main) ?: throw ReadException("This Excel file is damaged.")
        val rels = pkg.rels(main)
        val dir = main.substringBeforeLast('/', "")
        val date1904 = book.kid("workbookPr")?.attr("date1904") in setOf("1", "true")
        val shared = sharedStrings(pkg, rels.values.firstOrNull { it.endsWith("sharedStrings.xml") } ?: "$dir/sharedStrings.xml")
        val theme = rels.values.firstOrNull { "theme/" in it }?.let { pkg.xml(it) }?.find("clrScheme")?.kids.orEmpty()
            .map { it.kids.firstOrNull()?.let { c -> c.attr("lastClr") ?: c.attr("val") } }
            // Excel counts theme colours as light1, dark1, light2, dark2, accents…
            .let { t -> if (t.size > 3) listOf(t[1], t[0], t[3], t[2]) + t.drop(4) else t }
        val looks = looks(pkg.xml(rels.values.firstOrNull { it.endsWith("styles.xml") } ?: "$dir/styles.xml"), theme)
        val notes = LinkedHashSet<String>()
        val sheets = book.kid("sheets")?.kids.orEmpty().filter { it.attr("state") !in setOf("hidden", "veryHidden") }.mapNotNull { s ->
            val path = rels[s.rel("id")] ?: return@mapNotNull null
            if ("worksheets/" !in path) { notes += "Chart sheets are not shown."; return@mapNotNull null }
            if (pkg.rels(path).values.any { "drawings/drawing" in it }) notes += "Charts and pictures placed on sheets are not shown."
            sheet(pkg, path, s.attr("name") ?: "Sheet", shared, looks, date1904)
        }
        WebDoc(SheetHtml.page(sheets, notes), notes.toList())
    }

    private fun parse(pkg: Pkg, path: String, h: DefaultHandler) {
        pkg.stream(path) { input ->
            try { SAXParserFactory.newInstance().newSAXParser().parse(input, h) } catch (e: Stop) { /* enough rows */ }
        }
    }

    private class Stop : org.xml.sax.SAXException("stop")

    private fun name(local: String?, q: String?): String = (if (q.isNullOrEmpty()) local ?: "" else q).substringAfter(':')

    private fun sharedStrings(pkg: Pkg, path: String): List<Pair<String, Boolean>> {
        val out = ArrayList<Pair<String, Boolean>>()
        parse(pkg, path, object : DefaultHandler() {
            val sb = StringBuilder(); val run = StringBuilder(); var inT = false; var phonetic = false; var bijoy = false; var anyRun = false
            override fun startElement(u: String?, l: String?, q: String?, a: Attributes) {
                when (name(l, q)) {
                    "si" -> { sb.clear(); anyRun = false }
                    "r" -> { bijoy = false; anyRun = true }
                    "rFont" -> bijoy = Bijoy.isBijoyFont(a.getValue("val"))
                    "rPh" -> phonetic = true
                    "t" -> { inT = !phonetic; run.clear() }
                }
            }
            override fun characters(ch: CharArray, s: Int, n: Int) { if (inT) run.append(ch, s, n) }
            override fun endElement(u: String?, l: String?, q: String?) {
                when (name(l, q)) {
                    "t" -> { if (inT) sb.append(if (anyRun && bijoy) Bijoy.toUnicode(run.toString()) else run); inT = false }
                    "rPh" -> phonetic = false
                    "si" -> out += sb.toString() to anyRun
                }
            }
        })
        return out
    }

    private fun looks(root: org.w3c.dom.Element?, theme: List<String?>): List<Look> {
        if (root == null) return emptyList()
        val custom = root.kid("numFmts")?.kids.orEmpty().associate { (it.attr("numFmtId")?.toIntOrNull() ?: -1) to (it.attr("formatCode") ?: "") }
        fun color(e: org.w3c.dom.Element?): String? = e?.attr("rgb")?.takeLast(6)?.let { Html.color(it) }
            ?: e?.attr("theme")?.toIntOrNull()?.let { theme.getOrNull(it) }?.let { hex ->
                val tint = e.attr("tint")?.toDoubleOrNull() ?: 0.0
                Html.color(hex.chunked(2).joinToString("") { c ->
                    val v = c.toIntOrNull(16) ?: 0
                    "%02X".format((if (tint < 0) v * (1 + tint) else v + (255 - v) * tint).toInt().coerceIn(0, 255))
                })
            }
        val fonts = root.kid("fonts")?.kids.orEmpty().map { f ->
            val css = StringBuilder()
            if (f.kid("b")?.let { it.attr("val") != "0" } == true) css.append("font-weight:bold;")
            if (f.kid("i")?.let { it.attr("val") != "0" } == true) css.append("font-style:italic;")
            if (f.kid("u") != null) css.append("text-decoration:underline;")
            color(f.kid("color"))?.takeIf { it != "#000000" }?.let { css.append("color:$it;") }
            css.toString() to Bijoy.isBijoyFont(f.kid("name")?.attr("val"))
        }
        val fills = root.kid("fills")?.kids.orEmpty().map { f -> f.kid("patternFill")?.takeIf { it.attr("patternType") !in setOf(null, "none") }?.let { color(it.kid("fgColor")) } }
        return root.kid("cellXfs")?.kids.orEmpty().map { x ->
            val font = fonts.getOrNull(x.attr("fontId")?.toIntOrNull() ?: 0)
            val fill = fills.getOrNull(x.attr("fillId")?.toIntOrNull() ?: 0)
            Look(
                (font?.first ?: "") + (fill?.let { "background:$it;" } ?: ""),
                NumFmt.code(x.attr("numFmtId")?.toIntOrNull() ?: 0, custom), font?.second == true,
                x.kid("alignment")?.attr("horizontal"),
            )
        }
    }

    private fun sheet(pkg: Pkg, path: String, title: String, shared: List<Pair<String, Boolean>>, looks: List<Look>, date1904: Boolean): SheetData {
        val out = SheetData(title)
        var rowsSeen = 0
        parse(pkg, path, object : DefaultHandler() {
            var r = -1; var c = -1; var type = ""; var look: Look? = null; val v = StringBuilder(); var take = false
            override fun startElement(u: String?, l: String?, q: String?, a: Attributes) {
                when (name(l, q)) {
                    "row" -> {
                        r = a.getValue("r")?.toIntOrNull()?.minus(1) ?: (r + 1); c = -1
                        // Cells past the limit are skipped, but merges at the end of the file are still read.
                        if (++rowsSeen > SheetHtml.MAX_ROWS) { out.cut = true; throw Stop() }
                    }
                    "c" -> {
                        c = a.getValue("r")?.let { ref -> ref.takeWhile { it.isLetter() }.fold(0) { n, ch -> n * 26 + (ch.uppercaseChar() - 'A' + 1) } - 1 } ?: (c + 1)
                        type = a.getValue("t") ?: "n"; look = looks.getOrNull(a.getValue("s")?.toIntOrNull() ?: 0); v.clear()
                    }
                    "v", "t" -> take = true
                    "mergeCell" -> a.getValue("ref")?.let { ref -> range(ref)?.let { out.merges += it } }
                }
            }
            override fun characters(ch: CharArray, s: Int, n: Int) { if (take) v.append(ch, s, n) }
            override fun endElement(u: String?, l: String?, q: String?) {
                when (name(l, q)) {
                    "v", "t" -> take = false
                    "c" -> {
                        val lk = look
                        if (c >= SheetHtml.MAX_COLS) { if (v.isNotEmpty()) out.cut = true; return }
                        val raw = v.toString()
                        if (raw.isEmpty() && lk?.css?.contains("background") != true) return
                        var right = false
                        var text = when (type) {
                            "s" -> shared.getOrNull(raw.toIntOrNull() ?: -1)?.let { if (it.second || lk?.bijoy != true) it.first else Bijoy.toUnicode(it.first) } ?: ""
                            "b" -> if (raw == "1") "TRUE" else "FALSE"
                            "str", "inlineStr", "e", "d" -> if (lk?.bijoy == true && type != "e") Bijoy.toUnicode(raw) else raw
                            else -> { right = true; raw.toDoubleOrNull()?.let { NumFmt.format(it, lk?.fmt ?: "General", date1904) } ?: raw }
                        }
                        if (right && lk?.bijoy == true) text = Bijoy.toUnicode(text)
                        val align = when (lk?.align) { "center" -> "text-align:center;"; "right" -> "text-align:right;"; "left" -> "text-align:left;"; else -> "" }
                        out.rows.getOrPut(r) { java.util.TreeMap() }[c] = SheetCell(text, right, (lk?.css ?: "") + align)
                    }
                }
            }
        })
        return out
    }

    private fun range(ref: String): IntArray? {
        val m = Regex("([A-Z]+)(\\d+):([A-Z]+)(\\d+)").matchEntire(ref) ?: return null
        fun col(s: String) = s.fold(0) { n, ch -> n * 26 + (ch - 'A' + 1) } - 1
        return intArrayOf(m.groupValues[2].toInt() - 1, col(m.groupValues[1]), m.groupValues[4].toInt() - 1, col(m.groupValues[3]))
    }
}
