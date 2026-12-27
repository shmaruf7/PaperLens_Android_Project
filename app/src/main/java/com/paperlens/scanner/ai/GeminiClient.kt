package com.paperlens.scanner.ai

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class GeminiException(message: String) : Exception(message)

data class ChatTurn(val fromUser: Boolean, val text: String)

/**
 * Minimal Gemini API client (REST, no SDK). Uses your own free API key from Google AI Studio.
 * Docs: https://ai.google.dev/gemini-api/docs
 */
class GeminiClient(private val apiKey: String, private val model: String) {

    private val base = "https://generativelanguage.googleapis.com/v1beta"

    /**
     * @param system   instructions for the model
     * @param history  previous turns (oldest first); the last one must be the user's question
     * @param images   JPEG bytes sent along with the first user message (pages of the scan)
     */
    suspend fun generate(
        system: String,
        history: List<ChatTurn>,
        images: List<ByteArray> = emptyList(),
        temperature: Double = 0.3,
    ): String = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) throw GeminiException("Add your free Gemini API key in Settings first.")
        val contents = JSONArray()
        history.forEachIndexed { i, turn ->
            val parts = JSONArray()
            if (i == 0 && turn.fromUser) {
                images.forEach { bytes ->
                    parts.put(JSONObject().put("inline_data", JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP))))
                }
            }
            parts.put(JSONObject().put("text", turn.text))
            contents.put(JSONObject().put("role", if (turn.fromUser) "user" else "model").put("parts", parts))
        }
        val body = JSONObject()
            .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", contents)
            .put("generationConfig", JSONObject().put("temperature", temperature))

        val url = URL("$base/models/${URLEncoder.encode(model, "UTF-8")}:generateContent")
        val json = request(url, "POST", body.toString())
        val candidates = json.optJSONArray("candidates")
        if (candidates == null || candidates.length() == 0) {
            val reason = json.optJSONObject("promptFeedback")?.optString("blockReason")
            throw GeminiException(if (!reason.isNullOrBlank()) "The request was blocked ($reason)." else "No answer was returned.")
        }
        val parts = candidates.getJSONObject(0).optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val p = parts.getJSONObject(i)
            if (p.optBoolean("thought", false)) continue
            sb.append(p.optString("text", ""))
        }
        sb.toString().trim().ifEmpty { throw GeminiException("The model returned an empty answer.") }
    }

    /** Lists models your key can use for text generation. */
    suspend fun listModels(): List<String> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) throw GeminiException("Add your API key first.")
        val result = mutableListOf<String>()
        var pageToken: String? = null
        do {
            val q = "pageSize=100" + (pageToken?.let { "&pageToken=" + URLEncoder.encode(it, "UTF-8") } ?: "")
            val json = request(URL("$base/models?$q"), "GET", null)
            val models = json.optJSONArray("models") ?: JSONArray()
            for (i in 0 until models.length()) {
                val m = models.getJSONObject(i)
                val methods = m.optJSONArray("supportedGenerationMethods") ?: JSONArray()
                val canGenerate = (0 until methods.length()).any { methods.optString(it) == "generateContent" }
                val name = m.optString("name").removePrefix("models/")
                if (canGenerate && name.contains("gemini") && !name.contains("tts") && !name.contains("image")) result += name
            }
            pageToken = json.optString("nextPageToken").ifBlank { null }
        } while (pageToken != null)
        result.sorted()
    }

    private fun request(url: URL, method: String, body: String?): JSONObject {
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 20_000
            readTimeout = 120_000
            setRequestProperty("x-goog-api-key", apiKey)
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            if (body != null) doOutput = true
        }
        try {
            if (body != null) conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(text).getJSONObject("error").getString("message") }.getOrNull()
                throw GeminiException(
                    when (code) {
                        400 -> "Request rejected: ${msg ?: "bad request"}"
                        401, 403 -> "Your API key was not accepted. Check it in Settings. ${msg ?: ""}".trim()
                        404 -> "Model \"$model\" not found. Pick another model in Settings."
                        429 -> "Free quota reached for now. Wait a minute and try again, or choose another model in Settings."
                        else -> "Gemini error $code: ${msg ?: text.take(200)}"
                    }
                )
            }
            return JSONObject(text)
        } catch (e: GeminiException) {
            throw e
        } catch (e: java.io.IOException) {
            throw GeminiException("No connection to Gemini. Check your internet. (${e.message})")
        } finally {
            conn.disconnect()
        }
    }
}

/** Prompts used by the AI Assistant. */
object Prompts {
    fun system(docName: String): String = """
You are the AI Assistant inside a document scanner app. You help the user understand the scanned document "$docName".
Rules:
- Answer only from the document text and page images provided. If the answer is not in the document, say so plainly.
- After every fact taken from the document, cite its page like [p. 2]. Use the page numbers given in the [Page N] markers.
- Keep answers short and clear. Use bullet points for lists. Reply in the language the user writes in (English or Bangla).
- Never invent amounts, dates, names or numbers.
""".trimIndent()

    fun documentContext(fullText: String, maxChars: Int = 120_000): String {
        val text = if (fullText.length > maxChars) fullText.take(maxChars) + "\n[...document truncated...]" else fullText
        return "Here is the recognised text of the scanned document, page by page:\n\n$text"
    }

    /** Reading one page image. Accuracy matters more than a complete-looking text. */
    const val READ_PAGE = """You transcribe one photographed document page, which may be handwritten, creased, stamped or partly hidden by reflections.
Rules:
- Write exactly what is on the page, in its original language and script, line by line. Do not translate, correct, summarise or explain.
- Copy numbers, dates, names and amounts digit by digit and letter by letter.
- Where something can't be read with certainty, write [unclear] in its place. Never guess and never fill gaps from context.
- Write tables row by row with cells separated by " | ". Note stamps and signatures as [stamp: text] or [signature].
- Reply with the transcription only."""

    const val SUMMARY = "Give a generative summary of this document: start with a 2–3 sentence overview, then a short outline with a heading and 1–2 sentence summary for each main section. Cite pages."
    const val KEY_POINTS = "List the key points of this document as short bullet points, with page citations."
    const val DATES_AMOUNTS = "Extract every date, deadline, amount of money, ID/reference number and name in this document as a table-like list, with page citations."
    const val EXPLAIN = "Explain this document in simple words, as if to a friend. Mention anything I need to act on."
    const val TO_BANGLA = "Translate the document into Bangla (বাংলা). Keep the page structure with headings like 'Page 1'."
    const val TO_ENGLISH = "Translate the document into English. Keep the page structure with headings like 'Page 1'."
    const val NAME = "Suggest one short, descriptive file name for this document (max 6 words, no file extension, no quotes). Reply with the name only."
}
