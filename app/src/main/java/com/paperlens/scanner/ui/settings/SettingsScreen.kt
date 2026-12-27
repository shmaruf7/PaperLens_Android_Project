@file:OptIn(ExperimentalMaterial3Api::class)

package com.paperlens.scanner.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.paperlens.scanner.PaperLensApp
import com.paperlens.scanner.ai.ChatTurn
import com.paperlens.scanner.ai.GeminiClient
import com.paperlens.scanner.data.Compression
import com.paperlens.scanner.data.OcrLanguage
import com.paperlens.scanner.data.PageSize
import com.paperlens.scanner.util.ShareUtils
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val app = remember { PaperLensApp.from(context) }
    val scope = rememberCoroutineScope()
    val s by app.settings.state.collectAsState()

    var key by remember(s.geminiKey) { mutableStateOf(s.geminiKey) }
    var showKey by remember { mutableStateOf(false) }
    var model by remember(s.geminiModel) { mutableStateOf(s.geminiModel) }
    var album by remember(s.galleryAlbum) { mutableStateOf(s.galleryAlbum) }
    var status by remember { mutableStateOf<String?>(null) }
    var models by remember { mutableStateOf<List<String>?>(null) }

    val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName }

    fun saveAi() = app.settings.update { it.copy(geminiKey = key, geminiModel = model) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = { saveAi(); app.settings.update { it.copy(galleryAlbum = album) }; onBack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BackupSection()

            HorizontalDivider()
            Text("AI Assistant (Google Gemini)", style = MaterialTheme.typography.titleMedium)
            Text(
                "Free: create an API key in Google AI Studio and paste it here. The key stays on this phone, and in your Drive backup if you use it. It is sent only to Google with your questions.",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(onClick = { ShareUtils.openUrl(context, "https://aistudio.google.com/app/apikey") }) {
                Text("Get a free API key")
            }
            OutlinedTextField(
                value = key,
                onValueChange = { key = it.trim() },
                label = { Text("Gemini API key") },
                singleLine = true,
                visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { showKey = !showKey }) {
                        Icon(if (showKey) Icons.Filled.VisibilityOff else Icons.Filled.Visibility, "Show key")
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = model,
                onValueChange = { model = it.trim() },
                label = { Text("Model") },
                supportingText = { Text("gemini-flash-latest always points to Google's current Flash model.") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    saveAi()
                    status = "Testing…"
                    scope.launch {
                        status = try {
                            val reply = GeminiClient(key, model).generate("Reply with the single word OK.", listOf(ChatTurn(true, "Test")))
                            "Working ✓ (model replied: ${reply.take(20)})"
                        } catch (e: Exception) {
                            "Not working: ${e.message}"
                        }
                    }
                }) { Text("Save & test") }
                OutlinedButton(onClick = {
                    scope.launch {
                        try { models = GeminiClient(key, model).listModels() } catch (e: Exception) { status = e.message }
                    }
                }) { Text("Choose model") }
            }
            status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Let the AI see page images")
                    Text("Better for handwriting, tables and stamps. Uses more of the free quota.", style = MaterialTheme.typography.bodySmall)
                }
                Switch(s.aiSeesImages, { v -> app.settings.update { it.copy(aiSeesImages = v) } })
            }
            Text("Voice questions language", style = MaterialTheme.typography.labelLarge)
            listOf("en-US" to "English", "bn-BD" to "বাংলা (Bangla)").forEach { (code, label) ->
                Choice(label, s.voiceLanguage == code) { app.settings.update { it.copy(voiceLanguage = code) } }
            }

            HorizontalDivider()
            Text("Text recognition (OCR)", style = MaterialTheme.typography.titleMedium)
            Text("Runs on your phone, no page limit.", style = MaterialTheme.typography.bodySmall)
            OcrLanguage.entries.forEach { lang ->
                Choice(lang.label, s.ocrLanguage == lang) { app.settings.update { it.copy(ocrLanguage = lang) } }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Read text automatically after scanning", Modifier.weight(1f))
                Switch(s.autoOcr, { v -> app.settings.update { it.copy(autoOcr = v) } })
            }

            HorizontalDivider()
            Text("PDF defaults", style = MaterialTheme.typography.titleMedium)
            Text("Page size", style = MaterialTheme.typography.labelLarge)
            PageSize.entries.forEach { p -> Choice(p.label, s.pageSize == p) { app.settings.update { it.copy(pageSize = p) } } }
            Text("Compression", style = MaterialTheme.typography.labelLarge)
            Compression.entries.forEach { c -> Choice(c.label, s.compression == c) { app.settings.update { it.copy(compression = c) } } }

            HorizontalDivider()
            Text("Smart Camera", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = album,
                onValueChange = { album = it },
                label = { Text("Gallery album name") },
                supportingText = { Text("Photos are saved in Pictures/$album") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            HorizontalDivider()
            Text("Appearance", style = MaterialTheme.typography.titleMedium)
            Choice("Follow system", s.darkTheme == null) { app.settings.update { it.copy(darkTheme = null) } }
            Choice("Light", s.darkTheme == false) { app.settings.update { it.copy(darkTheme = false) } }
            Choice("Dark", s.darkTheme == true) { app.settings.update { it.copy(darkTheme = true) } }

            HorizontalDivider()
            Text(
                "PaperLens $version — personal, free, no ads. Scanning uses Google's on-device document scanner; " +
                    "OCR uses ML Kit and Tesseract; PDFs are built with PdfBox-Android.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }

    models?.let { list ->
        AlertDialog(
            onDismissRequest = { models = null },
            title = { Text("Models your key can use") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (list.isEmpty()) Text("No text models found for this key.")
                    list.forEach { m ->
                        Text(
                            m,
                            Modifier.fillMaxWidth().clickable { model = m; saveAi(); models = null }.padding(vertical = 10.dp),
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { models = null }) { Text("Close") } },
        )
    }
}

@Composable
private fun Choice(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = onClick)
        Text(label)
    }
}
