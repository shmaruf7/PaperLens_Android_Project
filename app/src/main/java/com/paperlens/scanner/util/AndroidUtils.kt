package com.paperlens.scanner.util

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.provider.ContactsContract
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Patterns
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContract
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun Context.findActivity(): Activity? {
    var c: Context = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

fun Context.toast(msg: String) = Toast.makeText(this, msg, if (msg.length > 45) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()

fun Context.copyToClipboard(label: String, text: String) {
    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
}

/** File names must not contain characters some apps refuse. */
fun safeFileName(name: String): String =
    name.replace(Regex("[\\\\/:*?\"<>|\\n\\r]"), " ").trim().ifEmpty { "Scan" }.take(80)

object GallerySaver {
    /** Android 8/9 need storage permission for the Gallery; Android 10+ does not. */
    val needsPermission: Boolean get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

    /**
     * Saves a JPEG into the phone's Gallery (Pictures/<album>). Returns true on success.
     */
    suspend fun saveJpeg(context: Context, input: () -> InputStream?, album: String, displayName: String? = null): Boolean =
        withContext(Dispatchers.IO) {
            val name = (displayName ?: ("${album}_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date()))) + ".jpg"
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, name)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                        put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + album)
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    val resolver = context.contentResolver
                    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return@withContext false
                    resolver.openOutputStream(uri)?.use { out -> input()?.use { it.copyTo(out) } }
                    values.clear()
                    values.put(MediaStore.Images.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    true
                } else {
                    @Suppress("DEPRECATION")
                    val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), album)
                    dir.mkdirs()
                    val file = File(dir, name)
                    FileOutputStream(file).use { out -> input()?.use { it.copyTo(out) } }
                    MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("image/jpeg"), null)
                    true
                }
            } catch (e: Exception) {
                false
            }
        }
}

/**
 * The system "Save as" screen, launched with a file name. It always gets the real type, never a general one: a file of
 * unknown type loses its extension or becomes a .bin file on some phones. Finish with [ShareUtils.saveTo].
 */
class SaveFileContract : ActivityResultContract<String, Uri?>() {
    override fun createIntent(context: Context, input: String): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(mimeOf(input)).putExtra(Intent.EXTRA_TITLE, input)

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? = intent?.takeIf { resultCode == Activity.RESULT_OK }?.data
}

fun mimeOf(fileName: String): String = when (val ext = fileName.substringAfterLast('.', "").lowercase()) {
    "pdf" -> "application/pdf"
    "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
    "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "text/plain"
}

/** The name a saved file should have, or null when [shown], the name the phone gave it, already ends in [ext]. */
fun correctedName(shown: String, ext: String): String? {
    fun String.ok() = endsWith(".$ext", ignoreCase = true)
    if (shown.ok()) return null
    val shorter = shown.substringBeforeLast('.')
    if (shorter.ok()) return shorter // "scan.pdf.bin"
    return (if (shown.endsWith(".bin", ignoreCase = true)) shorter else shown).trimEnd('.', ' ') + ".$ext"
}

object ShareUtils {
    fun uriFor(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)

