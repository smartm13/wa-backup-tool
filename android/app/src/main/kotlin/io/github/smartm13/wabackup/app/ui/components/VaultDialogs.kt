package io.github.smartm13.wabackup.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

// Secrets are kept in `remember`, not `rememberSaveable`, so that they are never written to saved state.

/** Asks for a new passphrase twice, or an explicit choice to go without one. */
@Composable
fun NewPassphraseDialog(
    title: String,
    explanation: String,
    confirmLabel: String,
    unprotectedLabel: String,
    unprotectedWarning: String,
    onConfirm: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    var passphrase by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }
    var unprotected by remember { mutableStateOf(false) }
    val mismatch = repeated.isNotEmpty() && repeated != passphrase
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(explanation)
                if (!unprotected) {
                    SecretField(passphrase, { passphrase = it }, "Passphrase")
                    SecretField(
                        repeated,
                        { repeated = it },
                        "Repeat passphrase",
                        error = if (mismatch) "The passphrases do not match" else null,
                    )
                }
                ConfirmationCheckbox(unprotectedLabel, unprotected, { unprotected = it })
                if (unprotected) Notice(unprotectedWarning, Tone.WARNING)
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(if (unprotected) null else passphrase) },
                enabled = unprotected || (passphrase.isNotEmpty() && passphrase == repeated),
            ) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun EnterPassphraseDialog(
    title: String,
    explanation: String,
    confirmLabel: String,
    error: String?,
    busy: Boolean,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
    onForgotten: (() -> Unit)? = null,
) {
    var passphrase by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(explanation)
                SecretField(passphrase, { passphrase = it }, "Passphrase", error = error)
                if (busy) LoadingRow("Checking…")
                if (onForgotten != null) TextButton(onClick = onForgotten) { Text("I lost the passphrase") }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(passphrase) }, enabled = passphrase.isNotEmpty() && !busy) {
                Text(confirmLabel)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun ProtectCredentialsDialog(onConfirm: (String?) -> Unit, onDismiss: () -> Unit) = NewPassphraseDialog(
    title = "Protect saved connections",
    explanation = "Google Drive sign-ins are kept in Documents/WABackupTool so that they survive reinstalling this " +
        "app. Choose a passphrase to encrypt them. This phone remembers it; you need it again only after a reinstall.",
    confirmLabel = "Continue",
    unprotectedLabel = "Store without encryption",
    unprotectedWarning = "Any app with access to your files could read your Google Drive sign-in.",
    onConfirm = onConfirm,
    onDismiss = onDismiss,
)
