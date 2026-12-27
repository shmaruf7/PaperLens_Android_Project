@file:OptIn(ExperimentalMaterial3Api::class)

package com.paperlens.scanner.ui.assistant

import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.paperlens.scanner.PaperLensApp
import com.paperlens.scanner.ai.ChatTurn
import com.paperlens.scanner.ai.GeminiClient
import com.paperlens.scanner.ai.Prompts
import com.paperlens.scanner.imaging.ImageUtils
import com.paperlens.scanner.util.copyToClipboard
import com.paperlens.scanner.util.toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private data class Message(val fromUser: Boolean, val text: String, val error: Boolean = false)

private val CITATION = Regex("\\[p\\.?\\s?(\\d+)(?:\\s?[-–,]\\s?(\\d+))?]", RegexOption.IGNORE_CASE)

/** Ask questions about a scan (text or voice); answers cite page numbers you can tap. */
@Composable
fun AssistantScreen(
    docId: String,
    onBack: () -> Unit,
    onOpenPage: (Int) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val app = remember { PaperLensApp.from(context) }
    val scope = rememberCoroutineScope()
    val docs by app.store.docs.collectAsState()
    val settings by app.settings.state.collectAsState()
    val ocrProgress by app.ocrProgress.collectAsState()
    val doc = docs.firstOrNull { it.id == docId }
    if (doc == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }

    val messages = remember { mutableStateListOf<Message>() }
    var input by remember { mutableStateOf("") }
    var thinking by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val reading = ocrProgress[docId]

    // Make sure every page has text before the assistant reads the document.
    LaunchedEffect(docId) { if (!doc.ocrComplete) app.runOcr(docId) }
    LaunchedEffect(messages.size, thinking) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1 + if (thinking) 1 else 0)
    }

    fun ask(question: String) {
        if (question.isBlank() || thinking) return
        messages += Message(true, question)
        input = ""
        thinking = true
        scope.launch {
            try {
                val current = app.store.get(docId) ?: return@launch
                val images = if (settings.aiSeesImages) withContext(Dispatchers.IO) {
                    // Page images help with handwriting, tables and stamps (first 10 pages).
                    current.pages.take(10).mapNotNull { p ->
                        ImageUtils.decodeFile(File(app.store.docDir(docId), p.rendered), 1280)?.let { b ->
                            ImageUtils.jpegBytes(b, 70).also { b.recycle() }
                        }
                    }
                } else emptyList()
                val contextTurn = ChatTurn(true, Prompts.documentContext(current.fullText))
                val ack = ChatTurn(false, "I have read the document. What would you like to know?")
                val history = listOf(contextTurn, ack) + messages.filterNot { it.error }.map { ChatTurn(it.fromUser, it.text) }
                val answer = GeminiClient(settings.geminiKey, settings.geminiModel)
                    .generate(Prompts.system(current.name), history, images)
                messages += Message(false, answer)
            } catch (e: Exception) {
                messages += Message(false, "⚠ " + (e.message ?: "Something went wrong"), error = true)
            } finally {
                thinking = false
            }
        }
    }

    val voice = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!spoken.isNullOrBlank()) ask(spoken)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("AI Assistant")
                        Text(doc.name, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    }
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    if (messages.isNotEmpty()) {
                        IconButton(onClick = {
                            context.copyToClipboard("Chat", messages.joinToString("\n\n") { (if (it.fromUser) "You: " else "AI: ") + it.text })
                            context.toast("Chat copied")
                        }) { Icon(Icons.Filled.ContentCopy, "Copy full chat") }
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
            if (settings.geminiKey.isBlank()) {
                Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Filled.AutoAwesome, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
                    Text(
                        "The AI Assistant uses Google Gemini with your own free API key. " +
                            "Get one at aistudio.google.com (API keys), then paste it in Settings.",
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                    Button(onClick = onOpenSettings) { Icon(Icons.Filled.Settings, null); Text("  Open Settings") }
                }
                return@Column
            }
            if (reading != null) {
                Text(
                    "Reading the document's text first (${reading.first}/${reading.second})…",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (messages.isEmpty()) {
                    item {
                        Text(
                            "Ask anything about this scan — “What is the total?”, “When is the deadline?”, “Summarise page 3”. " +
                                "Answers cite the pages they come from; tap a page to jump there.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                items(messages) { m -> Bubble(m, onOpenPage) }
                if (thinking) {
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Text("  Reading your document…", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(
                    "Summary" to Prompts.SUMMARY,
                    "Key points" to Prompts.KEY_POINTS,
                    "Dates & amounts" to Prompts.DATES_AMOUNTS,
                    "Explain simply" to Prompts.EXPLAIN,
                    "বাংলায় অনুবাদ" to Prompts.TO_BANGLA,
                    "To English" to Prompts.TO_ENGLISH,
                ).forEach { (label, prompt) ->
                    SuggestionChip(onClick = { ask(prompt) }, label = { Text(label) }, enabled = !thinking)
                }
            }
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = {
                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, settings.voiceLanguage)
                        putExtra(RecognizerIntent.EXTRA_PROMPT, "Ask about this document")
                    }
                    try { voice.launch(intent) } catch (e: Exception) { context.toast("Voice input isn't available on this phone") }
                }) { Icon(Icons.Filled.Mic, "Ask by voice") }
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = { Text("Ask about this document") },
                    modifier = Modifier.weight(1f),
                    maxLines = 4,
                )
                IconButton(onClick = { ask(input) }, enabled = input.isNotBlank() && !thinking) {
                    Icon(Icons.AutoMirrored.Filled.Send, "Send")
                }
            }
        }
    }
}

@Composable
private fun Bubble(m: Message, onOpenPage: (Int) -> Unit) {
    val bg = when {
        m.error -> MaterialTheme.colorScheme.errorContainer
        m.fromUser -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    val pages = remember(m.text) {
        if (m.fromUser) emptyList()
        else CITATION.findAll(m.text).flatMap { mr ->
            val a = mr.groupValues[1].toIntOrNull()
            val b = mr.groupValues[2].toIntOrNull()
            if (a != null && b != null && b >= a && b - a < 20) (a..b).toList() else listOfNotNull(a)
        }.distinct().sorted().toList()
    }
    Box(Modifier.fillMaxWidth(), contentAlignment = if (m.fromUser) Alignment.CenterEnd else Alignment.CenterStart) {
        Column(
            Modifier
                .widthIn(max = 340.dp)
                .background(bg, RoundedCornerShape(14.dp))
                .padding(12.dp),
        ) {
            SelectionContainer { Text(m.text, style = MaterialTheme.typography.bodyMedium) }
            if (pages.isNotEmpty()) {
                Row(
                    Modifier.horizontalScroll(rememberScrollState()).padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    pages.forEach { p ->
                        AssistChip(onClick = { onOpenPage(p - 1) }, label = { Text("Page $p") })
                    }
                }
            }
        }
    }
}
