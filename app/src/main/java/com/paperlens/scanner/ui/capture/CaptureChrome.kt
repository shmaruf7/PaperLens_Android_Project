package com.paperlens.scanner.ui.capture

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** Black camera layout: preview on top and controls below, or side by side in landscape. */
@Composable
fun CaptureLayout(
    preview: @Composable BoxScope.(viewRatio: Float) -> Unit,
    controls: @Composable () -> Unit,
) = MaterialTheme(colorScheme = darkColorScheme()) { // always on black, whatever the app theme is
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding()) {
        if (maxWidth > maxHeight) {
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.fillMaxHeight().aspectRatio(4f / 3f, matchHeightConstraintsFirst = true)) { preview(4f / 3f) }
                Column(
                    Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(8.dp),
                    verticalArrangement = Arrangement.Center,
                ) { controls() }
            }
        } else {
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.weight(1f, fill = false).aspectRatio(3f / 4f)) { preview(3f / 4f) }
                Column(Modifier.fillMaxWidth().padding(12.dp)) { controls() }
            }
        }
    }
}

@Composable
fun CaptureTopBar(title: String, camera: CameraHandle, onClose: () -> Unit) {
    var torch by remember(camera.ready) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.45f)).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Close", tint = Color.White) }
        Text(title, Modifier.weight(1f), color = Color.White, style = MaterialTheme.typography.titleMedium)
        if (camera.hasTorch) {
            IconButton(onClick = { torch = !torch; camera.setTorch(torch) }) {
                Icon(if (torch) Icons.Filled.FlashOn else Icons.Filled.FlashOff, if (torch) "Light off" else "Light on", tint = Color.White)
            }
        }
    }
}

@Composable
fun ShutterButton(enabled: Boolean, busy: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(74.dp).clip(CircleShape).border(4.dp, if (enabled) Color.White else Color.Gray, CircleShape)
            .clickable(enabled = enabled, onClick = onClick).semantics { contentDescription = "Take photo" }.padding(9.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(34.dp), color = Color.White)
        else Box(Modifier.fillMaxSize().background(if (enabled) Color.White else Color.Gray, CircleShape))
    }
}
