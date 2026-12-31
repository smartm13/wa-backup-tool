package io.github.smartm13.wabackup.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.smartm13.wabackup.app.data.EngineSession
import io.github.smartm13.wabackup.app.data.PermissionHelper
import io.github.smartm13.wabackup.app.data.whatsAppDestinationFor
import io.github.smartm13.wabackup.app.di.AppGraph
import io.github.smartm13.wabackup.app.ui.components.ChoiceCard
import io.github.smartm13.wabackup.app.ui.components.ConfirmationCheckbox
import io.github.smartm13.wabackup.app.ui.components.DetailScaffold
import io.github.smartm13.wabackup.app.ui.components.FolderBrowserDialog
import io.github.smartm13.wabackup.app.ui.components.LoadingRow
import io.github.smartm13.wabackup.app.ui.components.MetricRow
import io.github.smartm13.wabackup.app.ui.components.Notice
import io.github.smartm13.wabackup.app.ui.components.PathText
import io.github.smartm13.wabackup.app.ui.components.PrimaryButton
import io.github.smartm13.wabackup.app.ui.components.SecondaryButton
import io.github.smartm13.wabackup.app.ui.components.SectionCard
import io.github.smartm13.wabackup.app.ui.components.SpaceBudgetCard
import io.github.smartm13.wabackup.app.ui.components.StatusPill
import io.github.smartm13.wabackup.app.ui.components.SupportingText
import io.github.smartm13.wabackup.app.ui.components.Tone
import io.github.smartm13.wabackup.app.ui.files
import io.github.smartm13.wabackup.app.ui.formatTimestamp
import io.github.smartm13.wabackup.app.ui.providerLabel
import io.github.smartm13.wabackup.app.ui.variantLabel
import io.github.smartm13.wabackup.engine.api.MergeStrategy
import io.github.smartm13.wabackup.format.BackupState
import io.github.smartm13.wabackup.format.BackupSummary
import io.github.smartm13.wabackup.format.formatBytes

