package com.paperlens.scanner.backup

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant

/**
 * The part of the Google Drive API that the backup needs (REST, no SDK). It only sees the hidden folder that Drive keeps
 * for this app. Docs: https://developers.google.com/workspace/drive/api/guides/appdata
 *
 * @param token gives an access token; called with true when Google refused the last one
 */
class DriveApi(
    private val base: String = "https://www.googleapis.com",
    private val token: suspend (refused: Boolean) -> String,
) : BackupRemote {

    override suspend fun list(): List<RemoteFile> {
        val out = ArrayList<RemoteFile>()
        var page: String? = null
        do {
            val url = "$base/drive/v3/files?spaces=appDataFolder&pageSize=1000&fields=" + enc("nextPageToken,files($FIELDS)") +
                (page?.let { "&pageToken=" + enc(it) } ?: "")
            val o = call("GET", url) { JSONObject(it.text()) }
            val files = o.optJSONArray("files") ?: JSONArray()
            for (i in 0 until files.length()) out += remoteFile(files.getJSONObject(i))
            page = o.optString("nextPageToken").ifEmpty { null }
        } while (page != null)
        return out
    }

    override suspend fun download(id: String, to: File) = call("GET", "$base/drive/v3/files/${enc(id)}?alt=media") { c ->
        c.inputStream.use { i -> to.outputStream().use { i.copyTo(it) } }
        Unit
    }

    override suspend fun create(name: String, from: File): RemoteFile {
        val about = JSONObject().put("name", name).put("parents", JSONArray().put("appDataFolder"))
        return send("POST", "$base/upload/drive/v3/files?uploadType=resumable&fields=" + enc(FIELDS), about, from)
    }

    override suspend fun replace(id: String, from: File) {
        send("PATCH", "$base/upload/drive/v3/files/${enc(id)}?uploadType=resumable&fields=" + enc(FIELDS), JSONObject(), from)
    }

    override suspend fun delete(id: String) = call("DELETE", "$base/drive/v3/files/${enc(id)}", missingOk = true) { }

    /** Google asks for the description first and then gives an address for the content. */
    private suspend fun send(method: String, url: String, about: JSONObject, from: File): RemoteFile {
        val address = call(method, url, body = about.toString().toByteArray()) { it.getHeaderField("Location") ?: throw IOException("No upload address") }
        return call("PUT", address, file = from) { remoteFile(JSONObject(it.text())) }
    }

    private suspend fun <T> call(
        method: String, url: String, body: ByteArray? = null, file: File? = null, missingOk: Boolean = false, read: (HttpURLConnection) -> T,
    ): T = withContext(Dispatchers.IO) {
        var refused = false
        var attempt = 0
        while (true) {
            val key = token(refused)
            val c = URL(url).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 20_000
                c.readTimeout = 120_000
                // HttpURLConnection knows no PATCH; Google accepts it as a POST with this header.
                if (method == "PATCH") { c.requestMethod = "POST"; c.setRequestProperty("X-HTTP-Method-Override", "PATCH") } else c.requestMethod = method
                c.setRequestProperty("Authorization", "Bearer $key")
                if (body != null) {
                    c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    c.doOutput = true
                    c.outputStream.use { it.write(body) }
                } else if (file != null) {
                    // Opened first, so a file that is gone does not look like a network problem.
                    file.inputStream().use { input ->
                        c.setRequestProperty("Content-Type", "application/octet-stream")
                        c.doOutput = true
                        c.setFixedLengthStreamingMode(file.length())
                        c.outputStream.use { input.copyTo(it) }
                    }
                }
                val code = c.responseCode
                if (code in 200..299 || (code == 404 && missingOk)) return@withContext read(c)
                val text = runCatching { c.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull().orEmpty()
                val reason = runCatching { JSONObject(text).getJSONObject("error").getJSONArray("errors").getJSONObject(0).getString("reason") }.getOrDefault("")
                when {
                    code == 401 && !refused -> { refused = true; continue }
                    code == 401 -> throw BackupException("Google asks you to sign in again.", signInAgain = true)
                    reason == "storageQuotaExceeded" -> throw BackupException("Your Google Drive is full. Free some space there, then try again.")
                    reason == "accessNotConfigured" -> throw BackupException("The Google Drive API is not turned on yet in your Google Cloud project (step 2 of the setup).")
                    reason == "insufficientPermissions" -> throw BackupException("PaperLens has no permission to use Google Drive. Sign in again and allow it.", signInAgain = true)
                    (code == 429 || code >= 500 || reason.endsWith("ateLimitExceeded")) && attempt < 4 -> Unit // wait and try again
                    else -> throw BackupException("Google Drive answered with error $code${if (reason.isEmpty()) "" else " ($reason)"}.")
                }
            } catch (e: java.io.FileNotFoundException) {
                throw e
            } catch (e: IOException) {
                if (attempt >= 3) throw BackupException("No connection to Google Drive. PaperLens tries again later.")
            } finally { c.disconnect() }
            delay(1000L shl attempt++)
        }
        @Suppress("UNREACHABLE_CODE") error("unreachable")
    }

    private fun HttpURLConnection.text() = inputStream.bufferedReader().use { it.readText() }
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun time(s: String) = runCatching { Instant.parse(s).toEpochMilli() }.getOrDefault(0L)
    private fun remoteFile(o: JSONObject) =
        RemoteFile(o.getString("id"), o.optString("name"), o.optString("md5Checksum").ifEmpty { null }, time(o.optString("createdTime")), time(o.optString("modifiedTime")))

    private companion object { const val FIELDS = "id,name,md5Checksum,createdTime,modifiedTime" }
}
