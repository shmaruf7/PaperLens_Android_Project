package com.paperlens.scanner.reader

import java.nio.charset.Charset

/** Reads the container that old Office files (.doc, .xls, .ppt) use: a small file system inside one file. */
internal class Ole(private val b: ByteArray) {
    private class Entry(val name: String, val start: Int, val size: Int)

    private val sector: Int
    private val mini: Int
    private val fat: IntArray
    private val miniFat: IntArray
    private val miniStream: ByteArray
    private val cutoff: Int
    private val entries: List<Entry>

    init {
        if (b.size < 512) throw ReadException("This file is damaged.")
        sector = 1 shl b.u16(30)
        mini = 1 shl b.u16(32)
        cutoff = b.i32(56)
        if (sector !in 512..4096 || mini !in 16..512) throw ReadException("This file is damaged.")
        val fatSectors = ArrayList<Int>()
        for (i in 0 until 109) { val s = b.i32(76 + i * 4); if (s >= 0) fatSectors += s }
        var dif = b.i32(68)
        var guard = 0
        while (dif >= 0 && guard++ < 10000) {
            val o = off(dif)
            for (i in 0 until sector / 4 - 1) { val s = b.i32(o + i * 4); if (s >= 0) fatSectors += s }
            dif = b.i32(o + sector - 4)
        }
        fat = IntArray(fatSectors.size * sector / 4)
        fatSectors.forEachIndexed { n, s -> for (i in 0 until sector / 4) fat[n * sector / 4 + i] = b.i32(off(s) + i * 4) }
        val dir = chain(b.i32(48))
        val list = ArrayList<Entry>()
        for (i in 0 until dir.size / 128) {
            val o = i * 128
            val len = dir.u16(o + 64)
            if (len < 2 || len > 64 || dir[o + 66].toInt() == 0) continue
            list += Entry(String(dir, o, len - 2, Charsets.UTF_16LE), dir.i32(o + 116), dir.i32(o + 120))
        }
        entries = list
        val mf = if (b.i32(60) >= 0) chain(b.i32(60)) else ByteArray(0)
        miniFat = IntArray(mf.size / 4) { mf.i32(it * 4) }
        miniStream = entries.firstOrNull { it.name == "Root Entry" }?.let { if (it.start >= 0) chain(it.start) else null } ?: ByteArray(0)
    }

    private fun off(s: Int) = (s + 1) * sector

    private fun chain(start: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var s = start
        while (s >= 0 && s < fat.size && out.size() <= b.size) {
            val o = off(s)
            if (o >= b.size) break
            out.write(b, o, minOf(sector, b.size - o))
            s = fat[s]
        }
        return out.toByteArray()
    }

    fun has(name: String) = entries.any { it.name == name }

    fun stream(name: String): ByteArray? {
        val e = entries.firstOrNull { it.name == name } ?: return null
        if (e.size >= cutoff) return chain(e.start).let { it.copyOf(minOf(e.size, it.size)) }
        val out = java.io.ByteArrayOutputStream()
        var s = e.start
        while (s >= 0 && s < miniFat.size && out.size() < e.size) {
            val o = s * mini
            if (o >= miniStream.size) break
            out.write(miniStream, o, minOf(mini, miniStream.size - o)); s = miniFat[s]
        }
        return out.toByteArray().let { it.copyOf(minOf(e.size, it.size)) }
    }
}

// Out-of-range reads return 0 so that a damaged file gives partial text instead of a crash.
internal fun ByteArray.u8(o: Int): Int = if (o in indices) this[o].toInt() and 0xFF else 0
internal fun ByteArray.u16(o: Int): Int = u8(o) or (u8(o + 1) shl 8)
internal fun ByteArray.i32(o: Int): Int = u16(o) or (u16(o + 2) shl 16)

private val cp1252: Charset = Charset.forName("windows-1252")

/** Word 97-2003: text, bold/italic/underline, size, font (needed for Bijoy), alignment and tables. */
internal object LegacyDoc {
    private data class Look(val bold: Boolean = false, val italic: Boolean = false, val under: Boolean = false, val size: Int = 0, val font: Int = -1, val hidden: Boolean = false)
    private class Para(val inTable: Boolean = false, val rowEnd: Boolean = false, val align: Int = 0)
    private class Range<T>(val from: Int, val to: Int, val v: T)

