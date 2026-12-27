@file:OptIn(ExperimentalMaterial3Api::class)

package com.paperlens.scanner.ui.capture

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.paperlens.scanner.PaperLensApp
import com.paperlens.scanner.data.Compression
import com.paperlens.scanner.data.DocType
import com.paperlens.scanner.data.PageSize
import com.paperlens.scanner.data.ScanDocument
import com.paperlens.scanner.imaging.ImageUtils
import com.paperlens.scanner.imaging.PageTools
import com.paperlens.scanner.pdf.PdfOptions
import com.paperlens.scanner.ui.common.BusyOverlay
import com.paperlens.scanner.ui.common.ConfirmDialog
import com.paperlens.scanner.ui.common.PageImage
import com.paperlens.scanner.ui.editor.OutlineEditor
import com.paperlens.scanner.ui.editor.OutlineState
import com.paperlens.scanner.util.GallerySaver
import com.paperlens.scanner.util.SaveFileContract
import com.paperlens.scanner.util.ShareUtils
import com.paperlens.scanner.util.safeFileName
import com.paperlens.scanner.util.toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** Front, then back, then one A4 page. Card photos live in the cache and are deleted when leaving. */
class IdCardModel(application: Application, private val state: SavedStateHandle) : AndroidViewModel(application) {
    private val app = PaperLensApp.from(application)
    private val dir = File(app.cacheDir, "idcard")

    var front by mutableStateOf(saved("front"))
        private set
    var back by mutableStateOf(saved("back"))
        private set
    var sheet by mutableStateOf(saved("sheet"))
        private set
    /** The photo whose edges are being checked, and the side it is for. */
    var cropping by mutableStateOf<CropStep?>(null)
        private set
    var busy by mutableStateOf<String?>(null)
    var error by mutableStateOf<String?>(null)

    class CropStep(val photo: File, val isFront: Boolean, val corners: FloatArray, val found: Boolean, val again: Boolean)

    init { if (front == null && back == null) dir.deleteRecursively() }

    private fun saved(key: String): File? = state.get<String>(key)?.let(::File)?.takeIf { it.exists() }

    fun newFile() = File(dir, "${UUID.randomUUID()}.jpg")

    private fun key(isFront: Boolean) = if (isFront) "front" else "back"

    /** Takes a photo for the side that is missing (the front first), finds the card and asks to check its edges. */
    fun addSide(photo: Uri, guide: GuideFrame?, temp: File?) = work("Finding the card…", "Couldn't use that photo") {
        try {
            val isFront = front == null
            val upright = newFile()
            val edges = withContext(Dispatchers.Default) {
                val full = ImageUtils.decodeUri(app, photo) ?: error("the photo couldn't be read")
                ImageUtils.saveJpeg(full, upright, 95)
                CaptureProcessing.findCard(full, guide).also { full.recycle() }
            }
            cropping = CropStep(upright, isFront, edges.corners, edges.found, again = false)
        } finally { temp?.delete() }
    }

    /** Crops the checked photo. The whole photo is kept, so the edges can be changed again later. */
    fun useCrop(corners: FloatArray) {
        val step = cropping ?: return
        work("Cropping…", "Couldn't crop that photo") {
            val out = newFile()
            withContext(Dispatchers.Default) {
                val full = ImageUtils.decodeFile(step.photo) ?: error("the photo is missing")
                val card = PageTools.crop(full, corners)
                full.recycle()
                ImageUtils.saveJpeg(card, out, 95)
                card.recycle()
            }
            if (step.again) removeSheet()
            val key = key(step.isFront)
            (if (step.isFront) front else back)?.delete()
            if (step.isFront) front = out else back = out
            state[key] = out.path; state[key + "Photo"] = step.photo.path; state[key + "Corners"] = corners
            cropping = null
            buildSheet()
        }
    }

    /** Leaves the edge check: a new photo is thrown away, an earlier crop stays as it was. */
    fun cancelCrop() {
        cropping?.let { if (!it.again) it.photo.delete() }
        cropping = null
    }

    fun cropAgain(isFront: Boolean) {
        val photo = saved(key(isFront) + "Photo") ?: return
        val corners = state.get<FloatArray>(key(isFront) + "Corners") ?: return
        cropping = CropStep(photo, isFront, corners, found = true, again = true)
    }

    private fun work(label: String, problem: String, block: suspend () -> Unit) {
        if (busy != null) return
        busy = label
        error = null
        viewModelScope.launch {
            try { block() } catch (e: Exception) { error = "$problem: ${e.message}" } finally { busy = null }
        }
    }

    private suspend fun buildSheet() {
        val f = front ?: return
        val b = back ?: return
        val out = newFile()
        withContext(Dispatchers.Default) {
            val fb = ImageUtils.decodeFile(f) ?: error("front photo is missing")
            val bb = ImageUtils.decodeFile(b) ?: error("back photo is missing")
            val page = ImageUtils.combineIdCard(fb, bb)
            fb.recycle(); bb.recycle()
            ImageUtils.saveJpeg(page, out, 95)
            page.recycle()
        }
        sheet = out; state["sheet"] = out.path
    }

