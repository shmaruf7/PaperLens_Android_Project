@file:OptIn(ExperimentalMaterial3Api::class)

package com.paperlens.scanner.ui.files

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.print.PrintAttributes
import android.print.PrintManager
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.paperlens.scanner.PaperLensApp
import com.paperlens.scanner.pdf.PdfFiles
import com.paperlens.scanner.pdf.PdfImporter
import com.paperlens.scanner.pdf.PdfLockedException
import com.paperlens.scanner.pdf.PdfPages
import com.paperlens.scanner.pdf.PdfToWord
import com.paperlens.scanner.pdf.WordMode
import com.paperlens.scanner.pdf.WordResult
import com.paperlens.scanner.reader.DocFormat
import com.paperlens.scanner.reader.DocReader
import com.paperlens.scanner.reader.LibraryItem
import com.paperlens.scanner.reader.WebDoc
import com.paperlens.scanner.ui.common.ConfirmDialog
import com.paperlens.scanner.ui.common.TextInputDialog
import com.paperlens.scanner.util.PrintUtils
import com.paperlens.scanner.util.SaveFileContract
import com.paperlens.scanner.util.ShareUtils
import com.paperlens.scanner.util.copyToClipboard
import com.paperlens.scanner.util.findActivity
import com.paperlens.scanner.util.safeFileName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File

/** Opens one file from the library: PDFs in the page viewer, everything else as a page. start is "edit" or "word" to begin with that. */
@Composable
fun ReaderScreen(id: String, start: String, onBack: () -> Unit, onOpen: (String) -> Unit, onEdit: (Int) -> Unit, onPages: () -> Unit, onOpenScan: (String) -> Unit) {
    val context = LocalContext.current
    val app = remember { PaperLensApp.from(context) }
    val items by app.library.items.collectAsState()
    val item = items.firstOrNull { it.id == id }
    if (item == null) return
    if (item.format == DocFormat.PDF) PdfReader(app, item, start, onBack, onOpen, onEdit, onPages, onOpenScan) else WebReader(app, item, start, onBack)
}

private fun share(context: Context, app: PaperLensApp, item: LibraryItem, file: File) {
    val out = File(context.cacheDir, "exports/${item.fileName}")
    out.parentFile?.mkdirs()
    file.copyTo(out, overwrite = true)
    ShareUtils.shareFiles(context, listOf(out), item.format.mime, "Share ${item.fileName}")
}

