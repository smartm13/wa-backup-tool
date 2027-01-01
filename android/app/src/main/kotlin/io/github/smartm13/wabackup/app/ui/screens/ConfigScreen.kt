package io.github.smartm13.wabackup.app.ui.screens

import android.content.ActivityNotFoundException
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.smartm13.wabackup.app.BuildConfig
import io.github.smartm13.wabackup.app.data.AppUpdater
import io.github.smartm13.wabackup.app.data.EngineSession
import io.github.smartm13.wabackup.app.data.UpdateStatus
import io.github.smartm13.wabackup.app.data.VaultState
import io.github.smartm13.wabackup.app.data.release
import io.github.smartm13.wabackup.app.di.AppGraph
import io.github.smartm13.wabackup.app.ui.components.ChoiceCard
import io.github.smartm13.wabackup.app.ui.components.ConfirmDialog
import io.github.smartm13.wabackup.app.ui.components.ConfirmationCheckbox
import io.github.smartm13.wabackup.app.ui.components.EnterPassphraseDialog
import io.github.smartm13.wabackup.app.ui.components.LoadingRow
import io.github.smartm13.wabackup.app.ui.components.MetricRow
import io.github.smartm13.wabackup.app.ui.components.NewPassphraseDialog
import io.github.smartm13.wabackup.app.ui.components.Notice
import io.github.smartm13.wabackup.app.ui.components.PathText
import io.github.smartm13.wabackup.app.ui.components.ProtectCredentialsDialog
import io.github.smartm13.wabackup.app.ui.components.ScrollingColumn
import io.github.smartm13.wabackup.app.ui.components.SecondaryButton
import io.github.smartm13.wabackup.app.ui.components.SecretField
import io.github.smartm13.wabackup.app.ui.components.SectionCard
import io.github.smartm13.wabackup.app.ui.components.StatusPill
import io.github.smartm13.wabackup.app.ui.components.SupportingText
import io.github.smartm13.wabackup.app.ui.components.Tone
import io.github.smartm13.wabackup.app.ui.formatTimestamp
import io.github.smartm13.wabackup.app.ui.providerLabel
import io.github.smartm13.wabackup.format.ConfigBundle
import io.github.smartm13.wabackup.format.DriveCredentials
import io.github.smartm13.wabackup.format.formatBytes
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

