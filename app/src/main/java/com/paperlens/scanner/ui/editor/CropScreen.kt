@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.paperlens.scanner.ui.editor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.paperlens.scanner.PaperLensApp
import com.paperlens.scanner.imaging.ImageUtils
import com.paperlens.scanner.imaging.PageTools
import com.paperlens.scanner.ui.common.BusyOverlay
import com.paperlens.scanner.util.toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Crop with four draggable corners that start on the page's own edges when they can be found. The page is
 * flattened, so the result has exactly the borders you set. "Bent paper" adds a handle on every side for
 * curved edges and also levels the lines of writing.
 */
@Composable
fun CropScreen(docId: String, index: Int, onBack: () -> Unit) {
    val context = LocalContext.current
    val app = remember { PaperLensApp.from(context) }
    val scope = rememberCoroutineScope()
    val page = app.store.get(docId)?.pages?.getOrNull(index)
    if (page == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val dir = app.store.docDir(docId)
    var image by remember { mutableStateOf<ImageBitmap?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    val outline = remember { OutlineState(OutlineState.inset(0.03f)) }

    LaunchedEffect(page.base) {
        val bmp = withContext(Dispatchers.IO) { ImageUtils.decodeFile(File(dir, page.base), 1600) } ?: return@LaunchedEffect
        // Only a clear outline: this page may already be cropped.
        withContext(Dispatchers.Default) { PageTools.findCorners(bmp, minScore = 0.5f) }?.let(outline::setCorners)
        image = bmp.asImageBitmap()
    }

    fun findEdges() = scope.launch {
        val bmp = image?.asAndroidBitmap() ?: return@launch
        val found = withContext(Dispatchers.Default) { PageTools.findCorners(bmp) }
        if (found == null) { context.toast("No clear page edges found. Drag the corners by hand."); return@launch }
        val mids = if (outline.bent) withContext(Dispatchers.Default) { PageTools.findMids(bmp, found) } else null
        outline.setCorners(found)
        outline.setBent(outline.bent, mids)
    }

    fun toggleBent() = scope.launch {
        val bmp = image?.asAndroidBitmap() ?: return@launch
        if (outline.bent) outline.setBent(false)
        else outline.setBent(true, withContext(Dispatchers.Default) { PageTools.findMids(bmp, outline.corners()) })
    }

    fun applyCrop() = scope.launch {
        if (busy != null) return@launch
        busy = if (outline.bent) "Flattening…" else "Cropping…"
        try {
            val result = withContext(Dispatchers.Default) {
                val full = ImageUtils.decodeFile(File(dir, page.base)) ?: error("the page image is missing")
                val o = outline.outline()
                (if (outline.bent) PageTools.flatten(full, o).bitmap else PageTools.crop(full, o.corners)).also { full.recycle() }
            }
            app.store.replaceBase(docId, index, result)
            onBack()
        } catch (e: Exception) {
            context.toast("Couldn't crop: ${e.message}")
        } catch (e: OutOfMemoryError) {
            context.toast("Not enough memory to flatten this page")
        } finally { busy = null }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Crop page ${index + 1}") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.Close, "Cancel") } },
                actions = { IconButton(onClick = { applyCrop() }, enabled = image != null) { Icon(Icons.Filled.Check, "Apply crop") } },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxWidth()) { image?.let { OutlineEditor(it, outline, Modifier.fillMaxSize()) } }
                FlowRow(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                ) {
                    OutlinedButton(onClick = { findEdges() }) { Text("Find edges") }
                    OutlinedButton(onClick = {
                        outline.setCorners(OutlineState.inset(0f)); outline.setBent(outline.bent)
                    }) { Text("Full page") }
                    FilterChip(selected = outline.bent, onClick = { toggleBent() }, label = { Text("Bent paper") })
                }
                Text(
                    if (outline.bent) "Drag the corners and the small side handles onto the paper's curved edges. The page and its lines are then flattened."
                    else "Drag the corners onto the page's edges. Tilted photos are straightened automatically.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp),
                )
            }
            busy?.let { BusyOverlay(it) }
        }
    }
}
