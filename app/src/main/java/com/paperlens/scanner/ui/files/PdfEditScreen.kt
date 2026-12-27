@file:OptIn(ExperimentalMaterial3Api::class)

package com.paperlens.scanner.ui.files

import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.RectF
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.FormatColorReset
import androidx.compose.material.icons.filled.Gesture
import androidx.compose.material.icons.filled.Highlight
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Title
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.paperlens.scanner.PaperLensApp
import com.paperlens.scanner.imaging.ImageUtils
import com.paperlens.scanner.pdf.PdfEditor
import com.paperlens.scanner.pdf.PdfMark
import com.paperlens.scanner.pdf.PdfPages
import com.paperlens.scanner.pdf.PdfTextLine
import com.paperlens.scanner.ui.common.BusyOverlay
import com.paperlens.scanner.ui.common.ConfirmDialog
import com.paperlens.scanner.ui.editor.SignaturePad
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min

private enum class PdfTool(val label: String, val icon: ImageVector, val hint: String) {
    CHANGE("Change text", Icons.Filled.EditNote, "Tap a line of text to change or remove it."),
    TEXT("Add text", Icons.Filled.Title, "Tap where the text should go."),
    PEN("Pen", Icons.Filled.Create, "Draw with your finger."),
    HIGHLIGHT("Highlight", Icons.Filled.Highlight, "Drag along the text."),
    COVER("Cover", Icons.Filled.FormatColorReset, "Drag a box over what should disappear. It gets the colour of the paper."),
    SIGN("Sign", Icons.Filled.Gesture, "Tap where your signature should go."),
    PICTURE("Picture", Icons.Filled.Image, "Tap where the picture should go."),
}

private val inks = listOf(Color(0xFF111111), Color(0xFF1747C4), Color(0xFFC62828), Color(0xFF2E7D32))

/** A step the user can undo; changing a line of text is two marks but one step. */
private typealias Step = List<PdfMark>