    fun read(ole: Ole): WebDoc {
        val w = ole.stream("WordDocument") ?: throw ReadException("This Word file is damaged.")
        val flags = w.u16(0x0A)
        if (flags and 0x100 != 0) throw ReadException("This Word file is locked with a password. Remove the password in Word first.")
        if (w.u16(2) < 101) throw ReadException("This file is from a very old version of Word (6 or 95), which isn't supported.")
        val t = ole.stream(if (flags and 0x200 != 0) "1Table" else "0Table") ?: throw ReadException("This Word file is damaged.")
        val ccpText = w.i32(0x4C)

        // piece table: which bytes hold which characters
        var o = w.i32(0x1A2)
        val end = o + w.i32(0x1A6)
        while (o < end && t.u8(o) == 1) o += 3 + t.u16(o + 1)
        val len = t.i32(o + 1)
        val plc = o + 5
        val n = (len - 4) / 12
        if (n !in 1..1_000_000) throw ReadException("This Word file is damaged.")

        val fonts = fonts(t, w.i32(0x112), w.i32(0x116))
        val chars = runs(w, t, w.i32(0xFA), w.i32(0xFE), false) { g, from, to -> look(g, from, to) }
        val paras = runs(w, t, w.i32(0x102), w.i32(0x106), true) { g, from, to -> para(g, from, to) }
        // Files where Bijoy is the only Bangla font often set it in a style; then runs carry no font of their own.
        val mostlyBijoy = fonts.isNotEmpty() && fonts.count { Bijoy.isBijoyFont(it) } * 2 > fonts.size

        val body = StringBuilder()
        val para = StringBuilder()
        val run = StringBuilder()
        var cur = Look()
        val cells = ArrayList<String>()
        var tableOpen = false
        val cell = StringBuilder()
        var field = 0
        var instr = false
        var pictures = false

        fun flushRun() {
            if (run.isEmpty()) return
            val raw = run.toString(); run.clear()
            if (cur.hidden) return
            val bijoy = if (cur.font >= 0) Bijoy.isBijoyFont(fonts.getOrNull(cur.font)) else mostlyBijoy
            val css = StringBuilder()
            if (cur.bold) css.append("font-weight:bold;")
            if (cur.italic) css.append("font-style:italic;")
            if (cur.under) css.append("text-decoration:underline;")
            if (cur.size in 8..200) css.append("font-size:${cur.size * 8 / 11}px;")
            val html = Html.esc(if (bijoy) Bijoy.toUnicode(raw) else raw).replace("\n", "<br>")
            para.append(if (css.isEmpty()) html else "<span style=\"$css\">$html</span>")
        }
        fun endPara(p: Para): String {
            flushRun()
            val a = when (p.align) { 1 -> " style=\"text-align:center\""; 2 -> " style=\"text-align:right\""; 3 -> " style=\"text-align:justify\""; else -> "" }
            return "<div$a>${para.ifEmpty { "<br>" }}</div>".also { para.clear() }
        }
        fun closeTable() { if (tableOpen) { body.append("</table></div>"); tableOpen = false } }

        var ci = 0
        var pi = 0
        for (i in 0 until n) {
            val cpFrom = t.i32(plc + i * 4)
            val cpTo = minOf(t.i32(plc + (i + 1) * 4), ccpText)
            val fcRaw = t.i32(plc + (n + 1) * 4 + i * 8 + 2)
            val compressed = fcRaw and 0x40000000 != 0
            val fc = if (compressed) (fcRaw and 0x3FFFFFFF) / 2 else fcRaw
            if (cpFrom >= ccpText) break
            for (cp in cpFrom until cpTo) {
                val at = fc + (cp - cpFrom) * (if (compressed) 1 else 2)
                val c = if (compressed) String(byteArrayOf(w.u8(at).toByte()), cp1252)[0] else w.u16(at).toChar()
                ci = seek(chars, at, ci); pi = seek(paras, at, pi)
                val look = chars.getOrNull(ci)?.takeIf { at in it.from until it.to }?.v ?: Look()
                if (look != cur) { flushRun(); cur = look }
                val p = paras.getOrNull(pi)?.takeIf { at in it.from until it.to }?.v ?: Para()
                when (c.code) {
                    0x13 -> { field++; instr = true }
                    0x14 -> instr = false
                    0x15 -> { field--; instr = false }
                    0x0D -> if (!instr) { val h = endPara(p); if (p.inTable) cell.append(h) else { closeTable(); body.append(h) } }
                    0x07 -> {
                        if (p.rowEnd) {
                            flushRun(); para.clear()
                            if (!tableOpen) { body.append("<div class=w><table class=g style=\"width:100%\">"); tableOpen = true }
                            body.append("<tr>"); cells.forEach { body.append("<td>").append(it).append("</td>") }; body.append("</tr>"); cells.clear()
                        } else { cell.append(endPara(p)); cells += cell.toString(); cell.clear() }
                    }
                    0x0C -> { val h = endPara(p); closeTable(); body.append(h).append("<div class=pb></div>") }
                    0x0B -> run.append('\n')
                    0x01, 0x08 -> if (!instr) pictures = true
                    0x1E -> run.append('\u2011')
                    0x1F, 0x02, 0x05 -> {}
                    else -> if (!instr) run.append(c)
                }
            }
        }
        flushRun()
        if (para.isNotEmpty()) body.append(endPara(Para()))
        closeTable()
        val notes = ArrayList<String>()
        notes += "Old .doc files may lose list numbers and heading styles. Save as .docx to see everything."
        if (pictures) notes += "Pictures in old .doc files are not shown."
        if (w.i32(0x50) > 0 || w.i32(0x54) > 0) notes += "Headers, footers and footnotes of old .doc files are not shown."
        return WebDoc(Html.page(body.toString()), notes)
    }