@Composable
fun ConfigScreen(graph: AppGraph, session: EngineSession) {
    val viewModel = screenViewModel { ConfigViewModel(session) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val vault by session.vault.state.collectAsStateWithLifecycle()

    ScrollingColumn {
        Text("Config", style = MaterialTheme.typography.headlineSmall)
        TransferSetupCard(viewModel, state, vault)
        DriveCard(viewModel, state, vault)
        SavedStateCard(session, viewModel, state, vault)
        AppUpdatesCard(graph)
    }
}

@Composable
private fun MessageNotice(message: CardMessage?) {
    if (message != null) Notice(message.text, if (message.isError) Tone.ERROR else Tone.VERIFIED)
}

// ---------------------------------------------------------------------- transfer setup

private enum class ExportTarget { FILE, CODE }

@Composable
private fun TransferSetupCard(viewModel: ConfigViewModel, state: ConfigUiState, vault: VaultState) {
    val context = LocalContext.current
    var exportTarget by rememberSaveable { mutableStateOf<ExportTarget?>(null) }
    var pasting by rememberSaveable { mutableStateOf(false) }
    // Holds credentials, so it is deliberately not saved across process death.
    var pendingFile by remember { mutableStateOf<JsonObject?>(null) }

    val createFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val bundle = pendingFile
        pendingFile = null
        when {
            uri == null -> Unit
            bundle != null -> viewModel.writeExport(context.contentResolver, uri, bundle)
            else -> viewModel.showTransferMessage("The export was interrupted, so the new file is empty. Export again.", isError = true)
        }
    }
    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.readImport(context.contentResolver, uri)
    }

    SectionCard(title = "Transfer setup", icon = Icons.Outlined.SwapHoriz) {
        SupportingText(
            "Copy settings and connections to another phone or to the command-line tool. This does not include WhatsApp " +
                "data, job history or unfinished transfers.",
        )
        Text("Export", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SecondaryButton("Save .wacfg file", onClick = { exportTarget = ExportTarget.FILE }, enabled = !state.transferBusy)
            SecondaryButton("Copy transfer code", onClick = { exportTarget = ExportTarget.CODE }, enabled = !state.transferBusy)
        }
        Text("Import", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // Providers rarely know the .wacfg type, so filtering would hide the file.
            SecondaryButton("Choose .wacfg file", onClick = { openFile.launch(arrayOf("*/*")) }, enabled = !state.transferBusy)
            SecondaryButton("Paste code", onClick = { pasting = true }, enabled = !state.transferBusy)
        }
        if (state.transferBusy) LoadingRow("Working…")
        MessageNotice(state.transferMessage)
    }

    exportTarget?.let { target ->
        ExportDialogs(
            remotes = state.storedRemotes,
            vault = vault,
            onDismiss = { exportTarget = null },
            onExport = { remoteNames, passphrase ->
                exportTarget = null
                viewModel.export(remoteNames, passphrase) { bundle ->
                    when (target) {
                        ExportTarget.FILE -> {
                            pendingFile = bundle
                            createFile.launch("wa-backup-setup.wacfg")
                        }
                        ExportTarget.CODE -> {
                            val code = ConfigBundle.encodeCompactTransferCode(bundle)
                            copyToClipboard(context, "WA Backup setup", code, sensitive = true)
                            viewModel.showTransferMessage("Code copied. On the other phone, open Config and choose Paste code.")
                        }
                    }
                }
            },
        )
    }
    if (pasting) {
        PasteCodeDialog(
            onDismiss = { pasting = false },
            onContinue = {
                pasting = false
                viewModel.readImport(it)
            },
        )
    }
    if (state.lockedImport != null) {
        EnterPassphraseDialog(
            title = "Protected setup",
            explanation = "Enter the passphrase chosen when this setup was exported.",
            confirmLabel = "Open",
            error = state.importError,
            busy = state.transferBusy,
            onConfirm = viewModel::unlockImport,
            onDismiss = viewModel::cancelImport,
        )
    }
    state.importPreview?.let { ImportPreviewDialogs(it, vault, viewModel) }
}

