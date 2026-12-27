package com.paperlens.scanner.ui

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Badge
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.MenuBook
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import com.paperlens.scanner.PaperLensApp
import com.paperlens.scanner.data.DocType
import com.paperlens.scanner.data.PageFilter
import com.paperlens.scanner.data.ScanDocument
import com.paperlens.scanner.imaging.Filters
import com.paperlens.scanner.imaging.ImageUtils
import com.paperlens.scanner.imaging.PageTools
import com.paperlens.scanner.util.GallerySaver
import com.paperlens.scanner.util.findActivity
import com.paperlens.scanner.util.toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Capture modes offered on the home screen. */
enum class ScanMode(val label: String, val hint: String, val icon: ImageVector, val pageLimit: Int, val gallery: Boolean) {
    SMART_CAMERA("Smart Camera", "Auto-crops to the page border and saves to your Gallery", Icons.Filled.CameraAlt, 50, false),
    DOCUMENT("Document", "Scan pages into a PDF", Icons.Filled.Description, 100, true),
    BOOK("Book", "Page after page until the book is finished", Icons.Filled.MenuBook, 100, false),
    ID_CARD("ID card", "Front and back on one page", Icons.Filled.Badge, 2, true),
}

/**
 * Returns a function that opens Google's on-device document scanner (live edge detection,
 * auto-capture, automatic crop to the page border) and gives back the scanned page images.
 * Its own filters stay off: they can leave grey patches, and they would change the page before
 * [Filters.autoEnhance] sees it.
 */
@Composable
fun rememberDocumentScanner(
    onPages: (List<Uri>) -> Unit,
    onError: (String) -> Unit,
): (pageLimit: Int, galleryImport: Boolean) -> Unit {
    val context = LocalContext.current
    val currentOnPages by rememberUpdatedState(onPages)
    val currentOnError by rememberUpdatedState(onError)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val scan = GmsDocumentScanningResult.fromActivityResultIntent(result.data)
            val uris = scan?.pages?.map { it.imageUri } ?: emptyList()
            if (uris.isNotEmpty()) currentOnPages(uris)
        }
    }
    return remember(launcher, context) {
        { pageLimit: Int, galleryImport: Boolean ->
            val activity = context.findActivity()
            if (activity == null) {
                currentOnError("Scanner needs an activity")
            } else {
                val options = GmsDocumentScannerOptions.Builder()
                    .setGalleryImportAllowed(galleryImport)
                    .setPageLimit(pageLimit.coerceAtLeast(1))
                    .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
                    .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_BASE)
                    .build()
                GmsDocumentScanning.getClient(options)
                    .getStartScanIntent(activity)
                    .addOnSuccessListener { sender -> launcher.launch(IntentSenderRequest.Builder(sender).build()) }
                    .addOnFailureListener { e ->
                        currentOnError(
                            "Scanner couldn't start: ${e.message ?: "unknown error"}. " +
                                "Make sure Google Play services is up to date."
                        )
                    }
            }
        }
    }
}

/** Turns scanner output into a saved document according to the mode. Returns the new document (or null for Smart Camera). */
suspend fun processScan(context: Context, mode: ScanMode, uris: List<Uri>): ScanResult {
    val app = PaperLensApp.from(context)
    val store = app.store
    if (mode == ScanMode.SMART_CAMERA) {
        var saved = 0
        uris.forEach { uri ->
            val jpeg = withContext(Dispatchers.Default) {
                ImageUtils.decodeUri(context, uri)?.let { photo ->
                    val clean = Filters.autoEnhance(photo)
                    photo.recycle()
                    ImageUtils.jpegBytes(clean, 95).also { clean.recycle() }
                }
            }
            val ok = jpeg != null && GallerySaver.saveJpeg(context, { jpeg.inputStream() }, app.settings.current.galleryAlbum)
            if (ok) saved++
        }
        return ScanResult(null, "Saved $saved photo${if (saved == 1) "" else "s"} to Gallery › Pictures › ${app.settings.current.galleryAlbum}")
    }
    val bitmaps = store.decodeUris(uris)
    if (bitmaps.isEmpty()) return ScanResult(null, "Nothing was captured")
    context.noteGlare(bitmaps)
    val doc: ScanDocument = when (mode) {
        ScanMode.DOCUMENT -> store.createDocument(DocType.DOCUMENT, bitmaps, PageFilter.AUTO_COLOR)
        ScanMode.SMART_CAMERA, ScanMode.BOOK, ScanMode.ID_CARD -> error("$mode has its own flow")
    }
    if (app.settings.current.autoOcr) app.runOcr(doc.id)
    return ScanResult(doc, null)
}

/** Tells the person which pages have reflections, while the paper is still at hand. */
suspend fun Context.noteGlare(pages: List<Bitmap>, firstPage: Int = 1) {
    val shiny = withContext(Dispatchers.Default) { pages.indices.filter { PageTools.hasGlare(pages[it]) } }
    if (shiny.isNotEmpty()) toast(PageTools.glareNote(shiny.map { it + firstPage }))
}

data class ScanResult(val doc: ScanDocument?, val message: String?)