    private fun <T> seek(list: List<Range<T>>, at: Int, hint: Int): Int {
        if (list.getOrNull(hint)?.let { at >= it.from && at < it.to } == true) return hint
        if (list.getOrNull(hint + 1)?.let { at >= it.from && at < it.to } == true) return hint + 1
        var lo = 0; var hi = list.size - 1
        while (lo <= hi) { val m = (lo + hi) / 2; val r = list[m]; if (at < r.from) hi = m - 1 else if (at >= r.to) lo = m + 1 else return m }
        return hint
    }

    private fun fonts(t: ByteArray, at: Int, len: Int): List<String> {
        if (len <= 0) return emptyList()
        val n = t.u16(at)
        var o = at + 4
        return (0 until minOf(n, 2000)).map {
            val size = t.u8(o) + 1
            var e = o + 40
            val sb = StringBuilder()
            while (e + 1 < o + size && t.u16(e) != 0) { sb.append(t.u16(e).toChar()); e += 2 }
            o += size
            sb.toString()
        }
    }

    /** Walks the formatting pages (512 bytes each) that describe characters or paragraphs. */
    private fun <T> runs(w: ByteArray, t: ByteArray, at: Int, len: Int, isPara: Boolean, make: (ByteArray, Int, Int) -> T): List<Range<T>> {
        val n = (len - 4) / 8
        val out = ArrayList<Range<T>>()
        for (i in 0 until n) {
            val page = (t.i32(at + (n + 1) * 4 + i * 4) and 0x3FFFFF) * 512
            val count = w.u8(page + 511)
            for (k in 0 until count) {
                val from = w.i32(page + k * 4); val to = w.i32(page + (k + 1) * 4)
                val offAt = page + (count + 1) * 4 + k * (if (isPara) 13 else 1)
                val o = page + w.u8(offAt) * 2
                out += Range(from, to, when {
                    o == page -> make(w, 0, 0)
                    !isPara -> make(w, o + 1, o + 1 + w.u8(o))
                    w.u8(o) == 0 -> make(w, o + 4, o + 2 + w.u8(o + 1) * 2)
                    else -> make(w, o + 3, o + w.u8(o) * 2)
                })
            }
        }
        return out.sortedBy { it.from }
    }

    private inline fun sprms(w: ByteArray, from: Int, to: Int, f: (Int, Int) -> Unit) {
        var o = from
        while (o + 2 < to + 1 && o + 2 <= to) {
            val op = w.u16(o); o += 2
            f(op, o)
            o += when (op shr 13) { 0, 1 -> 1; 2, 4, 5 -> 2; 3 -> 4; 7 -> 3; else -> if (op == 0xD608) w.u16(o) + 1 else w.u8(o) + 1 }
        }
    }

