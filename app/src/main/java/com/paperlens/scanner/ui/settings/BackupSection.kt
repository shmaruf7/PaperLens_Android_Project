package com.paperlens.scanner.ui.settings

import android.accounts.AccountManager
import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.AccountPicker
import com.paperlens.scanner.PaperLensApp
import com.paperlens.scanner.backup.Backup
import com.paperlens.scanner.ui.common.ConfirmDialog
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/** Returns a function that lets the person choose a Google account and allow the backup. It then starts by itself. */
@Composable
fun rememberGoogleSignIn(onError: (String) -> Unit): () -> Unit {
    val context = LocalContext.current
    val backup = PaperLensApp.from(context).backup
    val scope = rememberCoroutineScope()
    var account by rememberSaveable { mutableStateOf("") }

    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        // The answer is read even when it is not OK, because it can hold Google's reason.
        runCatching { Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(result.data) }
            .onSuccess { if (it.accessToken != null) backup.signedIn(account) else onError("Google Drive was not allowed, so nothing is backed up.") }
            .onFailure { onError(if (result.resultCode == Activity.RESULT_CANCELED && result.data == null) "Sign-in was cancelled." else Backup.explain(context, it)) }
    }
    val choose = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val name = result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)
        if (result.resultCode == Activity.RESULT_OK && name != null) {
            account = name
            scope.launch {
                try {
                    val question = backup.authorize(name)
                    if (question == null) backup.signedIn(name) else consent.launch(IntentSenderRequest.Builder(question.intentSender).build())
                } catch (e: Exception) { onError(Backup.explain(context, e)) }
            }
        }
    }
    return {
        val options = AccountPicker.AccountChooserOptions.Builder().setAllowableAccountsTypes(listOf("com.google")).setAlwaysShowAccountPicker(true).build()
        runCatching { choose.launch(AccountPicker.newChooseAccountIntent(options)) }.onFailure { onError("Google Play services is missing or too old on this phone.") }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BackupSection() {
    val context = LocalContext.current
    val backup = PaperLensApp.from(context).backup
    val scope = rememberCoroutineScope()
    val s by backup.status.collectAsState()
    var message by remember { mutableStateOf<String?>(null) }
    var askDelete by remember { mutableStateOf(false) }
    val signIn = rememberGoogleSignIn { message = it }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Google account and backup", style = MaterialTheme.typography.titleMedium)
        val account = s.account
        if (account == null) {
            Text(
                "Sign in to keep a copy of your files and settings in your own Google Drive. After you reinstall PaperLens or change your phone, sign in again and everything comes back.",
                style = MaterialTheme.typography.bodySmall,
            )
            Button(onClick = { message = null; signIn() }) {
                Icon(Icons.Filled.AccountCircle, null, Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)); Text("Sign in with Google")
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.AccountCircle, null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(account)
                    Text(
                        when {
                            s.running -> s.progress
                            s.lastBackup > 0 -> "Last backup: " + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(s.lastBackup))
                            else -> "No backup yet"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            if (s.running) LinearProgressIndicator(Modifier.fillMaxWidth())
            s.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Automatic backup only on Wi-Fi")
                    Text("\"Back up now\" also uses mobile data.", style = MaterialTheme.typography.bodySmall)
                }
                Switch(s.wifiOnly, backup::setWifiOnly)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (s.signInAgain) Button(onClick = { message = null; signIn() }) { Text("Sign in again") }
                else OutlinedButton(onClick = { message = null; backup.runNow() }, enabled = !s.running) { Text("Back up now") }
                OutlinedButton(onClick = { message = null; backup.signOut() }, enabled = !s.running) { Text("Sign out") }
                TextButton(onClick = { askDelete = true }, enabled = !s.running) { Text("Delete the backup") }
            }
            Text(
                "The backup holds your scans, opened files and settings with the Gemini key, in a hidden folder of your Drive that only PaperLens can open.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        // Can be copied, because it can hold values that Google Cloud asks for.
        message?.let { SelectionContainer { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) } }
    }

    if (askDelete) ConfirmDialog(
        "Delete the backup in Google Drive?",
        "The copy of your files and settings in Drive is deleted for good and you are signed out. The files on this phone stay.",
        "Delete",
        onConfirm = {
            scope.launch {
                message = try { backup.deleteOnline(); "The backup was deleted." } catch (e: Exception) { Backup.explain(context, e) }
            }
        },
        onDismiss = { askDelete = false },
    )
}