    fun shareFiles(context: Context, files: List<File>, mime: String, title: String = "Share") {
        if (files.isEmpty()) return
        val uris = ArrayList(files.map { uriFor(context, it) })
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply { putExtra(Intent.EXTRA_STREAM, uris[0]) }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply { putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris) }
        }
        intent.type = mime
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent, title))
    }

    fun shareText(context: Context, text: String) {
        val intent = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text) }
        context.startActivity(Intent.createChooser(intent, "Share text"))
    }

    /**
     * Copies a file into the place the user picked with [SaveFileContract], then checks the name the phone gave it and
     * puts the extension back when it is missing or was replaced. Returns a message for the user; throws if nothing was saved.
     */
    suspend fun saveTo(context: Context, file: File, target: Uri): String = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        fun nameOf(uri: Uri) = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
        // "wt" empties a file that is being replaced; not every storage app knows it.
        fun open(uri: Uri) = runCatching { resolver.openOutputStream(uri, "wt") }.getOrNull() ?: runCatching { resolver.openOutputStream(uri) }.getOrNull()
        // The name is corrected while the file is still empty: once it has content the phone indexes it and can undo a rename.
        fun rename(uri: Uri, better: String): Uri? {
            // A file with that name may already be there, and the phone then refuses.
            val names = listOf(better) + List(9) { "${better.substringBeforeLast('.')} (${it + 1}).${better.substringAfterLast('.')}" }
            return names.firstNotNullOfOrNull { n -> runCatching { DocumentsContract.renameDocument(resolver, uri, n) }.getOrNull() }
        }
        var uri = nameOf(target)?.let { correctedName(it, file.extension) }?.let { rename(target, it) } ?: target
        val out = open(uri) ?: open(target)?.also { uri = target } ?: throw java.io.IOException("The phone didn't open the new file.")
        out.use { o -> file.inputStream().use { it.copyTo(o) } }
        var shown = nameOf(uri) ?: return@withContext "Saved"
        // If that didn't work, wait until the phone has finished indexing, rename, and look again.
        for (attempt in 0..3) {
            val better = correctedName(shown, file.extension) ?: return@withContext "Saved as $shown"
            delay(1500)
            rename(uri, better)?.let { uri = it }
            delay(1000)
            shown = nameOf(uri) ?: nameOf(target)?.also { uri = target } ?: shown
        }
        val better = correctedName(shown, file.extension) ?: return@withContext "Saved as $shown"
        "Saved as $shown. Rename it to $better so other apps can open it."
    }

    fun openUrl(context: Context, url: String) = safeStart(context, Intent(Intent.ACTION_VIEW, Uri.parse(url)))

    fun safeStart(context: Context, intent: Intent) {
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            context.toast("No app found to handle this")
        }
    }
}

/** Sends a finished PDF to the Android print system. */
object PrintUtils {
    fun printPdf(context: Context, file: File, jobName: String) {
        val pm = context.findActivity()?.getSystemService(Context.PRINT_SERVICE) as? PrintManager ?: return
        pm.print(jobName, object : PrintDocumentAdapter() {
            override fun onLayout(
                oldAttributes: PrintAttributes?, newAttributes: PrintAttributes?,
                cancellationSignal: CancellationSignal?, callback: LayoutResultCallback?, extras: Bundle?,
            ) {
                if (cancellationSignal?.isCanceled == true) { callback?.onLayoutCancelled(); return }
                val info = PrintDocumentInfo.Builder(jobName)
                    .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                    .build()
                callback?.onLayoutFinished(info, true)
            }

            override fun onWrite(
                pages: Array<out PageRange>?, destination: ParcelFileDescriptor?,
                cancellationSignal: CancellationSignal?, callback: WriteResultCallback?,
            ) {
                try {
                    FileInputStream(file).use { input ->
                        FileOutputStream(destination?.fileDescriptor).use { out -> input.copyTo(out) }
                    }
                    callback?.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
                } catch (e: Exception) {
                    callback?.onWriteFailed(e.message)
                }
            }
        }, null)
    }
}

/** Phone numbers, emails, links found in recognised text → one-tap actions. */
data class QuickAction(val kind: Kind, val value: String) {
    enum class Kind { PHONE, EMAIL, LINK }
}

object QuickActions {
    fun detect(text: String, limit: Int = 12): List<QuickAction> {
        val found = LinkedHashSet<QuickAction>()
        Patterns.EMAIL_ADDRESS.toRegex().findAll(text).forEach { found += QuickAction(QuickAction.Kind.EMAIL, it.value) }
        Patterns.WEB_URL.toRegex().findAll(text).forEach { m ->
            val v = m.value.trimEnd('.', ',', ')')
            val isEmailPart = found.any { it.kind == QuickAction.Kind.EMAIL && it.value.contains(v) }
            if (!isEmailPart && (v.contains("www.") || v.startsWith("http") || v.contains(".com") || v.contains(".org") || v.contains(".bd"))) {
                found += QuickAction(QuickAction.Kind.LINK, v)
            }
        }
        Regex("(\\+?\\d[\\d\\s()-]{6,}\\d)").findAll(text).forEach { m ->
            val digits = m.value.filter { it.isDigit() || it == '+' }
            if (digits.count { it.isDigit() } in 7..15) found += QuickAction(QuickAction.Kind.PHONE, digits)
        }
        return found.take(limit)
    }

