package com.paperlens.scanner.reader

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.paperlens.scanner.util.safeFileName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** A file opened in the app. [name] has no extension. */
data class LibraryItem(val id: String, val name: String, val ext: String, val format: DocFormat, val opened: Long, val size: Long, val page: Int = 0, val edited: Boolean = false) {
    val fileName get() = "$name.$ext"
}

/**
 * Files opened in the reader. The app keeps its own copy (files/library/<id>/), so a file stays readable after the
 * chat or e-mail it came from is gone, and edits never touch the user's original file.
 */
class Library(private val context: Context, private val onDeleted: (String) -> Unit = {}) {
    private val root = File(context.filesDir, "library").apply { mkdirs() }
    private val lock = Mutex()
    private val _items = MutableStateFlow<List<LibraryItem>>(emptyList())
    val items: StateFlow<List<LibraryItem>> = _items.asStateFlow()

    fun get(id: String) = _items.value.firstOrNull { it.id == id }
    fun file(item: LibraryItem) = File(File(root, item.id), "current.${item.ext}")
    private fun original(item: LibraryItem) = File(File(root, item.id), "original.${item.ext}")

    suspend fun loadAll() = withContext(Dispatchers.IO) {
        lock.withLock {
            _items.value = root.listFiles().orEmpty().mapNotNull { dir -> runCatching { read(dir, dir.name) }.getOrNull() }.sortedByDescending { it.opened }
        }
    }

    private fun read(dir: File, id: String): LibraryItem {
        val o = JSONObject(File(dir, "meta.json").readText())
        val ext = o.getString("ext")
        return LibraryItem(id, o.getString("name"), ext, DocFormat.valueOf(o.getString("format")), o.optLong("opened"), File(dir, "current.$ext").length(), o.optInt("page"), File(dir, "original.$ext").exists())
    }

    /** Puts a document from the backup in place of the one here, if any. */
    suspend fun install(id: String, folder: File) = withContext(Dispatchers.IO) {
        lock.withLock {
            val item = read(folder, id)
            val dir = File(root, id)
            dir.deleteRecursively()
            if (!folder.renameTo(dir)) folder.copyRecursively(dir, overwrite = true)
            _items.value = (_items.value.filterNot { it.id == id } + item).sortedByDescending { it.opened }
        }
    }

    private fun save(i: LibraryItem) {
        File(File(root, i.id), "meta.json").writeText(
            JSONObject().put("name", i.name).put("ext", i.ext).put("format", i.format.name).put("opened", i.opened).put("page", i.page).toString(),
        )
        _items.value = (_items.value.filterNot { it.id == i.id } + i).sortedByDescending { it.opened }
    }

    /** Copies a file from another app or folder into the library. */
    suspend fun import(uri: Uri): LibraryItem = withContext(Dispatchers.IO) {
        val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            ?: uri.lastPathSegment?.substringAfterLast('/') ?: "Document"
        val tmp = File(context.cacheDir, "import_${UUID.randomUUID()}")
        try {
            (context.contentResolver.openInputStream(uri) ?: throw ReadException("That file can't be opened.")).use { i -> tmp.outputStream().use { i.copyTo(it) } }
            add(tmp, name)
        } finally { tmp.delete() }
    }

    /** Adds a copy of [source]. [name] includes the extension. */
    suspend fun add(source: File, name: String): LibraryItem = withContext(Dispatchers.IO) {
        if (source.length() == 0L) throw ReadException("That file is empty.")
        val format = DocFormat.detect(source, name) ?: throw ReadException("PaperLens can't read this type of file (${name.substringAfterLast('.', "unknown")}).")
        val given = name.substringAfterLast('.', "").lowercase()
        val ext = if (format in setOf(DocFormat.TEXT, DocFormat.IMAGE, DocFormat.HTML, DocFormat.CSV) && given.matches(Regex("[a-z0-9]{1,5}"))) given else format.ext
        // "scan.pdf.bin" becomes "scan"
        val base = safeFileName((if ('.' in name) name.substringBeforeLast('.') else name).let { if (given == "bin") it.removeSuffix(".$ext") else it })
        lock.withLock {
            val item = LibraryItem(UUID.randomUUID().toString(), base, ext, format, System.currentTimeMillis(), source.length())
            File(root, item.id).mkdirs()
            source.copyTo(file(item), overwrite = true)
            save(item)
            item
        }
    }

    suspend fun update(id: String, change: (LibraryItem) -> LibraryItem) = withContext(Dispatchers.IO) { lock.withLock { get(id)?.let { save(change(it)) } } }

    /** Stores an edited version and keeps the first one, so all changes can be undone later. */
    suspend fun replace(id: String, edited: File) = withContext(Dispatchers.IO) {
        lock.withLock {
            val item = get(id) ?: return@withLock
            val now = file(item); val first = original(item)
            if (!first.exists()) now.copyTo(first)
            val next = File(now.path + ".new")
            edited.copyTo(next, overwrite = true)
            if (!next.renameTo(now)) { next.copyTo(now, overwrite = true); next.delete() }
            save(item.copy(size = now.length(), opened = System.currentTimeMillis(), edited = true))
        }
    }

    suspend fun restoreOriginal(id: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val item = get(id) ?: return@withLock
            val first = original(item)
            if (first.exists()) { first.copyTo(file(item), overwrite = true); first.delete(); save(item.copy(size = file(item).length(), edited = false)) }
        }
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        lock.withLock { onDeleted(id); File(root, id).deleteRecursively(); _items.value = _items.value.filterNot { it.id == id } }
    }
}
