@file:OptIn(ExperimentalLayoutApi::class)

package com.paperlens.scanner.ui.capture

import android.app.Application
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.paperlens.scanner.PaperLensApp
import com.paperlens.scanner.data.DocType
import com.paperlens.scanner.data.PageFilter
import com.paperlens.scanner.imaging.SteadyDetector
import com.paperlens.scanner.ui.common.BusyOverlay
import com.paperlens.scanner.ui.common.PageImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * Keeps a book scan going. Every photo is processed and stored straight away, one at a time, so a long
 * book never fills the memory and nothing is lost if the app closes: the pages are already in "Recent scans".
 */
class BookCaptureModel(application: Application, private val state: SavedStateHandle) : AndroidViewModel(application) {
    private class Shot(val file: File, val split: Boolean, val enhance: Boolean)

    private val app = PaperLensApp.from(application)
    private val shots = Channel<Shot>(Channel.UNLIMITED)
    private var lastShotPages = 0

    var docId by mutableStateOf<String?>(state["docId"])
        private set
    var pending by mutableIntStateOf(0)
        private set
    var canRetake by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)

    init {
        app.appScope.launch(Dispatchers.Main) {
            for (shot in shots) {
                try { store(shot) } catch (e: Throwable) { // also out of memory: keep the book going
                     error = "That photo couldn't be saved: ${e.message}" }
                shot.file.delete()
                pending--
            }
        }
    }

    fun newFile() = File(app.cacheDir, "book/${UUID.randomUUID()}.jpg")

    fun add(file: File, split: Boolean, enhance: Boolean) {
        error = null
        pending++
        shots.trySend(Shot(file, split, enhance))
    }

    private suspend fun store(shot: Shot) {
        val pages = withContext(Dispatchers.Default) { CaptureProcessing.bookPages(app, Uri.fromFile(shot.file), shot.split) }
        val count = pages.size
        val filter = if (shot.enhance) PageFilter.AUTO_COLOR else PageFilter.ORIGINAL
        val id = docId
        if (id == null) setDoc(app.store.createDocument(DocType.BOOK, pages, filter).id)
        else app.store.addPages(id, pages, filter)
        lastShotPages = count
        canRetake = true
    }

    private fun setDoc(id: String?) { docId = id; state["docId"] = id }

    /** Removes the pages of the latest photo. Only offered while nothing is being saved. */
    suspend fun removeLast() {
        val id = docId ?: return
        canRetake = false
        repeat(lastShotPages) {
            val count = app.store.get(id)?.pages?.size ?: 0
            if (count > 1) app.store.deletePage(id, count - 1) else { app.store.delete(id); setDoc(null) }
        }
        lastShotPages = 0
    }

    fun finish() { docId?.let { if (app.settings.current.autoOcr) app.runOcr(it) } }

    suspend fun discard() { docId?.let { app.store.delete(it) }; setDoc(null) }

    override fun onCleared() { shots.close() } // photos already taken are still stored
}

@Composable
fun BookCaptureScreen(onBack: () -> Unit, onOpenDoc: (String) -> Unit) {
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        CameraPermissionGate(onBack) { BookCamera(onBack, onOpenDoc) }
    }
}

