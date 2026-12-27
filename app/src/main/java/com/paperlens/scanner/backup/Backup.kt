package com.paperlens.scanner.backup

import android.accounts.Account
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import com.paperlens.scanner.PaperLensApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** What the screens show about the Google account and the backup. */
data class BackupStatus(
    val account: String? = null,
    val running: Boolean = false,
    val progress: String = "",
    val lastBackup: Long = 0,
    val error: String? = null,
    val signInAgain: Boolean = false,
    val wifiOnly: Boolean = true,
)

/** Google sign-in and the backup in the person's own Google Drive. */
class Backup(private val app: PaperLensApp) {
    private val state = BackupState(File(app.noBackupFilesDir, "backup.json"))
    private val lock = Mutex()
    private val _status = MutableStateFlow(BackupStatus())
    val status: StateFlow<BackupStatus> = _status.asStateFlow()

    init { refresh() }

    private fun refresh() {
        _status.value = _status.value.copy(account = state.account, lastBackup = if (state.lastAccount == state.account) state.lastBackup else 0, wifiOnly = state.wifiOnly)
    }

    /** Backs up a while after something changed, also when the app is closed meanwhile. */
    @OptIn(FlowPreview::class)
    fun watch() {
        app.appScope.launch {
            combine(app.store.docs, app.library.items, app.settings.state) { _, _, _ -> }.drop(1).debounce(3000).collect { schedule() }
        }
    }

    fun noteDeleted(key: String) { state.addDeletion(key, System.currentTimeMillis()) }

    fun setWifiOnly(on: Boolean) { state.wifiOnly = on; refresh(); schedule(replace = true) }

    private fun schedule(replace: Boolean = false) {
        if (state.account == null) return
        val work = OneTimeWorkRequestBuilder<BackupWorker>()
            .setInitialDelay(20, TimeUnit.SECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(if (state.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED).build())
            .build()
        // While one is running, the next one waits for it, so a late change is not missed. Otherwise one waiting is enough.
        val policy = if (status.value.running && !replace) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE
        WorkManager.getInstance(app).enqueueUniqueWork(WORK, policy, work)
    }

    /** Asks Google for permission. Gives back a question to show to the person, or null when everything is allowed already. */
    suspend fun authorize(account: String): PendingIntent? = request(account).let { if (it.hasResolution()) it.pendingIntent else null }

    fun signedIn(account: String) {
        lastToken = null
        state.account = account
        _status.value = _status.value.copy(error = null, signInAgain = false)
        refresh()
        runNow()
    }

    fun signOut() {
        state.account = null
        WorkManager.getInstance(app).cancelUniqueWork(WORK)
        _status.value = _status.value.copy(error = null, signInAgain = false)
        refresh()
    }

    fun runNow() { app.appScope.launch { run() } }

    /** True when the backup is complete. */
    suspend fun run(): Boolean = lock.withLock {
        val account = state.account ?: return@withLock true
        _status.value = _status.value.copy(running = true, progress = "Starting…", error = null, signInAgain = false)
        try {
            // Everything must be loaded before a restored file is added to the lists.
            app.loaded.join()
            val result = withContext(Dispatchers.IO) {
                BackupEngine(DriveApi { refused -> token(account, refused) }, LocalFiles(app), state, app.cacheDir).run(account) { p -> _status.value = _status.value.copy(progress = p) }
            }
            result.skipped == 0
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _status.value = _status.value.copy(error = explain(app, e), signInAgain = (e as? BackupException)?.signInAgain == true)
            false
        } finally {
            _status.value = _status.value.copy(running = false, progress = "")
            refresh()
        }
    }

    /** Deletes everything PaperLens keeps in Drive. Nothing on the phone changes. */
    suspend fun deleteOnline() = lock.withLock {
        val account = state.account ?: return@withLock
        val drive = DriveApi { refused -> token(account, refused) }
        // The list goes first: without it the rest is only unused content.
        drive.list().sortedByDescending { it.name == "index.json" }.forEach { drive.delete(it.id) }
        state.forgetBackup()
        signOut()
    }

    private var lastToken: String? = null

    private suspend fun token(account: String, refused: Boolean): String {
        val old = lastToken
        if (!refused && old != null) return old
        if (old != null) runCatching { Identity.getAuthorizationClient(app).clearToken(ClearTokenRequest.builder().setToken(old).build()).await() }
        val r = request(account)
        if (r.hasResolution()) throw BackupException("Google asks you to sign in again.", signInAgain = true)
        return (r.accessToken ?: throw BackupException("Google asks you to sign in again.", signInAgain = true)).also { lastToken = it }
    }

    private suspend fun request(account: String): AuthorizationResult = Identity.getAuthorizationClient(app).authorize(
        AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(SCOPE))).setAccount(Account(account, "com.google")).build(),
    ).await()

    companion object {
        /** The SHA-1 of the key that signed this app, as Google Cloud asks for it. */
        private fun signature(context: Context): String = runCatching {
            val pm = context.packageManager
            @Suppress("DEPRECATION")
            val signer = if (Build.VERSION.SDK_INT >= 28) pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo!!.apkContentsSigners.first()
            else pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures!!.first()
            MessageDigest.getInstance("SHA-1").digest(signer.toByteArray()).joinToString(":") { "%02X".format(it) }
        }.getOrDefault("unknown")

        private const val WORK = "drive-backup"
        /** Only the hidden folder of this app; the person's other Drive files stay out of reach. */
        private const val SCOPE = "https://www.googleapis.com/auth/drive.appdata"

        fun explain(context: Context, e: Throwable): String = when {
            e is BackupException -> e.message!!
            // Newer versions of Play services report the missing client as an internal error with this text.
            e is ApiException && (e.statusCode == CommonStatusCodes.DEVELOPER_ERROR || e.message?.contains("UNREGISTERED_ON_API_CONSOLE") == true) ->
                "Google doesn't know this app yet. In Google Cloud, open Google Auth Platform > Clients and create a client of the type Android with exactly these values, then wait a few minutes.\n\nPackage name:\n${context.packageName}\n\nSHA-1:\n${signature(context)}"
            e is ApiException && e.statusCode == CommonStatusCodes.NETWORK_ERROR -> "No connection to Google. Check your internet."
            e is ApiException -> "Google sign-in didn't work: ${CommonStatusCodes.getStatusCodeString(e.statusCode)}. ${e.message ?: ""}".trim()
            e.message?.contains("ENOSPC") == true -> "The phone has too little free space to bring your files back."
            else -> "The backup stopped: ${e.message ?: e.javaClass.simpleName}"
        }
    }
}

internal class LocalFiles(private val app: PaperLensApp) : BackupLocal {
    override val filesDir: File get() = app.filesDir
    override suspend fun install(key: String, folder: File) {
        val id = key.substringAfter('/')
        if (key.startsWith("docs/")) app.store.install(id, folder) else app.library.install(id, folder)
    }
    override fun exportSettings(): JSONObject = app.settings.export()
    override fun importSettings(settings: JSONObject, changedAt: Long) = app.settings.import(settings, changedAt)
    override val settingsChangedAt: Long get() = app.settings.changedAt
}

class BackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val backup = PaperLensApp.from(applicationContext).backup
        return when {
            backup.run() -> Result.success()
            // Only the person can solve this, so trying again is no use. Success, because a failure would stop the next ones.
            backup.status.value.signInAgain || runAttemptCount >= 5 -> Result.success()
            else -> Result.retry()
        }
    }
}

private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { c ->
    addOnSuccessListener { c.resume(it) }
    addOnFailureListener { c.resumeWithException(it) }
    addOnCanceledListener { c.cancel() }
}
