@file:OptIn(ExperimentalMaterial3Api::class)

package com.paperlens.scanner.ui.editor

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Brush
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.RotateLeft
import androidx.compose.material.icons.filled.RotateRight
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.paperlens.scanner.PaperLensApp
import com.paperlens.scanner.data.PageFilter
import com.paperlens.scanner.imaging.Filters
import com.paperlens.scanner.imaging.ImageUtils
import com.paperlens.scanner.imaging.PageTools
import com.paperlens.scanner.ui.common.BusyOverlay
import com.paperlens.scanner.util.toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Filters, brightness/contrast, rotate, and shortcuts to crop / markup for one page. */
@Composable
fun PageEditorScreen(
    docId: String,
    index: Int,
    onBack: () -> Unit,
    onCrop: () -> Unit,
    onMarkup: () -> Unit,
) {
    val context = LocalContext.current
    val app = remember { PaperLensApp.from(context) }
    val scope = rememberCoroutineScope()
    val doc = app.store.get(docId)
    val page = doc?.pages?.getOrNull(index)
    if (doc == null || page == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val dir = app.store.docDir(docId)

    var filter by remember { mutableStateOf(page.filter) }
    var brightness by remember { mutableFloatStateOf(page.brightness) }
    var contrast by remember { mutableFloatStateOf(page.contrast) }
    var tab by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf<String?>(null) }
    var baseVersion by remember { mutableIntStateOf(0) }

    var small by remember { mutableStateOf<Bitmap?>(null) }       // base image for preview (~1400 px)
    var preview by remember { mutableStateOf<ImageBitmap?>(null) }
    val thumbs = remember { mutableStateMapOf<PageFilter, ImageBitmap>() }

    // Load (or reload after rotation) the base image at preview size.
    LaunchedEffect(baseVersion) {
        val currentPage = app.store.get(docId)?.pages?.getOrNull(index) ?: return@LaunchedEffect
        val bmp = withContext(Dispatchers.IO) { ImageUtils.decodeFile(File(dir, currentPage.base), 1400) }
        small = bmp
        thumbs.clear()
        if (bmp != null) {
            val tiny = withContext(Dispatchers.Default) { ImageUtils.scaleDownIfNeeded(bmp.copy(Bitmap.Config.ARGB_8888, false), 220) }
            PageFilter.entries.forEach { f ->
                thumbs[f] = withContext(Dispatchers.Default) { Filters.apply(tiny, f, 0f, 1f).asImageBitmap() }
            }
        }
    }

    // Re-render the preview when settings change (debounced).
    LaunchedEffect(small, filter, brightness, contrast) {
        val src = small ?: return@LaunchedEffect
        delay(120)
        preview = withContext(Dispatchers.Default) { Filters.apply(src, filter, brightness, contrast).asImageBitmap() }
    }

    fun rotateBase(degrees: Float) = scope.launch {
        busy = "Rotating…"
        val current = app.store.get(docId)?.pages?.getOrNull(index)
        val full = current?.let { withContext(Dispatchers.IO) { ImageUtils.decodeFile(File(dir, it.base)) } }
        if (full != null) {
            val rotated = withContext(Dispatchers.Default) { ImageUtils.rotate(full, degrees) }
            full.recycle()
            app.store.replaceBase(docId, index, rotated)
            baseVersion++
        }
        busy = null
    }

    fun flattenPage() = scope.launch {
        if (busy != null) return@launch
        busy = "Flattening page…"
        try {
            val flat = withContext(Dispatchers.Default) {
                val current = app.store.get(docId)?.pages?.getOrNull(index) ?: error("the page is missing")
                val full = ImageUtils.decodeFile(File(dir, current.base)) ?: error("the page image is missing")
                PageTools.flattenPage(full).also { full.recycle() }
            }
            if (flat.levelled) {
                app.store.replaceBase(docId, index, flat.bitmap)
                baseVersion++
                context.toast("Page flattened. Reset brings the original back.")
            } else {
                flat.bitmap.recycle()
                context.toast("Too little writing to follow. Try Crop, then Bent paper.")
            }
        } catch (e: Exception) {
            context.toast("Couldn't flatten: ${e.message}")
        } catch (e: OutOfMemoryError) {
            context.toast("Not enough memory to flatten this page")
        } finally { busy = null }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Edit page ${index + 1}") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.Close, "Cancel") } },
                actions = {
                    TextButton(onClick = {
                        scope.launch {
                            busy = "Applying to all pages…"
                            val d = app.store.get(docId)
                            d?.pages?.indices?.forEach { app.store.setLook(docId, it, filter, brightness, contrast) }
                            busy = null
                            onBack()
                        }
                    }) { Text("Apply to all") }
                    IconButton(onClick = {
                        scope.launch {
                            busy = "Saving…"
                            app.store.setLook(docId, index, filter, brightness, contrast)
                            busy = null
                            onBack()
                        }
                    }) { Icon(Icons.Filled.Check, "Save") }
                },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            Column(Modifier.fillMaxSize()) {
                Box(
                    Modifier.weight(1f).fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    preview?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
                }
                TabRow(selectedTabIndex = tab) {
                    Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Filters") })
                    Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Adjust") })
                    Tab(selected = tab == 2, onClick = { tab = 2 }, text = { Text("Tools") })
                }
                Surface(Modifier.fillMaxWidth().height(150.dp)) {
                    when (tab) {
                        0 -> LazyRow(
                            contentPadding = PaddingValues(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(PageFilter.entries.toList()) { f ->
                                val selected = f == filter
                                Column(
                                    Modifier.width(76.dp).clickable { filter = f },
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    val t = thumbs[f]
                                    val shape = RoundedCornerShape(6.dp)
                                    val mod = Modifier.size(width = 70.dp, height = 90.dp).clip(shape)
                                        .border(if (selected) 3.dp else 1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, shape)
                                    if (t != null) Image(t, f.label, mod, contentScale = ContentScale.Crop)
                                    else Box(mod.background(MaterialTheme.colorScheme.surfaceVariant))
                                    Text(f.label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                                }
                            }
                        }
                        1 -> Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                            Text("Brightness ${brightness.toInt()}", style = MaterialTheme.typography.labelMedium)
                            Slider(value = brightness, onValueChange = { brightness = it }, valueRange = -100f..100f)
                            Text("Contrast ${"%.2f".format(contrast)}", style = MaterialTheme.typography.labelMedium)
                            Slider(value = contrast, onValueChange = { contrast = it }, valueRange = 0.5f..2f)
                        }
                        else -> Row(
                            Modifier.fillMaxSize().padding(8.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ToolIcon("Left", Icons.Filled.RotateLeft) { rotateBase(-90f) }
                            ToolIcon("Right", Icons.Filled.RotateRight) { rotateBase(90f) }
                            ToolIcon("Crop", Icons.Filled.Crop) {
                                scope.launch { app.store.setLook(docId, index, filter, brightness, contrast); onCrop() }
                            }
                            ToolIcon("Flatten", Icons.Filled.AutoFixHigh) { flattenPage() }
                            ToolIcon("Markup", Icons.Filled.Brush) {
                                scope.launch { app.store.setLook(docId, index, filter, brightness, contrast); onMarkup() }
                            }
                            ToolIcon("Reset", Icons.Filled.Restore) {
                                scope.launch {
                                    busy = "Restoring original…"
                                    app.store.resetPage(docId, index)
                                    filter = PageFilter.ORIGINAL; brightness = 0f; contrast = 1f
                                    baseVersion++
                                    busy = null
                                }
                            }
                        }
                    }
                }
            }
            busy?.let { BusyOverlay(it) }
        }
    }
}

@Composable
private fun ToolIcon(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    Column(
        Modifier.clickable(onClick = onClick).padding(horizontal = 4.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, label, Modifier.size(28.dp))
        Text(label, style = MaterialTheme.typography.labelMedium)
    }
}
