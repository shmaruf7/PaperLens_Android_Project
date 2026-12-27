@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.paperlens.scanner.ui.document

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.RotateRight
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.BottomAppBar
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.paperlens.scanner.PaperLensApp
import com.paperlens.scanner.ai.GeminiClient
import com.paperlens.scanner.ai.Prompts
import com.paperlens.scanner.ai.ChatTurn
import com.paperlens.scanner.data.Compression
import com.paperlens.scanner.data.DocType
import com.paperlens.scanner.data.PageFilter
import com.paperlens.scanner.data.PageSize
import com.paperlens.scanner.data.ScanDocument
import com.paperlens.scanner.imaging.ImageUtils
import com.paperlens.scanner.pdf.DocxWriter
import com.paperlens.scanner.pdf.PdfToWord
import com.paperlens.scanner.pdf.WordMode
import com.paperlens.scanner.pdf.PdfOptions
import com.paperlens.scanner.ui.ScanMode
import com.paperlens.scanner.ui.common.BusyOverlay
import com.paperlens.scanner.ui.common.ConfirmDialog
import com.paperlens.scanner.ui.common.PageImage
import com.paperlens.scanner.ui.common.TextInputDialog
import com.paperlens.scanner.ui.noteGlare
import com.paperlens.scanner.ui.rememberDocumentScanner
import com.paperlens.scanner.util.ContactParser
import com.paperlens.scanner.util.GallerySaver
import com.paperlens.scanner.util.PrintUtils
import com.paperlens.scanner.util.QuickAction
import com.paperlens.scanner.util.QuickActions
import com.paperlens.scanner.util.SaveFileContract
import com.paperlens.scanner.util.ShareUtils
import com.paperlens.scanner.util.safeFileName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private enum class ExportKind { PDF, WORD, TEXT }
private enum class ExportTarget { SHARE, SAVE, PRINT }

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DocumentScreen(
    docId: String,
    startPage: Int,
    onBack: () -> Unit,
    onEditPage: (Int) -> Unit,
    onCropPage: (Int) -> Unit,
    onEditText: (Int) -> Unit,
    onOrganize: () -> Unit,
    onAssistant: () -> Unit,
) {
    val context = LocalContext.current
    val app = remember { PaperLensApp.from(context) }
    val scope = rememberCoroutineScope()
    val docs by app.store.docs.collectAsState()
    val doc = docs.firstOrNull { it.id == docId }
    val ocrProgress by app.ocrProgress.collectAsState()
    val settings by app.settings.state.collectAsState()
    val snackbar = remember { SnackbarHostState() }

    if (doc == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }

    val pageCount = doc.pages.size
    val pager = rememberPagerState(initialPage = startPage.coerceIn(0, (pageCount - 1).coerceAtLeast(0))) { pageCount }
    val stripState = rememberLazyListState()
    LaunchedEffect(pager.currentPage) { if (pageCount > 0) stripState.animateScrollToItem(pager.currentPage) }

    var busy by remember { mutableStateOf<String?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var confirmDeleteDoc by remember { mutableStateOf(false) }
    var confirmDeletePage by remember { mutableStateOf(false) }
    var exportDialog by remember { mutableStateOf<Pair<ExportKind, ExportTarget>?>(null) }
    var pendingSave by rememberSaveable { mutableStateOf<String?>(null) }
    var showContact by remember { mutableStateOf(false) }

    fun msg(text: String) { scope.launch { snackbar.showSnackbar(text) } }
    val exportsDir = File(context.cacheDir, "exports")
    val dir = app.store.docDir(doc.id)

    // "Save to phone" uses the system Save dialog (no storage permission needed).
    val saveLauncher = rememberLauncherForActivityResult(SaveFileContract()) { uri ->
        val file = pendingSave?.let(::File)
        pendingSave = null
        if (uri != null && file != null) scope.launch {
            msg(try { ShareUtils.saveTo(context, file, uri) } catch (e: java.io.IOException) { "Couldn't save the file: ${e.message}" })
        }
    }

    // Add more pages to this document with the scanner
    val addScanner = rememberDocumentScanner(
        onPages = { uris ->
            scope.launch {
                busy = "Adding pages…"
                try {
                    val bitmaps = app.store.decodeUris(uris)
                    context.noteGlare(bitmaps, firstPage = pageCount + 1)
                    app.store.addPages(doc.id, bitmaps, if (doc.type == DocType.WHITEBOARD) PageFilter.WHITEBOARD else PageFilter.AUTO_COLOR)
                    if (settings.autoOcr) app.runOcr(doc.id)
                } finally { busy = null }
            }
        },
        onError = { msg(it) },
    )

    val galleryPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) msg("Storage permission is needed on this Android version")
    }

    // The pages still are those of an imported PDF, so its own text gives a far better Word file than text recognition.
    val fromPdf = remember(doc) { doc.pages.isNotEmpty() && doc.pages.all { it.source >= 0 && !it.textEdited } && app.store.sourceFile(doc.id).exists() }

    suspend fun buildFile(kind: ExportKind, options: PdfOptions, includeImages: Boolean): File {
        val base = safeFileName(doc.name)
        return when (kind) {
            ExportKind.PDF -> app.pdf.export(doc, dir, File(exportsDir, "$base.pdf"), options)
            ExportKind.WORD -> File(exportsDir, "$base.docx").also { out ->
                if (fromPdf && !includeImages) PdfToWord(context, app.ocr).convert(app.store.sourceFile(doc.id), out, WordMode.AUTO, settings.ocrLanguage, doc.pages.map { it.source }) { i, n -> busy = "Converting page ${i + 1} of $n…" }
                else DocxWriter.write(doc, dir, out, includeImages)
            }
            ExportKind.TEXT -> DocxWriter.writeText(doc, File(exportsDir, "$base.txt"))
        }
    }

    fun runExport(kind: ExportKind, target: ExportTarget, options: PdfOptions, includeImages: Boolean) {
        scope.launch {
            busy = when (kind) { ExportKind.PDF -> "Creating PDF…"; ExportKind.WORD -> "Creating Word file…"; ExportKind.TEXT -> "Creating text file…" }
            try {
                val file = buildFile(kind, options, includeImages)
                val mime = when (kind) {
                    ExportKind.PDF -> "application/pdf"
                    ExportKind.WORD -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                    ExportKind.TEXT -> "text/plain"
                }
                when (target) {
                    ExportTarget.SHARE -> ShareUtils.shareFiles(context, listOf(file), mime, "Share ${file.name}")
                    ExportTarget.SAVE -> { pendingSave = file.path; saveLauncher.launch(file.name) }
                    ExportTarget.PRINT -> PrintUtils.printPdf(context, file, doc.name)
                }
            } catch (e: Exception) {
                msg("Export failed: ${e.message}")
            } finally { busy = null }
        }
    }

    fun needsOcrFirst(): Boolean {
        if (doc.ocrComplete) return false
        app.runOcr(doc.id)
        msg("Reading the text first… try again in a moment.")
        return true
    }

    val currentPage = doc.pages.getOrNull(pager.currentPage)
    val actions = remember(currentPage?.text) { currentPage?.let { QuickActions.detect(it.text) } ?: emptyList() }
    val progress = ocrProgress[doc.id]

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        doc.name, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clickable { renaming = true },
                    )
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    IconButton(onClick = onAssistant) { Icon(Icons.Filled.AutoAwesome, "AI Assistant", tint = MaterialTheme.colorScheme.primary) }
                    IconButton(onClick = {
                        runExport(ExportKind.PDF, ExportTarget.SHARE, PdfOptions(settings.pageSize, settings.compression), false)
                    }) { Icon(Icons.Filled.Share, "Share PDF") }
                    Box {
                        IconButton(onClick = { menuOpen = true }) { Icon(Icons.Filled.MoreVert, "More") }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            val close = { menuOpen = false }
                            MenuEntry(close, "Rename") { renaming = true }
                            MenuEntry(close, "Save PDF to phone…") { exportDialog = ExportKind.PDF to ExportTarget.SAVE }
                            MenuEntry(close, "Share PDF with options…") { exportDialog = ExportKind.PDF to ExportTarget.SHARE }
                            MenuEntry(close, "Password-protect PDF…") { exportDialog = ExportKind.PDF to ExportTarget.SAVE }
                            MenuEntry(close, "Compress PDF…") { exportDialog = ExportKind.PDF to ExportTarget.SHARE }
                            MenuEntry(close, "Export to Word (.docx)") { if (fromPdf || !needsOcrFirst()) exportDialog = ExportKind.WORD to ExportTarget.SAVE }
                            MenuEntry(close, "Export text (.txt)") { if (!needsOcrFirst()) runExport(ExportKind.TEXT, ExportTarget.SHARE, PdfOptions(settings.pageSize, settings.compression), false) }
                            MenuEntry(close, "Save pages to Gallery (JPEG)") {
                                if (GallerySaver.needsPermission &&
                                    ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
                                ) {
                                    galleryPermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                                } else scope.launch {
                                    busy = "Saving to Gallery…"
                                    var n = 0
                                    doc.pages.forEachIndexed { i, p ->
                                        val f = File(dir, p.rendered)
                                        if (GallerySaver.saveJpeg(context, { f.inputStream() }, settings.galleryAlbum, safeFileName(doc.name) + "_${i + 1}")) n++
                                    }
                                    busy = null
                                    msg("Saved $n page${if (n == 1) "" else "s"} to Gallery")
                                }
                            }
                            MenuEntry(close, "Print") { runExport(ExportKind.PDF, ExportTarget.PRINT, PdfOptions(settings.pageSize, Compression.NONE), false) }
                            MenuEntry(close, "Read text again (OCR)") { app.runOcr(doc.id, force = true); msg("Reading text with ${settings.ocrLanguage.label}…") }
                            MenuEntry(close, "Smart rename with AI") {
                                if (!needsOcrFirst()) scope.launch {
                                    busy = "Thinking of a name…"
                                    try {
                                        val client = GeminiClient(settings.geminiKey, settings.geminiModel)
                                        val name = client.generate(
                                            Prompts.system(doc.name),
                                            listOf(ChatTurn(true, Prompts.documentContext(doc.fullText, 8000) + "\n\n" + Prompts.NAME)),
                                        ).lines().first().trim().trim('"', '\'', '.')
                                        app.store.rename(doc.id, name)
                                        msg("Renamed to \"$name\"")
                                    } catch (e: Exception) {
                                        msg(e.message ?: "AI rename failed")
                                    } finally { busy = null }
                                }
                            }
                            HorizontalDivider()
                            MenuEntry(close, "Delete document") { confirmDeleteDoc = true }
                        }
                    }
                },
            )
        },
        bottomBar = {
            BottomAppBar {
                ToolButton("Edit", Icons.Filled.Tune) { onEditPage(pager.currentPage) }
                ToolButton("Crop", Icons.Filled.Crop) { onCropPage(pager.currentPage) }
                ToolButton("Rotate", Icons.Filled.RotateRight) {
                    scope.launch {
                        val p = doc.pages.getOrNull(pager.currentPage) ?: return@launch
                        busy = "Rotating…"
                        val base = withContext(Dispatchers.IO) { ImageUtils.decodeFile(File(dir, p.base)) }
                        if (base != null) {
                            val rotated = withContext(Dispatchers.Default) { ImageUtils.rotate(base, 90f) }
                            base.recycle()
                            app.store.replaceBase(doc.id, pager.currentPage, rotated)
                        }
                        busy = null
                    }
                }
                ToolButton("Text", Icons.Filled.TextFields) { onEditText(pager.currentPage) }
                ToolButton("Pages", Icons.Filled.SwapVert) { onOrganize() }
                ToolButton("Add", Icons.Filled.Add) { addScanner(ScanMode.DOCUMENT.pageLimit, true) }
                ToolButton("Delete", Icons.Filled.Delete) { confirmDeletePage = true }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            Column(Modifier.fillMaxSize()) {
                if (progress != null) {
                    LinearProgressIndicator(
                        progress = { progress.first.toFloat() / progress.second.coerceAtLeast(1) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "Reading text (${settings.ocrLanguage.label}) ${progress.first}/${progress.second}",
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                    )
                }
                HorizontalPager(
                    state = pager,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    pageSpacing = 12.dp,
                ) { index ->
                    val p = doc.pages[index]
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        PageImage(File(dir, p.rendered), Modifier.fillMaxSize(), maxSide = 2000)
                    }
                }
                Text(
                    if (pageCount > 0) "Page ${pager.currentPage + 1} of $pageCount" else "No pages",
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
                if (doc.type == DocType.BUSINESS_CARD || actions.isNotEmpty()) {
                    FlowRow(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (doc.type == DocType.BUSINESS_CARD) {
                            AssistChip(
                                onClick = { if (!needsOcrFirst()) showContact = true },
                                label = { Text("Add to contacts") },
                                leadingIcon = { Icon(Icons.Filled.PersonAdd, null, Modifier.size(18.dp)) },
                            )
                        }
                        actions.take(6).forEach { a ->
                            AssistChip(
                                onClick = { ShareUtils.safeStart(context, QuickActions.intentFor(a)) },
                                label = { Text(a.value, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                leadingIcon = {
                                    Icon(
                                        when (a.kind) {
                                            QuickAction.Kind.PHONE -> Icons.Filled.Phone
                                            QuickAction.Kind.EMAIL -> Icons.Filled.Email
                                            QuickAction.Kind.LINK -> Icons.Filled.Link
                                        }, null, Modifier.size(18.dp),
                                    )
                                },
                            )
                        }
                    }
                }
                LazyRow(
                    state = stripState,
                    contentPadding = PaddingValues(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    itemsIndexed(doc.pages, key = { _, p -> p.id }) { i, p ->
                        val isCurrent = i == pager.currentPage
                        PageImage(
                            File(dir, p.rendered),
                            Modifier
                                .size(width = 48.dp, height = 64.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .border(
                                    BorderStroke(if (isCurrent) 2.dp else 1.dp, if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline),
                                    RoundedCornerShape(4.dp),
                                )
                                .clickable { scope.launch { pager.animateScrollToPage(i) } },
                            maxSide = 200,
                            contentScale = ContentScale.Crop,
                        )
                    }
                }
            }
            busy?.let { BusyOverlay(it) }
        }
    }

    if (renaming) {
        TextInputDialog("Rename", doc.name, "File name", onConfirm = { scope.launch { app.store.rename(doc.id, it) } }, onDismiss = { renaming = false })
    }
    if (confirmDeleteDoc) {
        ConfirmDialog(
            "Delete this scan?", "\"${doc.name}\" and all its pages will be removed from this app permanently.", "Delete",
            onConfirm = { scope.launch { app.store.delete(doc.id); onBack() } },
            onDismiss = { confirmDeleteDoc = false },
        )
    }
    if (confirmDeletePage) {
        ConfirmDialog(
            "Delete page ${pager.currentPage + 1}?", "This page will be removed permanently.", "Delete",
            onConfirm = {
                val index = pager.currentPage
                scope.launch {
                    if (doc.pages.size <= 1) { app.store.delete(doc.id); onBack() }
                    else app.store.deletePage(doc.id, index)
                }
            },
            onDismiss = { confirmDeletePage = false },
        )
    }
    exportDialog?.let { (kind, target) ->
        ExportDialog(
            kind = kind,
            fromPdf = fromPdf,
            defaults = PdfOptions(settings.pageSize, settings.compression),
            onDismiss = { exportDialog = null },
            onExport = { options, images, chosenTarget ->
                exportDialog = null
                runExport(kind, chosenTarget ?: target, options, images)
            },
        )
    }
    if (showContact) {
        val info = remember(doc.fullText) { ContactParser.parse(doc.pages.firstOrNull()?.text ?: "") }
        ContactDialog(info = info, onDismiss = { showContact = false }, onSave = { edited ->
            ShareUtils.safeStart(context, ContactParser.insertIntent(edited))
        })
    }
}

@Composable
private fun MenuEntry(close: () -> Unit, label: String, action: () -> Unit) {
    DropdownMenuItem(text = { Text(label) }, onClick = { close(); action() })
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.ToolButton(label: String, icon: ImageVector, onClick: () -> Unit) {
    Column(
        Modifier.weight(1f).clickable(onClick = onClick).padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, label)
        Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
    }
}

@Composable
private fun ExportDialog(
    kind: ExportKind,
    fromPdf: Boolean,
    defaults: PdfOptions,
    onDismiss: () -> Unit,
    onExport: (PdfOptions, Boolean, ExportTarget?) -> Unit,
) {
    var pageSize by remember { mutableStateOf(defaults.pageSize) }
    var compression by remember { mutableStateOf(defaults.compression) }
    var searchable by remember { mutableStateOf(true) }
    var usePassword by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var includeImages by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (kind == ExportKind.WORD) "Export to Word" else "PDF options") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (kind == ExportKind.PDF) {
                    Text("Page size", style = MaterialTheme.typography.labelLarge)
                    PageSize.entries.forEach { s ->
                        Row(Modifier.fillMaxWidth().clickable { pageSize = s }, verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = pageSize == s, onClick = { pageSize = s }); Text(s.label)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("Compression", style = MaterialTheme.typography.labelLarge)
                    Compression.entries.forEach { c ->
                        Row(Modifier.fillMaxWidth().clickable { compression = c }, verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = compression == c, onClick = { compression = c }); Text(c.label)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Searchable text (OCR)", Modifier.weight(1f)); Switch(searchable, { searchable = it })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Password-protect (AES)", Modifier.weight(1f)); Switch(usePassword, { usePassword = it })
                    }
                    if (usePassword) {
                        OutlinedTextField(
                            value = password, onValueChange = { password = it },
                            label = { Text("Password to open") }, singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            "Keep this password safe — the PDF can't be opened without it.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                } else {
                    Text(if (fromPdf && !includeImages) "Makes an editable Word file with the PDF's own text, tables and pictures." else "Each page's recognised text becomes editable text in Word.")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Also add a photo of every page", Modifier.weight(1f)); Switch(includeImages, { includeImages = it })
                    }
                }
            }
        },
        confirmButton = {
            Row {
                TextButton(
                    enabled = !usePassword || password.length >= 4,
                    onClick = {
                        onExport(PdfOptions(pageSize, compression, searchable, password.takeIf { usePassword }), includeImages, ExportTarget.SHARE)
                    },
                ) { Text("Share") }
                TextButton(
                    enabled = !usePassword || password.length >= 4,
                    onClick = {
                        onExport(PdfOptions(pageSize, compression, searchable, password.takeIf { usePassword }), includeImages, ExportTarget.SAVE)
                    },
                ) { Text("Save") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ContactDialog(
    info: com.paperlens.scanner.util.ContactInfo,
    onDismiss: () -> Unit,
    onSave: (com.paperlens.scanner.util.ContactInfo) -> Unit,
) {
    var name by remember { mutableStateOf(info.name) }
    var company by remember { mutableStateOf(info.company) }
    var title by remember { mutableStateOf(info.jobTitle) }
    var phones by remember { mutableStateOf(info.phones.joinToString(", ")) }
    var emails by remember { mutableStateOf(info.emails.joinToString(", ")) }
    var website by remember { mutableStateOf(info.website) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add to contacts") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
                OutlinedTextField(title, { title = it }, label = { Text("Job title") }, singleLine = true)
                OutlinedTextField(company, { company = it }, label = { Text("Company") }, singleLine = true)
                OutlinedTextField(phones, { phones = it }, label = { Text("Phone(s)") }, singleLine = true)
                OutlinedTextField(emails, { emails = it }, label = { Text("Email(s)") }, singleLine = true)
                OutlinedTextField(website, { website = it }, label = { Text("Website") }, singleLine = true)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onSave(
                    com.paperlens.scanner.util.ContactInfo(
                        name, company, title,
                        phones.split(",").map { it.trim() }.filter { it.isNotEmpty() },
                        emails.split(",").map { it.trim() }.filter { it.isNotEmpty() },
                        website,
                    )
                )
                onDismiss()
            }) { Text("Open in Contacts") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Suppress("unused")
private fun ScanDocument.isEmptyText() = pages.all { it.text.isBlank() }
