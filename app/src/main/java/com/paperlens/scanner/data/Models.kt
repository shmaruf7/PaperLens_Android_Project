package com.paperlens.scanner.data

import org.json.JSONArray
import org.json.JSONObject

/** The kind of scan, which decides default name, filter and post-processing. */
enum class DocType(val label: String) {
    DOCUMENT("Document"),
    BOOK("Book"),
    ID_CARD("ID card"),
    BUSINESS_CARD("Business card"),
    WHITEBOARD("Whiteboard"),
    IMPORTED("Imported"),
}

/** Image filters, applied non-destructively on top of the page's base image. */
enum class PageFilter(val label: String) {
    ORIGINAL("Original"),
    AUTO_COLOR("Auto enhance"),
    GRAYSCALE("Grayscale"),
    BLACK_WHITE("B&W"),
    WHITEBOARD("Whiteboard"),
    LIGHT_TEXT("Light text"),
}

/** One recognised word with its box, in pixels of the page's rendered image. */
data class OcrWord(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

/**
 * A page keeps three files inside its document folder:
 *  - original: exactly what the scanner produced (used by "Reset")
 *  - base: original + geometry edits (crop, rotate, markup)
 *  - rendered: base + filter + brightness/contrast (what you see and export)
 */
data class Page(
    val id: String,
    val original: String,
    val base: String,
    val rendered: String,
    val filter: PageFilter = PageFilter.ORIGINAL,
    val brightness: Float = 0f,   // -100 .. 100
    val contrast: Float = 1f,     // 0.5 .. 2.0
    val text: String = "",
    val words: List<OcrWord> = emptyList(),
    val ocrDone: Boolean = false,
    val textEdited: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
    /** Page number in the PDF this page was imported from, or -1 when it has none or its picture was changed. */
    val source: Int = -1,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("source", source)
        put("id", id); put("original", original); put("base", base); put("rendered", rendered)
        put("filter", filter.name); put("brightness", brightness.toDouble()); put("contrast", contrast.toDouble())
        put("text", text); put("ocrDone", ocrDone); put("textEdited", textEdited)
        put("width", width); put("height", height)
        val arr = JSONArray()
        words.forEach { w ->
            arr.put(JSONArray().apply { put(w.text); put(w.left); put(w.top); put(w.right); put(w.bottom) })
        }
        put("words", arr)
    }

    companion object {
        fun fromJson(o: JSONObject): Page {
            val wordsArr = o.optJSONArray("words") ?: JSONArray()
            val words = (0 until wordsArr.length()).mapNotNull { i ->
                val a = wordsArr.optJSONArray(i) ?: return@mapNotNull null
                OcrWord(a.optString(0), a.optInt(1), a.optInt(2), a.optInt(3), a.optInt(4))
            }
            return Page(
                id = o.getString("id"),
                original = o.getString("original"),
                base = o.getString("base"),
                rendered = o.getString("rendered"),
                filter = runCatching { PageFilter.valueOf(o.optString("filter")) }.getOrDefault(PageFilter.ORIGINAL),
                brightness = o.optDouble("brightness", 0.0).toFloat(),
                contrast = o.optDouble("contrast", 1.0).toFloat(),
                text = o.optString("text", ""),
                words = words,
                ocrDone = o.optBoolean("ocrDone", false),
                textEdited = o.optBoolean("textEdited", false),
                width = o.optInt("width", 0),
                height = o.optInt("height", 0),
                source = o.optInt("source", -1),
            )
        }
    }
}

data class ScanDocument(
    val id: String,
    val name: String,
    val type: DocType,
    val created: Long,
    val modified: Long,
    val pages: List<Page>,
) {
    val fullText: String
        get() = pages.mapIndexed { i, p -> "[Page ${i + 1}]\n${p.text}" }.joinToString("\n\n")

    val ocrComplete: Boolean get() = pages.isNotEmpty() && pages.all { it.ocrDone }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("name", name); put("type", type.name)
        put("created", created); put("modified", modified)
        put("pages", JSONArray().apply { pages.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(o: JSONObject): ScanDocument {
            val arr = o.optJSONArray("pages") ?: JSONArray()
            return ScanDocument(
                id = o.getString("id"),
                name = o.optString("name", "Scan"),
                type = runCatching { DocType.valueOf(o.optString("type")) }.getOrDefault(DocType.DOCUMENT),
                created = o.optLong("created"),
                modified = o.optLong("modified"),
                pages = (0 until arr.length()).map { Page.fromJson(arr.getJSONObject(it)) },
            )
        }
    }
}
