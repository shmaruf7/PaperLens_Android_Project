package com.paperlens.scanner.data

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.paperlens.scanner.imaging.Filters
import com.paperlens.scanner.imaging.ImageUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * All scans live in the app's private storage:
 *   files/docs/<docId>/doc.json      – names, page order, OCR text, filter settings
 *   files/docs/<docId>/<pageId>_*.jpg – page images
 */
class DocumentStore(private val context: Context, private val onDeleted: (String) -> Unit = {}) {

    private val root = File(context.filesDir, "docs").apply { mkdirs() }
    private val mutex = Mutex()
    private val _docs = MutableStateFlow<List<ScanDocument>>(emptyList())
    val docs: StateFlow<List<ScanDocument>> = _docs.asStateFlow()

    fun docDir(id: String) = File(root, id)
    fun pageFile(docId: String, name: String) = File(docDir(docId), name)

    suspend fun loadAll() = withContext(Dispatchers.IO) {
        val list = root.listFiles()?.mapNotNull { dir ->
            runCatching { ScanDocument.fromJson(JSONObject(File(dir, "doc.json").readText())) }.getOrNull()
        } ?: emptyList()
        _docs.value = list.sortedByDescending { it.modified }
    }

    /** Puts a scan from the backup in place of the one here, if any. */
    suspend fun install(id: String, folder: File) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val doc = ScanDocument.fromJson(JSONObject(File(folder, "doc.json").readText()))
            require(doc.id == id)
            docDir(id).deleteRecursively()
            if (!folder.renameTo(docDir(id))) folder.copyRecursively(docDir(id), overwrite = true)
            publish(doc)
        }
    }

    fun get(id: String): ScanDocument? = _docs.value.firstOrNull { it.id == id }

    private fun persist(doc: ScanDocument) {
        val dir = docDir(doc.id).apply { mkdirs() }
        val tmp = File(dir, "doc.json.tmp")
        tmp.writeText(doc.toJson().toString())
        tmp.renameTo(File(dir, "doc.json"))
    }

    private fun publish(doc: ScanDocument) {
        val others = _docs.value.filterNot { it.id == doc.id }
        _docs.value = (others + doc).sortedByDescending { it.modified }
    }

    /** Applies [transform] to a document, saves it and returns the new version. */
    suspend fun update(id: String, transform: (ScanDocument) -> ScanDocument): ScanDocument? = mutex.withLock {
        withContext(Dispatchers.IO) {
            val current = get(id) ?: return@withContext null
            val updated = transform(current).copy(modified = System.currentTimeMillis())
            persist(updated)
            publish(updated)
            updated
        }
    }

    fun defaultName(type: DocType): String {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH.mm", Locale.getDefault()).format(Date())
        val prefix = when (type) {
            DocType.DOCUMENT, DocType.IMPORTED -> "Scan"
            DocType.BOOK -> "Book"
            DocType.ID_CARD -> "ID Card"
            DocType.BUSINESS_CARD -> "Business Card"
            DocType.WHITEBOARD -> "Whiteboard"
        }
        return "$prefix $stamp"
    }

    /** Creates a page from a bitmap inside [docId]'s folder (does not save doc.json). */
    private fun createPage(docId: String, bmp: Bitmap, filter: PageFilter): Page {
        val pid = UUID.randomUUID().toString().take(8)
        val original = "${pid}_orig.jpg"
        val base = "${pid}_base.jpg"
        val rendered = "${pid}_view.jpg"
        val dir = docDir(docId).apply { mkdirs() }
        ImageUtils.saveJpeg(bmp, File(dir, original), 95)
        ImageUtils.saveJpeg(bmp, File(dir, base), 95)
        val view = if (filter == PageFilter.ORIGINAL) bmp else Filters.apply(bmp, filter, 0f, 1f)
        ImageUtils.saveJpeg(view, File(dir, rendered), 95)
        if (view !== bmp) view.recycle()
        return Page(pid, original, base, rendered, filter = filter, width = bmp.width, height = bmp.height)
    }

    /** Creates a new document from bitmaps. Bitmaps are recycled. */
    suspend fun createDocument(
        type: DocType,
        bitmaps: List<Bitmap>,
        filter: PageFilter = PageFilter.ORIGINAL,
        name: String? = null,
    ): ScanDocument = mutex.withLock {
        withContext(Dispatchers.IO) {
            val id = UUID.randomUUID().toString()
            val pages = bitmaps.map { bmp -> createPage(id, bmp, filter).also { bmp.recycle() } }
            val now = System.currentTimeMillis()
            val doc = ScanDocument(id, name ?: defaultName(type), type, now, now, pages)
            persist(doc)
            publish(doc)
            doc
        }
    }

    /** Appends pages (bitmaps are recycled). */
    suspend fun addPages(docId: String, bitmaps: List<Bitmap>, filter: PageFilter = PageFilter.ORIGINAL, atIndex: Int? = null) =
        update(docId) { doc ->
            val newPages = bitmaps.map { bmp -> createPage(docId, bmp, filter).also { bmp.recycle() } }
            val list = doc.pages.toMutableList()
            if (atIndex != null && atIndex in 0..list.size) list.addAll(atIndex, newPages) else list.addAll(newPages)
            doc.copy(pages = list)
        }

    /** Keeps the PDF a scan was imported from, so its real text can go into a Word file. */
    suspend fun setSource(docId: String, pdf: File) = update(docId) { doc ->
        pdf.copyTo(sourceFile(docId), overwrite = true)
        doc.copy(pages = doc.pages.mapIndexed { i, p -> p.copy(source = i) })
    }

    fun sourceFile(docId: String) = File(docDir(docId), "source.pdf")

    /** Loads images from Uris (scanner results or gallery). */
    suspend fun decodeUris(uris: List<Uri>): List<Bitmap> = withContext(Dispatchers.IO) {
        uris.mapNotNull { ImageUtils.decodeUri(context, it) }
    }

    suspend fun rename(docId: String, name: String) = update(docId) { it.copy(name = name.trim().ifEmpty { it.name }) }

    suspend fun delete(docId: String) = mutex.withLock {
        withContext(Dispatchers.IO) {
            onDeleted(docId)
            docDir(docId).deleteRecursively()
            _docs.value = _docs.value.filterNot { it.id == docId }
        }
    }

    suspend fun deletePage(docId: String, index: Int) = update(docId) { doc ->
        val page = doc.pages.getOrNull(index) ?: return@update doc
        listOf(page.original, page.base, page.rendered).forEach { pageFile(docId, it).delete() }
        doc.copy(pages = doc.pages.filterIndexed { i, _ -> i != index })
    }

    suspend fun movePage(docId: String, from: Int, to: Int) = update(docId) { doc ->
        if (from !in doc.pages.indices || to !in doc.pages.indices) return@update doc
        val list = doc.pages.toMutableList()
        val p = list.removeAt(from)
        list.add(to, p)
        doc.copy(pages = list)
    }

    /** Replaces a page's base image (after crop/rotate/markup) and re-renders it with its filter. */
    suspend fun replaceBase(docId: String, index: Int, newBase: Bitmap) = update(docId) { doc ->
        val page = doc.pages.getOrNull(index) ?: return@update doc
        ImageUtils.saveJpeg(newBase, pageFile(docId, page.base), 95)
        val view = Filters.apply(newBase, page.filter, page.brightness, page.contrast)
        ImageUtils.saveJpeg(view, pageFile(docId, page.rendered), 95)
        val updated = page.copy(
            width = newBase.width, height = newBase.height,
            // geometry changed, so word positions are stale
            words = emptyList(), ocrDone = page.textEdited, source = -1,
        )
        view.recycle()
        newBase.recycle()
        doc.copy(pages = doc.pages.toMutableList().also { it[index] = updated })
    }

    /** Changes filter / brightness / contrast and re-renders. */
    suspend fun setLook(docId: String, index: Int, filter: PageFilter, brightness: Float, contrast: Float) = update(docId) { doc ->
        val page = doc.pages.getOrNull(index) ?: return@update doc
        val base = ImageUtils.decodeFile(pageFile(docId, page.base)) ?: return@update doc
        val view = Filters.apply(base, filter, brightness, contrast)
        ImageUtils.saveJpeg(view, pageFile(docId, page.rendered), 95)
        view.recycle(); base.recycle()
        doc.copy(pages = doc.pages.toMutableList().also {
            it[index] = page.copy(filter = filter, brightness = brightness, contrast = contrast)
        })
    }

    /** Applies one filter to every page (used for Whiteboard mode and "apply to all"). */
    suspend fun setLookAll(docId: String, filter: PageFilter) {
        val doc = get(docId) ?: return
        doc.pages.indices.forEach { setLook(docId, it, filter, 0f, 1f) }
    }

    /** Goes back to exactly what the camera captured. */
    suspend fun resetPage(docId: String, index: Int) {
        val doc = get(docId) ?: return
        val page = doc.pages.getOrNull(index) ?: return
        val orig = withContext(Dispatchers.IO) { ImageUtils.decodeFile(pageFile(docId, page.original)) } ?: return
        update(docId) { d ->
            d.copy(pages = d.pages.toMutableList().also {
                it[index] = page.copy(filter = PageFilter.ORIGINAL, brightness = 0f, contrast = 1f)
            })
        }
        replaceBase(docId, index, orig)
    }

    suspend fun setPageText(docId: String, index: Int, text: String, words: List<OcrWord>?, edited: Boolean) =
        update(docId) { doc ->
            val page = doc.pages.getOrNull(index) ?: return@update doc
            doc.copy(pages = doc.pages.toMutableList().also {
                it[index] = page.copy(
                    text = text,
                    words = words ?: page.words,
                    ocrDone = true,
                    textEdited = edited,
                )
            })
        }

    /** Splits one page into left/right halves (book spreads). */
    suspend fun splitPage(docId: String, index: Int, fraction: Float) {
        val doc = get(docId) ?: return
        val page = doc.pages.getOrNull(index) ?: return
        val base = withContext(Dispatchers.IO) { ImageUtils.decodeFile(pageFile(docId, page.base)) } ?: return
        val (left, right) = ImageUtils.splitVertical(base, fraction)
        base.recycle()
        deletePage(docId, index)
        addPages(docId, listOf(left, right), page.filter, atIndex = index)
    }

    /** Copies all pages of several documents into one new document ("Combine files"). */
    suspend fun combine(ids: List<String>, name: String): ScanDocument? {
        val sources = ids.mapNotNull { get(it) }
        if (sources.isEmpty()) return null
        return mutex.withLock {
            withContext(Dispatchers.IO) {
                val newId = UUID.randomUUID().toString()
                val newDir = docDir(newId).apply { mkdirs() }
                val pages = sources.flatMap { src ->
                    src.pages.map { p ->
                        val pid = UUID.randomUUID().toString().take(8)
                        val copy = p.copy(
                            id = pid,
                            original = "${pid}_orig.jpg",
                            base = "${pid}_base.jpg",
                            rendered = "${pid}_view.jpg",
                            source = -1,
                        )
                        pageFile(src.id, p.original).copyTo(File(newDir, copy.original), overwrite = true)
                        pageFile(src.id, p.base).copyTo(File(newDir, copy.base), overwrite = true)
                        pageFile(src.id, p.rendered).copyTo(File(newDir, copy.rendered), overwrite = true)
                        copy
                    }
                }
                val now = System.currentTimeMillis()
                val doc = ScanDocument(newId, name, DocType.DOCUMENT, now, now, pages)
                persist(doc)
                publish(doc)
                doc
            }
        }
    }

    fun search(query: String): List<ScanDocument> {
        val q = query.trim()
        if (q.isEmpty()) return _docs.value
        return _docs.value.filter { d ->
            d.name.contains(q, ignoreCase = true) || d.pages.any { it.text.contains(q, ignoreCase = true) }
        }
    }
}
