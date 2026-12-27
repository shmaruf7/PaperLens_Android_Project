package com.paperlens.scanner.pdf

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A piece of text on a page. Positions are in points from the top left corner; [y] is the baseline. */
data class PdfWord(
    val text: String, val x: Float, val y: Float, val w: Float, val size: Float,
    val bold: Boolean = false, val italic: Boolean = false, val font: String = "", val color: Int = 0,
    /** True when this piece continues the previous one without a space (only its look changed). */
    val glued: Boolean = false,
) {
    val right get() = x + w
    val midX get() = x + w / 2
    val midY get() = y - size * 0.35f
}

/** A straight ruling line: horizontal when [y1] == [y2], otherwise vertical. */
data class PdfRule(val x1: Float, val y1: Float, val x2: Float, val y2: Float)

data class PdfPicture(val x: Float, val y: Float, val w: Float, val h: Float, val id: Int)

/**
 * Rebuilds paragraphs and tables from loose words. A PDF only says where letters are, not what belongs together,
 * so this is careful guessing: ruled tables are found from their lines, paragraphs from line spacing and line ends.
 */
object PdfLayout {

    sealed class Block { abstract val top: Float }

    class Para(
        val words: List<PdfWord>, val align: String, val indent: Float, override val top: Float, val bottom: Float, val size: Float,
        /** Distance of each tab stop from the left margin, in the order the tabs appear. */
        val tabs: List<Float>, var before: Float = 0f,
    ) : Block() {
        /** Text with "\t" where the line had a wide gap. */
        val text: String get() = buildString {
            words.forEachIndexed { i, w -> if (i > 0 && !w.glued) append(if (gapBefore(words, i)) '\t' else ' '); append(w.text) }
        }
    }

    class Cell(val paras: List<Para>, val span: Int, /** null, "restart" or "continue" */ val merge: String?)
    class Table(val widths: List<Float>, val rows: List<List<Cell>>, val left: Float, override val top: Float, val bottom: Float) : Block()
    class Picture(val pic: PdfPicture) : Block() { override val top get() = pic.y }

    class Line(val words: MutableList<PdfWord>) {
        val left get() = words.minOf { it.x }
        val right get() = words.maxOf { it.right }
        val base get() = words[0].y
        val size get() = words.maxOf { it.size }
        val text get() = buildString { words.forEachIndexed { i, w -> if (i > 0 && !w.glued) append(' '); append(w.text) } }
    }

    internal fun gapBefore(words: List<PdfWord>, i: Int): Boolean {
        val a = words[i - 1]; val b = words[i]
        return abs(a.y - b.y) < a.size * 0.5f && b.x - a.right > max(a.size, b.size) * 2.2f
    }

    fun build(words: List<PdfWord>, rules: List<PdfRule>, pictures: List<PdfPicture>, pageW: Float): List<Block> {
        val tables = findTables(rules)
        val left = ArrayList(words)
        val out = ArrayList<Block>()
        for (t in tables) {
            val inside = left.filter { it.midX > t.xs.first() && it.midX < t.xs.last() && it.midY > t.ys.first() && it.midY < t.ys.last() }
            if (inside.isEmpty()) continue
            left.removeAll(inside.toSet())
            out += fill(t, inside)
        }
        val lines = lines(left)
        if (lines.isNotEmpty()) {
            val l = lines.minOf { it.left }
            val r = max(lines.maxOf { it.right }, pageW - l)
            val paras = paragraphs(lines, l, r)
            val placed = (out + pictures.map { Picture(it) }).sortedBy { it.top }.toMutableList<Block>()
            // Text keeps the order of the file (right for columns); tables and pictures go in by height.
            val merged = ArrayList<Block>()
            for (p in paras) {
                while (placed.isNotEmpty() && placed[0].top < p.top) merged += placed.removeAt(0)
                merged += p
            }
            merged += placed
            return merged
        }
        return (out + pictures.map { Picture(it) }).sortedBy { it.top }
    }

    // ---------------- lines and paragraphs ----------------

    fun lines(words: List<PdfWord>): List<Line> {
        val out = ArrayList<Line>()
        for (w in words) {
            val cur = out.lastOrNull()
            val last = cur?.words?.last()
            val same = last != null && abs(last.midY - w.midY) < max(last.size, w.size) * 0.45f && w.x > last.right - max(last.size, w.size)
            if (same) cur!!.words += w else out += Line(mutableListOf(w.copy(glued = false)))
        }
        return out
    }