    fun retake(isFront: Boolean) {
        saved(key(isFront) + "Photo")?.delete(); state[key(isFront) + "Photo"] = null
        if (isFront) { front?.delete(); front = null; state["front"] = null } else { back?.delete(); back = null; state["back"] = null }
        removeSheet()
    }

    private fun removeSheet() {
        sheet?.delete(); sheet = null; state["sheet"] = null
        // A copy saved earlier in this visit would show the old photo.
        discard()
    }

    /** Leaving without saving also removes a copy made for a PDF that was then cancelled. */
    fun discard() { state.get<String>("docId")?.let { id -> state["docId"] = null; app.appScope.launch { app.store.delete(id) } } }

    /** The A4 page as a scan in the app, created the first time it is needed. */
    suspend fun document(): ScanDocument {
        state.get<String>("docId")?.let { id -> app.store.get(id)?.let { return it } }
        val file = sheet ?: error("both sides are needed")
        val page = withContext(Dispatchers.IO) { ImageUtils.decodeFile(file, 3508) } ?: error("the page is missing")
        val doc = app.store.createDocument(DocType.ID_CARD, listOf(page))
        state["docId"] = doc.id
        if (app.settings.current.autoOcr) app.runOcr(doc.id)
        return doc
    }

    suspend fun pdf(): File {
        val doc = document()
        val out = File(app.cacheDir, "exports/${safeFileName(doc.name)}.pdf")
        return app.pdf.export(doc, app.store.docDir(doc.id), out, PdfOptions(PageSize.A4, Compression.NONE))
    }

    override fun onCleared() { dir.deleteRecursively() }
}

@Composable
fun IdCardCaptureScreen(onBack: () -> Unit, onOpenDoc: (String) -> Unit) {
    val model: IdCardModel = viewModel()
    var confirmLeave by remember { mutableStateOf(false) }
    val leave = { if (model.front != null || model.back != null) confirmLeave = true else onBack() }
    BackHandler { if (model.cropping != null) model.cancelCrop() else leave() }

    val sheet = model.sheet
    val step = model.cropping
    if (step != null) {
        CardCropStep(model, step)
    } else if (sheet != null) {
        IdCardResult(model, sheet, leave, onOpenDoc)
    } else {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            CameraPermissionGate(leave) { IdCardCamera(model, leave) }
        }
    }
    if (confirmLeave) {
        ConfirmDialog(
            "Leave ID card scan?", "Photos that you haven't saved will be discarded.", "Leave",
            onConfirm = { model.discard(); onBack() }, onDismiss = { confirmLeave = false },
        )
    }
}

@Composable
private fun IdCardCamera(model: IdCardModel, onClose: () -> Unit) {
    val context = LocalContext.current
    val camera = remember { CameraHandle() }
    var taking by remember { mutableStateOf(false) }
    var guide by remember { mutableStateOf(GuideFrame.card(3f / 4f)) }
    val isFront = model.front == null
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) model.addSide(uri, null, null)
    }

    Box {
        CaptureLayout(
            preview = { ratio ->
                guide = GuideFrame.card(ratio)
                CameraView(camera, Modifier.fillMaxSize(), onError = { model.error = it })
                CardGuide(guide)
                CaptureTopBar(
                    when { !isFront -> "ID card · 2 of 2: back"; model.back != null -> "ID card · front"; else -> "ID card · 1 of 2: front" },
                    camera, onClose,
                )
            },
            controls = {
                Text(
                    model.error ?: if (isFront) "Hold the FRONT of the card near the frame. Its edges are found for you." else "Now turn the card over and photograph the BACK",
                    color = Color.White, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                )
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        IconButton(
                            enabled = !taking && model.busy == null,
                            onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                        ) { Icon(Icons.Filled.PhotoLibrary, "Choose from photos", tint = Color.White) }
                    }
                    ShutterButton(enabled = camera.ready && !taking && model.busy == null, busy = taking) {
                        taking = true
                        val frame = guide
                        camera.takePhoto(
                            context, model.newFile(),
                            onSaved = { taking = false; model.addSide(Uri.fromFile(it), frame, it) },
                            onError = { taking = false; model.error = it },
                        )
                    }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        if (!isFront) TextButton(onClick = { model.retake(true) }, enabled = !taking && model.busy == null) { Text("Retake front") }
                    }
                }
            },
        )
        model.busy?.let { BusyOverlay(it) }
    }
}

