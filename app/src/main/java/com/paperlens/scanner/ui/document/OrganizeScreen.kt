@file:OptIn(ExperimentalMaterial3Api::class)

package com.paperlens.scanner.ui.document

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.RotateLeft
import androidx.compose.material.icons.filled.VerticalSplit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.paperlens.scanner.PaperLensApp
import com.paperlens.scanner.imaging.ImageUtils
import com.paperlens.scanner.ui.common.BusyOverlay
import com.paperlens.scanner.ui.common.PageImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Reorder, rotate, duplicate, split and delete pages. */
@Composable
fun OrganizeScreen(docId: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val app = remember { PaperLensApp.from(context) }
    val scope = rememberCoroutineScope()
    val docs by app.store.docs.collectAsState()
    val doc = docs.firstOrNull { it.id == docId }
    var busy by remember { mutableStateOf<String?>(null) }
    var splitIndex by remember { mutableStateOf<Int?>(null) }

    if (doc == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val dir = app.store.docDir(doc.id)

    fun rotate(index: Int) = scope.launch {
        val p = doc.pages.getOrNull(index) ?: return@launch
        busy = "Rotating…"
        val rotated = withContext(Dispatchers.Default) {
            ImageUtils.decodeFile(File(dir, p.base))?.let { b -> ImageUtils.rotate(b, -90f).also { b.recycle() } }
        }
        if (rotated != null) app.store.replaceBase(doc.id, index, rotated)
        busy = null
    }

    fun duplicate(index: Int) = scope.launch {
        val p = doc.pages.getOrNull(index) ?: return@launch
        busy = "Copying…"
        val bmp = withContext(Dispatchers.IO) { ImageUtils.decodeFile(File(dir, p.base)) }
        if (bmp != null) app.store.addPages(doc.id, listOf(bmp), p.filter, atIndex = index + 1)
        busy = null
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Organize pages") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            LazyColumn(contentPadding = PaddingValues(12.dp)) {
                itemsIndexed(doc.pages, key = { _, p -> p.id }) { i, p ->
                    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            PageImage(
                                File(dir, p.rendered),
                                Modifier.size(width = 60.dp, height = 80.dp).clip(RoundedCornerShape(4.dp)),
                                maxSide = 300,
                                contentScale = ContentScale.Crop,
                            )
                            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                Text("Page ${i + 1}", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    if (p.ocrDone) "${p.text.length} characters of text" else "Text not read yet",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(onClick = { scope.launch { app.store.movePage(doc.id, i, i - 1) } }, enabled = i > 0) {
                                Icon(Icons.Filled.ArrowUpward, "Move up")
                            }
                            IconButton(onClick = { scope.launch { app.store.movePage(doc.id, i, i + 1) } }, enabled = i < doc.pages.lastIndex) {
                                Icon(Icons.Filled.ArrowDownward, "Move down")
                            }
                        }
                        Row(Modifier.padding(start = 8.dp, end = 8.dp, bottom = 4.dp)) {
                            IconButton(onClick = { rotate(i) }) { Icon(Icons.Filled.RotateLeft, "Rotate") }
                            IconButton(onClick = { duplicate(i) }) { Icon(Icons.Filled.ContentCopy, "Duplicate") }
                            IconButton(onClick = { splitIndex = i }) { Icon(Icons.Filled.VerticalSplit, "Split book spread") }
                            IconButton(
                                onClick = {
                                    scope.launch {
                                        if (doc.pages.size <= 1) { app.store.delete(doc.id); onBack() }
                                        else app.store.deletePage(doc.id, i)
                                    }
                                },
                            ) { Icon(Icons.Filled.Delete, "Delete page", tint = Color(0xFFC62828)) }
                        }
                    }
                }
            }
            busy?.let { BusyOverlay(it) }
        }
    }

    splitIndex?.let { index ->
        var fraction by remember(index) { mutableFloatStateOf(0.5f) }
        AlertDialog(
            onDismissRequest = { splitIndex = null },
            title = { Text("Split into two pages") },
            text = {
                Column {
                    Text("Move the slider to where the book's spine is.")
                    Slider(value = fraction, onValueChange = { fraction = it }, valueRange = 0.2f..0.8f)
                    Text("${(fraction * 100).toInt()}% from the left", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    splitIndex = null
                    scope.launch { busy = "Splitting…"; app.store.splitPage(doc.id, index, fraction); busy = null }
                }) { Text("Split") }
            },
            dismissButton = { TextButton(onClick = { splitIndex = null }) { Text("Cancel") } },
        )
    }
}