@Composable
fun RestoreWizardScreen(
    graph: AppGraph,
    session: EngineSession,
    onClose: () -> Unit,
    onOpenConfig: () -> Unit,
    onOpenChecklist: () -> Unit,
    onStarted: (String) -> Unit,
) {
    val viewModel = screenViewModel { RestoreViewModel(graph, session) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val service by graph.transfers.state.collectAsStateWithLifecycle()
    val onBack = { if (!viewModel.back()) onClose() }

    LaunchedEffect(state.startedJobId) { state.startedJobId?.let(onStarted) }
    BackHandler(enabled = state.step != RestoreStep.BACKUP) { viewModel.back() }

    if (state.step == RestoreStep.MERGE_PREVIEW) {
        MergePreviewScreen(state, viewModel, onBack)
        return
    }

    DetailScaffold(
        title = "Restore on this phone",
        subtitle = when (state.step) {
            RestoreStep.BACKUP -> "Step 1 of 3 · Backup"
            RestoreStep.DESTINATION -> "Step 2 of 3 · Destination"
            else -> "Step 3 of 3 · Review & start"
        },
        onBack = onBack,
        footer = {
            when (state.step) {
                RestoreStep.BACKUP -> if (state.choosingLocation) {
                    PrimaryButton("Show backups", onClick = viewModel::loadBackups, enabled = state.location?.isComplete == true)
                } else {
                    PrimaryButton("Choose destination", onClick = viewModel::openDestination, enabled = state.backup != null)
                }
                RestoreStep.DESTINATION -> PrimaryButton(
                    "Continue",
                    onClick = viewModel::checkDestination,
                    enabled = state.destination != null && !state.probing,
                    busy = state.checkingFolder,
                )
                else -> {
                    val mustWait = service.running && state.changesFolderFirst
                    val deletes = state.existingChoice == ExistingChoice.DELETE
                    PrimaryButton(
                        when {
                            deletes -> "Delete and restore"
                            service.running && !mustWait -> "Add to queue"
                            else -> "Start restore"
                        },
                        onClick = viewModel::start,
                        enabled = state.canStart && !mustWait,
                        busy = state.submitting,
                        destructive = deletes,
                    )
                }
            }
        },
    ) {
        when (state.step) {
            RestoreStep.BACKUP -> BackupStepContent(graph, session, state, viewModel, onOpenConfig)
            RestoreStep.DESTINATION -> DestinationStepContent(graph, session, state, viewModel, onOpenChecklist)
            else -> ReviewStepContent(state, viewModel, transferRunning = service.running)
        }
    }

    if (state.askAboutExisting) ExistingFolderSheet(state, viewModel)
}

// ---------------------------------------------------------------------- step 1

@Composable
private fun ColumnScope.BackupStepContent(
    graph: AppGraph,
    session: EngineSession,
    state: RestoreUiState,
    viewModel: RestoreViewModel,
    onOpenConfig: () -> Unit,
) {
    val location = state.location
    if (state.choosingLocation || location == null) {
        Text("Where is the backup?", style = MaterialTheme.typography.headlineSmall)
        LocationPicker(graph, session, location, viewModel::setLocation, onOpenConfig)
        return
    }

    Text("Which backup?", style = MaterialTheme.typography.headlineSmall)
    SectionCard(
        title = providerLabel(location.providerType),
        trailing = { TextButton(onClick = viewModel::changeLocation) { Text("Change") } },
    ) {
        PathText(location.folder.orEmpty().ifEmpty { "My Drive" })
    }
    if (state.loadingBackups) LoadingRow("Reading backups…")
    state.backupsError?.let { error ->
        Notice(error, Tone.ERROR, title = "The backups could not be read") {
            TextButton(onClick = viewModel::loadBackups) { Text("Try again") }
        }
    }
    val backups = state.backups ?: return
    if (backups.isEmpty()) {
        Notice(
            "Choose the folder that contains the backup folders, not a backup folder itself.",
            Tone.WARNING,
            title = "No backups in this folder",
        )
    } else if (backups.none { it.state == BackupState.COMPLETE }) {
        Notice("None of these backups is complete, so none can be restored yet.", Tone.WARNING)
    }
    backups.forEach { backup ->
        BackupChoice(backup, selected = backup == state.backup, onSelect = { viewModel.selectBackup(backup) })
    }
}

@Composable
private fun BackupChoice(backup: BackupSummary, selected: Boolean, onSelect: () -> Unit) {
    val complete = backup.state == BackupState.COMPLETE
    ChoiceCard(
        title = backup.sourceDevice.ifEmpty { backup.backupId },
        supporting = variantLabel(backup.whatsappVariant),
        selected = selected,
        onSelect = onSelect,
        enabled = complete,
    ) {
        when (backup.state) {
            BackupState.COMPLETE -> StatusPill("COMPLETE", Tone.VERIFIED)
            BackupState.CORRUPT -> StatusPill("CORRUPT", Tone.ERROR, icon = Icons.Outlined.Lock)
            else -> StatusPill("INCOMPLETE", Tone.WARNING, icon = Icons.Outlined.Lock)
        }
        if (complete) {
            MetricRow("Completed", formatTimestamp(backup.completedAt) ?: "Unknown")
            MetricRow("Chat database", formatTimestamp(backup.latestMsgstoreMtime) ?: "None in this backup")
            MetricRow("Size", "${formatBytes(backup.totalBytes)} · ${backup.shardCount} shards")
            MetricRow("Contents", files(backup.totalFiles))
        } else {
            SupportingText(
                if (backup.state == BackupState.CORRUPT) {
                    "Its completion marker does not match its file list, so it cannot be restored safely."
                } else {
                    "This backup was never finished. Resume it on the source phone."
                },
            )
        }
        PathText(backup.backupId)
    }
}

// ---------------------------------------------------------------------- step 2

@Composable
private fun ColumnScope.DestinationStepContent(
    graph: AppGraph,
    session: EngineSession,
    state: RestoreUiState,
    viewModel: RestoreViewModel,
    onOpenChecklist: () -> Unit,
) {
    val variant = state.backup?.whatsappVariant ?: return
    var browsing by rememberSaveable { mutableStateOf(false) }

    Text("Where should the files go?", style = MaterialTheme.typography.headlineSmall)
    state.changedNotice?.let { Notice(it, Tone.WARNING) }
    if (state.stagingFallback) {
        Notice(
            "This phone blocked direct writing. Staging saves the verified files elsewhere; you'll need a computer to move them." +
                state.directProbe?.message?.let { "\n\nReason: $it" }.orEmpty(),
            Tone.WARNING,
            title = "Staging selected instead",
        )
    }

    ChoiceCard(
        title = "Direct to WhatsApp",
        supporting = "Recommended. Files go straight to where WhatsApp looks for them.",
        selected = state.mode == DestinationMode.DIRECT,
        onSelect = { viewModel.selectMode(DestinationMode.DIRECT) },
    ) {
        PathText(whatsAppDestinationFor(variant))
        if (state.probing) LoadingRow("Checking write access…")
        when (state.directProbe?.ok) {
            true -> StatusPill("Write access checked", Tone.VERIFIED)
            false -> StatusPill("Direct writing blocked", Tone.ERROR)
            null -> Unit
        }
    }
    ChoiceCard(
        title = "Custom folder",
        supporting = "For keeping a copy. WhatsApp does not read from here.",
        selected = state.mode == DestinationMode.CUSTOM,
        onSelect = { if (state.customFolder == null) browsing = true else viewModel.selectMode(DestinationMode.CUSTOM) },
    ) {
        if (state.mode == DestinationMode.CUSTOM) state.destination?.let { PathText(it) }
        SecondaryButton(if (state.customFolder == null) "Choose folder" else "Change folder", onClick = { browsing = true })
    }
    ChoiceCard(
        title = "Staging + ADB",
        supporting = "Saves to Download. You then move the files with a computer and USB debugging.",
        selected = state.mode == DestinationMode.STAGING,
        onSelect = { viewModel.selectMode(DestinationMode.STAGING) },
    ) {
        if (state.mode == DestinationMode.STAGING) state.destination?.let { PathText(it) }
    }

    if (state.mode != null && state.mode != DestinationMode.CUSTOM) {
        Notice(
            "Install WhatsApp and open it once before restoring. Clearing its storage later would delete the restored files.",
            Tone.ACTIVE,
        ) {
            TextButton(onClick = onOpenChecklist) { Text("Prepare WhatsApp first") }
        }
    }
    state.destinationError?.let { Notice(it, Tone.ERROR) }

    if (browsing) {
        FolderBrowserDialog(
            title = "Restore to",
            provider = remember { session.providers.local() },
            initialFolder = state.customFolder ?: PermissionHelper.PRIMARY_STORAGE,
            volumes = remember { graph.permissions.storageVolumes() },
            onFolderChosen = {
                browsing = false
                viewModel.setCustomFolder(it)
            },
            onDismiss = { browsing = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ExistingFolderSheet(state: RestoreUiState, viewModel: RestoreViewModel) {
    val existing = state.existing ?: return
    var choice by rememberSaveable { mutableStateOf<ExistingChoice?>(null) }
    ModalBottomSheet(
        onDismissRequest = viewModel::dismissExistingSheet,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("This folder already has files", style = MaterialTheme.typography.headlineSmall)
            Text("${files(existing.fileCount)} · ${formatBytes(existing.bytes)}")
            PathText(state.destination.orEmpty())

            ChoiceCard(
                title = "Merge",
                supporting = "Keep files that exist only on this phone, and review which matching files would be replaced.",
                selected = choice == ExistingChoice.MERGE,
                onSelect = { choice = ExistingChoice.MERGE },
            )
            ChoiceCard(
                title = "Move aside",
                supporting = "Keep the existing folder under a new name. It is moved when the restore starts and still uses its space.",
                selected = choice == ExistingChoice.MOVE_ASIDE,
                onSelect = { choice = ExistingChoice.MOVE_ASIDE },
            ) {
                PathText(state.moveTarget.orEmpty())
            }
            HorizontalDivider()
            ChoiceCard(
                title = "Delete",
                supporting = "Permanently remove the existing folder once the restore has started. You confirm this once more first.",
                selected = choice == ExistingChoice.DELETE,
                onSelect = { choice = ExistingChoice.DELETE },
            )
            PrimaryButton(
                if (choice == ExistingChoice.MERGE) "Preview changes" else "Continue to review",
                onClick = { choice?.let(viewModel::chooseExisting) },
                enabled = choice != null,
            )
        }
    }
}

// ---------------------------------------------------------------------- step 3

@Composable
private fun ColumnScope.ReviewStepContent(state: RestoreUiState, viewModel: RestoreViewModel, transferRunning: Boolean) {
    val backup = state.backup ?: return
    val destination = state.destination ?: return

    SectionCard(title = "Backup") {
        MetricRow("Device", backup.sourceDevice.ifEmpty { "Unknown" })
        MetricRow("Completed", formatTimestamp(backup.completedAt) ?: "Unknown")
        MetricRow("Chat database", formatTimestamp(backup.latestMsgstoreMtime) ?: "None in this backup")
        MetricRow("Size", "${formatBytes(backup.totalBytes)} · ${files(backup.totalFiles)}")
    }
    SectionCard(title = "Destination") {
        PathText(destination)
        SupportingText(
            when (state.mode) {
                DestinationMode.STAGING ->
                    "Afterwards you move the files with a computer to ${whatsAppDestinationFor(backup.whatsappVariant)}. " +
                        "This app shows the commands."
                DestinationMode.CUSTOM -> "WhatsApp does not read from this folder unless you move the files yourself."
                else -> "Afterwards a checklist helps you import the chats in WhatsApp."
            },
        )
    }
    ExistingFilesReview(state, viewModel, destination)

    if (state.checkingSpace) LoadingRow("Checking free space…")
    state.spaceError?.let { Notice(it, Tone.ERROR, title = "Free space could not be checked") }
    state.space.forEachIndexed { index, check ->
        val after = if (index == 0 && state.existingChoice == ExistingChoice.DELETE) " after deleting" else ""
        SpaceBudgetCard(if (index == 0) "Space at the destination$after" else "Temporary space on this phone", check)
    }
    if (state.spaceError != null || state.space.any { !it.sufficient }) {
        SecondaryButton("Check space again", onClick = viewModel::checkSpace)
    }
    if (transferRunning && state.changesFolderFirst) {
        Notice(
            "Moving or deleting a folder is never done from the queue. Wait until the current transfer has finished.",
            Tone.WARNING,
        )
    }
    state.submitError?.let { Notice(it, Tone.ERROR, title = "The restore was not started") }
}

@Composable
private fun ExistingFilesReview(state: RestoreUiState, viewModel: RestoreViewModel, destination: String) {
    val existing = state.existing ?: return
    val summary = "${files(existing.fileCount)}, ${formatBytes(existing.bytes)}"
    when (state.existingChoice) {
        ExistingChoice.MERGE -> {
            val strategy = state.strategy ?: return
            val report = state.preview?.report(strategy) ?: return
            SectionCard(title = "Merge · ${strategy.title}") {
                MergeCounts(report)
                SupportingText(mergeCost(report, state.location?.isLocal == true))
            }
            val databases = state.databasesAtStake
            if (databases.isNotEmpty()) {
                Notice(databaseWarning(strategy, databases), Tone.WARNING)
                ConfirmationCheckbox(
                    if (strategy == MergeStrategy.OVERRIDE_DATE) {
                        "I understand that WhatsApp may use the newer chats on this phone instead of the backup."
                    } else {
                        "I understand that newer chat databases on this phone will be replaced by the backup."
                    },
                    state.confirmsDatabase,
                    viewModel::setConfirmsDatabase,
                )
            }
        }
        ExistingChoice.MOVE_ASIDE -> SectionCard(title = "Existing folder is moved aside") {
            SupportingText("$summary, moved to:")
            PathText(state.moveTarget.orEmpty())
        }
        ExistingChoice.DELETE -> {
            Notice("$destination\n\n$summary. This cannot be undone.", Tone.ERROR, title = "This folder will be deleted")
            ConfirmationCheckbox(
                "I have a separate copy of the files I want to keep.",
                state.confirmsDelete,
                viewModel::setConfirmsDelete,
            )
        }
        null -> Unit
    }
}
