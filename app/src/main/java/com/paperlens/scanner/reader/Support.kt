package com.paperlens.scanner.reader

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

// ---------------- XML ----------------
// Tags are matched by local name ("w:p" and "p" are both "p"), because some programs use other prefixes.

internal fun parseXml(bytes: ByteArray): Element =
    DocumentBuilderFactory.newInstance().newDocumentBuilder().apply {
        // Never fetch anything a document points to.
        setEntityResolver { _, _ -> org.xml.sax.InputSource(ByteArrayInputStream(ByteArray(0))) }
    }.parse(ByteArrayInputStream(bytes)).documentElement

internal val Node.ln: String get() = nodeName.substringAfter(':')

internal val Element.kids: List<Element>
    get() {
        val out = ArrayList<Element>()
        var n: Node? = firstChild
        while (n != null) { if (n is Element) out += n; n = n.nextSibling }
        return out
    }

internal fun Element.kid(name: String): Element? {
    var n: Node? = firstChild
    while (n != null) { if (n is Element && n.ln == name) return n; n = n.nextSibling }
    return null
}

internal fun Element.path(vararg names: String): Element? = names.fold(this as Element?) { e, n -> e?.kid(n) }

internal fun Element.find(name: String): Element? {
    for (k in kids) { if (k.ln == name) return k; k.find(name)?.let { return it } }
    return null
}

internal fun Element.findAll(name: String, out: MutableList<Element> = ArrayList()): List<Element> {
    for (k in kids) { if (k.ln == name) out += k; k.findAll(name, out) }
    return out
}

/** Attribute by local name; an attribute without a prefix wins ("id" before "r:id"). */
internal fun Element.attr(name: String): String? {
    if (hasAttribute(name)) return getAttribute(name)
    val a = attributes
    for (i in 0 until a.length) { val n = a.item(i); if (n.ln == name) return n.nodeValue }
    return null
}

/** Attribute that must have a prefix, for relationship ids such as r:id. */
internal fun Element.rel(name: String): String? {
    val a = attributes
    for (i in 0 until a.length) { val n = a.item(i); if (n.nodeName.endsWith(":$name")) return n.nodeValue }
    return null
}

internal val Element.text: String get() = textContent ?: ""

// ---------------- ZIP packages ----------------

/** Read access to a ZIP based document, with limits so a damaged or hostile file can't fill the memory. */
internal class Pkg(private val file: File) : Closeable {
    private val zip = ZipFile(file)
    override fun close() = zip.close()

    fun has(path: String) = zip.getEntry(path) != null
    val names: List<String> get() = zip.entries().toList().map { it.name }

    fun bytes(path: String): ByteArray? {
        val e = zip.getEntry(path) ?: return null
        return zip.getInputStream(e).use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > MAX_PART) throw ReadException("This file is too large to show on the phone.")
            }
            out.toByteArray()
        }
    }

    fun <T> stream(path: String, block: (java.io.InputStream) -> T): T? =
        zip.getEntry(path)?.let { e -> zip.getInputStream(e).use(block) }

    fun xml(path: String): Element? = bytes(path)?.let { parseXml(it) }

    /** Relationship id → target path inside the package (external targets are kept as they are). */
    fun rels(part: String): Map<String, String> {
        val dir = part.substringBeforeLast('/', "")
        val relsPath = (if (dir.isEmpty()) "" else "$dir/") + "_rels/" + part.substringAfterLast('/') + ".rels"
        val root = xml(relsPath) ?: return emptyMap()
        return root.kids.mapNotNull { r ->
            val id = r.attr("Id") ?: return@mapNotNull null
            val target = r.attr("Target") ?: return@mapNotNull null
            id to if (r.attr("TargetMode") == "External") target else resolve(dir, target)
        }.toMap()
    }

    companion object {
        const val MAX_PART = 60 * 1024 * 1024

        fun resolve(dir: String, target: String): String {
            if (target.startsWith("/")) return target.removePrefix("/")
            val parts = ArrayList(dir.split('/').filter { it.isNotEmpty() })
            target.split('/').forEach { p ->
                when (p) { "", "." -> {}; ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex); else -> parts += p }
            }
            return parts.joinToString("/")
        }

        /** Serves pictures after reading is finished, opening the file again for each one. */
        fun resources(file: File): (String) -> ByteArray? = { path -> Pkg(file).use { it.bytes(path) } }
    }
}

// ---------------- HTML ----------------

internal object Html {
    fun esc(s: String): String {
        val sb = StringBuilder(s.length + 16)
        for (c in s) when {
            c == '&' -> sb.append("&amp;")
            c == '<' -> sb.append("&lt;")
            c == '>' -> sb.append("&gt;")
            c == '"' -> sb.append("&quot;")
            c == '\t' -> sb.append("&emsp;")
            c < ' ' && c != '\n' -> {}
            else -> sb.append(c)
        }
        return sb.toString()
    }

    /** Path of a package part, safe inside src="…". */
    fun url(path: String): String = "/" + path.split('/').joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

    /** Only colours and names that can't break out of a style attribute. */
    fun color(hex: String?): String? = hex?.takeIf { it.matches(Regex("[0-9A-Fa-f]{6}")) }?.let { "#$it" }

    private const val CSS = """
*{box-sizing:border-box}
body{margin:0;padding:16px;font:16px/1.45 sans-serif;color:#111;background:#fff;overflow-wrap:break-word}
img{max-width:100%;height:auto}
table{border-collapse:collapse;max-width:100%}
td,th{vertical-align:top;padding:3px 6px;text-align:left}
.g td,.g th{border:1px solid #888}
.w{overflow-x:auto}
.hf{color:#666;font-size:.9em;padding:4px 0;margin-bottom:10px;border-bottom:1px solid #ddd}
.ft{border-bottom:0;border-top:1px solid #ddd;margin-top:16px}
.pb{border-top:2px dashed #ccc;margin:18px 0}
.box{border:1px solid #bbb;padding:6px;margin:6px 0}
.miss{display:inline-block;border:1px dashed #999;color:#666;padding:6px 10px;margin:4px 0;font-size:14px}
.sheet td{border:1px solid #d5d5d5;white-space:pre-wrap;font-size:14px;max-width:360px}
.sheet .n{background:#f1f3f4;color:#666;text-align:center;font-size:12px}
.r{text-align:right}
pre{white-space:pre-wrap;font:15px/1.45 sans-serif;margin:0}
code{font-family:monospace;background:#f1f3f4}
h1,h2,h3,h4{line-height:1.25}
a{color:#0b57d0}
"""

    fun page(body: String, css: String = "", viewport: String = "width=device-width"): String =
        "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"$viewport\"><style>$CSS$css</style></head><body>$body</body></html>"
}