    private fun look(w: ByteArray, from: Int, to: Int): Look {
        var b = false; var i = false; var u = false; var s = 0; var f = -1; var h = false
        sprms(w, from, to) { op, at ->
            when (op) {
                0x0835 -> b = w.u8(at) and 1 == 1
                0x0836 -> i = w.u8(at) and 1 == 1
                0x2A3E -> u = w.u8(at) != 0
                0x4A43 -> s = w.u16(at)
                0x4A4F -> f = w.u16(at)
                0x083C -> h = w.u8(at) == 1
            }
        }
        return Look(b, i, u, s, f, h)
    }

    private fun para(w: ByteArray, from: Int, to: Int): Para {
        var t = false; var r = false; var a = 0
        sprms(w, from, to) { op, at -> when (op) { 0x2416 -> t = w.u8(at) == 1; 0x2417 -> r = w.u8(at) == 1; 0x2403, 0x2461 -> a = w.u8(at) } }
        return Para(t, r, a)
    }
}

/** PowerPoint 97-2003: the text of every slide in order. */
internal object LegacyPpt {
    fun read(ole: Ole): WebDoc {
        val d = ole.stream("PowerPoint Document") ?: throw ReadException("This PowerPoint file is damaged.")
        val user = ole.stream("Current User")
        if (user != null && user.i32(12) == 0xF3D1C4DF.toInt()) throw ReadException("This PowerPoint file is locked with a password. Remove the password first.")
        // The file keeps old versions of slides; the persist directory tells which ones are current.
        val where = HashMap<Int, Int>()
        var edit = user?.i32(16) ?: 0
        var guard = 0
        while (edit > 0 && edit < d.size && guard++ < 1000 && d.u16(edit + 2) == 4085) {
            val dir = d.i32(edit + 8 + 12)
            var o = dir + 8
            val end = o + d.i32(dir + 4)
            while (o < end && o < d.size) {
                val v = d.i32(o); o += 4
                val id = v and 0xFFFFF
                for (k in 0 until (v ushr 20)) { where.putIfAbsent(id + k, d.i32(o)); o += 4 }
            }
            edit = d.i32(edit + 8 + 8)
        }
        var hasBijoy = false
        walk(d, 0, d.size) { type, _, at, len ->
            if (type == 4023 && Bijoy.isBijoyFont(String(d, at, minOf(64, len), Charsets.UTF_16LE).substringBefore('\u0000'))) hasBijoy = true
            true
        }
        class Slide(val ref: Int) { val texts = LinkedHashSet<String>() }
        val slides = ArrayList<Slide>()
        walk(d, 0, d.size) { type, ver, at, len ->
            if (type == 4080 && ver shr 4 == 0) {
                slides.clear() // a later outline replaces an older one
                walk(d, at, at + len) { t, _, a, l ->
                    if (t == 1011) slides += Slide(d.i32(a)) else text(d, t, a, l)?.let { slides.lastOrNull()?.texts?.add(it) }
                    false
                }
                false
            } else type == 1000
        }
        val sb = StringBuilder()
        slides.forEachIndexed { i, s ->
            where[s.ref]?.let { at ->
                walk(d, at, minOf(d.size.toLong(), at + 8L + d.i32(at + 4)).toInt()) { t, _, a, l ->
                    text(d, t, a, l)?.let { s.texts.add(it) }
                    true
                }
            }
            sb.append("<div class=hf>Slide ${i + 1} of ${slides.size}</div>")
            s.texts.filter { it.isNotBlank() && it != "*" }.map { if (hasBijoy && Bijoy.looksBijoy(it)) Bijoy.toUnicode(it) else it }.forEachIndexed { k, t ->
                val html = Html.esc(t).replace("\n", "<br>")
                sb.append(if (k == 0) "<h3>$html</h3>" else "<p>$html</p>")
            }
            sb.append("<div class=pb></div>")
        }
        if (slides.isEmpty()) throw ReadException("No slides could be read from this old PowerPoint file.")
        return WebDoc(Html.page(sb.toString()), listOf("Old .ppt files show their text only, without pictures and layout. Save as .pptx to see the full slides."))
    }

    private fun text(d: ByteArray, type: Int, at: Int, len: Int): String? = when (type) {
        4000 -> String(d, at, len, Charsets.UTF_16LE)
        4008 -> String(d, at, len, cp1252)
        else -> null
    }?.replace('\r', '\n')?.replace('\u000B', '\n')?.trim()