/** First what to include, then how to protect it. Lists every stored remote: nothing is exported unseen. */
@Composable
private fun ExportDialogs(
    remotes: List<StoredRemote>,
    vault: VaultState,
    onDismiss: () -> Unit,
    onExport: (remoteNames: List<String>, passphrase: String?) -> Unit,
) {
    var chosen by rememberSaveable { mutableStateOf(remotes.filter { it.isDrive }.map { it.name }) }
    var protecting by rememberSaveable { mutableStateOf(false) }
    if (protecting) {
        NewPassphraseDialog(
            title = "Protect this setup",
            explanation = "You enter this passphrase on the other phone. It cannot be recovered.",
            confirmLabel = "Export",
            unprotectedLabel = "Export without a passphrase",
            unprotectedWarning = if (chosen.isNotEmpty()) {
                "Anyone who gets this setup can use these connections: ${chosen.joinToString()}."
            } else {
                "Anyone who gets this setup can read your settings."
            },
            onConfirm = { onExport(chosen, it) },
            onDismiss = onDismiss,
        )
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("What to export") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Settings: storage type, backup folder and shard size.")
                when {
                    remotes.isNotEmpty() -> {
                        Text("Saved connections to include, with their sign-in details:")
                        remotes.forEach { remote ->
                            ConfirmationCheckbox(
                                "${remote.name} · ${remoteTypeLabel(remote.type)}",
                                remote.name in chosen,
                                { include -> chosen = if (include) chosen + remote.name else chosen - remote.name },
                            )
                        }
                    }
                    vault == VaultState.LOCKED ->
                        SupportingText("Unlock your saved connections first if you want to include them.")
                    vault == VaultState.CORRUPT ->
                        SupportingText("Your saved connections are damaged, so they cannot be included.")
                    else -> SupportingText("There are no saved connections to include.")
                }
            }
        },
        confirmButton = { TextButton(onClick = { protecting = true }) { Text("Continue") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private fun remoteTypeLabel(type: String): String =
    if (type == DriveCredentials.DRIVE_TYPE) "Google Drive" else "${type.ifEmpty { "unknown type" }} (command line only)"

@Composable
private fun PasteCodeDialog(onDismiss: () -> Unit, onContinue: (String) -> Unit) {
    var code by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Paste transfer code") },
        text = {
            OutlinedTextField(
                value = code,
                onValueChange = { code = it },
                label = { Text("${ConfigBundle.COMPACT_PREFIX}…") },
                maxLines = 5,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = { onContinue(code) }, enabled = code.isNotBlank()) { Text("Continue") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ImportPreviewDialogs(preview: ImportPreview, vault: VaultState, viewModel: ConfigViewModel) {
    var replace by rememberSaveable { mutableStateOf(false) }
    var protecting by rememberSaveable { mutableStateOf(false) }
    val remotes = preview.payload.rcloneRemotes
    val blocked = remotes.isNotEmpty() && (vault == VaultState.LOCKED || vault == VaultState.CORRUPT)

    if (protecting) {
        ProtectCredentialsDialog(onConfirm = { viewModel.applyImport(replace, it) }, onDismiss = { protecting = false })
        return
    }
    AlertDialog(
        onDismissRequest = viewModel::cancelImport,
        title = { Text("Apply this setup?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MetricRow("From", preview.payload.sourceHost.ifEmpty { "Unknown" })
                MetricRow("Exported", formatTimestamp(preview.payload.exportedAt) ?: "Unknown")
                HorizontalDivider()
                val new = preview.newSettings
                val old = preview.currentSettings
                ChangedSetting("Storage", old.defaultProvider.let(::storageName), new.defaultProvider.let(::storageName))
                ChangedSetting("Backup folder", old.defaultMasterDir, new.defaultMasterDir)
                ChangedSetting("Connection", old.defaultRcloneRemote, new.defaultRcloneRemote)
                ChangedSetting("Shard size", "${old.defaultShardMib} MiB", "${new.defaultShardMib} MiB")
                if (new == old) SupportingText("The settings are the same as on this phone.")
                if (remotes.isNotEmpty()) {
                    HorizontalDivider()
                    remotes.forEach { (name, section) ->
                        MetricRow(name, remoteTypeLabel(section["type"].orEmpty()))
                    }
                }
                if (preview.conflicts.isNotEmpty()) {
                    Text("Already on this phone: ${preview.conflicts.joinToString()}")
                    ChoiceCard("Keep the ones on this phone", selected = !replace, onSelect = { replace = false })
                    ChoiceCard("Replace them", selected = replace, onSelect = { replace = true })
                }
                if (blocked) {
                    val action = if (vault == VaultState.CORRUPT) "Reset" else "Unlock"
                    Notice("$action your saved connections in the Google Drive card first, then import again.", Tone.WARNING)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (remotes.isNotEmpty() && vault == VaultState.EMPTY) protecting = true else viewModel.applyImport(replace, null)
                },
                enabled = !blocked,
            ) { Text("Apply") }
        },
        dismissButton = { TextButton(onClick = viewModel::cancelImport) { Text("Cancel") } },
    )
}

private fun storageName(provider: String): String = if (provider.isEmpty()) "" else providerLabel(provider)

@Composable
private fun ChangedSetting(label: String, old: String, new: String) {
    if (old != new) MetricRow(label, "${old.ifEmpty { "Not set" }} → ${new.ifEmpty { "Not set" }}")
}

// ---------------------------------------------------------------------- Google Drive

@Composable
private fun DriveCard(viewModel: ConfigViewModel, state: ConfigUiState, vault: VaultState) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var form by remember { mutableStateOf<SignInRequestForm?>(null) }
    var formOpen by rememberSaveable { mutableStateOf(false) }
    var unlocking by rememberSaveable { mutableStateOf(false) }
    var confirmReset by rememberSaveable { mutableStateOf(false) }
    var confirmCorruptReset by rememberSaveable { mutableStateOf(false) }
    var removing by rememberSaveable { mutableStateOf<String?>(null) }
    var openedUrl by rememberSaveable { mutableStateOf<String?>(null) }
    /** Waits for the user to choose how credentials are stored. */
    var unprotected by remember { mutableStateOf<SignInRequestForm?>(null) }

    SectionCard(title = "Google Drive", icon = Icons.Outlined.Cloud) {
        if (vault == VaultState.LOCKED) {
            Notice("Connections were found on this phone. Enter your passphrase to use them.", Tone.WARNING, title = "Locked") {
                TextButton(onClick = { unlocking = true }) { Text("Unlock") }
            }
        } else if (vault == VaultState.CORRUPT) {
            Notice(
                "The file auth_store.wacfg in the state folder cannot be read, so Google Drive cannot be used. Your backups are not affected." +
                    state.vaultProblem?.let { "\n\nReason: $it" }.orEmpty(),
                Tone.WARNING,
                title = "Saved connections are damaged",
            ) {
                TextButton(onClick = { confirmCorruptReset = true }) { Text("Backup corrupt file & Reset Vault") }
            }
        } else {
            if (state.remotes.isEmpty()) SupportingText("Not connected. You need a Google Cloud OAuth client of type Desktop app.")
            state.remotes.forEach { name ->
                RemoteRow(
                    name = name,
                    testing = name in state.testing,
                    result = state.testResults[name],
                    onTest = { viewModel.testConnection(name) },
                    onReconnect = {
                        scope.launch {
                            form = viewModel.formFor(name)
                            formOpen = form != null
                        }
                    },
                    onRemove = { removing = name },
                )
                HorizontalDivider()
            }
            SecondaryButton(
                if (state.remotes.isEmpty()) "Connect Google Drive" else "Add another connection",
                onClick = {
                    form = null
                    formOpen = true
                },
                enabled = !state.signInBusy,
            )
        }
        MessageNotice(state.driveMessage)
    }

    if (formOpen) {
        ConnectDialog(
            existing = form,
            takenNames = state.storedRemotes.map { it.name },
            onDismiss = { formOpen = false },
            onConnect = {
                formOpen = false
                if (vault == VaultState.EMPTY) unprotected = it else viewModel.connect(it, null)
            },
        )
    }
    unprotected?.let { waiting ->
        ProtectCredentialsDialog(
            onConfirm = { passphrase ->
                unprotected = null
                viewModel.connect(waiting, passphrase)
            },
            onDismiss = { unprotected = null },
        )
    }
    state.signInUrl?.let { url ->
        LaunchedEffect(url) {
            // Not again after a rotation.
            if (openedUrl != url) {
                openedUrl = url
                openInBrowser(context, url)
            }
        }
        SignInDialog(
            state = state,
            onReopen = { openInBrowser(context, url) },
            onComplete = viewModel::completeSignIn,
            onCancel = viewModel::cancelSignIn,
        )
    }

    LaunchedEffect(vault) { if (vault != VaultState.LOCKED) unlocking = false }
    if (unlocking) {
        EnterPassphraseDialog(
            title = "Unlock saved connections",
            explanation = "The passphrase you chose when you first connected Google Drive on this phone.",
            confirmLabel = "Unlock",
            error = state.unlockError,
            busy = state.unlocking,
            onConfirm = viewModel::unlockVault,
            onDismiss = { unlocking = false },
            onForgotten = {
                unlocking = false
                confirmReset = true
            },
        )
    }
    if (confirmReset) {
        ConfirmDialog(
            title = "Remove saved connections?",
            text = "Without the passphrase they cannot be opened. Your backups are not affected, but you have to connect " +
                "Google Drive again.",
            confirmLabel = "Remove",
            destructive = true,
            onConfirm = {
                confirmReset = false
                viewModel.resetVault()
            },
            onDismiss = { confirmReset = false },
        )
    }
    if (confirmCorruptReset) {
        ConfirmDialog(
            title = "Reset saved connections?",
            text = "The damaged file is renamed to auth_store.wacfg.corrupt_ followed by the time, and stays in the same folder. " +
                "You then connect Google Drive again or import a setup file.",
            confirmLabel = "Back up and reset",
            destructive = true,
            onConfirm = {
                confirmCorruptReset = false
                viewModel.backUpAndResetVault()
            },
            onDismiss = { confirmCorruptReset = false },
        )
    }
    removing?.let { name ->
        ConfirmDialog(
            title = "Remove $name?",
            text = "This phone forgets the sign-in. Backups in Google Drive stay. Unfinished transfers that use this " +
                "connection cannot continue until you add it again under the same name.",
            confirmLabel = "Remove",
            destructive = true,
            onConfirm = {
                removing = null
                viewModel.removeRemote(name)
            },
            onDismiss = { removing = null },
        )
    }
}

@Composable
private fun RemoteRow(
    name: String,
    testing: Boolean,
    result: CardMessage?,
    onTest: () -> Unit,
    onReconnect: () -> Unit,
    onRemove: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(name, style = MaterialTheme.typography.titleSmall)
        when {
            testing -> LoadingRow("Checking…")
            result == null -> SupportingText("Saved · not tested yet")
            else -> StatusPill(result.text, if (result.isError) Tone.ERROR else Tone.VERIFIED)
        }
        FlowRow {
            TextButton(onClick = onTest, enabled = !testing) { Text("Test connection") }
            TextButton(onClick = onReconnect) { Text("Reconnect") }
            TextButton(onClick = onRemove) { Text("Remove") }
        }
    }
}

/** The characters that rclone allows in a remote name. */
private val REMOTE_NAME = Regex("[A-Za-z0-9_.+@][A-Za-z0-9_.+@ -]*(?<! )")

@Composable
private fun ConnectDialog(
    existing: SignInRequestForm?,
    takenNames: List<String>,
    onDismiss: () -> Unit,
    onConnect: (SignInRequestForm) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(existing?.remoteName ?: "gdrive") }
    var clientId by rememberSaveable { mutableStateOf(existing?.clientId.orEmpty()) }
    var clientSecret by remember { mutableStateOf(existing?.clientSecret.orEmpty()) }
    val nameError = when {
        existing != null -> null
        !REMOTE_NAME.matches(name) -> "Use letters, digits and . _ - only"
        name in takenNames -> "This name is already used. Reconnect it instead."
        else -> null
    }
    val clientIdOk = clientId.trim().endsWith(".apps.googleusercontent.com")

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existing == null) "Connect Google Drive" else "Reconnect ${existing.remoteName}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SupportingText(
                    "In Google Cloud Console, enable the Google Drive API and create an OAuth client of type Desktop app. " +
                        "Use the same client as the command-line tool so that both see the same backups.",
                )
                if (existing == null) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Connection name") },
                        singleLine = true,
                        isError = nameError != null,
                        supportingText = nameError?.let { { Text(it) } },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedTextField(
                    value = clientId,
                    onValueChange = { clientId = it },
                    label = { Text("Client ID") },
                    singleLine = true,
                    isError = clientId.isNotBlank() && !clientIdOk,
                    supportingText = { Text("Ends with .apps.googleusercontent.com") },
                    modifier = Modifier.fillMaxWidth(),
                )
                SecretField(clientSecret, { clientSecret = it }, "Client secret")
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConnect(SignInRequestForm(name, clientId.trim(), clientSecret.trim())) },
                enabled = nameError == null && clientIdOk && clientSecret.isNotBlank(),
            ) { Text("Continue to Google") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun SignInDialog(
    state: ConfigUiState,
    onReopen: () -> Unit,
    onComplete: (String) -> Unit,
    onCancel: () -> Unit,
) {
    var pasted by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = {}, // Touching outside must not abort the sign-in.
        title = { Text("Sign in with Google") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LoadingRow("Waiting for the browser…")
                SupportingText(
                    "After you allow access, the page finishes by itself. If it keeps loading or shows an error, copy its full " +
                        "address, which starts with http://127.0.0.1, and paste it here.",
                )
                OutlinedTextField(
                    value = pasted,
                    onValueChange = { pasted = it },
                    label = { Text("Address from the browser") },
                    singleLine = true,
                    isError = state.signInError != null,
                    supportingText = state.signInError?.let { { Text(it) } },
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(onClick = onReopen) { Text("Open the page again") }
            }
        },
        confirmButton = {
            TextButton(onClick = { onComplete(pasted) }, enabled = pasted.isNotBlank() && !state.signInBusy) { Text("Use address") }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } },
    )
}

