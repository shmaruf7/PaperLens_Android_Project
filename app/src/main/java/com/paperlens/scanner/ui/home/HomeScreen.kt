@file:OptIn(ExperimentalMaterial3Api::class)

package com.paperlens.scanner.ui.home

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.DocumentScanner
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.MergeType
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.paperlens.scanner.PaperLensApp
import com.paperlens.scanner.data.DocType
import com.paperlens.scanner.reader.ReadException
import com.paperlens.scanner.ui.ScanMode
import com.paperlens.scanner.ui.common.BusyOverlay
import com.paperlens.scanner.ui.common.ConfirmDialog
import com.paperlens.scanner.ui.common.TextInputDialog
import com.paperlens.scanner.ui.processScan
import com.paperlens.scanner.ui.rememberDocumentScanner
import com.paperlens.scanner.ui.settings.rememberGoogleSignIn
import com.paperlens.scanner.util.GallerySaver
import com.paperlens.scanner.util.safeFileName
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.launch

/** [incoming] is a file that another app asked PaperLens to open. */
@Composable
fun HomeScreen(
    incoming: Uri?,
    onIncomingHandled: () -> Unit,
    onOpenDoc: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenFile: (String, String) -> Unit,
    onCapture: (ScanMode) -> Unit,
) {
    val context = LocalContext.current
    val app = remember { PaperLensApp.from(context) }
    val scope = rememberCoroutineScope()
    val docs by app.store.docs.collectAsState()
    val opened by app.library.items.collectAsState()
    val settings by app.settings.state.collectAsState()
    val backup by app.backup.status.collectAsState()
    val ocrProgress by app.ocrProgress.collectAsState()
    val snackbar = remember { SnackbarHostState() }

    var busy by remember { mutableStateOf<String?>(null) }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val selected = remember { mutableStateListOf<String>() }
    var confirmDelete by remember { mutableStateOf(false) }
    var combineName by remember { mutableStateOf<String?>(null) }
    var renaming by remember { mutableStateOf<HomeFile?>(null) }
    var pendingMode by rememberSaveable { mutableStateOf(ScanMode.DOCUMENT) }

    fun showMessage(msg: String) { scope.launch { snackbar.showSnackbar(msg) } }

    val signIn = rememberGoogleSignIn { msg -> scope.launch { snackbar.showSnackbar(msg, duration = SnackbarDuration.Long) } }

    val scanner = rememberDocumentScanner(
        onPages = { uris ->
            val mode = pendingMode
            scope.launch {
                busy = if (mode == ScanMode.SMART_CAMERA) "Saving to Gallery…" else "Processing scan…"
                try {
                    val result = processScan(context, mode, uris)
                    result.message?.let { showMessage(it) }
                    result.doc?.let { onOpenDoc(it.id) }
                } catch (e: Exception) {
                    showMessage("Couldn't process the scan: ${e.message}")
                } finally {
                    busy = null
                }
            }
        },
        onError = { showMessage(it) },
    )

    val storagePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scanner(ScanMode.SMART_CAMERA.pageLimit, false)
        else showMessage("Storage permission is needed to save into the Gallery")
    }

    fun startScan(mode: ScanMode) {
        if (mode == ScanMode.ID_CARD || mode == ScanMode.BOOK) {
            onCapture(mode) // these have their own guided camera screens
            return
        }
        pendingMode = mode
        if (mode == ScanMode.SMART_CAMERA && GallerySaver.needsPermission &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        scanner(mode.pageLimit, mode.gallery)
    }

    val pickImages = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(100)) { uris ->
        if (uris.isNotEmpty()) scope.launch {
            busy = "Importing photos…"
            try {
                val bitmaps = app.store.decodeUris(uris)
                val doc = app.store.createDocument(DocType.IMPORTED, bitmaps)
                if (app.settings.current.autoOcr) app.runOcr(doc.id)
                onOpenDoc(doc.id)
            } finally { busy = null }
        }
    }

    var pdfAction by rememberSaveable { mutableStateOf("") }
    fun openFile(uri: Uri, action: String) {
        scope.launch {
            busy = "Opening…"
            try {
                onOpenFile(app.library.import(uri).id, action)
            } catch (e: Exception) {
                showMessage((e as? ReadException)?.message ?: "That file can't be opened. Try saving it to the phone first.")
            } finally { busy = null }
        }
    }
    LaunchedEffect(incoming) { if (incoming != null) { onIncomingHandled(); openFile(incoming, "") } }
    val pickPdf = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? -> if (uri != null) openFile(uri, pdfAction) }

    // PDFs that were saved without their ending are listed too.
    fun choosePdf(action: String) { pdfAction = action; pickPdf.launch(arrayOf("application/pdf", "application/octet-stream")) }

    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? -> if (uri != null) openFile(uri, "") }

    val files = remember(docs, opened, query) {
        val scans = if (query.isBlank()) docs else app.store.search(query)
        val others = opened.filter { query.isBlank() || it.name.contains(query.trim(), ignoreCase = true) }
        (scans.map { HomeFile.Scan(it) } + others.map { HomeFile.Opened(it) }).sortedByDescending { it.time }
    }
    // Selected files are remembered by their key; only scans can be combined.
    val selectedScans = docs.filter { "scan:${it.id}" in selected }
    val tools = ScanMode.entries.map { mode -> Tool(mode.label, mode.icon, highlight = mode == ScanMode.SMART_CAMERA) { startScan(mode) } } + listOf(
        Tool("Photos", Icons.Filled.PhotoLibrary) { pickImages.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
        Tool("Edit PDF", Icons.Filled.EditNote, highlight = true) { choosePdf("edit") },
        Tool("PDF to Word", Icons.Filled.Description, highlight = true) { choosePdf("word") },
        Tool("Open file", Icons.Filled.FileOpen, highlight = true) { pickFile.launch(arrayOf("*/*")) },
    )

    Scaffold(
        topBar = {
            if (selected.isNotEmpty()) {
                TopAppBar(
                    title = { Text("${selected.size} selected") },
                    navigationIcon = { IconButton(onClick = { selected.clear() }) { Icon(Icons.Filled.Close, "Clear selection") } },
                    actions = {
                        if (selected.size == 1) IconButton(onClick = { renaming = files.find { it.key == selected.first() } }) { Icon(Icons.Filled.DriveFileRenameOutline, "Rename") }
                        IconButton(onClick = { combineName = "Combined " + DateFormat.getDateInstance().format(Date()) }, enabled = selectedScans.size >= 2 && selectedScans.size == selected.size) {
                            Icon(Icons.Filled.MergeType, "Combine")
                        }
                        IconButton(onClick = { confirmDelete = true }) { Icon(Icons.Filled.Delete, "Delete") }
                    },
                )
            } else {
                TopAppBar(
                    title = {
                        if (searching) {
                            OutlinedTextField(
                                value = query,
                                onValueChange = { query = it },
                                placeholder = { Text("Search names and text inside scans") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.DocumentScanner, null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(8.dp))
                                Text("PaperLens", fontWeight = FontWeight.Bold)
                            }
                        }
                    },
                    actions = {
                        IconButton(onClick = { searching = !searching; if (!searching) query = "" }) {
                            Icon(if (searching) Icons.Filled.Close else Icons.Filled.Search, "Search")
                        }
                        IconButton(onClick = onOpenSettings) { Icon(Icons.Filled.Settings, "Settings") }
                    },
                )
            }
        },
        floatingActionButton = {
            if (selected.isEmpty()) {
                ExtendedFloatingActionButton(
                    onClick = { startScan(ScanMode.DOCUMENT) },
                    icon = { Icon(Icons.Filled.DocumentScanner, null) },
                    text = { Text("Scan") },
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            // A list whose rows hold several files in grid view. LazyVerticalGrid crashes when the span of its items changes.
            val perRow = if (settings.homeGrid) (LocalConfiguration.current.screenWidthDp / 125).coerceAtLeast(3) else 1
            LazyColumn(
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (!searching) {
                    item(key = "tools") { ToolGrid(tools) }
                    item(key = "hint") { AssistantHint(hasKey = settings.geminiKey.isNotBlank(), onOpenSettings = onOpenSettings) }
                }
                if (backup.running && backup.progress.startsWith("Bringing") || backup.signInAgain) item(key = "backup") {
                    Column(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 12.dp)) {
                        if (backup.signInAgain) TextButton(onClick = signIn) { Text("The backup stopped. Sign in to Google again") }
                        else { Text(backup.progress, style = MaterialTheme.typography.bodyMedium); LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp)) }
                    }
                }
                item(key = "title") {
                    Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (query.isBlank()) "Recent files" else "${files.size} result${if (files.size == 1) "" else "s"}",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f),
                        )
                        ViewSwitch(grid = settings.homeGrid) { v -> app.settings.update { it.copy(homeGrid = v) } }
                    }
                }
                if (files.isEmpty()) {
                    item(key = "empty") { Column {
                        Text(
                            if (query.isBlank()) "Nothing here yet. Tap Scan to capture a page, or Open file to read a document."
                            else "Nothing matches \"$query\".",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(4.dp),
                        )
                        if (query.isBlank() && backup.account == null) OutlinedButton(onClick = signIn, Modifier.padding(4.dp)) {
                            Icon(Icons.Filled.AccountCircle, null, Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)); Text("Sign in with Google to bring back your files")
                        }
                    } }
                }
                items(files.chunked(perRow), key = { "$perRow ${it.first().key}" }) { row -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { row.forEach { file ->
                    val isSelected = file.key in selected
                    val ocr = (file as? HomeFile.Scan)?.let { ocrProgress[it.doc.id] }
                    val onClick = {
                        if (selected.isNotEmpty()) {
                            if (isSelected) selected.remove(file.key) else selected.add(file.key)
                        } else when (file) {
                            is HomeFile.Scan -> onOpenDoc(file.doc.id)
                            is HomeFile.Opened -> onOpenFile(file.item.id, "")
                        }
                        Unit
                    }
                    val onLongClick = { if (!isSelected) selected.add(file.key); Unit }
                    if (settings.homeGrid) FileCell(file, isSelected, ocr, onClick, onLongClick, Modifier.weight(1f))
                    else FileRow(file, isSelected, ocr, onClick, onLongClick)
                }
                    repeat(perRow - row.size) { Spacer(Modifier.weight(1f)) }
                } }
            }
            busy?.let { BusyOverlay(it) }
        }
    }

    if (confirmDelete) {
        ConfirmDialog(
            title = "Delete ${selected.size} file${if (selected.size == 1) "" else "s"}?",
            message = "They will be removed from this app${if (backup.account != null) " and from your Google Drive backup" else ""} permanently. Files you already shared or saved elsewhere are not affected.",
            confirmLabel = "Delete",
            onConfirm = {
                val ids = selected.toList()
                selected.clear()
                scope.launch {
                    ids.forEach { key ->
                        val id = key.substringAfter(':')
                        if (key.startsWith("scan:")) app.store.delete(id) else app.library.delete(id)
                    }
                }
            },
            onDismiss = { confirmDelete = false },
        )
    }

    renaming?.let { file ->
        TextInputDialog("Rename", file.name, "File name", onConfirm = { name ->
            selected.clear()
            scope.launch {
                when (file) {
                    is HomeFile.Scan -> app.store.rename(file.doc.id, name)
                    is HomeFile.Opened -> app.library.update(file.item.id) { it.copy(name = safeFileName(name)) }
                }
            }
        }, onDismiss = { renaming = null })
    }

    combineName?.let { initial ->
        TextInputDialog(
            title = "Combine ${selected.size} scans",
            initial = initial,
            label = "New file name",
            confirmLabel = "Combine",
            onConfirm = { name ->
                val ids = selectedScans.map { it.id }.reversed() // oldest first
                selected.clear()
                scope.launch {
                    busy = "Combining…"
                    val doc = app.store.combine(ids, name)
                    busy = null
                    doc?.let { onOpenDoc(it.id) }
                }
            },
            onDismiss = { combineName = null },
        )
    }
}

/** List or grid for the files below. */
@Composable
private fun ViewSwitch(grid: Boolean, onChange: (Boolean) -> Unit) {
    SingleChoiceSegmentedButtonRow {
        listOf(false to Icons.AutoMirrored.Filled.ViewList, true to Icons.Filled.GridView).forEachIndexed { i, (value, icon) ->
            SegmentedButton(
                selected = grid == value,
                onClick = { onChange(value) },
                shape = SegmentedButtonDefaults.itemShape(i, 2),
                icon = {},
            ) { Icon(icon, if (value) "Grid view" else "List view", Modifier.size(20.dp)) }
        }
    }
}

@Composable
private fun AssistantHint(hasKey: Boolean, onOpenSettings: () -> Unit) {
    if (hasKey) return
    Card(
        onClick = onOpenSettings,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.AutoAwesome, null)
            Spacer(Modifier.width(12.dp))
            Text(
                "Turn on the AI Assistant: add your free Gemini API key in Settings.",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}