    private val listStart = Regex("^([•▪●○◦‣➢✓\\-–*]|[(]?[0-9০-৯]{1,3}[.)।]|[(]?[a-zA-Zivx]{1,4}[.)])\\s?.*")

    fun paragraphs(lines: List<Line>, l: Float, r: Float): List<Para> {
        val width = max(1f, r - l)
        val groups = ArrayList<MutableList<Line>>()
        for (line in lines) {
            val prev = groups.lastOrNull()?.last()
            var join = false
            if (prev != null) {
                val gap = line.base - prev.base
                // Right edge of this column: the longest line that starts at about the same place.
                val edge = lines.filter { abs(it.left - prev.left) < prev.size * 3 }.maxOf { it.right }
                val first = line.words[0]
                join = gap > prev.size * 0.7f && gap < prev.size * 1.9f && abs(line.size - prev.size) < prev.size * 0.12f &&
                    abs(line.left - prev.left) < prev.size * 4 && !listStart.matches(line.text) &&
                    prev.right + first.size * 0.3f + first.w > edge && prev.right - prev.left > width * 0.3f &&
                    !hasGap(prev) && !hasGap(line)
            }
            if (join) groups.last() += line else groups += mutableListOf(line)
        }
        var prevBottom = Float.NaN
        return groups.map { g ->
            val first = g[0]
            val left = g.minOf { it.left }; val right = g.maxOf { it.right }
            val sideL = left - l; val sideR = r - right
            val align = when {
                hasGap(first) -> "left"
                sideL > width * 0.06f && abs(sideL - sideR) < width * 0.05f -> "center"
                sideR < width * 0.03f && sideL > width * 0.3f && g.size == 1 -> "right"
                else -> "left"
            }
            val words = ArrayList<PdfWord>()
            g.forEachIndexed { i, line ->
                val hyphen = i > 0 && words.last().text.endsWith("-") && line.words[0].text.firstOrNull()?.isLowerCase() == true
                line.words.forEachIndexed { k, w -> words += if (k == 0 && hyphen) w.copy(glued = true) else w }
            }
            val tabs = if (align == "left") first.words.indices.drop(1).filter { gapBefore(first.words, it) }.map { first.words[it].x - l } else emptyList()
            val top = first.base - first.size
            val bottom = g.last().base + g.last().size * 0.25f
            val before = if (prevBottom.isNaN() || top < prevBottom) 0f else top - prevBottom
            prevBottom = bottom
            Para(words, align, if (align == "left" && sideL < width * 0.35f) max(0f, min(first.left, left) - l) else 0f, top, bottom, g.map { it.size }.sorted()[g.size / 2], tabs, before)
        }
    }

    private fun hasGap(line: Line) = line.words.indices.drop(1).any { gapBefore(line.words, it) }

    // ---------------- ruled tables ----------------

    private class Grid(val xs: List<Float>, val ys: List<Float>, val hs: List<PdfRule>, val vs: List<PdfRule>)

    private const val T = 3f

    private fun merge(rules: List<PdfRule>, horizontal: Boolean): List<PdfRule> {
        fun pos(r: PdfRule) = if (horizontal) r.y1 else r.x1
        fun a(r: PdfRule) = if (horizontal) min(r.x1, r.x2) else min(r.y1, r.y2)
        fun b(r: PdfRule) = if (horizontal) max(r.x1, r.x2) else max(r.y1, r.y2)
        fun make(p: Float, s: Float, e: Float) = if (horizontal) PdfRule(s, p, e, p) else PdfRule(p, s, p, e)
        val lanes = ArrayList<MutableList<PdfRule>>()
        for (r in rules.sortedBy { pos(it) }) {
            val lane = lanes.lastOrNull()
            if (lane != null && pos(r) - pos(lane[0]) < T) lane += r else lanes += mutableListOf(r)
        }
        return lanes.flatMap { lane ->
            val p = lane.map { pos(it) }.average().toFloat()
            val out = ArrayList<PdfRule>()
            for (r in lane.sortedBy { a(it) }) {
                val last = out.lastOrNull()
                if (last != null && a(r) <= b(last) + T) out[out.lastIndex] = make(p, a(last), max(b(last), b(r)))
                else out += make(p, a(r), b(r))
            }
            out
        }.filter { b(it) - a(it) > 6f }
    }

