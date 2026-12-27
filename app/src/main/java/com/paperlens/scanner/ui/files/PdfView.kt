package com.paperlens.scanner.ui.files

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.paperlens.scanner.pdf.PdfPages
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.min

class PdfViewState(start: Int) {
    var page by mutableIntStateOf(start)
        internal set
    internal var target by mutableStateOf<Pair<Int, Long>?>(null)
    fun jump(index: Int) { target = index to System.nanoTime() }
}

/** Keeps only a few drawn pages, so a 1000 page PDF needs no more memory than a short one. */
internal class PageCache(private val pages: PdfPages) {
    private val cache = object : LruCache<Long, Bitmap>(72 * 1024 * 1024) { override fun sizeOf(key: Long, value: Bitmap) = value.byteCount }
    fun peek(i: Int, w: Int): Bitmap? = cache.get(i * 10_000L + w)
    suspend fun get(i: Int, w: Int): Bitmap? = peek(i, w) ?: pages.render(i, w)?.also { cache.put(i * 10_000L + w, it) }
}

/** All pages below each other. Pinch or double tap to zoom. */
@Composable
fun PdfView(pages: PdfPages, state: PdfViewState) {
    val cache = remember(pages) { PageCache(pages) }
    val list = rememberLazyListState(state.page.coerceIn(0, maxOf(0, pages.count - 1)))
    val side = rememberScrollState()
    val scope = rememberCoroutineScope()
    var zoom by remember { mutableFloatStateOf(1f) }

    LaunchedEffect(list) {
        snapshotFlow {
            val info = list.layoutInfo
            val mid = (info.viewportStartOffset + info.viewportEndOffset) / 2
            info.visibleItemsInfo.firstOrNull { it.offset + it.size > mid } ?: info.visibleItemsInfo.lastOrNull()
        }.collect { if (it != null) state.page = it.index }
    }
    LaunchedEffect(state.target) { state.target?.let { list.scrollToItem(it.first.coerceIn(0, maxOf(0, pages.count - 1))) } }

    fun zoomTo(next: Float, at: Offset) {
        val z = next.coerceIn(1f, 5f)
        val k = z / zoom
        if (k == 1f) return
        zoom = z
        val dx = (side.value + at.x) * (k - 1)
        val dy = (list.firstVisibleItemScrollOffset + at.y) * (k - 1)
        scope.launch { withFrameNanos { }; side.dispatchRawDelta(dx); list.dispatchRawDelta(dy) }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant)) {
        val full = maxWidth
        val px = with(LocalDensity.current) { full.toPx() }
        Box(
            Modifier.fillMaxSize()
                .pointerInput(pages) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        do {
                            val e = awaitPointerEvent(PointerEventPass.Initial)
                            if (e.changes.count { it.pressed } >= 2) {
                                val c = e.calculateCentroid()
                                if (c != Offset.Unspecified) zoomTo(zoom * e.calculateZoom(), c)
                                e.changes.forEach { it.consume() }
                            }
                        } while (e.changes.any { it.pressed })
                    }
                }
                .pointerInput(pages) { detectTapGestures(onDoubleTap = { zoomTo(if (zoom > 1.2f) 1f else 2.5f, it) }) }
                .horizontalScroll(side),
        ) {
            LazyColumn(Modifier.width(full * zoom), state = list, contentPadding = PaddingValues(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(pages.count) { i -> key(pages) { PdfPage(pages, cache, i, (px * zoom).toInt()) } } // key: never keep a picture of the file before an edit was undone
            }
        }
    }
}

@Composable
private fun PdfPage(pages: PdfPages, cache: PageCache, index: Int, width: Int) {
    val ratio by produceState(0.707f, pages, index) { pages.size(index)?.let { value = it.x / it.y.coerceAtLeast(1f) } }
    // Rounded up to steps, so small zoom changes reuse the same picture.
    val want = min(2800, (width + 399) / 400 * 400)
    val image by produceState(cache.peek(index, want), pages, index, want) {
        if (value == null || value?.width != want) {
            if (value != null) delay(150) // wait until the zoom gesture settles
            cache.get(index, want)?.let { value = it }
        }
    }
    Box(Modifier.fillMaxWidth().aspectRatio(ratio.coerceIn(0.02f, 50f)).background(Color.White).semantics { contentDescription = "Page ${index + 1}" }) {
        image?.let { b ->
            val img = remember(b) { b.asImageBitmap() }
            Image(img, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
        }
    }
}
