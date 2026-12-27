@file:OptIn(ExperimentalMaterial3Api::class)

package com.paperlens.scanner.ui.files

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.paperlens.scanner.PaperLensApp
import com.paperlens.scanner.imaging.ImageUtils
import com.paperlens.scanner.pdf.PageRef
import com.paperlens.scanner.pdf.PdfEditor
import com.paperlens.scanner.pdf.PdfLockedException
import com.paperlens.scanner.pdf.PdfPages
import com.paperlens.scanner.ui.common.BusyOverlay
import com.paperlens.scanner.ui.common.ConfirmDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** Move, turn, delete, take out and add pages. Nothing changes in the file until the tick is pressed. */
@Composable
fun PdfPagesScreen(id: String, onBack: () -> Unit, onOpen: (String) -> Unit) {
    val context = LocalContext.current
    val app = remember { PaperLensApp.from(context) }
    val item = remember { app.library.get(id) }
    if (item == null) { LaunchedEffect(Unit) { onBack() }; return }
    val file = remember { app.pdfFile(item) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val refs = remember { mutableStateListOf<PageRef>() }
    val selected = remember { mutableStateListOf<Long>() }
    val sources = remember { mutableStateMapOf<File, PdfPages>() }
    val temp = remember { File(context.cacheDir, "arrange/${UUID.randomUUID()}").apply { mkdirs() } }
    var changed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf<String?>(null) }
    var addMenu by remember { mutableStateOf(false) }
    var leave by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        try {
            val p = withContext(Dispatchers.IO) { PdfPages(file) }
            sources[file] = p
            refs += List(p.count) { PageRef(index = it) }
        } catch (e: Exception) { if (e is CancellationException) throw e; onBack() }
    }
    DisposableEffect(Unit) { onDispose { sources.values.forEach { it.close() }; temp.deleteRecursively() } }

    fun place() = refs.indexOfLast { it.key in selected }.let { if (it < 0) refs.size else it + 1 }
    fun fail(e: Throwable) { scope.launch { snackbar.showSnackbar(e.message ?: "Something went wrong.") } }
    fun run(text: String, block: suspend () -> Unit) = scope.launch {
        busy = text
        try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) { fail(e) } finally { busy = null }
    }
    val addPdf = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) run("Adding pages…") {
            val f = File(temp, "${UUID.randomUUID()}.pdf")
            val p = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.use { i -> f.outputStream().use { i.copyTo(it) } }
                try { PdfPages(f) } catch (e: PdfLockedException) { throw IllegalStateException("That PDF is locked with a password.") } catch (e: Exception) { throw IllegalStateException("That PDF can't be opened.") }
            }
            sources[f] = p
            refs.addAll(place(), List(p.count) { PageRef(source = f, index = it) }); changed = true
        }
    }
    val addPhotos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(30)) { uris ->
        if (uris.isNotEmpty()) run("Adding photos…") {
            val new = withContext(Dispatchers.IO) {
                uris.mapNotNull { u -> ImageUtils.decodeUri(context, u, 2400)?.let { b -> val f = File(temp, "${UUID.randomUUID()}.jpg"); ImageUtils.saveJpeg(b, f, 90); b.recycle(); PageRef(photo = f) } }
            }
            refs.addAll(place(), new); changed = true
        }
    }
    fun move(d: Int) {
        val idx = refs.indices.filter { refs[it].key in selected }
        if (idx.isEmpty() || idx.first() + d < 0 || idx.last() + d > refs.lastIndex) return
        for (i in if (d < 0) idx else idx.reversed()) { val r = refs.removeAt(i); refs.add(i + d, r) }
        changed = true
    }
    fun back() { if (selected.isNotEmpty()) selected.clear() else if (changed) leave = true else onBack() }
    BackHandler { back() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (selected.isEmpty()) "Arrange pages" else "${selected.size} selected") },
                navigationIcon = { IconButton(onClick = { back() }) { Icon(if (selected.isEmpty()) Icons.AutoMirrored.Filled.ArrowBack else Icons.Filled.Close, "Back") } },
                actions = {
                    IconButton(onClick = { addMenu = true }) { Icon(Icons.Filled.Add, "Add pages") }
                    DropdownMenu(addMenu, { addMenu = false }) {
                        DropdownMenuItem({ Text("Pages from another PDF") }, onClick = { addMenu = false; addPdf.launch(arrayOf("application/pdf")) })
                        DropdownMenuItem({ Text("Photos") }, onClick = { addMenu = false; addPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) })
                        DropdownMenuItem({ Text("Blank page") }, onClick = { addMenu = false; refs.add(place(), PageRef(blank = true)); changed = true })
                    }
                    IconButton(enabled = changed && refs.isNotEmpty(), onClick = {
                        run("Saving…") {
                            val out = File(temp, "out.pdf")
                            PdfEditor(context).arrange(file, refs.toList(), out)
                            app.library.replace(id, out); app.unlocked.remove(id)?.delete()
                            app.library.update(id) { it.copy(page = 0) }
                            onBack()
                        }
                    }) { Icon(Icons.Filled.Check, "Save") }
                },
            )
        },
        bottomBar = {
            if (selected.isNotEmpty()) BottomAppBar {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    IconButton(onClick = { move(-1) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Move earlier") }
                    IconButton(onClick = { move(1) }) { Icon(Icons.AutoMirrored.Filled.ArrowForward, "Move later") }
                    IconButton(onClick = { refs.indices.forEach { if (refs[it].key in selected) refs[it] = refs[it].copy(turn = (refs[it].turn + 90) % 360) }; changed = true }) { Icon(Icons.AutoMirrored.Filled.RotateRight, "Turn") }
                    IconButton(onClick = {
                        run("Making a new PDF…") {
                            val out = File(temp, "part.pdf")
                            PdfEditor(context).arrange(file, refs.filter { it.key in selected }, out)
                            onOpen(app.library.add(out, "${item.name} (${selected.size} page${if (selected.size == 1) "" else "s"}).pdf").id)
                        }
                    }) { Icon(Icons.Filled.ContentCut, "Copy to a new PDF") }
                    IconButton(enabled = selected.size < refs.size, onClick = { refs.removeAll { it.key in selected }; selected.clear(); changed = true }) { Icon(Icons.Filled.Delete, "Delete pages") }
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            LazyVerticalGrid(GridCells.Adaptive(104.dp), contentPadding = PaddingValues(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                itemsIndexed(refs, key = { _, r -> r.key }) { i, r ->
                    val on = r.key in selected
                    val src = sources[r.source ?: file]
                    val thumb by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, r.key, src) {
                        value = when {
                            r.blank -> null
                            r.photo != null -> withContext(Dispatchers.IO) { ImageUtils.decodeFile(r.photo, 300)?.asImageBitmap() }
                            else -> src?.render(r.index, 240)?.asImageBitmap()
                        }
                    }
                    Column(Modifier.clickable { if (on) selected.remove(r.key) else selected.add(r.key) }, horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(
                            Modifier.fillMaxWidth().aspectRatio(0.72f).background(if (on) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)
                                .border(if (on) 3.dp else 1.dp, if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant).padding(6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            val t = thumb
                            if (t != null) Image(t, "Page ${i + 1}", Modifier.fillMaxSize().scale(if (r.turn % 180 == 0) 1f else 0.7f).rotate(r.turn.toFloat())) else if (r.blank) Box(Modifier.fillMaxSize().background(Color.White))
                        }
                        Text("${i + 1}", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            busy?.let { BusyOverlay(it) }
        }
    }
    if (leave) ConfirmDialog("Leave without saving?", "Your changes to the pages will be lost.", "Leave", onBack, { leave = false })
}