    private fun findTables(rules: List<PdfRule>): List<Grid> {
        val hs = merge(rules.filter { abs(it.y1 - it.y2) < 1f }, true)
        val vs = merge(rules.filter { abs(it.x1 - it.x2) < 1f }, false)
        if (hs.size + vs.size > 4000) return emptyList() // a drawing, not a table
        val parent = IntArray(hs.size + vs.size) { it }
        fun root(i: Int): Int { var k = i; while (parent[k] != k) { parent[k] = parent[parent[k]]; k = parent[k] }; return k }
        hs.forEachIndexed { i, h ->
            vs.forEachIndexed { j, v ->
                if (v.x1 > h.x1 - T && v.x1 < h.x2 + T && h.y1 > v.y1 - T && h.y1 < v.y2 + T) parent[root(i)] = root(hs.size + j)
            }
        }
        return parent.indices.groupBy { root(it) }.values.mapNotNull { g ->
            val h = g.filter { it < hs.size }.map { hs[it] }
            val v = g.filter { it >= hs.size }.map { vs[it - hs.size] }
            val xs = distinct(v.map { it.x1 }); val ys = distinct(h.map { it.y1 })
            if (xs.size < 2 || ys.size < 2 || (xs.size - 1) * (ys.size - 1) < 2 || xs.size > 60) null else Grid(xs, ys, h, v)
        }
    }

    private fun distinct(v: List<Float>): List<Float> {
        val out = ArrayList<Float>()
        v.sorted().forEach { if (out.isEmpty() || it - out.last() > T) out += it }
        return out
    }

    private fun fill(g: Grid, words: List<PdfWord>): Table {
        val cols = g.xs.size - 1; val rows = g.ys.size - 1
        fun lineRight(r: Int, c: Int): Boolean { // is there a line on the right side of this cell?
            val x = g.xs[c + 1]; val y = (g.ys[r] + g.ys[r + 1]) / 2
            return g.vs.any { abs(it.x1 - x) < T && it.y1 < y && it.y2 > y }
        }
        fun lineAbove(r: Int, c: Int, span: Int): Boolean {
            val y = g.ys[r]; val x = (g.xs[c] + g.xs[c + span]) / 2
            return g.hs.any { abs(it.y1 - y) < T && it.x1 < x && it.x2 > x }
        }
        // the (row, col) that owns each grid square, and its size
        class Area(val row: Int, val col: Int, val span: Int, var down: Int = 1)
        val owner = Array(rows) { arrayOfNulls<Area>(cols) }
        for (r in 0 until rows) {
            var c = 0
            while (c < cols) {
                var span = 1
                while (c + span < cols && !lineRight(r, c + span - 1)) span++
                val up = if (r > 0) owner[r - 1][c] else null
                val area = if (up != null && up.col == c && up.span == span && !lineAbove(r, c, span)) up.also { it.down++ } else Area(r, c, span)
                for (k in c until c + span) owner[r][k] = area
                c += span
            }
        }
        val texts = HashMap<Area, MutableList<PdfWord>>()
        words.forEach { w ->
            val c = g.xs.indexOfLast { it <= w.midX }.coerceIn(0, cols - 1)
            val r = g.ys.indexOfLast { it <= w.midY }.coerceIn(0, rows - 1)
            texts.getOrPut(owner[r][c]!!) { ArrayList() } += w
        }
        val table = (0 until rows).map { r ->
            val out = ArrayList<Cell>()
            var c = 0
            while (c < cols) {
                val a = owner[r][c]!!
                val own = a.row == r
                val paras = if (own) texts[a]?.let { ws ->
                    val lines = lines(ws)
                    val l = g.xs[a.col]; val rr = g.xs[a.col + a.span]
                    // Inside a cell the text rarely starts right at the line, so its own left edge counts.
                    val inner = min(lines.minOf { it.left }, l + 6f)
                    paragraphs(lines, inner, rr - (inner - l))
                }.orEmpty() else emptyList()
                out += Cell(paras, a.span, if (a.down == 1) null else if (own) "restart" else "continue")
                c += a.span
            }
            out
        }
        return Table((0 until cols).map { g.xs[it + 1] - g.xs[it] }, table, g.xs.first(), g.ys.first(), g.ys.last())
    }
}
