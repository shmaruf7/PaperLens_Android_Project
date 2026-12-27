@file:OptIn(ExperimentalMaterial3Api::class)

package com.paperlens.scanner.ui.editor

import android.graphics.Bitmap
import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.Gesture
import androidx.compose.material.icons.filled.Highlight
import androidx.compose.material.icons.filled.Title
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.paperlens.scanner.PaperLensApp
import com.paperlens.scanner.imaging.ImageUtils
import com.paperlens.scanner.ui.common.BusyOverlay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min

private enum class Tool(val label: String) { PEN("Pen"), HIGHLIGHT("Highlight"), CLEANUP("Cleanup"), TEXT("Text"), SIGN("Sign") }

/** Every mark is stored in normalised image coordinates (0..1) so it scales to any resolution. */
private sealed class Mark {
    data class Line(val tool: Tool, val color: Int, val width: Float, val points: List<Offset>) : Mark()
    data class Label(val pos: Offset, val text: String, val color: Int, val size: Float) : Mark()
    data class Signature(val center: Offset, val strokes: List<List<Offset>>, val width: Float, val aspect: Float, val color: Int) : Mark()
}

private val palette = listOf(Color(0xFF111111), Color(0xFF1747C4), Color(0xFFC62828), Color(0xFF2E7D32))

