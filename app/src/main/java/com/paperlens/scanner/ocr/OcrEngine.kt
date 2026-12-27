package com.paperlens.scanner.ocr

import android.content.Context
import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.googlecode.tesseract.android.TessBaseAPI
import com.paperlens.scanner.data.OcrLanguage
import com.paperlens.scanner.data.OcrWord
import com.paperlens.scanner.imaging.ImageUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.roundToInt

data class OcrResult(
    val text: String,
    val words: List<OcrWord>,
    /** How many Bangla words the Bangla reader was sure about. */
    val sureBangla: Int = 0,
)

/**
 * Text recognition, fully on-device:
 *  - English: Google ML Kit (fast, accurate for Latin script)
 *  - Bangla / Bangla+English: Tesseract with the bundled "ben" and "eng" models
 * Word boxes are returned in the coordinates of the image that was passed in.
 */
class OcrEngine(private val context: Context) {

    private val tessLock = Mutex()
    private val tessDir: File get() = File(context.filesDir, "tesseract")

    suspend fun recognize(file: File, language: OcrLanguage): OcrResult = withContext(Dispatchers.Default) {
        val bmp = ImageUtils.decodeFile(file) ?: return@withContext OcrResult("", emptyList())
        try {
            recognize(bmp, language)
        } finally {
            bmp.recycle()
        }
    }

    /** With [keepBangla] the Bangla reader's result is always used, for text that is known to be Bangla. */
    suspend fun recognize(bitmap: Bitmap, language: OcrLanguage, keepBangla: Boolean = false): OcrResult {
        val code = language.tessCode
        if (code == null) return mlKit(bitmap)
        val read = tesseract(bitmap, code)
        // The Bangla reader turns English words and dotted lines into Bangla digits. A page without real Bangla words is
        // English, and the English reader does that much better.
        if (!keepBangla && "eng" in code && mostlyLatin(read.text, read.sureBangla)) {
            runCatching { mlKit(bitmap) }.getOrNull()?.takeIf { it.text.length > 3 }?.let { return tidy(it) }
        }
        return tidy(read)
    }

    // ---------------- ML Kit (English / Latin) ----------------

    private suspend fun mlKit(bitmap: Bitmap): OcrResult {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        try {
            val text = suspendCancellableCoroutine { cont ->
                recognizer.process(InputImage.fromBitmap(bitmap, 0))
                    .addOnSuccessListener { cont.resume(it) }
                    .addOnFailureListener { cont.resumeWithException(it) }
            }
            val words = mutableListOf<OcrWord>()
            for (block in text.textBlocks) for (line in block.lines) for (el in line.elements) {
                val r = el.boundingBox ?: continue
                words += OcrWord(el.text, r.left, r.top, r.right, r.bottom)
            }
            val lines = text.textBlocks.flatMap { it.lines }.map { l ->
                val r = l.boundingBox
                OcrWord(l.text, r?.left ?: 0, r?.top ?: 0, r?.right ?: 0, r?.bottom ?: 0)
            }
            return OcrResult(joinNumbers(lines), words)
        } finally {
            recognizer.close()
        }
    }

    // ---------------- Tesseract (Bangla + English) ----------------

    private fun ensureTessData(code: String) {
        val dataDir = File(tessDir, "tessdata").apply { mkdirs() }
        code.split("+").forEach { lang ->
            val target = File(dataDir, "$lang.traineddata")
            if (!target.exists() || target.length() == 0L) {
                context.assets.open("tessdata/$lang.traineddata").use { input ->
                    target.outputStream().use { input.copyTo(it) }
                }
            }
        }
    }

    private suspend fun tesseract(source: Bitmap, code: String): OcrResult = tessLock.withLock {
        withContext(Dispatchers.Default) {
            ensureTessData(code)
            // Tesseract is slow on 12 MP photos; ~2200 px on the long side keeps accuracy and speed.
            val maxSide = 2200
            val longest = max(source.width, source.height)
            val scale = if (longest > maxSide) maxSide.toFloat() / longest else 1f
            val work = if (scale < 1f) {
                Bitmap.createScaledBitmap(source, (source.width * scale).roundToInt(), (source.height * scale).roundToInt(), true)
            } else source

            val tess = TessBaseAPI()
            try {
                if (!tess.init(tessDir.absolutePath, code)) {
                    return@withContext OcrResult("", emptyList())
                }
                tess.setImage(work)
                val text = tess.getUTF8Text() ?: ""
                val hocr = tess.getHOCRText(0) ?: ""
                val inv = 1f / scale
                val words = parseHocrWords(hocr).map { w ->
                    if (scale < 1f) OcrWord(
                        w.text, (w.left * inv).roundToInt(), (w.top * inv).roundToInt(),
                        (w.right * inv).roundToInt(), (w.bottom * inv).roundToInt(),
                    ) else w
                }
                OcrResult(text.trim(), words, sureBanglaWords(hocr))
            } finally {
                tess.recycle()
                if (work !== source) work.recycle()
            }
        }
    }