    /** Calls [f] for each record; when it returns true, a container's children are visited too. */
    private fun walk(d: ByteArray, from: Int, to: Int, f: (Int, Int, Int, Int) -> Boolean) {
        var o = from
        while (o + 8 <= to && o + 8 <= d.size) {
            val ver = d.u16(o); val type = d.u16(o + 2); val len = d.i32(o + 4)
            if (len < 0 || o + 8L + len > d.size) return
            if (f(type, ver, o + 8, len) && ver and 0xF == 0xF) walk(d, o + 8, o + 8 + len, f)
            o += 8 + len
        }
    }
}

/** Excel 97-2003 (BIFF8): values, dates, merged cells. */
internal object LegacyXls {
    fun read(ole: Ole): WebDoc {
        val b = ole.stream("Workbook") ?: throw ReadException("This file is from a very old version of Excel (5 or 95), which isn't supported.")
        val names = ArrayList<Triple<String, Int, Boolean>>() // name, position, visible worksheet
        val fmts = HashMap<Int, String>()
        val xfs = ArrayList<IntArray>() // font, format
        val fonts = ArrayList<Pair<Boolean, Boolean>>() // bold, bijoy
        var strings: List<String> = emptyList()
        var date1904 = false
        val notes = LinkedHashSet<String>()

        records(b, 0) { type, at, len, next ->
            when (type) {
                0x2F -> throw ReadException("This Excel file is locked with a password. Remove the password first.")
                0x85 -> names += Triple(str(b, at + 6, b.u8(at + 6), at + 7), b.i32(at), b.u8(at + 4) == 0 && b.u8(at + 5) == 0)
                0x22 -> date1904 = b.u16(at) == 1
                0x31 -> fonts += (b.u16(at + 6) >= 700) to Bijoy.isBijoyFont(str(b, at, b.u8(at + 14), at + 15))
                0x41E -> fmts[b.u16(at)] = str(b, at, b.u16(at + 2), at + 4)
                0xE0 -> xfs += intArrayOf(b.u16(at), b.u16(at + 2))
                0xFC -> strings = sst(b, at, len, next)
            }
            type != 0x0A
        }
        // Font number 4 doesn't exist in this format.
        fun font(xf: Int) = xfs.getOrNull(xf)?.get(0)?.let { fonts.getOrNull(if (it > 4) it - 1 else it) }

        val sheets = names.filter { it.third }.map { (name, pos, _) ->
            val out = SheetData(name)
            var pending: Triple<Int, Int, Int>? = null
            fun put(r: Int, c: Int, xf: Int, text: String, right: Boolean) {
                if (r >= SheetHtml.MAX_ROWS || c >= SheetHtml.MAX_COLS) { out.cut = true; return }
                val f = font(xf)
                out.rows.getOrPut(r) { java.util.TreeMap() }[c] = SheetCell(if (f?.second == true) Bijoy.toUnicode(text) else text, right, if (f?.first == true) "font-weight:bold;" else "")
            }
            fun num(r: Int, c: Int, xf: Int, v: Double) = put(r, c, xf, NumFmt.format(v, NumFmt.code(xfs.getOrNull(xf)?.get(1) ?: 0, fmts), date1904), true)
            var depth = 0
            records(b, pos) { type, at, len, _ ->
                if (type == 0x809) depth++
                if (depth <= 1) when (type) {
                    0xFD -> put(b.u16(at), b.u16(at + 2), b.u16(at + 4), strings.getOrNull(b.i32(at + 6)) ?: "", false)
                    0x203 -> num(b.u16(at), b.u16(at + 2), b.u16(at + 4), dbl(b, at + 6))
                    0x27E -> num(b.u16(at), b.u16(at + 2), b.u16(at + 4), rk(b.i32(at + 6)))
                    0xBD -> for (k in 0 until (len - 6) / 6) num(b.u16(at), b.u16(at + 2) + k, b.u16(at + 4 + k * 6), rk(b.i32(at + 6 + k * 6)))
                    0x204 -> put(b.u16(at), b.u16(at + 2), b.u16(at + 4), str(b, at, b.u16(at + 6), at + 8), false)
                    0x205 -> put(b.u16(at), b.u16(at + 2), b.u16(at + 4), if (b.u8(at + 7) == 1) "#ERROR" else if (b.u8(at + 6) == 1) "TRUE" else "FALSE", false)
                    0x06 -> {
                        val r = b.u16(at); val c = b.u16(at + 2); val xf = b.u16(at + 4)
                        if (b.u16(at + 12) == 0xFFFF) when (b.u8(at + 6)) {
                            0 -> pending = Triple(r, c, xf)
                            1 -> put(r, c, xf, if (b.u8(at + 8) == 1) "TRUE" else "FALSE", false)
                            2 -> put(r, c, xf, "#ERROR", false)
                        } else num(r, c, xf, dbl(b, at + 6))
                    }
                    0x207 -> pending?.let { (r, c, xf) -> put(r, c, xf, str(b, at, b.u16(at), at + 2), false); pending = null }
                    0xE5 -> for (k in 0 until b.u16(at)) { val o = at + 2 + k * 8; out.merges += intArrayOf(b.u16(o), b.u16(o + 4), b.u16(o + 2), b.u16(o + 6)) }
                    0xEC -> notes += "Charts and pictures placed on sheets are not shown."
                }
                if (type == 0x0A) depth--
                depth > 0
            }
            out
        }
        return WebDoc(SheetHtml.page(sheets, notes), notes.toList())
    }