/** Shows the edges that were found on the photo, so they can be corrected before the card is cut out. */
@Composable
private fun CardCropStep(model: IdCardModel, step: IdCardModel.CropStep) {
    val image by produceState<ImageBitmap?>(null, step.photo) {
        value = withContext(Dispatchers.IO) { ImageUtils.decodeFile(step.photo, 1600)?.asImageBitmap() }
    }
    val outline = remember(step) { OutlineState(step.corners) }
    val side = if (step.isFront) "front" else "back"
    Box(Modifier.fillMaxSize()) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Check the edges · $side") },
                    navigationIcon = { IconButton(onClick = { model.cancelCrop() }) { Icon(Icons.Filled.Close, "Cancel") } },
                )
            },
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                Box(Modifier.weight(1f).fillMaxWidth()) { image?.let { OutlineEditor(it, outline, Modifier.fillMaxSize()) } }
                Text(
                    model.error ?: if (step.found) "The card was found. Drag a corner if an edge is not exact."
                    else "The card's edges weren't clear. Drag the corners onto the card.",
                    style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
                Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { model.cancelCrop() }, modifier = Modifier.weight(1f)) { Text(if (step.again) "Cancel" else "Retake") }
                    Button(onClick = { model.useCrop(outline.corners()) }, modifier = Modifier.weight(1f), enabled = image != null) { Text("Use $side") }
                }
            }
        }
        model.busy?.let { BusyOverlay(it) }
    }
}

/** Dims everything outside the card frame. */
@Composable
private fun CardGuide(g: GuideFrame) {
    Canvas(Modifier.fillMaxSize()) {
        val l = g.left * size.width; val t = g.top * size.height
        val r = g.right * size.width; val b = g.bottom * size.height
        val dim = Color.Black.copy(alpha = 0.5f)
        drawRect(dim, Offset.Zero, Size(size.width, t))
        drawRect(dim, Offset(0f, b), Size(size.width, size.height - b))
        drawRect(dim, Offset(0f, t), Size(l, b - t))
        drawRect(dim, Offset(r, t), Size(size.width - r, b - t))
        drawRoundRect(Color.White, Offset(l, t), Size(r - l, b - t), CornerRadius(12.dp.toPx()), style = Stroke(3.dp.toPx()))
    }
}

@Composable
private fun IdCardResult(model: IdCardModel, sheet: File, onClose: () -> Unit, onOpenDoc: (String) -> Unit) {
    val context = LocalContext.current
    val app = remember { PaperLensApp.from(context) }
    val scope = rememberCoroutineScope()
    var pendingPdf by rememberSaveable { mutableStateOf<String?>(null) }

    fun work(label: String, block: suspend () -> Unit) {
        if (model.busy != null) return
        scope.launch {
            model.busy = label
            try { block() } catch (e: Exception) { context.toast("Couldn't save: ${e.message}") } finally { model.busy = null }
        }
    }

    val savePdf = rememberLauncherForActivityResult(SaveFileContract()) { uri ->
        val file = pendingPdf?.let(::File)
        pendingPdf = null
        if (file != null && uri == null) file.delete()
        if (file != null && uri != null) work("Saving PDF…") {
            val saved = ShareUtils.saveTo(context, file, uri)
            file.delete()
            context.toast(saved)
            onOpenDoc(model.document().id)
        }
    }

    fun saveImage() = work("Saving image…") {
        val doc = model.document()
        val page = app.store.pageFile(doc.id, doc.pages.first().rendered)
        val album = app.settings.current.galleryAlbum
        if (GallerySaver.saveJpeg(context, { page.inputStream() }, album, safeFileName(doc.name))) {
            context.toast("Image saved to Gallery › Pictures › $album")
            onOpenDoc(doc.id)
        } else context.toast("Couldn't save the image to the Gallery")
    }

    val storagePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) saveImage() else context.toast("Storage permission is needed to save into the Gallery")
    }

    Box(Modifier.fillMaxSize()) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("ID card on A4") },
                    navigationIcon = { IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Close") } },
                )
            },
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    PageImage(sheet, Modifier.border(1.dp, MaterialTheme.colorScheme.outline), maxSide = 1600)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    TextButton(onClick = { model.cropAgain(true) }) { Text("Crop front") }
                    TextButton(onClick = { model.cropAgain(false) }) { Text("Crop back") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    TextButton(onClick = { model.retake(true) }) { Text("Retake front") }
                    TextButton(onClick = { model.retake(false) }) { Text("Retake back") }
                }
                Text("Save as", style = MaterialTheme.typography.titleMedium)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(modifier = Modifier.weight(1f), onClick = {
                        work("Creating PDF…") { val f = model.pdf(); pendingPdf = f.path; savePdf.launch(f.name) }
                    }) { Text("PDF") }
                    Button(modifier = Modifier.weight(1f), onClick = {
                        if (GallerySaver.needsPermission &&
                            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
                        ) storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) else saveImage()
                    }) { Text("Image") }
                }
                OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = {
                    work("Saving…") { onOpenDoc(model.document().id) }
                }) { Text("Keep in app only") }
            }
        }
        model.busy?.let { BusyOverlay(it) }
    }
}
