package com.paperlens.scanner.backup

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.coroutineContext

class BackupException(message: String, val signInAgain: Boolean = false) : Exception(message)

class RemoteFile(val id: String, val name: String, val md5: String?, val created: Long, val modified: Long)

/** The storage the backup goes to. The app uses [DriveApi]; tests use a folder in memory. */
interface BackupRemote {
    suspend fun list(): List<RemoteFile>
    suspend fun download(id: String, to: File)
    suspend fun create(name: String, from: File): RemoteFile
    suspend fun replace(id: String, from: File)
    suspend fun delete(id: String)
}

/** What the engine needs from the app. Item keys are "docs/<id>" and "library/<id>", which are also the folder names. */
interface BackupLocal {
    val filesDir: File
    /** Puts a restored folder in place and shows it in the app. */
    suspend fun install(key: String, folder: File)
    fun exportSettings(): JSONObject
    fun importSettings(settings: JSONObject, changedAt: Long)
    val settingsChangedAt: Long
}

/** What this phone remembers between backups. It must not travel with Android's own backup, or a new phone would look like the old one. */
class BackupState(private val file: File) {
    private val json: JSONObject = runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())

    @get:Synchronized @set:Synchronized
    var account: String?
        get() = json.optString("account").ifEmpty { null }
        set(v) { json.put("account", v ?: ""); save() }

    /** The account of the last backup; stays after signing out. */
    @get:Synchronized
    val lastAccount: String get() = json.optString("lastAccount")

    @get:Synchronized
    val lastBackup: Long get() = json.optLong("lastBackup")

    @get:Synchronized @set:Synchronized
    var wifiOnly: Boolean
        get() = json.optBoolean("wifiOnly", true)
        set(v) { json.put("wifiOnly", v); save() }

    @Synchronized
    fun finished(account: String, time: Long) { json.put("lastAccount", account).put("lastBackup", time); save() }

    @Synchronized
    fun forgetBackup() { json.remove("lastAccount"); json.remove("lastBackup"); save() }

    /** Items the person deleted in the app that still have to be deleted in the backup. */
    @Synchronized
    fun deletions(): Map<String, Long> = (json.optJSONObject("deleted") ?: JSONObject()).let { o -> o.keys().asSequence().associateWith { o.getLong(it) } }

    @Synchronized
    fun addDeletion(key: String, time: Long) { json.put("deleted", (json.optJSONObject("deleted") ?: JSONObject()).put(key, time)); save() }

    @Synchronized
    fun removeDeletions(keys: Set<String>) { json.optJSONObject("deleted")?.let { o -> keys.forEach(o::remove) }; save() }

    @Synchronized
    private fun save() {
        val tmp = File(file.path + ".tmp")
        tmp.writeText(json.toString())
        if (!tmp.renameTo(file)) { tmp.copyTo(file, overwrite = true); tmp.delete() }
    }
}

/**
 * Keeps the app's files and an online copy in step.
 *
 * Online there is one "blob-<md5>" file for each different file content, and "index.json", which lists every scan and
 * document with its files. A blob is uploaded before the index names it, so the index never points to something missing.
 *
 * Files are never deleted on the phone because of the backup, and only deleted in the backup when the person deleted
 * them in the app ([BackupState.deletions]). An empty phone therefore gets everything back and removes nothing.
 */