@Composable
private fun BookCamera(onBack: () -> Unit, onOpenDoc: (String) -> Unit, model: BookCaptureModel = viewModel()) {
    val context = LocalContext.current
    val app = remember { PaperLensApp.from(context) }
    val docs by app.store.docs.collectAsState()
    val doc = docs.firstOrNull { it.id == model.docId }
    val pageCount = doc?.pages?.size ?: 0

    val camera = remember { CameraHandle() }
    val steady = remember { SteadyDetector() }
    var auto by rememberSaveable { mutableStateOf(false) }
    var split by rememberSaveable { mutableStateOf(true) }
    var enhance by rememberSaveable { mutableStateOf(true) }
    var askNext by rememberSaveable { mutableStateOf(false) } // auto mode: waiting for the page to be turned
    var taking by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    // The last step runs once every photo is stored.
    var ending by remember { mutableStateOf<Ending?>(null) }
    val started = pageCount > 0 || model.pending > 0

    fun shoot() {
        if (taking || ending != null) return
        taking = true
        model.error = null
        camera.takePhoto(
            context, model.newFile(),
            onSaved = { file -> taking = false; model.add(file, split, enhance); if (auto) askNext = true },
            onError = { msg -> taking = false; model.error = msg; if (auto) askNext = true },
        )
    }

    val watching = auto && !askNext && !closing && ending == null && camera.ready
    LaunchedEffect(watching) { if (watching) steady.arm() else steady.disarm() }

    LaunchedEffect(ending, model.pending) {
        val end = ending ?: return@LaunchedEffect
        if (model.pending > 0) return@LaunchedEffect
        when (end) {
            Ending.FINISH -> {
                val id = model.docId
                if (id == null) ending = null // the only photo failed; its message is on screen
                else { model.finish(); onOpenDoc(id) }
            }
            Ending.DISCARD -> { model.discard(); onBack() }
            Ending.RETAKE -> { if (model.canRetake) model.removeLast(); askNext = false; ending = null }
        }
    }

    BackHandler { if (started) closing = true else onBack() }

    Box {
        CaptureLayout(
            preview = {
                CameraView(
                    camera, Modifier.fillMaxSize(), onError = { model.error = it },
                    onFrame = { frame, time ->
                        if (steady.onFrame(frame, time)) context.mainExecutor.execute { if (auto && !askNext) shoot() }
                    },
                )
                CaptureTopBar(if (pageCount == 0) "Book" else "Book · $pageCount page${if (pageCount == 1) "" else "s"}", camera) {
                    if (started) closing = true else onBack()
                }
                val hint = model.error ?: when {
                    !camera.ready -> "Starting camera…"
                    askNext -> null
                    taking -> "Hold still…"
                    auto -> "Hold still over the page. It is captured automatically."
                    else -> "Fit the page in view and press the shutter."
                }
                if (hint != null) {
                    Text(
                        hint, color = Color.White, textAlign = TextAlign.Center,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp)
                            .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            },
            controls = {
                if (askNext) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            when {
                                model.error != null -> "Try that page again"
                                model.pending > 0 -> "Page captured. Saving…"
                                else -> "$pageCount page${if (pageCount == 1) "" else "s"} saved"
                            },
                            color = Color.White, style = MaterialTheme.typography.titleMedium,
                        )
                        Text("Turn to the next page, then press Next page.", color = Color.White, textAlign = TextAlign.Center)
                        Button(onClick = { model.error = null; askNext = false }, modifier = Modifier.fillMaxWidth()) { Text("Next page") }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { model.error = null; ending = Ending.RETAKE }, modifier = Modifier.weight(1f),
                                enabled = model.canRetake || model.pending > 0,
                            ) { Text("Retake") }
                            OutlinedButton(onClick = { ending = Ending.FINISH }, modifier = Modifier.weight(1f), enabled = started) { Text("Finish book") }
                        }
                    }
                } else {
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
                        CameraChip("Manual", !auto) { auto = false }
                        CameraChip("Auto", auto) { auto = true }
                        CameraChip("Split open book", split) { split = !split }
                        CameraChip("Enhance", enhance) { enhance = !enhance }
                    }
                    Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                            val last = doc?.pages?.lastOrNull()
                            if (last != null) {
                                PageImage(
                                    app.store.pageFile(doc.id, last.rendered),
                                    Modifier.size(width = 42.dp, height = 56.dp).clip(RoundedCornerShape(4.dp)),
                                    maxSide = 200, contentScale = ContentScale.Crop,
                                )
                            }
                            if (model.pending > 0) Text("Saving ${model.pending}…", color = Color.White, style = MaterialTheme.typography.labelSmall)
                            else if (model.canRetake) TextButton(onClick = { ending = Ending.RETAKE }) { Text("Undo last") }
                        }
                        ShutterButton(enabled = camera.ready && !taking && model.pending < 3, busy = taking) { shoot() }
                        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            Button(onClick = { ending = Ending.FINISH }, enabled = started && !taking) { Text("Finish") }
                        }
                    }
                }
            },
        )
        ending?.let { BusyOverlay(if (it == Ending.FINISH) "Finishing book…" else "Removing…") }
    }

    if (closing) {
        AlertDialog(
            onDismissRequest = { closing = false },
            title = { Text("Finish this book?") },
            text = { Text("You can keep the pages scanned so far, or discard them permanently.") },
            confirmButton = { TextButton(onClick = { closing = false; ending = Ending.FINISH }) { Text("Finish and save") } },
            dismissButton = {
                Row {
                    TextButton(onClick = { closing = false; ending = Ending.DISCARD }) { Text("Discard") }
                    TextButton(onClick = { closing = false }) { Text("Keep scanning") }
                }
            },
        )
    }
}

private enum class Ending { FINISH, DISCARD, RETAKE }

@Composable
private fun CameraChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected, onClick = onClick, label = { Text(label) },
        colors = FilterChipDefaults.filterChipColors(labelColor = Color.White),
    )
}
