package com.paperlens.scanner.ui.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.paperlens.scanner.imaging.PageFlattener
import com.paperlens.scanner.imaging.PageOutline
import kotlin.math.min

/** The page outline being edited: four corners, and for bent paper also the middle of each side. */
class OutlineState(start: FloatArray = inset(0.05f)) {
    // 0..3 corners TL, TR, BR, BL; 4..7 middle of the top, right, bottom and left side
    private val points = mutableStateListOf<Offset>()
    var bent by mutableStateOf(false)
        private set

    init { setCorners(start) }

    fun point(i: Int) = points[i]

    fun setCorners(c: FloatArray) {
        points.clear()
        for (i in 0 until 4) points.add(Offset(c[i * 2], c[i * 2 + 1]))
        for (i in 0 until 4) points.add((points[i] + points[(i + 1) % 4]) / 2f)
    }

    /** Turns the extra handles on (starting at [mids]) or off. */
    fun setBent(on: Boolean, mids: FloatArray? = null) {
        bent = on
        for (i in 0 until 4) points[4 + i] = if (mids != null) Offset(mids[i * 2], mids[i * 2 + 1]) else (points[i] + points[(i + 1) % 4]) / 2f
    }

    fun move(i: Int, by: Offset) {
        val p = points[i]
        val to = Offset((p.x + by.x).coerceIn(0f, 1f), (p.y + by.y).coerceIn(0f, 1f))
        points[i] = to
        // Side handles next to a corner follow it, so a curve keeps its shape.
        if (i < 4) for (s in intArrayOf(i, (i + 3) % 4)) {
            val m = points[4 + s] + (to - p) / 2f
            points[4 + s] = Offset(m.x.coerceIn(0f, 1f), m.y.coerceIn(0f, 1f))
        }
    }

    fun corners() = FloatArray(8) { val p = points[it / 2]; if (it % 2 == 0) p.x else p.y }

    fun outline(): PageOutline {
        val c = corners()
        return PageOutline(c, if (bent) FloatArray(8) { val p = points[4 + it / 2]; if (it % 2 == 0) p.x else p.y } else PageFlattener.straightMids(c))
    }

    companion object {
        fun inset(d: Float) = floatArrayOf(d, d, 1 - d, d, 1 - d, 1 - d, d, 1 - d)
    }
}

/** Photo with draggable outline handles and a magnifier for the handle being moved. */
@Composable
fun OutlineEditor(img: ImageBitmap, state: OutlineState, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier.padding(20.dp)) {
        val density = LocalDensity.current
        val boxW = with(density) { maxWidth.toPx() }
        val boxH = with(density) { maxHeight.toPx() }
        val scale = min(boxW / img.width, boxH / img.height)
        val drawW = img.width * scale
        val drawH = img.height * scale
        val left = (boxW - drawW) / 2f
        val top = (boxH - drawH) / 2f
        val reach = with(density) { 44.dp.toPx() }
        val primary = MaterialTheme.colorScheme.primary
        var dragging by remember { mutableIntStateOf(-1) }
        fun place(i: Int) = state.point(i).let { Offset(left + it.x * drawW, top + it.y * drawH) }

        Canvas(
            Modifier.fillMaxSize().pointerInput(img, drawW, drawH, left, top) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val handles = 0 until if (state.bent) 8 else 4
                    val nearest = handles.minByOrNull { (place(it) - down.position).getDistance() } ?: return@awaitEachGesture
                    if ((place(nearest) - down.position).getDistance() > reach) return@awaitEachGesture
                    dragging = nearest
                    down.consume()
                    drag(down.id) { change ->
                        val by = change.positionChange()
                        change.consume()
                        state.move(nearest, Offset(by.x / drawW, by.y / drawH))
                    }
                    dragging = -1
                }
            },
        ) {
            drawImage(img, dstOffset = IntOffset(left.toInt(), top.toInt()), dstSize = IntSize(drawW.toInt(), drawH.toInt()))
            val path = Path().apply {
                val first = place(0)
                moveTo(first.x, first.y)
                for (s in 0 until 4) {
                    val a = place(s); val b = place((s + 1) % 4)
                    if (state.bent) {
                        val m = place(4 + s)
                        quadraticTo(2 * m.x - (a.x + b.x) / 2, 2 * m.y - (a.y + b.y) / 2, b.x, b.y) // passes through the handle
                    } else lineTo(b.x, b.y)
                }
                close()
            }
            drawPath(path, primary.copy(alpha = 0.18f))
            drawPath(path, primary, style = Stroke(width = 2.dp.toPx()))
            for (i in 0 until if (state.bent) 8 else 4) {
                val pt = place(i)
                val r = if (i < 4) 10.dp.toPx() else 7.dp.toPx()
                drawCircle(Color.White, radius = r, center = pt)
                drawCircle(if (i == dragging) Color(0xFFFFB300) else primary, radius = r * 0.76f, center = pt)
            }

            if (dragging >= 0) { // magnifier in the far top corner, because the finger covers the edge
                val p = state.point(dragging)
                val d = 112.dp.toPx()
                val at = Offset(if (p.x < 0.5f) size.width - d else 0f, 0f)
                val zoom = 3f
                val clip = Path().apply { addRoundRect(androidx.compose.ui.geometry.RoundRect(at.x, at.y, at.x + d, at.y + d, CornerRadius(12.dp.toPx()))) }
                val centre = at + Offset(d / 2, d / 2)
                clipPath(clip) {
                    drawRect(Color.Black, at, Size(d, d))
                    drawImage(
                        img,
                        dstOffset = IntOffset((centre.x - p.x * drawW * zoom).toInt(), (centre.y - p.y * drawH * zoom).toInt()),
                        dstSize = IntSize((drawW * zoom).toInt(), (drawH * zoom).toInt()),
                    )
                    val arm = 14.dp.toPx()
                    drawLine(primary, centre - Offset(arm, 0f), centre + Offset(arm, 0f), 2.dp.toPx())
                    drawLine(primary, centre - Offset(0f, arm), centre + Offset(0f, arm), 2.dp.toPx())
                }
                drawPath(clip, Color.White, style = Stroke(2.dp.toPx()))
            }
        }
    }
}