class BackupEngine(
    private val remote: BackupRemote,
    private val local: BackupLocal,
    private val state: BackupState,
    private val cacheDir: File,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class Entry(val md5: String, val size: Long)
    private class Item(val modified: Long, val files: Map<String, Entry>) {
        fun sameFiles(o: Item) = files.mapValues { it.value.md5 } == o.files.mapValues { it.value.md5 }
    }

    /** The number of items brought back to this phone and sent to the backup. [skipped] changed while they were read. */
    class Result(val restored: Int, val uploaded: Int, val skipped: Int)

    suspend fun run(account: String, onProgress: (String) -> Unit = {}): Result {
        onProgress("Looking at your backup…")
        val online = remote.list()
        val indexFile = online.filter { it.name == INDEX }.maxByOrNull { it.modified }
        val blobs = online.filter { it.name.startsWith(BLOB) }.associateBy { it.name.removePrefix(BLOB) }.toMutableMap()
        val index = indexFile?.let { readIndex(it) } ?: JSONObject()
        if (index.optInt("version", 1) > VERSION) throw BackupException("Your backup was made by a newer PaperLens. Install the newest version first.")
        val items = LinkedHashMap<String, Item>()
        index.optJSONObject("items")?.let { o -> o.keys().forEach { k -> if (KEY.matches(k)) items[k] = itemFrom(o.getJSONObject(k)) } }
        val tombstones = HashMap<String, Long>()
        index.optJSONObject("deleted")?.let { o -> o.keys().forEach { tombstones[it] = o.getLong(it) } }
        var changed = indexFile == null

        // Settings: on the first backup after an install the online ones win, because the ones here are only defaults.
        val firstTime = state.lastAccount != account
        val onlineSettings = index.optJSONObject("settings")
        val onlineSettingsAt = index.optLong("settingsAt")
        if (onlineSettings != null && (firstTime || onlineSettingsAt > local.settingsChangedAt)) {
            local.importSettings(onlineSettings, onlineSettingsAt)
        } else {
            val mine = local.exportSettings()
            if (onlineSettings == null || !sameJson(mine, onlineSettings)) {
                index.put("settings", mine).put("settingsAt", local.settingsChangedAt.takeIf { it > 0 } ?: now())
                changed = true
            }
        }

        // Read before the deletions, so something deleted right now is not taken for a missing file.
        val here = localKeys()
        val deletions = state.deletions()
        deletions.forEach { (key, time) ->
            // Someone may have changed the same file later on another phone; then it stays.
            if ((items[key]?.modified ?: Long.MIN_VALUE) <= time) {
                if (items.remove(key) != null) changed = true
                if (tombstones.put(key, time) != time) changed = true
            }
        }

        // Bring back first, so that a new phone shows its files as early as possible.
        val missing = items.filterKeys { it !in here && it !in deletions }.toList().sortedByDescending { it.second.modified }
        var restored = 0
        for ((key, item) in missing) {
            onProgress("Bringing back file ${restored + 1} of ${missing.size}")
            restore(key, item, blobs)
            restored++
        }

        val toUpload = ArrayList<Pair<String, Item>>()
        var skipped = 0
        for (key in here) {
            coroutineContext.ensureActive()
            val mine = localItem(key) ?: continue
            val theirs = items[key]
            when {
                theirs == null -> if ((tombstones[key] ?: Long.MIN_VALUE) < mine.modified) toUpload += key to mine
                mine.sameFiles(theirs) -> Unit
                theirs.modified > mine.modified -> { restore(key, theirs, blobs); restored++ }
                else -> toUpload += key to mine
            }
        }
        var uploaded = 0
        for ((key, item) in toUpload.sortedByDescending { it.second.modified }) {
            onProgress("Backing up file ${uploaded + skipped + 1} of ${toUpload.size}")
            if (upload(key, item, blobs)) {
                items[key] = item
                tombstones.remove(key)
                uploaded++
                changed = true
                // Save the list now and then, so a long first backup is not lost when it is interrupted.
                if (uploaded % 10 == 0) writeIndex(index, items, tombstones)
            } else skipped++
        }
        if (changed) writeIndex(index, items, tombstones)
        state.removeDeletions(deletions.keys)

        // Contents nobody uses any more. Fresh ones stay a day, another phone may be about to list them.
        val used = items.values.flatMapTo(HashSet()) { i -> i.files.values.map { it.md5 } }
        blobs.filter { it.key !in used && it.value.created < now() - DAY }.forEach { remote.delete(it.value.id) }
        state.finished(account, now())
        return Result(restored, uploaded, skipped)
    }

    private suspend fun readIndex(file: RemoteFile): JSONObject {
        val tmp = File(cacheDir, "index_${UUID.randomUUID()}")
        try {
            remote.download(file.id, tmp)
            // A damaged list must never be taken for an empty backup.
            return runCatching { JSONObject(tmp.readText()) }.getOrElse { throw BackupException("The list of your backup can't be read. Nothing was changed.") }
        } finally { tmp.delete() }
    }

    private suspend fun writeIndex(index: JSONObject, items: Map<String, Item>, tombstones: Map<String, Long>) {
        val out = JSONObject()
        items.forEach { (key, i) ->
            val files = JSONObject()
            i.files.forEach { (n, e) -> files.put(n, JSONObject().put("md5", e.md5).put("size", e.size)) }
            out.put(key, JSONObject().put("modified", i.modified).put("files", files))
        }
        index.put("version", VERSION).put("items", out).put("deleted", JSONObject(tombstones as Map<*, *>))
        val tmp = File(cacheDir, "index_${UUID.randomUUID()}")
        try {
            tmp.writeText(index.toString())
            val existing = remote.list().filter { it.name == INDEX }.maxByOrNull { it.modified }
            if (existing != null) remote.replace(existing.id, tmp) else remote.create(INDEX, tmp)
        } finally { tmp.delete() }
    }

    private fun itemFrom(o: JSONObject): Item {
        val files = o.getJSONObject("files")
        return Item(o.optLong("modified"), files.keys().asSequence().filter { NAME.matches(it) }.associateWith { n ->
            files.getJSONObject(n).let { Entry(it.getString("md5"), it.optLong("size")) }
        })
    }

    private fun localKeys(): List<String> = listOf("docs", "library").flatMap { kind ->
        File(local.filesDir, kind).listFiles().orEmpty().filter { it.isDirectory }.map { "$kind/${it.name}" }.filter { KEY.matches(it) }
    }

    /** Null while an item has no description yet, which means it is still being made. */
    private fun localItem(key: String): Item? {
        val dir = File(local.filesDir, key)
        val isDoc = key.startsWith("docs/")
        val about = runCatching { JSONObject(File(dir, if (isDoc) "doc.json" else "meta.json").readText()) }.getOrNull() ?: return null
        val files = dir.listFiles().orEmpty().filter { it.isFile && NAME.matches(it.name) && !it.name.endsWith(".tmp") && !it.name.endsWith(".new") }
        return Item(about.optLong(if (isDoc) "modified" else "opened"), files.associate { it.name to Entry(hash(it), it.length()) })
    }

    private suspend fun upload(key: String, item: Item, blobs: MutableMap<String, RemoteFile>): Boolean = coroutineScope {
        val gate = Semaphore(3)
        item.files.entries.distinctBy { it.value.md5 }.filter { it.value.md5 !in blobs }.map { (name, entry) ->
            async {
                gate.withPermit {
                    val sent = try {
                        remote.create(BLOB + entry.md5, File(File(local.filesDir, key), name))
                    } catch (e: java.io.FileNotFoundException) { return@withPermit null } // deleted meanwhile
                    if (sent.md5 != null && sent.md5 != entry.md5) { remote.delete(sent.id); null } // changed meanwhile, next backup gets it
                    else entry.md5 to sent
                }
            }
        }.awaitAll().let { results ->
            results.filterNotNull().forEach { blobs[it.first] = it.second }
            results.none { it == null }
        }
    }

    private suspend fun restore(key: String, item: Item, blobs: Map<String, RemoteFile>) {
        val tmp = File(cacheDir, "restore_${UUID.randomUUID()}").apply { mkdirs() }
        try {
            coroutineScope {
                val gate = Semaphore(3)
                item.files.entries.groupBy { it.value.md5 }.map { (md5, same) ->
                    async {
                        gate.withPermit {
                            val blob = blobs[md5] ?: throw BackupException("A file in your backup is missing (${same.first().key}).")
                            val first = File(tmp, same.first().key)
                            remote.download(blob.id, first)
                            if (hash(first) != md5) throw BackupException("A file from your backup arrived damaged. Try again.")
                            same.drop(1).forEach { first.copyTo(File(tmp, it.key)) }
                        }
                    }
                }.awaitAll()
            }
            local.install(key, tmp)
        } finally { tmp.deleteRecursively() }
    }

    companion object {
        private const val VERSION = 1
        private const val INDEX = "index.json"
        private const val BLOB = "blob-"
        private const val DAY = 24 * 60 * 60 * 1000L
        // Names from the backup become paths on the phone, so nothing else is accepted.
        private val KEY = Regex("(docs|library)/[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        private val NAME = Regex("[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*")

        private fun sameJson(a: JSONObject, b: JSONObject) =
            a.keys().asSequence().toSet() == b.keys().asSequence().toSet() && a.keys().asSequence().all { a.get(it).toString() == b.get(it).toString() }

        internal fun hash(file: File): String {
            val md = MessageDigest.getInstance("MD5")
            file.inputStream().use { s ->
                val buf = ByteArray(64 * 1024)
                while (true) { val n = s.read(buf); if (n < 0) break; md.update(buf, 0, n) }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