private fun openInBrowser(context: Context, url: String, clipLabel: String = "Google sign-in address") {
    try {
        CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(context, url.toUri())
    } catch (_: ActivityNotFoundException) {
        // No browser here: the address can still be opened on another device (and, for a sign-in, pasted back).
        copyToClipboard(context, clipLabel, url)
    }
}

// ---------------------------------------------------------------------- saved state

@Composable
private fun SavedStateCard(session: EngineSession, viewModel: ConfigViewModel, state: ConfigUiState, vault: VaultState) {
    val lists by session.jobs.lists.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { viewModel.checkStateFolder() }

    SectionCard(
        title = "Saved state on this phone",
        icon = Icons.Outlined.Folder,
        trailing = {
            when (state.stateWritable) {
                true -> StatusPill("Writable", Tone.VERIFIED)
                false -> StatusPill("Not writable", Tone.ERROR)
                null -> Unit
            }
        },
    ) {
        PathText(session.stateDir.toString())
        lists?.let { jobs ->
            val error = jobs.error
            if (error == null) {
                MetricRow("Jobs in history", "${jobs.history.size + jobs.queued.size + listOfNotNull(jobs.active).size}")
            } else {
                Notice(error, Tone.ERROR)
            }
        }
        MetricRow(
            "Saved connections",
            when (vault) {
                VaultState.EMPTY -> "None"
                VaultState.LOCKED -> "Locked"
                VaultState.OPEN -> "${state.storedRemotes.size}"
                VaultState.CORRUPT -> "Damaged"
            },
        )
        SupportingText(
            "This folder stays on the phone when you uninstall the app. After reinstalling, allow All Files Access and your " +
                "settings, job history and unfinished transfers are found again. Encrypted connections need your passphrase. " +
                "Deleting the folder removes all of this, but not your backups.",
        )
    }
}