/** Edits the pages of a PDF. The page itself stays real text; marks are added on top. */
@Composable
fun PdfEditScreen(id: String, startPage: Int, onBack: () -> Unit) {
    val context = LocalContext.current
    val app = remember { PaperLensApp.from(context) }
    val item = remember { app.library.get(id) }
    if (item == null) { LaunchedEffect(Unit) { onBack() }; return }
    val file = remember { app.pdfFile(item) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val editor = remember { PdfEditor(context) }

    var pages by remember { mutableStateOf<PdfPages?>(null) }
    var page by remember { mutableIntStateOf(startPage) }
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var size by remember { mutableStateOf<PointF?>(null) }
    var lines by remember { mutableStateOf<List<PdfTextLine>?>(null) }
    val steps = remember { mutableStateMapOf<Int, List<Step>>() }
    var tool by remember { mutableStateOf(PdfTool.CHANGE) }
    var ink by remember { mutableIntStateOf(0) }
    var thick by remember { mutableFloatStateOf(2f) }
    var live by remember { mutableStateOf<List<Offset>>(emptyList()) }
    var sign by remember { mutableStateOf<Pair<List<List<Offset>>, Float>?>(null) }
    var signPad by remember { mutableStateOf(false) }
    var picture by remember { mutableStateOf<Bitmap?>(null) }
    var textAt by remember { mutableStateOf<Offset?>(null) }
    var change by remember { mutableStateOf<PdfTextLine?>(null) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var busy by remember { mutableStateOf<String?>(null) }
    var leave by remember { mutableStateOf(false) }
    var askSave by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { try { pages = withContext(Dispatchers.IO) { PdfPages(file) } } catch (e: Exception) { if (e is CancellationException) throw e; onBack() } }
    DisposableEffect(pages) { val p = pages; onDispose { p?.close() } }
    LaunchedEffect(pages, page) {
        val p = pages ?: return@LaunchedEffect
        bitmap = null; lines = null; live = emptyList(); zoom = 1f; pan = Offset.Zero
        size = p.size(page); bitmap = p.render(page, 2200)
        lines = runCatching { editor.textLines(file, page) }.getOrElse { if (it is CancellationException) throw it; emptyList() }
    }
    val pickPicture = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch { picture = withContext(Dispatchers.IO) { ImageUtils.decodeUri(context, uri, 1600) } }
    }
    val current = steps[page].orEmpty()
    fun add(vararg m: PdfMark) { steps[page] = steps[page].orEmpty() + listOf(m.toList()) }
    val dirty = steps.values.any { it.isNotEmpty() }
    fun save(erase: Boolean) = scope.launch {
        busy = "Saving…"
        val out = File(context.cacheDir, "edited.pdf")
        try {
            editor.applyMarks(file, steps.mapValues { it.value.flatten() }, erase, out)
            app.library.replace(id, out); app.unlocked.remove(id)?.delete()
            app.library.update(id) { it.copy(page = page) }
            onBack()
        } catch (e: CancellationException) { throw e } catch (e: Exception) { busy = null; snackbar.showSnackbar(e.message ?: "The PDF couldn't be saved.") } finally { busy = null; out.delete() }
    }
    fun back() { if (dirty) leave = true else onBack() }
    BackHandler { back() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Edit PDF") },
                navigationIcon = { IconButton(onClick = { back() }) { Icon(Icons.Filled.Close, "Close") } },
                actions = {
                    IconButton(enabled = current.isNotEmpty(), onClick = { steps[page] = current.dropLast(1) }) { Icon(Icons.AutoMirrored.Filled.Undo, "Undo") }
                    IconButton(enabled = dirty && busy == null, onClick = { if (steps.values.any { s -> s.flatten().any { it is PdfMark.Cover } }) askSave = true else save(false) }) { Icon(Icons.Filled.Check, "Save") }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            Column(Modifier.fillMaxSize()) {
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().clipToBounds().background(MaterialTheme.colorScheme.surfaceVariant)
                    .pointerInput(Unit) {
                        // Two fingers zoom and move the page; one finger belongs to the tool.
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            do {
                                val e = awaitPointerEvent(PointerEventPass.Initial)
                                if (e.changes.count { it.pressed } >= 2) {
                                    live = emptyList()
                                    val c = e.calculateCentroid() - Offset(this.size.width / 2f, this.size.height / 2f)
                                    val next = (zoom * e.calculateZoom()).coerceIn(1f, 5f)
                                    val moved = c - (c - pan) * (next / zoom) + e.calculatePan()
                                    val mx = this.size.width / 2f * (next - 1); val my = this.size.height / 2f * (next - 1)
                                    zoom = next; pan = Offset(moved.x.coerceIn(-mx, mx), moved.y.coerceIn(-my, my))
                                    e.changes.forEach { it.consume() }
                                }
                            } while (e.changes.any { it.pressed })
                        }
                    }.padding(8.dp), contentAlignment = Alignment.Center) {
                    val b = bitmap; val sz = size
                    if (b == null || sz == null) CircularProgressIndicator()
                    else {
                        val d = LocalDensity.current
                        val s = with(d) { min(maxWidth.toPx() / sz.x, maxHeight.toPx() / sz.y) }
                        val img = remember(b) { b.asImageBitmap() }
                        fun pt(o: Offset) = Offset((o.x / s).coerceIn(0f, sz.x), (o.y / s).coerceIn(0f, sz.y))
                        fun paper(x: Float, y: Float) = ImageUtils.sampleColor(b, (x / sz.x * b.width).toInt().coerceIn(0, b.width - 1), (y / sz.y * b.height).toInt().coerceIn(0, b.height - 1), 4)
                        val color = inks[ink].toArgb()
                        Canvas(
                            Modifier.graphicsLayer { scaleX = zoom; scaleY = zoom; translationX = pan.x; translationY = pan.y }.size(with(d) { (sz.x * s).toDp() }, with(d) { (sz.y * s).toDp() })
                                .pointerInput(tool, page, s, sign, picture, ink, lines) {
                                    when (tool) {
                                        PdfTool.PEN, PdfTool.HIGHLIGHT, PdfTool.COVER -> drawGesture(
                                            onStart = { live = listOf(pt(it)) },
                                            onMove = { live = live + pt(it) },
                                            onCancel = { live = emptyList() },
                                            onEnd = {
                                                val l = live; live = emptyList()
                                                if (l.isNotEmpty()) when (tool) {
                                                    PdfTool.PEN -> add(PdfMark.Stroke(l.map { PointF(it.x, it.y) }, color, thick, false))
                                                    PdfTool.HIGHLIGHT -> add(straight(l, thick))
                                                    else -> { val r = box(l); if (r.width() > 2 && r.height() > 2) add(PdfMark.Cover(r, paper(r.left, r.top))) }
                                                }
                                            },
                                        )
                                        else -> detectTapGestures { o ->
                                            val p = pt(o)
                                            when (tool) {
                                                PdfTool.TEXT -> textAt = p
                                                PdfTool.CHANGE -> {
                                                    val hit = lines?.firstOrNull { RectF(it.rect).apply { inset(-3f, -3f) }.contains(p.x, p.y) }
                                                    if (hit != null) change = hit
                                                    else if (lines?.isEmpty() == true) scope.launch { snackbar.showSnackbar("This page is a picture without text. Use Cover and Add text instead.") }
                                                }
                                                PdfTool.SIGN -> sign.let { g ->
                                                    if (g == null) signPad = true
                                                    else { val w = sz.x * 0.3f; val h = w * g.second; add(PdfMark.Signature(RectF(p.x - w / 2, p.y - h / 2, p.x + w / 2, p.y + h / 2), g.first.map { st -> st.map { PointF(it.x, it.y) } }, color)) }
                                                }
                                                else -> picture.let { pic ->
                                                    if (pic == null) pickPicture.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                                    else { val w = sz.x * 0.4f; val h = w * pic.height / pic.width; add(PdfMark.Picture(RectF(p.x - w / 2, p.y - h / 2, p.x + w / 2, p.y + h / 2), pic)) }
                                                }
                                            }
                                        }
                                    }
                                },
                        ) {
                            drawImage(img, dstOffset = IntOffset.Zero, dstSize = IntSize(this.size.width.toInt(), this.size.height.toInt()))
                            if (tool == PdfTool.CHANGE) lines?.forEach { l -> drawRect(Color(0x331747C4), Offset(l.rect.left * s, l.rect.bottom * s - 2f), Size(l.rect.width() * s, 2f)) }
                            val c = drawContext.canvas.nativeCanvas
                            c.save(); c.scale(s, s)
                            c.clipRect(0f, 0f, sz.x, sz.y)
                            current.flatten().forEach { it.draw(c) }
                            if (live.isNotEmpty()) when (tool) {
                                PdfTool.PEN -> PdfMark.Stroke(live.map { PointF(it.x, it.y) }, color, thick, false).draw(c)
                                PdfTool.HIGHLIGHT -> straight(live, thick).draw(c)
                                else -> {}
                            }
                            c.restore()
                            if (live.isNotEmpty() && tool == PdfTool.COVER) box(live).let { drawRect(Color(0xFF1747C4), Offset(it.left * s, it.top * s), Size(it.width() * s, it.height() * s), style = Stroke(3f)) }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    IconButton(enabled = page > 0, onClick = { page-- }) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "Previous page") }
                    Text("Page ${page + 1} of ${pages?.count ?: "…"}")
                    IconButton(enabled = page + 1 < (pages?.count ?: 0), onClick = { page++ }) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Next page") }
                }
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    PdfTool.entries.forEach { t ->
                        FilterChip(tool == t, onClick = {
                            // Tapping the active tool again picks a new signature or picture.
                            val again = tool == t; tool = t
                            if (t == PdfTool.SIGN && (sign == null || again)) signPad = true
                            if (t == PdfTool.PICTURE && (picture == null || again)) pickPicture.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        }, label = { Text(t.label) }, leadingIcon = { Icon(t.icon, null, Modifier.size(16.dp)) })
                    }
                }
                // Always there, so the page doesn't jump when another tool is chosen.
                Row(
                    Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (tool == PdfTool.TEXT || tool == PdfTool.PEN || tool == PdfTool.SIGN) inks.forEachIndexed { i, c ->
                        Box(Modifier.size(30.dp).clip(CircleShape).background(c).border(if (i == ink) 3.dp else 0.dp, MaterialTheme.colorScheme.primary, CircleShape).clickable { ink = i })
                    }
                    if (tool == PdfTool.PEN || tool == PdfTool.HIGHLIGHT) Slider(thick, { thick = it }, Modifier.weight(1f), valueRange = 0.8f..6f)
                }
                Text(tool.hint + " Zoom with two fingers.", Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 10.dp), style = MaterialTheme.typography.bodySmall)
            }
            busy?.let { BusyOverlay(it) }
        }
    }

    textAt?.let { at ->
        var text by remember(at) { mutableStateOf("") }
        var pts by remember(at) { mutableFloatStateOf(12f) }
        AlertDialog(
            onDismissRequest = { textAt = null }, title = { Text("Add text") },
            text = {
                Column {
                    OutlinedTextField(text, { text = it }, label = { Text("Text") }, modifier = Modifier.fillMaxWidth())
                    Text("Size ${pts.toInt()} pt", Modifier.padding(top = 12.dp)); Slider(pts, { pts = it }, valueRange = 6f..48f)
                }
            },
            confirmButton = { TextButton(enabled = text.isNotBlank(), onClick = { add(PdfMark.Text(at.x, at.y, text.trimEnd(), pts.toInt().toFloat(), inks[ink].toArgb(), maxWidth = (size!!.x - at.x - 6f).coerceAtLeast(20f))); textAt = null }) { Text("Add") } },
            dismissButton = { TextButton(onClick = { textAt = null }) { Text("Cancel") } },
        )
    }
    change?.let { l ->
        var text by remember(l) { mutableStateOf(l.text) }
        val garbled = remember(l) { l.text.any { it in '\u0980'..'\u09FF' } }
        AlertDialog(
            onDismissRequest = { change = null }, title = { Text("Change text") },
            text = {
                Column {
                    OutlinedTextField(text, { text = it }, label = { Text("Text") }, modifier = Modifier.fillMaxWidth())
                    Text(
                        if (garbled) "Bangla in PDFs is stored as shapes, so letters may be mixed up here. Please type the line again." else "Leave it empty to remove the line. The new text uses a similar font.",
                        Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                TextButton(enabled = text != l.text, onClick = {
                    val b = bitmap; val sz = size
                    if (b != null && sz != null) {
                        // Colour of the paper just outside the line
                        val bg = ImageUtils.sampleColor(b, ((l.rect.left - 2f).coerceAtLeast(0f) / sz.x * b.width).toInt().coerceIn(0, b.width - 1), (l.rect.centerY() / sz.y * b.height).toInt().coerceIn(0, b.height - 1), 2)
                        val cover = PdfMark.Cover(l.rect, bg)
                        if (text.isBlank()) add(cover)
                        else add(cover, PdfMark.Text(l.rect.left + 1f, l.baseline, text.trim(), l.size, l.color, l.bold, l.italic, l.serif, max(l.rect.width(), sz.x - l.rect.left - 12f)))
                    }
                    change = null
                }) { Text("Change") }
            },
            dismissButton = { TextButton(onClick = { change = null }) { Text("Cancel") } },
        )
    }
    if (signPad) SignaturePad(onDone = { st, aspect -> sign = st to aspect; signPad = false }, onDismiss = { signPad = false })
    if (leave) ConfirmDialog("Leave without saving?", "Your changes to this PDF will be lost.", "Leave", onBack, { leave = false })
    if (askSave) {
        var erase by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { askSave = false }, title = { Text("Save changes") },
            text = {
                Column {
                    Text("Covered text can't be seen any more, but it is still inside the file and could be copied out.")
                    Row(Modifier.fillMaxWidth().clickable { erase = !erase }.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(erase, { erase = it }); Text("Remove it completely. Those pages become pictures, so their text can't be searched.")
                    }
                }
            },
            confirmButton = { TextButton(onClick = { askSave = false; save(erase) }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { askSave = false }) { Text("Cancel") } },
        )
    }
}

