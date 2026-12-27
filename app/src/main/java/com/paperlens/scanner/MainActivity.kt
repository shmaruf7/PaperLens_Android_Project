package com.paperlens.scanner

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.content.IntentCompat
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.paperlens.scanner.ui.AppNav
import com.paperlens.scanner.ui.theme.PaperLensTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = PaperLensApp.from(this)
        // After a rotation the same intent comes again, but the file is already open.
        val incoming = if (savedInstanceState == null) incomingFile(intent) else null
        setContent {
            val settings by app.settings.state.collectAsState()
            PaperLensTheme(darkOverride = settings.darkTheme) {
                AppNav(incoming)
            }
        }
    }

    /** A file that another app opens with or shares to PaperLens. */
    private fun incomingFile(intent: Intent?): Uri? {
        val uri = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            else -> null
        }
        return uri?.takeIf { it.scheme == "content" && (intent!!.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0 }
    }
}
