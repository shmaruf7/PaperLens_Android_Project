@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.paperlens.scanner.ui.ocr

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.NoteAdd
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.paperlens.scanner.PaperLensApp
import com.paperlens.scanner.ai.ChatTurn
import com.paperlens.scanner.ai.GeminiClient
import com.paperlens.scanner.ai.Prompts
import com.paperlens.scanner.imaging.ImageUtils
import com.paperlens.scanner.ui.common.BusyOverlay
import com.paperlens.scanner.ui.common.ConfirmDialog
import com.paperlens.scanner.util.QuickActions
import com.paperlens.scanner.util.ShareUtils
import com.paperlens.scanner.util.copyToClipboard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The recognised text of one page: read it, copy it, fix mistakes, or turn it into a clean typed page
 * (the free equivalent of "Edit text in scanned documents").
 */
@Composable
fun TextEditScreen(docId: String, index: Int, onBack: () -> Unit) {
    val context = LocalContext.current
    val app = remember { PaperLensApp.from(context) }
    val scope = rememberCoroutineScope()
    val docs by app.store.docs.collectAsState()
    val settings by app.settings.state.collectAsState()
    val page = docs.firstOrNull { it.id == docId }?.pages?.getOrNull(index)
    val snackbar = remember { SnackbarHostState() }
    if (page == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    var text by remember(page.id, page.ocrDone) { mutableStateOf(page.text) }
    var busy by remember { mutableStateOf<String?>(null) }
    fun msg(m: String) { scope.launch { snackbar.showSnackbar(m) } }

    fun recognise() = scope.launch {
        busy = "Reading text (${settings.ocrLanguage.label})…"
        try {
            val r = app.ocr.recognize(app.store.pageFile(docId, page.rendered), settings.ocrLanguage)
            app.store.setPageText(docId, index, r.text, r.words, edited = false)
            text = r.text
            if (r.text.isBlank()) msg("No text found on this page")
        } catch (e: Exception) {
            msg("Text recognition failed: ${e.message}")
        } finally { busy = null }
    }

    var askAi by remember { mutableStateOf(false) }
    fun readWithAi() = scope.launch {
        busy = "AI is reading the page…"
        try {
            val jpeg = withContext(Dispatchers.IO) {
                // The untouched colours: a filter could hide faint writing.
                val bmp = ImageUtils.decodeFile(app.store.pageFile(docId, page.base), 2200) ?: error("the page image is missing")
                ImageUtils.jpegBytes(bmp, 88).also { bmp.recycle() }
            }
            text = GeminiClient(settings.geminiKey, settings.geminiModel)
                .generate(Prompts.READ_PAGE, listOf(ChatTurn(true, "Transcribe this page.")), listOf(jpeg), temperature = 0.0)
            msg("Compare names and numbers with the page, then tap ✓ to save. [unclear] marks what couldn't be read.")
        } catch (e: Exception) {
            msg(e.message ?: "The AI couldn't read this page")
        } finally { busy = null }
    }
    if (askAi) ConfirmDialog(
        "Read this page with AI?",
        "The picture of this page is sent to Google Gemini with your own API key. AI is better at handwriting, creases and faint print, but it can make mistakes. It replaces the text below only after you save.",
        "Send and read",
        onConfirm = { askAi = false; readWithAi() }, onDismiss = { askAi = false },
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Text · page ${index + 1}") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    IconButton(onClick = { context.copyToClipboard("Scan text", text); msg("Copied") }) { Icon(Icons.Filled.ContentCopy, "Copy") }
                    IconButton(onClick = { ShareUtils.shareText(context, text) }) { Icon(Icons.Filled.Share, "Share") }
                    IconButton(onClick = {
                        scope.launch {
                            app.store.setPageText(docId, index, text, null, edited = text != page.text || page.textEdited)
                            msg("Saved")
                        }
                    }) { Icon(Icons.Filled.Check, "Save") }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                if (!page.ocrDone && text.isBlank()) {
                    Text("The text on this page hasn't been read yet.", style = MaterialTheme.typography.bodyLarge)
                    Button(onClick = { recognise() }, modifier = Modifier.padding(vertical = 8.dp)) { Text("Read text now") }
                }
                val actions = remember(text) { QuickActions.detect(text) }
                if (actions.isNotEmpty()) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        actions.forEach { a ->
                            AssistChip(onClick = { ShareUtils.safeStart(context, QuickActions.intentFor(a)) }, label = { Text(a.value) })
                        }
                    }
                }
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(vertical = 8.dp),
                    label = { Text("Recognised text — tap to correct") },
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AssistChip(
                        onClick = { if (settings.geminiKey.isBlank()) msg("Add your free Gemini API key in Settings first") else askAi = true },
                        label = { Text("Read with AI") },
                        leadingIcon = { Icon(Icons.Filled.AutoAwesome, null) },
                    )
                    AssistChip(
                        onClick = { recognise() },
                        label = { Text("Read again") },
                        leadingIcon = { Icon(Icons.Filled.Refresh, null) },
                    )
                    AssistChip(
                        onClick = {
                            scope.launch {
                                busy = "Creating clean page…"
                                val bmp = withContext(Dispatchers.Default) { ImageUtils.renderTextPage(text) }
                                app.store.addPages(docId, listOf(bmp), atIndex = index + 1)
                                val newDoc = app.store.get(docId)
                                newDoc?.let { app.store.setPageText(docId, index + 1, text, emptyList(), edited = true) }
                                busy = null
                                msg("Added a clean typed copy as page ${index + 2}")
                            }
                        },
                        label = { Text("Make clean typed page") },
                        leadingIcon = { Icon(Icons.Filled.NoteAdd, null) },
                        enabled = text.isNotBlank(),
                    )
                }
            }
            busy?.let { BusyOverlay(it) }
        }
    }
}