/** Like a normal drag, but it starts where the finger lands, so short strokes and dots of handwriting aren't lost. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
private suspend fun PointerInputScope.drawGesture(onStart: (Offset) -> Unit, onMove: (Offset) -> Unit, onEnd: () -> Unit, onCancel: () -> Unit) = awaitEachGesture {
    val down = awaitFirstDown()
    down.consume()
    onStart(down.position)
    while (true) {
        val c = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
        // A second finger means zooming, and the page has then used up this event.
        if (c == null || c.isConsumed) { onCancel(); return@awaitEachGesture }
        c.historical.forEach { onMove(it.position) } // points between two frames, so fast strokes stay smooth
        if (!c.pressed) { c.consume(); onMove(c.position); onEnd(); return@awaitEachGesture }
        c.consume(); onMove(c.position)
    }
}

private fun box(l: List<Offset>) = RectF(min(l.first().x, l.last().x), min(l.first().y, l.last().y), max(l.first().x, l.last().x), max(l.first().y, l.last().y))

/** Highlighter lines are pulled straight, since text lines are straight and fingers aren't. */
private fun straight(l: List<Offset>, thick: Float): PdfMark.Stroke {
    val a = l.first(); val b = l.last()
    val y = if (kotlin.math.abs(a.y - b.y) < 20f) a.y else b.y
    return PdfMark.Stroke(listOf(PointF(a.x, a.y), PointF(b.x, y)), android.graphics.Color.argb(110, 255, 214, 0), 4f + thick * 5f, true)
}