// ---------------------------------------------------------------------- updates

@Composable
private fun AppUpdatesCard(graph: AppGraph) {
    val context = LocalContext.current
    val updater = graph.appUpdater
    val status by updater.status.collectAsStateWithLifecycle()

    SectionCard(title = "App & updates", icon = Icons.Outlined.SystemUpdate, trailing = { UpdateStatusPill(status) }) {
        MetricRow("Installed version", "v${BuildConfig.VERSION_NAME}")
        status.release?.let { release ->
            MetricRow("New version", "v${release.versionName}, ${formatBytes(release.apkSizeBytes)}")
            val notes = remember(release) { previewOf(release.releaseNotes) }
            if (notes.isNotEmpty()) {
                Text("What's new", style = MaterialTheme.typography.titleSmall)
                SupportingText(notes)
            }
            if (release.checksumUrl == null) {
                SupportingText("This release has no checksum. Android still checks that it is signed with the same key as this app.")
            }
        }
        UpdateActions(graph, status)
        (status as? UpdateStatus.Failed)?.let { Notice(it.message, Tone.ERROR, title = "Could not check for updates") }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SecondaryButton(
                "Check for updates",
                onClick = updater::checkNow,
                enabled = status !is UpdateStatus.Checking && status !is UpdateStatus.Downloading,
            )
            TextButton(onClick = { openInBrowser(context, AppUpdater.RELEASES_URL, "WA Backup Tool releases") }) {
                Text("Open Releases on GitHub")
            }
        }
    }
}

