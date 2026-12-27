package com.paperlens.scanner

import android.app.Application
import android.content.Context
import com.paperlens.scanner.backup.Backup
import com.paperlens.scanner.data.DocumentStore
import com.paperlens.scanner.data.SettingsRepo
import com.paperlens.scanner.ocr.OcrEngine
import com.paperlens.scanner.pdf.PdfExporter
import com.paperlens.scanner.reader.Library
import com.paperlens.scanner.reader.LibraryItem
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class PaperLensApp : Application() {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var store: DocumentStore
        private set
    lateinit var settings: SettingsRepo
        private set
    lateinit var ocr: OcrEngine
        private set
    lateinit var pdf: PdfExporter
        private set
    lateinit var library: Library
        private set

    lateinit var backup: Backup
        private set
    /** Finished when the lists of scans and documents are read. */
    lateinit var loaded: Job
        private set

    /** Working copies of PDFs whose password was entered, by library id. Deleted when the app starts again. */
    val unlocked: MutableMap<String, File> = ConcurrentHashMap()
    fun pdfFile(item: LibraryItem): File = unlocked[item.id]?.takeIf { it.exists() } ?: library.file(item)

    /** docId -> (pages done, total) while background OCR runs. */
    private val _ocrProgress = MutableStateFlow<Map<String, Pair<Int, Int>>>(emptyMap())
    val ocrProgress: StateFlow<Map<String, Pair<Int, Int>>> = _ocrProgress.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        PDFBoxResourceLoader.init(applicationContext)
        store = DocumentStore(this) { backup.noteDeleted("docs/$it") }
        settings = SettingsRepo(this)
        ocr = OcrEngine(this)
        pdf = PdfExporter(this)
        library = Library(this) { backup.noteDeleted("library/$it") }
        backup = Backup(this)
        loaded = appScope.launch { store.loadAll(); library.loadAll() }
        backup.watch()
        File(cacheDir, "unlocked").deleteRecursively()
    }

    /** Recognises text on every page that does not have it yet (no page limit). */
    fun runOcr(docId: String, force: Boolean = false) {
        if (_ocrProgress.value.containsKey(docId)) return
        val doc = store.get(docId) ?: return
        val todo = doc.pages.withIndex().filter { force || !it.value.ocrDone }
        if (todo.isEmpty()) return
        _ocrProgress.value = _ocrProgress.value + (docId to (0 to todo.size))
        appScope.launch {
            try {
                todo.forEachIndexed { n, (index, page) ->
                    val file = store.pageFile(docId, page.rendered)
                    val result = runCatching { ocr.recognize(file, settings.current.ocrLanguage) }.getOrNull()
                    if (result != null) store.setPageText(docId, index, result.text, result.words, edited = false)
                    _ocrProgress.value = _ocrProgress.value + (docId to (n + 1 to todo.size))
                }
            } finally {
                _ocrProgress.value = _ocrProgress.value - docId
            }
        }
    }

    companion object {
        fun from(context: Context): PaperLensApp = context.applicationContext as PaperLensApp
    }
}
