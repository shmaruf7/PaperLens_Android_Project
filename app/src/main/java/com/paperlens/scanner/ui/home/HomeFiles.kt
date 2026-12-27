@file:OptIn(ExperimentalFoundationApi::class)

package com.paperlens.scanner.ui.home

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.text.format.Formatter
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Slideshow
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.paperlens.scanner.PaperLensApp
import com.paperlens.scanner.data.ScanDocument
import com.paperlens.scanner.imaging.ImageUtils
import com.paperlens.scanner.reader.DocFormat
import com.paperlens.scanner.reader.LibraryItem
import com.paperlens.scanner.ui.common.PageImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date

/** One button of the feature grid. */
class Tool(val label: String, val icon: ImageVector, val highlight: Boolean = false, val onClick: () -> Unit)

/** All features at once: four in a row on a phone, three when large text needs the room, one row on a wide screen. */
@Composable
fun ToolGrid(tools: List<Tool>) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val room = maxWidth / LocalDensity.current.fontScale
        val columns = if (room >= 600.dp) 8 else if (room >= 325.dp) 4 else 3
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            tools.chunked(columns).forEach { row ->
                Row(Modifier.height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { ToolTile(it, Modifier.weight(1f).fillMaxHeight()) }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun ToolTile(tool: Tool, modifier: Modifier) {
    val color = if (tool.highlight) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
    Card(onClick = tool.onClick, colors = CardDefaults.cardColors(containerColor = color), modifier = modifier) {
        Column(
            Modifier.fillMaxSize().heightIn(min = 80.dp).padding(horizontal = 4.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(tool.icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp))
            Spacer(Modifier.height(6.dp))
            Text(tool.label, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A scan or an opened document, so that both can stand in one list, newest first. */
sealed interface HomeFile {
    val key: String
    val name: String
    val time: Long

    data class Scan(val doc: ScanDocument) : HomeFile {
        override val key get() = "scan:${doc.id}"
        override val name get() = doc.name
        override val time get() = doc.modified
    }

    data class Opened(val item: LibraryItem) : HomeFile {
        override val key get() = "file:${item.id}"
        override val name get() = item.name
        override val time get() = item.opened
    }
}

private fun HomeFile.kind() = when (this) {
    is HomeFile.Scan -> "${doc.type.label} · ${doc.pages.size} page${if (doc.pages.size == 1) "" else "s"}"
    is HomeFile.Opened -> item.format.label
}

@Composable
fun FileRow(file: HomeFile, selected: Boolean, ocr: Pair<Int, Int>?, onClick: () -> Unit, onLongClick: () -> Unit) {
    val context = LocalContext.current
    val shape = RoundedCornerShape(12.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.background)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            FileThumb(file, Modifier.size(width = 56.dp, height = 74.dp).clip(RoundedCornerShape(6.dp)))
            if (selected) SelectedMark(Modifier.align(Alignment.TopEnd))
        }
        Column(Modifier.padding(start = 14.dp).weight(1f)) {
            Text(file.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val size = if (file is HomeFile.Opened) " · ${Formatter.formatShortFileSize(context, file.item.size)}" else ""
            Text(
                "${file.kind()}$size · ${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(file.time))}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ReadingProgress(ocr)
        }
    }
}

@Composable
fun FileCell(file: HomeFile, selected: Boolean, ocr: Pair<Int, Int>?, onClick: () -> Unit, onLongClick: () -> Unit, modifier: Modifier) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier
            .clip(shape)
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.background)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(4.dp),
    ) {
        Box {
            FileThumb(file, Modifier.fillMaxWidth().aspectRatio(0.76f).clip(RoundedCornerShape(8.dp)))
            if (selected) SelectedMark(Modifier.align(Alignment.TopEnd).padding(4.dp))
        }
        Text(file.name, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(file.kind(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        ReadingProgress(ocr)
    }
}

@Composable
private fun SelectedMark(modifier: Modifier) =
    Icon(Icons.Filled.CheckCircle, "Selected", tint = MaterialTheme.colorScheme.primary, modifier = modifier.size(22.dp))

@Composable
private fun ReadingProgress(ocr: Pair<Int, Int>?) {
    if (ocr == null) return
    LinearProgressIndicator(progress = { ocr.first.toFloat() / ocr.second.coerceAtLeast(1) }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
    Text("Reading text ${ocr.first}/${ocr.second}", style = MaterialTheme.typography.labelSmall)
}

/** The first page where there is one, otherwise the icon of the file type. */
@Composable
private fun FileThumb(file: HomeFile, modifier: Modifier) {
    val context = LocalContext.current
    val app = PaperLensApp.from(context)
    val picture: File? = when (file) {
        is HomeFile.Scan -> file.doc.pages.firstOrNull()?.let { app.store.pageFile(file.doc.id, it.rendered) }
        is HomeFile.Opened -> when (file.item.format) {
            DocFormat.IMAGE -> app.library.file(file.item)
            DocFormat.PDF -> produceState<File?>(null, file.item.id, file.item.size, file.item.edited) {
                value = PdfThumbs.get(context, app.library.file(file.item), file.item.id)
            }.value
            else -> null
        }
    }
    if (picture != null) {
        PageImage(picture, modifier, maxSide = 400, contentScale = ContentScale.Crop)
    } else {
        Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
            val icon = if (file is HomeFile.Opened) iconFor(file.item.format) else iconFor(DocFormat.IMAGE)
            Icon(icon, null, Modifier.fillMaxSize(0.45f), tint = MaterialTheme.colorScheme.primary)
        }
    }
}

private fun iconFor(f: DocFormat): ImageVector = when (f) {
    DocFormat.PDF -> Icons.Filled.PictureAsPdf
    DocFormat.DOCX, DocFormat.DOC, DocFormat.ODT, DocFormat.RTF -> Icons.Filled.Description
    DocFormat.PPTX, DocFormat.PPT, DocFormat.ODP -> Icons.Filled.Slideshow
    DocFormat.XLSX, DocFormat.XLS, DocFormat.ODS, DocFormat.CSV -> Icons.Filled.TableChart
    DocFormat.EPUB -> Icons.AutoMirrored.Filled.MenuBook
    DocFormat.IMAGE -> Icons.Filled.Image
    else -> Icons.AutoMirrored.Filled.Article
}

/** Small pictures of the first page of PDFs, kept in the cache folder. */
private object PdfThumbs {
    private val lock = Mutex() // Android's PDF renderer handles one file at a time

    /** Null when the PDF is locked with a password or damaged. */
    suspend fun get(context: Context, pdf: File, id: String): File? = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "thumbs").apply { mkdirs() }
        val out = File(dir, "$id-${pdf.lastModified()}.jpg")
        lock.withLock {
            if (out.exists()) return@withLock out
            runCatching {
                ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                    PdfRenderer(fd).use { renderer ->
                        renderer.openPage(0).use { page ->
                            val scale = 400f / maxOf(page.width, page.height)
                            val bmp = Bitmap.createBitmap((page.width * scale).toInt().coerceAtLeast(1), (page.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                            bmp.eraseColor(Color.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            dir.listFiles { f -> f.name.startsWith("$id-") }?.forEach { it.delete() }
                            ImageUtils.saveJpeg(bmp, out, 85)
                            bmp.recycle()
                        }
                    }
                }
                out
            }.getOrNull()
        }
    }
}