@Composable
fun MarkupScreen(docId: String, index: Int, onBack: () -> Unit) {
    val context = LocalContext.current
    val app = remember { PaperLensApp.from(context) }
    val scope = rememberCoroutineScope()
    val page = app.store.get(docId)?.pages?.getOrNull(index)
    if (page == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val dir = app.store.docDir(docId)

    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var image by remember { mutableStateOf<ImageBitmap?>(null) }
    var tool by remember { mutableStateOf(Tool.PEN) }
    var colorIndex by remember { mutableIntStateOf(1) }
    var thickness by remember { mutableFloatStateOf(0.006f) }
    val marks = remember { mutableStateListOf<Mark>() }
    var current by remember { mutableStateOf<Mark.Line?>(null) }
    var textAt by remember { mutableStateOf<Offset?>(null) }
    var signPad by remember { mutableStateOf(false) }
    var pendingSign by remember { mutableStateOf<Pair<List<List<Offset>>, Float>?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(page.base) {
        val b = withContext(Dispatchers.IO) { ImageUtils.decodeFile(File(dir, page.base), 1600) }
        bitmap = b
        image = b?.asImageBitmap()
    }

    fun save() = scope.launch {
        busy = "Saving…"
        val result = withContext(Dispatchers.Default) {
            val full = ImageUtils.decodeFile(File(dir, page.base)) ?: return@withContext null
            val mutable = full.copy(Bitmap.Config.ARGB_8888, true)
            full.recycle()
            renderMarks(mutable, marks.toList())
            mutable
        }
        if (result != null) app.store.replaceBase(docId, index, result)
        busy = null
        onBack()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Markup") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.Close, "Cancel") } },
                actions = {
                    IconButton(onClick = { if (marks.isNotEmpty()) marks.removeAt(marks.lastIndex) }, enabled = marks.isNotEmpty()) {
                        Icon(Icons.AutoMirrored.Filled.Undo, "Undo")
                    }
                    IconButton(onClick = { save() }, enabled = marks.isNotEmpty()) { Icon(Icons.Filled.Check, "Save") }
                },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            Column(Modifier.fillMaxSize()) {
                BoxWithConstraints(
                    Modifier.weight(1f).fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(8.dp),
                ) {
                    val img = image
                    val bmp = bitmap
                    if (img != null && bmp != null) {
                        val density = LocalDensity.current
                        val boxW = with(density) { maxWidth.toPx() }
                        val boxH = with(density) { maxHeight.toPx() }
                        val scale = min(boxW / img.width, boxH / img.height)
                        val drawW = img.width * scale
                        val drawH = img.height * scale
                        val left = (boxW - drawW) / 2f
                        val top = (boxH - drawH) / 2f
                        fun norm(p: Offset) = Offset(((p.x - left) / drawW).coerceIn(0f, 1f), ((p.y - top) / drawH).coerceIn(0f, 1f))
                        val color = palette[colorIndex].toArgb()

                        Canvas(
                            Modifier
                                .fillMaxSize()
                                .pointerInput(tool, left, top, drawW, drawH, colorIndex, thickness, pendingSign) {
                                    when (tool) {
                                        Tool.PEN, Tool.HIGHLIGHT, Tool.CLEANUP -> detectDragGestures(
                                            onDragStart = { pos ->
                                                val n = norm(pos)
                                                val c = when (tool) {
                                                    Tool.HIGHLIGHT -> android.graphics.Color.argb(110, 255, 214, 0)
                                                    Tool.CLEANUP -> ImageUtils.sampleColor(bmp, (n.x * bmp.width).toInt(), (n.y * bmp.height).toInt())
                                                    else -> color
                                                }
                                                val w = when (tool) { Tool.HIGHLIGHT -> thickness * 4f; Tool.CLEANUP -> thickness * 5f; else -> thickness }
                                                current = Mark.Line(tool, c, w, listOf(n))
                                            },
                                            onDrag = { change, _ ->
                                                change.consume()
                                                current = current?.let { it.copy(points = it.points + norm(change.position)) }
                                            },
                                            onDragEnd = { current?.let { marks.add(it) }; current = null },
                                            onDragCancel = { current = null },
                                        )
                                        Tool.TEXT -> detectTapGestures(onTap = { pos -> textAt = norm(pos) })
                                        Tool.SIGN -> detectTapGestures(onTap = { pos ->
                                            val sig = pendingSign
                                            if (sig != null) {
                                                marks.add(Mark.Signature(norm(pos), sig.first, 0.32f, sig.second, color))
                                                pendingSign = null
                                            } else signPad = true
                                        })
                                    }
                                },
                        ) {
                            drawImage(img, dstOffset = IntOffset(left.toInt(), top.toInt()), dstSize = IntSize(drawW.toInt(), drawH.toInt()))
                            val all = marks.toList() + listOfNotNull(current)
                            all.forEach { m -> drawMark(m, left, top, drawW, drawH) }
                        }
                    }
                }
                // Tool bar
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Tool.entries.forEach { t ->
                        FilterChip(
                            selected = tool == t,
                            onClick = { tool = t; if (t == Tool.SIGN && pendingSign == null) signPad = true },
                            label = { Text(t.label) },
                            leadingIcon = {
                                Icon(
                                    when (t) {
                                        Tool.PEN -> Icons.Filled.Create
                                        Tool.HIGHLIGHT -> Icons.Filled.Highlight
                                        Tool.CLEANUP -> Icons.Filled.CleaningServices
                                        Tool.TEXT -> Icons.Filled.Title
                                        Tool.SIGN -> Icons.Filled.Gesture
                                    }, null, Modifier.size(16.dp),
                                )
                            },
                        )
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    palette.forEachIndexed { i, c ->
                        Box(
                            Modifier.size(30.dp).clip(CircleShape).background(c)
                                .border(if (i == colorIndex) 3.dp else 0.dp, MaterialTheme.colorScheme.primary, CircleShape)
                                .clickable { colorIndex = i },
                        )
                    }
                    Slider(
                        value = thickness, onValueChange = { thickness = it }, valueRange = 0.002f..0.02f,
                        modifier = Modifier.weight(1f),
                    )
                }
                Text(
                    when (tool) {
                        Tool.PEN -> "Draw with your finger."
                        Tool.HIGHLIGHT -> "Drag over text to highlight it."
                        Tool.CLEANUP -> "Paint over stains, marks or handwriting to erase them with the paper's colour."
                        Tool.TEXT -> "Tap where the text should go."
                        Tool.SIGN -> if (pendingSign != null) "Tap where to place your signature." else "Draw your signature first."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                )
            }
            busy?.let { BusyOverlay(it) }
        }
    }

    textAt?.let { pos ->
        var text by remember(pos) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { textAt = null },
            title = { Text("Add text") },
            text = { OutlinedTextField(text, { text = it }, label = { Text("Text") }) },
            confirmButton = {
                TextButton(enabled = text.isNotBlank(), onClick = {
                    marks.add(Mark.Label(pos, text, palette[colorIndex].toArgb(), thickness * 5f))
                    textAt = null
                }) { Text("Add") }
            },
            dismissButton = { TextButton(onClick = { textAt = null }) { Text("Cancel") } },
        )
    }

    if (signPad) {
        SignaturePad(
            onDone = { strokes, aspect -> pendingSign = strokes to aspect; signPad = false },
            onDismiss = { signPad = false },
        )
    }
}

private fun DrawScope.drawMark(m: Mark, left: Float, top: Float, w: Float, h: Float) {
    fun map(p: Offset) = Offset(left + p.x * w, top + p.y * h)
    when (m) {
        is Mark.Line -> {
            if (m.points.isEmpty()) return
            val path = Path().apply {
                val first = map(m.points.first())
                moveTo(first.x, first.y)
                m.points.drop(1).forEach { val q = map(it); lineTo(q.x, q.y) }
                if (m.points.size == 1) lineTo(first.x + 0.5f, first.y + 0.5f)
            }
            drawPath(
                path, Color(m.color),
                style = Stroke(
                    width = m.width * w,
                    cap = if (m.tool == Tool.HIGHLIGHT) StrokeCap.Square else StrokeCap.Round,
                    join = StrokeJoin.Round,
                ),
            )
        }
        is Mark.Label -> {
            val p = map(m.pos)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = m.color; textSize = m.size * w }
            drawContext.canvas.nativeCanvas.drawText(m.text, p.x, p.y, paint)
        }
        is Mark.Signature -> {
            val sw = m.width * w
            val sh = sw * m.aspect
            val c = map(m.center)
            val ox = c.x - sw / 2f
            val oy = c.y - sh / 2f
            m.strokes.forEach { stroke ->
                if (stroke.isEmpty()) return@forEach
                val path = Path().apply {
                    moveTo(ox + stroke[0].x * sw, oy + stroke[0].y * sh)
                    stroke.drop(1).forEach { lineTo(ox + it.x * sw, oy + it.y * sh) }
                }
                drawPath(path, Color(m.color), style = Stroke(width = max(2f, sw * 0.012f), cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    }
}

/** Draws the marks onto the full-resolution bitmap. */
private fun renderMarks(target: Bitmap, marks: List<Mark>) {
    val canvas = android.graphics.Canvas(target)
    val w = target.width.toFloat()
    val h = target.height.toFloat()
    marks.forEach { m ->
        when (m) {
            is Mark.Line -> {
                if (m.points.isEmpty()) return@forEach
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    color = m.color
                    strokeWidth = m.width * w
                    strokeCap = if (m.tool == Tool.HIGHLIGHT) Paint.Cap.SQUARE else Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                }
                val path = android.graphics.Path().apply {
                    moveTo(m.points[0].x * w, m.points[0].y * h)
                    m.points.drop(1).forEach { lineTo(it.x * w, it.y * h) }
                    if (m.points.size == 1) lineTo(m.points[0].x * w + 0.5f, m.points[0].y * h + 0.5f)
                }
                canvas.drawPath(path, paint)
            }
            is Mark.Label -> {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = m.color; textSize = m.size * w }
                canvas.drawText(m.text, m.pos.x * w, m.pos.y * h, paint)
            }
            is Mark.Signature -> {
                val sw = m.width * w
                val sh = sw * m.aspect
                val ox = m.center.x * w - sw / 2f
                val oy = m.center.y * h - sh / 2f
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE; color = m.color; strokeWidth = max(2f, sw * 0.012f)
                    strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
                }
                m.strokes.forEach { s ->
                    if (s.isEmpty()) return@forEach
                    val path = android.graphics.Path().apply {
                        moveTo(ox + s[0].x * sw, oy + s[0].y * sh)
                        s.drop(1).forEach { lineTo(ox + it.x * sw, oy + it.y * sh) }
                    }
                    canvas.drawPath(path, paint)
                }
            }
        }
    }
}

/** A drawing pad for a handwritten signature. Returns strokes normalised to their bounding box. */
@Composable
internal fun SignaturePad(onDone: (List<List<Offset>>, Float) -> Unit, onDismiss: () -> Unit) {
    val strokes = remember { mutableStateListOf<List<Offset>>() }
    var live by remember { mutableStateOf<List<Offset>>(emptyList()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Draw your signature") },
        text = {
            Canvas(
                Modifier
                    .fillMaxWidth()
                    .height(200.dp)
                    .background(Color.White)
                    .border(1.dp, Color.Gray)
                    .pointerInput(Unit) {
                        detectDragGestures(
                            onDragStart = { live = listOf(it) },
                            onDrag = { change, _ -> change.consume(); live = live + change.position },
                            onDragEnd = { if (live.isNotEmpty()) strokes.add(live); live = emptyList() },
                        )
                    },
            ) {
                (strokes.toList() + listOf(live)).forEach { s ->
                    if (s.size < 2) return@forEach
                    val path = Path().apply { moveTo(s[0].x, s[0].y); s.drop(1).forEach { lineTo(it.x, it.y) } }
                    drawPath(path, Color(0xFF1747C4), style = Stroke(width = 5f, cap = StrokeCap.Round, join = StrokeJoin.Round))
                }
            }
        },
        confirmButton = {
            TextButton(enabled = strokes.isNotEmpty(), onClick = {
                val pts = strokes.flatten()
                val minX = pts.minOf { it.x }; val maxX = pts.maxOf { it.x }
                val minY = pts.minOf { it.y }; val maxY = pts.maxOf { it.y }
                val bw = max(1f, maxX - minX); val bh = max(1f, maxY - minY)
                val normalized = strokes.map { s -> s.map { Offset((it.x - minX) / bw, (it.y - minY) / bh) } }
                onDone(normalized, bh / bw)
            }) { Text("Use signature") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { strokes.clear() }) { Text("Clear") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}