    private fun records(b: ByteArray, from: Int, f: (type: Int, at: Int, len: Int, next: Int) -> Boolean) {
        var o = from
        while (o + 4 <= b.size) {
            val len = b.u16(o + 2)
            if (!f(b.u16(o), o + 4, len, o + 4 + len)) return
            o += 4 + len
        }
    }

    private fun dbl(b: ByteArray, o: Int): Double = java.lang.Double.longBitsToDouble((b.i32(o).toLong() and 0xFFFFFFFFL) or (b.i32(o + 4).toLong() shl 32))

    private fun rk(v: Int): Double {
        val x = if (v and 2 != 0) (v shr 2).toDouble() else java.lang.Double.longBitsToDouble((v.toLong() and 0xFFFFFFFCL) shl 32)
        return if (v and 1 != 0) x / 100 else x
    }

    /** A string of [n] characters whose option byte is at [at]. */
    private fun str(b: ByteArray, @Suppress("UNUSED_PARAMETER") rec: Int, n: Int, at: Int): String {
        val wide = b.u8(at) and 1 != 0
        val sb = StringBuilder(n)
        for (i in 0 until n) sb.append((if (wide) b.u16(at + 1 + i * 2) else b.u8(at + 1 + i)).toChar())
        return sb.toString()
    }

    /** The shared string table. Long tables continue in follow-up records, also in the middle of a string. */
    private fun sst(b: ByteArray, at: Int, len: Int, next: Int): List<String> {
        val parts = ArrayList<IntArray>() // start, end
        parts += intArrayOf(at, at + len)
        var o = next
        while (b.u16(o) == 0x3C && o + 4 <= b.size) { val l = b.u16(o + 2); parts += intArrayOf(o + 4, o + 4 + l); o += 4 + l }
        var p = 0
        var i = at
        fun fix() { while (i >= parts[p][1] && p < parts.lastIndex) { p++; i = parts[p][0] } }
        fun byte(): Int { fix(); return b.u8(i++) }
        fun short() = byte() or (byte() shl 8)
        fun int() = short() or (short() shl 16)
        int()
        val count = int()
        val out = ArrayList<String>(minOf(maxOf(count, 0), 100_000))
        for (k in 0 until count) {
            fix()
            if (i >= parts[p][1]) break
            val n = short()
            var opt = byte()
            val runs = if (opt and 8 != 0) short() else 0
            val ext = if (opt and 4 != 0) int() else 0
            val sb = StringBuilder(n)
            while (sb.length < n) {
                if (i >= parts[p][1]) {
                    if (p == parts.lastIndex) break
                    p++; i = parts[p][0]
                    opt = b.u8(i++) // the continuation says again whether characters are one or two bytes
                }
                if (opt and 1 != 0) { sb.append(b.u16(i).toChar()); i += 2 } else sb.append(b.u8(i++).toChar())
            }
            out += sb.toString()
            var skip = runs * 4 + ext
            while (skip > 0) { fix(); val s = minOf(skip, parts[p][1] - i); if (s <= 0) break; i += s; skip -= s }
        }
        return out
    }
}