    companion object {
        /**
         * The English reader returns page numbers and amounts at the right edge as lines of their own, after all other
         * text. Here they go back to the end of the line they stand on.
         */
        fun joinNumbers(lines: List<OcrWord>): String {
            val numbers = lines.filter { l -> l.text.any { it.isDigit() } && l.text.all { it.isDigit() || it in " .,…" } }
            val text = lines.filter { it !in numbers }.map { mutableListOf(it) }
            val alone = ArrayList<OcrWord>()
            for (n in numbers.sortedBy { it.left }) {
                val mid = (n.top + n.bottom) / 2
                val home = text.filter { it[0].right <= n.left + 5 && mid in it[0].top..it[0].bottom }.maxByOrNull { it[0].right }
                if (home != null) home += n else alone += n
            }
            // Numbers that stand on no line keep the place where the reader had them.
            return (text.map { it[0] to it.joinToString(" ") { w -> w.text } } + alone.map { it to it.text })
                .sortedBy { (first, _) -> lines.indexOfFirst { it === first } }.joinToString("\n") { it.second }
        }

        private fun isBanglaLetter(c: Char) = c.code in 0x0985..0x09B9

        /** True for an English page: English letters, and no Bangla words but a stray misreading. */
        fun mostlyLatin(text: String, sureBangla: Int): Boolean {
            val latin = text.count { it in 'a'..'z' || it in 'A'..'Z' }
            return latin >= 10 && sureBangla < 2 && text.count(::isBanglaLetter) * 4 < latin
        }

        private val LEADER = Regex("[.,:;\\-_·•…০৮0]{10,}")

        /** Dotted lines, as in a table of contents, are read as rows of dots, commas and zeros. */
        fun tidyLeaders(line: String): String = LEADER.replace(line) { m ->
            if (m.value.toSet().size == 1 && m.value[0] in "-_") m.value else " ..... "
        }.replace(Regex(" {2,}"), " ").trim()

        private fun tidy(r: OcrResult) = OcrResult(
            r.text.lines().joinToString("\n") { if (LEADER.containsMatchIn(it)) tidyLeaders(it) else it },
            r.words.map { w -> if (LEADER.containsMatchIn(w.text)) w.copy(text = tidyLeaders(w.text)) else w },
            r.sureBangla,
        )

        private val SURE_REGEX = Regex("x_wconf (\\d+)[^>]*>(.*?)</span>", RegexOption.DOT_MATCHES_ALL)

        fun sureBanglaWords(hocr: String): Int = SURE_REGEX.findAll(hocr).count { m -> m.groupValues[1].toInt() >= 80 && m.groupValues[2].count(::isBanglaLetter) >= 2 }

        private val WORD_REGEX = Regex(
            "<span[^>]*class=['\"]ocrx_word['\"][^>]*title=['\"]bbox (\\d+) (\\d+) (\\d+) (\\d+)[^'\"]*['\"][^>]*>(.*?)</span>",
            setOf(RegexOption.DOT_MATCHES_ALL),
        )
        private val TAG_REGEX = Regex("<[^>]+>")

        /** Reads word boxes from Tesseract's hOCR output. */
        fun parseHocrWords(hocr: String): List<OcrWord> = WORD_REGEX.findAll(hocr).mapNotNull { m ->
            val raw = m.groupValues[5].replace(TAG_REGEX, "")
            val text = raw.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'").trim()
            if (text.isEmpty()) null
            else OcrWord(
                text,
                m.groupValues[1].toInt(), m.groupValues[2].toInt(),
                m.groupValues[3].toInt(), m.groupValues[4].toInt(),
            )
        }.toList()
    }
}