@Composable
private fun Title(item: LibraryItem, sub: String?) = Column {
    Text(item.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun SearchField(value: String, onChange: (String) -> Unit, onSearch: () -> Unit) = OutlinedTextField(
    value, onChange, Modifier.fillMaxWidth(), placeholder = { Text("Find in document") }, singleLine = true,
    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { onSearch() }),
)

// ---------------- Word, PowerPoint, Excel, text… ----------------

@Composable
private fun WebReader(app: PaperLensApp, item: LibraryItem, start: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var doc by remember { mutableStateOf<WebDoc?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var web by remember { mutableStateOf<WebView?>(null) }
    var menu by remember { mutableStateOf(false) }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var hits by remember { mutableStateOf("") }
    var showNotes by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { if (start.isNotEmpty()) snackbar.showSnackbar("This is not a PDF, so it opens for reading only.") }

    LaunchedEffect(item.id) {
        withContext(Dispatchers.IO) {
            try {
                doc = DocReader.open(app.library.file(item), item.format)
            } catch (e: CancellationException) { throw e } catch (e: OutOfMemoryError) {
                error = "This file is too large to show on this phone."
            } catch (e: Exception) {
                error = e.message?.takeIf { e is com.paperlens.scanner.reader.ReadException } ?: "This file is damaged or uses something PaperLens can't read."
            }
        }
        app.library.update(item.id) { it.copy(opened = System.currentTimeMillis()) }
    }
    val save = rememberLauncherForActivityResult(SaveFileContract()) { uri ->
        if (uri != null) scope.launch { runCatching { ShareUtils.saveTo(context, app.library.file(item), uri) }.onSuccess { snackbar.showSnackbar(it) }.onFailure { snackbar.showSnackbar("Couldn't save the file") } }
    }
    fun closeSearch() { searching = false; query = ""; hits = ""; web?.clearMatches() }
    BackHandler(searching) { closeSearch() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { if (searching) SearchField(query, { query = it; web?.findAllAsync(it) }) { web?.findNext(true) } else Title(item, item.format.label) },
                navigationIcon = { IconButton(onClick = { if (searching) closeSearch() else onBack() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    if (searching) {
                        Text(hits, style = MaterialTheme.typography.bodySmall)
                        IconButton(onClick = { web?.findNext(false) }) { Icon(Icons.Filled.KeyboardArrowUp, "Previous match") }
                        IconButton(onClick = { web?.findNext(true) }) { Icon(Icons.Filled.KeyboardArrowDown, "Next match") }
                    } else {
                        IconButton(onClick = { searching = true }) { Icon(Icons.Filled.Search, "Find") }
                        IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem({ Text("Share") }, onClick = { menu = false; share(context, app, item, app.library.file(item)) })
                            DropdownMenuItem({ Text("Save a copy") }, onClick = { menu = false; save.launch(item.fileName) })
                            DropdownMenuItem({ Text("Print or save as PDF") }, enabled = web != null, onClick = {
                                menu = false
                                val v = web; val pm = context.findActivity()?.getSystemService(Context.PRINT_SERVICE) as? PrintManager
                                if (v != null) pm?.print(item.name, v.createPrintDocumentAdapter(item.name), PrintAttributes.Builder().build())
                            })
                            if (!doc?.notes.isNullOrEmpty()) DropdownMenuItem({ Text("What isn't shown") }, onClick = { menu = false; showNotes = true })
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            doc?.notes?.takeIf { it.isNotEmpty() }?.let {
                Surface(onClick = { showNotes = true }, color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
                    Text("Some parts of this file are not shown. Tap for details.", Modifier.padding(horizontal = 16.dp, vertical = 6.dp), style = MaterialTheme.typography.bodySmall)
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                val d = doc
                when {
                    error != null -> Text(error!!, Modifier.padding(24.dp))
                    d == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                    else -> DocWebView(d, item.format == DocFormat.PPTX, onReady = { web = it }, onHits = { hits = it })
                }
            }
        }
    }
    if (showNotes) AlertDialog(
        onDismissRequest = { showNotes = false }, title = { Text("Not shown in this file") },
        text = { Text(doc?.notes.orEmpty().joinToString("\n\n")) }, confirmButton = { TextButton(onClick = { showNotes = false }) { Text("OK") } },
    )
}

private const val HOST = "doc.paperlens.invalid"

/** A closed-off web view: no scripts, no network, no access to files. It only gets what [doc] hands out. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun DocWebView(doc: WebDoc, fitWidth: Boolean, onReady: (WebView) -> Unit, onHits: (String) -> Unit) {
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            WebView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                settings.javaScriptEnabled = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.builtInZoomControls = true
                settings.displayZoomControls = false
                settings.useWideViewPort = true
                settings.loadWithOverviewMode = fitWidth
                setBackgroundColor(android.graphics.Color.WHITE)
                setFindListener { active, count, done -> if (done) onHits(if (count == 0) "0" else "${active + 1}/$count") }
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                        val u = request.url
                        val data = if (u.host != HOST) null else if (u.path == "/index.html") doc.html.toByteArray() else runCatching { doc.resource(u.path.orEmpty().removePrefix("/")) }.getOrNull()
                        val mime = when (u.path.orEmpty().substringAfterLast('.').lowercase()) {
                            "html" -> "text/html"; "svg" -> "image/svg+xml"; "png" -> "image/png"; "gif" -> "image/gif"; "webp" -> "image/webp"; "bmp" -> "image/bmp"; "jpg", "jpeg", "jfif" -> "image/jpeg"
                            else -> null
                        }
                        return if (data == null) WebResourceResponse("text/plain", "utf-8", 404, "Not found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                        else WebResourceResponse(mime, "utf-8", ByteArrayInputStream(data))
                    }
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        val u = request.url
                        if (u.host == HOST) return u.fragment == null
                        // Only a tap opens the browser; a page can't send the user away by itself.
                        if (request.hasGesture() && u.scheme in setOf("http", "https", "mailto")) ShareUtils.openUrl(ctx, u.toString())
                        return true
                    }
                }
                loadUrl("https://$HOST/index.html")
                onReady(this)
            }
        },
        onRelease = { it.destroy() },
    )
}

// ---------------- PDF ----------------

@Composable
private fun RowScope.BarButton(label: String, icon: ImageVector, onClick: () -> Unit) = Column(
    Modifier.weight(1f).clickable(onClick = onClick).padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally,
) {
    Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
    Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1)
}

@Composable
private fun PdfReader(app: PaperLensApp, item: LibraryItem, start: String, onBack: () -> Unit, onOpen: (String) -> Unit, onEdit: (Int) -> Unit, onPages: () -> Unit, onOpenScan: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val view = remember { PdfViewState(item.page) }
    var file by remember(item.id, item.size, item.edited) { mutableStateOf<File?>(null) }
    var pages by remember { mutableStateOf<PdfPages?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var askPassword by remember { mutableStateOf<String?>(null) }
    var openCopy by remember { mutableStateOf<(() -> Unit)?>(null) }
    var menu by remember { mutableStateOf(false) }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val found = remember { mutableStateListOf<Int>() }
    var foundAt by remember { mutableIntStateOf(-1) }
    var searchJob by remember { mutableStateOf<Job?>(null) }
    var searchRunning by remember { mutableStateOf(false) }
    var pageText by remember { mutableStateOf<String?>(null) }
    var goTo by remember { mutableStateOf(false) }
    var askWord by remember { mutableStateOf(false) }
    var confirmRestore by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<Pair<String, Float>?>(null) }
    var work by remember { mutableStateOf<Job?>(null) }
    var wordDone by remember { mutableStateOf<Pair<LibraryItem, WordResult>?>(null) }

    LaunchedEffect(item.id, item.size, item.edited) {
        val f = app.unlocked[item.id]?.takeIf { it.exists() } ?: app.library.file(item)
        try {
            pages = withContext(Dispatchers.IO) { PdfPages(f) }; file = f
        } catch (e: PdfLockedException) { askPassword = "" } catch (e: Exception) { if (e is CancellationException) throw e; error = "This PDF is damaged and can't be opened." }
    }
    DisposableEffect(pages) { val p = pages; onDispose { p?.close() } }
    DisposableEffect(item.id) { onDispose { app.appScope.launch { app.library.update(item.id) { it.copy(page = view.page, opened = System.currentTimeMillis()) } } } }
    val screen = LocalView.current
    DisposableEffect(progress != null) { screen.keepScreenOn = progress != null; onDispose { screen.keepScreenOn = false } }

    val save = rememberLauncherForActivityResult(SaveFileContract()) { uri ->
        if (uri != null) scope.launch { runCatching { ShareUtils.saveTo(context, app.library.file(item), uri) }.onSuccess { snackbar.showSnackbar(it) }.onFailure { snackbar.showSnackbar("Couldn't save the file") } }
    }
    /** Edits of a locked PDF are saved unlocked; the user has to know that first. */
    fun guarded(action: () -> Unit) { if (app.unlocked.containsKey(item.id)) openCopy = action else action() }
    var started by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(file) { if (file != null && !started) { started = true; if (start == "edit") guarded { onEdit(view.page) } else if (start == "word") askWord = true } }
    fun message(e: Throwable) = e.message ?: "Something went wrong."
    fun closeSearch() { searchJob?.cancel(); searching = false; searchRunning = false; query = ""; found.clear(); foundAt = -1 }
    fun search() {
        val f = file ?: return
        if (query.isBlank()) return
        searchJob?.cancel(); found.clear(); foundAt = -1; searchRunning = true
        val from = view.page
        searchJob = scope.launch {
            val job = coroutineContext[Job]!!
            try {
                withContext(Dispatchers.IO) {
                    PdfFiles.load(context, f).use { d -> PdfFiles.search(d, query, { job.isActive }) { hit -> scope.launch { if (job.isActive || job.isCompleted) { found += hit; if (foundAt < 0 && hit >= from) { foundAt = found.lastIndex; view.jump(hit) } } } } }
                }
                if (isActive) {
                    if (found.isEmpty()) snackbar.showSnackbar("Not found. Scanned pages have no text to search; use \"Import as scan\" for those.")
                    else if (foundAt < 0) { foundAt = 0; view.jump(found[0]) }
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { snackbar.showSnackbar("This PDF can't be searched.") } finally { searchRunning = false }
        }
    }
    fun step(d: Int) { if (found.isNotEmpty()) { foundAt = (foundAt + d + found.size) % found.size; view.jump(found[foundAt]) } }

    fun toWord(mode: WordMode) {
        val f = file ?: return
        work = scope.launch {
            progress = "Converting to Word…" to 0f
            try {
                val name = "${safeFileName(item.name)}.docx"
                val out = File(context.cacheDir, "convert/$name")
                val r = PdfToWord(context, app.ocr).convert(f, out, mode, app.settings.current.ocrLanguage) { i, n -> progress = "Converting page ${i + 1} of $n…" to i.toFloat() / n }
                val added = app.library.add(out, name)
                out.delete()
                wordDone = added to r
            } catch (e: CancellationException) { throw e } catch (e: OutOfMemoryError) { snackbar.showSnackbar("There isn't enough memory for this PDF.") } catch (e: Exception) { snackbar.showSnackbar(message(e)) } finally { progress = null }
        }
    }
    fun toScan() {
        val f = file ?: return
        work = scope.launch {
            progress = "Importing pages…" to 0f
            try {
                val doc = PdfImporter.import(app.store, f, item.name) { i, n -> progress = "Importing page ${i + 1} of $n…" to i.toFloat() / n }
                if (app.settings.current.autoOcr) app.runOcr(doc.id)
                progress = null
                onOpenScan(doc.id)
            } catch (e: CancellationException) { throw e } catch (e: Exception) { snackbar.showSnackbar(message(e)) } finally { progress = null }
        }
    }
    BackHandler(searching) { closeSearch() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { if (searching) SearchField(query, { query = it }) { search() } else Title(item, pages?.let { "Page ${view.page + 1} of ${it.count}" }) },
                navigationIcon = { IconButton(onClick = { if (searching) closeSearch() else onBack() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    if (searching) {
                        Text(if (found.isEmpty()) (if (searchRunning) "…" else "") else "${foundAt + 1}/${found.size}${if (searchRunning) "+" else ""}", style = MaterialTheme.typography.bodySmall)
                        IconButton(onClick = { step(-1) }) { Icon(Icons.Filled.KeyboardArrowUp, "Previous page with a match") }
                        IconButton(onClick = { if (found.isEmpty()) search() else step(1) }) { Icon(Icons.Filled.KeyboardArrowDown, "Next page with a match") }
                    } else {
                        IconButton(enabled = pages != null, onClick = { searching = true }) { Icon(Icons.Filled.Search, "Find") }
                        IconButton(enabled = file != null, onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem({ Text("Copy page text") }, onClick = {
                                menu = false
                                scope.launch {
                                    pageText = withContext(Dispatchers.IO) { runCatching { PdfFiles.load(context, file!!).use { PdfFiles.text(it, view.page) } }.getOrDefault("") }
                                }
                            })
                            DropdownMenuItem({ Text("Go to page") }, onClick = { menu = false; goTo = true })
                            HorizontalDivider()
                            DropdownMenuItem({ Text("Save a copy") }, onClick = { menu = false; save.launch(item.fileName) })
                            DropdownMenuItem({ Text("Print") }, onClick = { menu = false; PrintUtils.printPdf(context, file!!, item.name) })
                            DropdownMenuItem({ Text("Import as scan (text recognition, AI)") }, onClick = { menu = false; toScan() })
                            if (item.edited) DropdownMenuItem({ Text("Undo all edits") }, onClick = { menu = false; confirmRestore = true })
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (file != null && !searching) BottomAppBar {
                BarButton("Edit PDF", Icons.Filled.Edit) { guarded { onEdit(view.page) } }
                BarButton("To Word", Icons.Filled.Description) { askWord = true }
                BarButton("Pages", Icons.Filled.SwapVert) { guarded(onPages) }
                BarButton("Share", Icons.Filled.Share) { share(context, app, item, app.library.file(item)) }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            val p = pages
            when {
                error != null -> Text(error!!, Modifier.padding(24.dp))
                p == null -> if (askPassword == null) CircularProgressIndicator(Modifier.align(Alignment.Center)) else Button(onClick = { askPassword = "" }, Modifier.align(Alignment.Center)) { Text("Enter password") }
                else -> PdfView(p, view)
            }
            progress?.let { (text, part) ->
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.4f)) {
                    Box(contentAlignment = Alignment.Center) {
                        Surface(shape = MaterialTheme.shapes.large, modifier = Modifier.padding(32.dp)) {
                            Column(Modifier.padding(24.dp)) {
                                Text(text)
                                LinearProgressIndicator(progress = { part }, modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp))
                                TextButton(onClick = { work?.cancel() }, Modifier.align(Alignment.End)) { Text("Cancel") }
                            }
                        }
                    }
                }
            }
        }
    }
    BackHandler(progress != null) { work?.cancel() }

    if (askPassword != null && askPassword != "closed" && pages == null) {
        TextInputDialog(
            if (askPassword == "wrong") "Wrong password. Try again" else "This PDF is locked", "", "Password", "Open", password = true,
            onConfirm = { pw ->
                scope.launch {
                    try {
                        val out = File(context.cacheDir, "unlocked/${item.id}.pdf")
                        pages = withContext(Dispatchers.IO) { PdfFiles.unlock(context, app.library.file(item), pw, out); PdfPages(out) }
                        app.unlocked[item.id] = out; file = out
                    } catch (e: PdfLockedException) { askPassword = "wrong" } catch (e: Exception) { if (e is CancellationException) throw e; error = "This PDF can't be unlocked." }
                }
            },
            onDismiss = { askPassword = "closed" },
        )
    }
    openCopy?.let { action ->
        ConfirmDialog(
            "Save without the password?", "PaperLens saves the changed PDF without its password, so anyone who gets that file can open it.", "Continue",
            onConfirm = action, onDismiss = { openCopy = null },
        )
    }
    pageText?.let { t ->
        AlertDialog(
            onDismissRequest = { pageText = null }, title = { Text("Text on page ${view.page + 1}") },
            text = { if (t.isBlank()) Text("This page is a picture without text. Use \"Import as scan\" to recognise its text.") else SelectionContainer(Modifier.verticalScroll(rememberScrollState())) { Text(t) } },
            confirmButton = { TextButton(enabled = t.isNotBlank(), onClick = { context.copyToClipboard("Page text", t); pageText = null }) { Text("Copy all") } },
            dismissButton = { TextButton(onClick = { pageText = null }) { Text("Close") } },
        )
    }
    if (goTo) TextInputDialog("Go to page (1–${pages?.count ?: 1})", "", "Page number", "Go", onConfirm = { t -> t.trim().toIntOrNull()?.let { view.jump((it - 1).coerceIn(0, (pages?.count ?: 1) - 1)) } }, onDismiss = { goTo = false })
    if (confirmRestore) ConfirmDialog("Undo all edits?", "The PDF goes back to how it was when you first opened it here.", "Undo all", { scope.launch { app.unlocked.remove(item.id)?.delete(); app.library.restoreOriginal(item.id) } }, { confirmRestore = false })
    if (askWord) {
        var mode by remember { mutableStateOf(WordMode.AUTO) }
        AlertDialog(
            onDismissRequest = { askWord = false }, title = { Text("Convert to Word") },
            text = {
                Column {
                    WordMode.entries.forEach { m ->
                        Row(verticalAlignment = Alignment.Top) {
                            RadioButton(mode == m, { mode = m })
                            Column(Modifier.padding(top = 12.dp)) { Text(m.label); Text(m.hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { askWord = false; toWord(mode) }) { Text("Convert") } },
            dismissButton = { TextButton(onClick = { askWord = false }) { Text("Cancel") } },
        )
    }
    wordDone?.let { (added, r) ->
        AlertDialog(
            onDismissRequest = { wordDone = null }, title = { Text("Word file is ready") },
            text = {
                Text(buildString {
                    append("${r.pages} page${if (r.pages == 1) "" else "s"} converted. The file is in Recent files.")
                    if (r.ocrPages > 0) append("\n\n${r.ocrPages} page${if (r.ocrPages == 1) " was" else "s were"} read with text recognition. Please check names and numbers there.")
                    if (r.banglaLines > 0) append("\n\nBangla text was read with text recognition. Please check it.")
                    if (r.emptyPages > 0) append("\n\n${r.emptyPages} page${if (r.emptyPages == 1) " has" else "s have"} no text and ${if (r.emptyPages == 1) "was" else "were"} added as pictures or left empty.")
                })
            },
            confirmButton = { TextButton(onClick = { wordDone = null; onOpen(added.id) }) { Text("Open") } },
            dismissButton = { TextButton(onClick = { wordDone = null; share(context, app, added, app.library.file(added)) }) { Text("Share") } },
        )
    }
}
