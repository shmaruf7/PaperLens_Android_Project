package com.paperlens.scanner.backup

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BackupTest {
    @get:Rule val tmp = TemporaryFolder()
    private var clock = 1_000_000L

    /** Google Drive in memory. */
    private inner class FakeDrive : BackupRemote {
        val files = LinkedHashMap<String, Triple<String, ByteArray, Long>>()
        var uploads = 0
        var failAfter = Int.MAX_VALUE
        private var n = 0
        override suspend fun list() = files.map { (id, f) -> RemoteFile(id, f.first, null, f.third, f.third) }
        override suspend fun download(id: String, to: File) = to.writeBytes(files.getValue(id).second)
        override suspend fun create(name: String, from: File): RemoteFile {
            if (uploads >= failAfter) throw BackupException("No connection")
            uploads++
            val id = "f${n++}"
            files[id] = Triple(name, from.readBytes(), clock)
            return RemoteFile(id, name, BackupEngine.hash(from), clock, clock)
        }
        override suspend fun replace(id: String, from: File) { files[id] = Triple(files.getValue(id).first, from.readBytes(), clock) }
        override suspend fun delete(id: String) { files.remove(id) }
    }

    private inner class Phone(private val drive: FakeDrive) : BackupLocal {
        val root: File = tmp.newFolder()
        override val filesDir = root
        val state = BackupState(File(root, "backup.json"))
        var settings = JSONObject().put("theme", "default")
        override var settingsChangedAt = 0L
        override suspend fun install(key: String, folder: File) { File(root, key).deleteRecursively(); folder.copyRecursively(File(root, key)) }
        override fun exportSettings() = JSONObject(settings.toString())
        override fun importSettings(settings: JSONObject, changedAt: Long) { this.settings = settings; settingsChangedAt = changedAt }
        fun scan(n: Int, text: String, modified: Long) {
            val dir = File(root, key(n)).apply { mkdirs() }
            File(dir, "p_orig.jpg").writeText("photo $n"); File(dir, "p_base.jpg").writeText("photo $n")
            File(dir, "doc.json").writeText(JSONObject().put("text", text).put("modified", modified).toString())
        }
        fun text(n: Int) = File(root, key(n) + "/doc.json").takeIf { it.exists() }?.let { JSONObject(it.readText()).getString("text") }
        fun delete(n: Int) { state.addDeletion(key(n), clock); File(root, key(n)).deleteRecursively() }
        fun sync(account: String = "a@example.com") = runBlocking { BackupEngine(drive, this@Phone, state, tmp.newFolder()) { clock }.run(account) }
    }

    private fun key(n: Int) = "docs/00000000-0000-0000-0000-00000000000$n"

    @Test fun reinstallBringsFilesAndSettingsBack() {
        val drive = FakeDrive()
        val old = Phone(drive).apply { scan(1, "এক", 10); scan(2, "two", 20); settings.put("theme", "dark"); settingsChangedAt = 5 }
        old.sync()
        val new = Phone(drive)
        new.settingsChangedAt = 999 // touched before signing in; the backup still wins the first time
        assertEquals(2, new.sync().restored)
        assertEquals("এক", new.text(1)); assertEquals("two", new.text(2))
        assertEquals("photo 1", File(new.root, key(1) + "/p_base.jpg").readText())
        assertEquals("dark", new.settings.getString("theme"))
        old.sync()
        assertEquals("two", old.text(2))
    }

    @Test fun sameContentIsStoredOnceAndNotSentAgain() {
        val drive = FakeDrive()
        val p = Phone(drive).apply { scan(1, "a", 10) }
        p.sync()
        assertEquals(3, drive.uploads) // one photo for both files, the description, the index
        assertEquals(0, p.sync().uploaded)
        assertEquals(3, drive.uploads)
    }

    @Test fun deletedScanLeavesTheBackupAndDoesNotReturn() {
        val drive = FakeDrive()
        val p = Phone(drive).apply { scan(1, "a", 10); scan(2, "b", 20) }
        val other = Phone(drive)
        p.sync(); other.sync()
        p.delete(1)
        clock += 25 * 60 * 60 * 1000L
        p.sync()
        assertEquals(null, p.text(1))
        assertFalse(drive.files.values.any { String(it.second) == "photo 1" })
        other.sync() // keeps its own copy, but doesn't send it back
        assertEquals("a", other.text(1))
        p.sync()
        assertEquals(null, p.text(1))
        assertEquals(1, Phone(drive).sync().restored)
    }

    @Test fun missingFolderIsNotADeletion() {
        val drive = FakeDrive()
        val p = Phone(drive).apply { scan(1, "a", 10) }
        p.sync()
        File(p.root, "docs").deleteRecursively()
        p.sync()
        assertEquals("a", p.text(1))
    }

    @Test fun newestVersionWins() {
        val drive = FakeDrive()
        val a = Phone(drive).apply { scan(1, "old", 10) }
        a.sync()
        val b = Phone(drive).apply { sync(); scan(1, "new", 30) }
        b.sync(); a.sync()
        assertEquals("new", a.text(1))
        a.settings.put("theme", "light"); a.settingsChangedAt = clock + 5
        a.sync(); b.sync()
        assertEquals("light", b.settings.getString("theme"))
    }

    @Test fun interruptedBackupContinues() {
        val drive = FakeDrive().apply { failAfter = 1 }
        val p = Phone(drive).apply { scan(1, "a", 10); scan(2, "b", 20) }
        try { p.sync(); fail() } catch (_: BackupException) { }
        assertEquals(0L, p.state.lastBackup)
        drive.failAfter = Int.MAX_VALUE
        p.sync()
        assertEquals(2, Phone(drive).sync().restored)
    }

    @Test fun damagedIndexChangesNothing() {
        val drive = FakeDrive()
        val p = Phone(drive).apply { scan(1, "a", 10) }
        p.sync()
        val id = drive.files.entries.first { it.value.first == "index.json" }.key
        drive.files[id] = Triple("index.json", "{broken".toByteArray(), clock)
        val before = drive.files.size
        try { p.sync(); fail() } catch (_: BackupException) { }
        assertEquals(before, drive.files.size)
    }

    @Test fun strangeNamesFromTheBackupAreIgnored() {
        val drive = FakeDrive()
        val p = Phone(drive).apply { scan(1, "a", 10); sync() }
        val (id, f) = drive.files.entries.first { it.value.first == "index.json" }.toPair()
        val index = JSONObject(String(f.second))
        index.getJSONObject("items").put("docs/../../evil", index.getJSONObject("items").getJSONObject(key(1)))
        index.getJSONObject("items").getJSONObject(key(1)).getJSONObject("files").put("../evil", JSONObject().put("md5", "x"))
        drive.files[id] = Triple("index.json", index.toString().toByteArray(), clock)
        val new = Phone(drive)
        assertEquals(1, new.sync().restored)
        assertTrue(new.root.parentFile!!.walk().none { it.name == "evil" })
        assertEquals("a", p.text(1))
    }

    @Test fun driveRequests() = runBlocking {
        val web = MockWebServer().apply { start() }
        val base = web.url("/").toString().trimEnd('/')
        val refusals = ArrayList<Boolean>()
        val drive = DriveApi(base) { refused -> refusals += refused; if (refused) "new" else "old" }
        web.enqueue(MockResponse().setResponseCode(401))
        web.enqueue(MockResponse().setBody("""{"nextPageToken":"n&1","files":[{"id":"1","name":"index.json","createdTime":"2026-12-28T00:00:00.000Z","modifiedTime":"2026-12-28T00:00:00.000Z"}]}"""))
        web.enqueue(MockResponse().setBody("""{"files":[{"id":"2","name":"blob-x","md5Checksum":"x"}]}"""))
        assertEquals(listOf("1", "2"), drive.list().map { it.id })
        assertEquals(listOf(false, true, false), refusals)
        assertTrue(web.takeRequest().path!!.contains("spaces=appDataFolder"))
        assertEquals("Bearer new", web.takeRequest().getHeader("Authorization"))
        assertTrue(web.takeRequest().path!!.endsWith("pageToken=n%261"))

        val f = tmp.newFile().apply { writeText("content") }
        web.enqueue(MockResponse().setHeader("Location", "$base/session"))
        web.enqueue(MockResponse().setBody("""{"id":"9","name":"blob-x","md5Checksum":"abc"}"""))
        assertEquals("abc", drive.create("blob-x", f).md5)
        assertTrue(web.takeRequest().body.readUtf8().contains("appDataFolder"))
        web.takeRequest().let { assertEquals("PUT", it.method); assertEquals("content", it.body.readUtf8()) }

        web.enqueue(MockResponse().setHeader("Location", "$base/session"))
        web.enqueue(MockResponse().setBody("""{"id":"1","name":"index.json"}"""))
        drive.replace("1", f)
        assertEquals("PATCH", web.takeRequest().getHeader("X-HTTP-Method-Override")); web.takeRequest()

        web.enqueue(MockResponse().setResponseCode(503))
        web.enqueue(MockResponse().setBody("back"))
        val to = tmp.newFile()
        drive.download("1", to)
        assertEquals("back", to.readText())

        web.enqueue(MockResponse().setResponseCode(404)); drive.delete("gone")
        web.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":{"errors":[{"reason":"storageQuotaExceeded"}]}}"""))
        try { drive.create("a", f); fail() } catch (e: BackupException) { assertTrue(e.message!!.contains("full")) }
        web.shutdown()
    }
}