@Composable
private fun UpdateStatusPill(status: UpdateStatus) = when (status) {
    UpdateStatus.Idle -> StatusPill("Not checked", Tone.NEUTRAL)
    UpdateStatus.Checking -> StatusPill("Checking…", Tone.ACTIVE)
    UpdateStatus.UpToDate -> StatusPill("Up to date", Tone.VERIFIED)
    is UpdateStatus.Available -> StatusPill("v${status.info.versionName} available", Tone.ACTIVE)
    is UpdateStatus.Downloading -> StatusPill("Downloading…", Tone.ACTIVE)
    is UpdateStatus.ReadyToInstall -> StatusPill("v${status.info.versionName} ready", Tone.VERIFIED)
    is UpdateStatus.Failed -> StatusPill("Check failed", Tone.ERROR)
}

private const val NOTES_PREVIEW_LINES = 6

/** The first lines of Markdown release notes, without the markup that would only be noise here. */
private fun previewOf(markdown: String): String {
    val lines = markdown.lines()
        .map { it.trim().trimStart('#').replace("**", "").replace("`", "").trim() }
        .filter { it.isNotEmpty() }
    return lines.take(NOTES_PREVIEW_LINES).joinToString("\n") + if (lines.size > NOTES_PREVIEW_LINES) "\n…" else ""
}