    fun intentFor(a: QuickAction): Intent = when (a.kind) {
        QuickAction.Kind.PHONE -> Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + a.value))
        QuickAction.Kind.EMAIL -> Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:" + a.value))
        QuickAction.Kind.LINK -> Intent(Intent.ACTION_VIEW, Uri.parse(if (a.value.startsWith("http")) a.value else "https://" + a.value))
    }
}

data class ContactInfo(
    val name: String = "",
    val company: String = "",
    val jobTitle: String = "",
    val phones: List<String> = emptyList(),
    val emails: List<String> = emptyList(),
    val website: String = "",
)

/** Reads a business card's text and guesses the fields of a contact. */
object ContactParser {
    private val titleWords = listOf(
        "manager", "director", "engineer", "officer", "ceo", "cto", "cfo", "founder", "executive", "head",
        "lead", "developer", "designer", "consultant", "assistant", "president", "professor", "lecturer", "doctor", "dr.",
    )
    private val companyWords = listOf("ltd", "limited", "inc", "llc", "corp", "company", "group", "bank", "university", "pvt", "plc", "solutions", "technologies")

    fun parse(text: String): ContactInfo {
        val actions = QuickActions.detect(text, 20)
        val phones = actions.filter { it.kind == QuickAction.Kind.PHONE }.map { it.value }
        val emails = actions.filter { it.kind == QuickAction.Kind.EMAIL }.map { it.value }
        val web = actions.firstOrNull { it.kind == QuickAction.Kind.LINK }?.value ?: ""
        val lines = text.lines().map { it.trim() }.filter { line ->
            line.length in 2..60 && line.any { it.isLetter() } &&
                actions.none { a -> line.contains(a.value) } && !line.contains("@")
        }
        val title = lines.firstOrNull { l -> titleWords.any { l.lowercase().contains(it) } } ?: ""
        val company = lines.firstOrNull { l -> companyWords.any { l.lowercase().contains(it) } } ?: ""
        val name = lines.firstOrNull { l ->
            l != title && l != company && l.split(" ").size in 1..4 && l.none { it.isDigit() }
        } ?: ""
        return ContactInfo(name, company, title, phones, emails, web)
    }

    fun insertIntent(c: ContactInfo): Intent = Intent(ContactsContract.Intents.Insert.ACTION).apply {
        type = ContactsContract.RawContacts.CONTENT_TYPE
        if (c.name.isNotBlank()) putExtra(ContactsContract.Intents.Insert.NAME, c.name)
        if (c.company.isNotBlank()) putExtra(ContactsContract.Intents.Insert.COMPANY, c.company)
        if (c.jobTitle.isNotBlank()) putExtra(ContactsContract.Intents.Insert.JOB_TITLE, c.jobTitle)
        c.phones.getOrNull(0)?.let { putExtra(ContactsContract.Intents.Insert.PHONE, it) }
        c.phones.getOrNull(1)?.let { putExtra(ContactsContract.Intents.Insert.SECONDARY_PHONE, it) }
        c.emails.getOrNull(0)?.let { putExtra(ContactsContract.Intents.Insert.EMAIL, it) }
        c.emails.getOrNull(1)?.let { putExtra(ContactsContract.Intents.Insert.SECONDARY_EMAIL, it) }
        if (c.website.isNotBlank()) putExtra(ContactsContract.Intents.Insert.NOTES, c.website)
    }
}
