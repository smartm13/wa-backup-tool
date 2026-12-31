package io.github.smartm13.wabackup.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.smartm13.wabackup.app.data.EngineSession
import io.github.smartm13.wabackup.app.data.PermissionHelper
import io.github.smartm13.wabackup.app.data.WHATSAPP_BUSINESS_PACKAGE
import io.github.smartm13.wabackup.app.data.WhatsAppSource
import io.github.smartm13.wabackup.app.data.whatsAppPackageFor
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
import io.github.smartm13.wabackup.app.ui.components.SupportingText
import io.github.smartm13.wabackup.app.ui.components.Tone
import io.github.smartm13.wabackup.app.ui.components.colors
import io.github.smartm13.wabackup.app.ui.files
import io.github.smartm13.wabackup.app.ui.formatAge
import io.github.smartm13.wabackup.app.ui.formatCount
import io.github.smartm13.wabackup.app.ui.formatTimestamp
import io.github.smartm13.wabackup.app.ui.parseTimestamp
import io.github.smartm13.wabackup.app.ui.providerLabel
import io.github.smartm13.wabackup.app.ui.theme.MetricTextStyle
import io.github.smartm13.wabackup.format.DEFAULT_WHATSAPP_VARIANT
import io.github.smartm13.wabackup.format.DirBreakdown
import io.github.smartm13.wabackup.format.MsgstoreInfo
import io.github.smartm13.wabackup.format.ScanResult
import io.github.smartm13.wabackup.format.formatBytes
import java.time.Duration
import java.time.Instant

@Composable
fun BackupWizardScreen(
    graph: AppGraph,
    session: EngineSession,
    onClose: () -> Unit,
    onOpenConfig: () -> Unit,
    onStarted: (String) -> Unit,
) {
    val viewModel = screenViewModel { BackupViewModel(graph, session) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val service by graph.transfers.state.collectAsStateWithLifecycle()

    LaunchedEffect(state.startedJobId) { state.startedJobId?.let(onStarted) }
    BackHandler(enabled = state.step != BackupStep.SOURCE) { viewModel.back() }

    DetailScaffold(
        title = "Back up this phone",
        subtitle = "Step ${state.step.ordinal + 1} of ${BackupStep.entries.size} · ${state.step.label}",
        onBack = { if (!viewModel.back()) onClose() },
        footer = {
            when (state.step) {
                BackupStep.SOURCE ->
                    PrimaryButton("Scan this folder", onClick = viewModel::openScan, enabled = state.source != null)
                BackupStep.SCAN -> PrimaryButton(
                    "Choose destination",
                    onClick = viewModel::openDestination,
                    enabled = state.scanUsable && state.whatsAppStopped,
                )
                BackupStep.DESTINATION ->
                    PrimaryButton("Review", onClick = viewModel::openReview, enabled = state.location?.isComplete == true)
                BackupStep.REVIEW -> PrimaryButton(
                    if (service.running) "Add to queue" else "Start backup",
                    onClick = viewModel::start,
                    enabled = state.canStart,
                    busy = state.submitting,
                )
            }
        },
    ) {
        when (state.step) {
            BackupStep.SOURCE -> SourceStep(graph, session, state, viewModel)
            BackupStep.SCAN -> ScanStep(graph, state, viewModel)
            BackupStep.DESTINATION -> {
                Text("Where should the backup go?", style = MaterialTheme.typography.headlineSmall)
                LocationPicker(graph, session, state.location, viewModel::setLocation, onOpenConfig)
                state.locationError?.let { Notice(it, Tone.ERROR) }
            }
            BackupStep.REVIEW -> ReviewStep(state, viewModel)
        }
    }
}

// ---------------------------------------------------------------------- step 1

@Composable
private fun ColumnScope.SourceStep(
    graph: AppGraph,
    session: EngineSession,
    state: BackupUiState,
    viewModel: BackupViewModel,
) {
    Text("What do you want to back up?", style = MaterialTheme.typography.headlineSmall)
    val detected = state.detected
    if (detected == null) {
        LoadingRow("Looking for WhatsApp folders…")
        return
    }
    if (detected.isEmpty()) {
        Notice("No WhatsApp folder was found on this phone. You can still choose a folder yourself.", Tone.WARNING)
    }

    val legacy = detected.filter { "legacy" in it.variant }
    val current = detected - legacy.toSet()
    val (business, regular) = current.partition { "w4b" in it.variant }
    SourceChoice("WhatsApp", regular, state, viewModel)
    SourceChoice("WhatsApp Business", business, state, viewModel)
    SourceChoice("Legacy folder", legacy, state, viewModel)

    var browsing by rememberSaveable { mutableStateOf(false) }
    val custom = state.customPath
    val customSelected = custom != null && state.source?.path == custom
    ChoiceCard(
        title = "Custom folder",
        supporting = "A copied WhatsApp folder, for example on an SD card.",
        selected = customSelected,
        onSelect = {
            if (custom == null) browsing = true else viewModel.selectCustom(custom, DEFAULT_WHATSAPP_VARIANT)
        },
    ) {
        if (custom != null) PathText(custom)
        if (customSelected) {
            // The folder name does not reliably tell, and this decides where a restore goes.
            SupportingText("Which app does it belong to?")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(DEFAULT_WHATSAPP_VARIANT to "WhatsApp", WHATSAPP_BUSINESS_PACKAGE to "Business").forEach { (variant, label) ->
                    FilterChip(
                        selected = state.source?.variant == variant,
                        onClick = { viewModel.selectCustom(custom, variant) },
                        label = { Text(label) },
                    )
                }
            }
        }
        SecondaryButton(if (custom == null) "Choose folder" else "Change folder", onClick = { browsing = true })
    }

    if (browsing) {
        FolderBrowserDialog(
            title = "WhatsApp folder",
            provider = remember { session.providers.local() },
            initialFolder = custom ?: PermissionHelper.PRIMARY_STORAGE,
            volumes = remember { graph.permissions.storageVolumes() },
            onFolderChosen = {
                browsing = false
                viewModel.selectCustom(it, DEFAULT_WHATSAPP_VARIANT)
            },
            onDismiss = { browsing = false },
        )
    }
}

@Composable
private fun SourceChoice(
    title: String,
    sources: List<WhatsAppSource>,
    state: BackupUiState,
    viewModel: BackupViewModel,
) {
    if (sources.isEmpty()) {
        ChoiceCard(title, selected = false, onSelect = {}, enabled = false, supporting = "Not found on this phone")
    }
    sources.forEach { source ->
        ChoiceCard(title, selected = state.source == source, onSelect = { viewModel.selectSource(source) }) {
            PathText(source.path)
        }
    }
}

// ---------------------------------------------------------------------- step 2

@Composable
private fun ColumnScope.ScanStep(graph: AppGraph, state: BackupUiState, viewModel: BackupViewModel) {
    if (state.scanning) {
        SectionCard(title = "Scanning", prominent = true) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("${files(state.scannedFiles)} · ${formatBytes(state.scannedBytes)} found", style = MetricTextStyle)
        }
        return
    }
    state.scanError?.let { error ->
        Notice(error, Tone.ERROR, title = "The folder could not be scanned") {
            TextButton(onClick = viewModel::rescan) { Text("Scan again") }
        }
    }
    val scan = state.scan ?: return

    SectionCard(title = "What will be backed up", prominent = true) {
        MetricRow("Size", formatBytes(scan.totalBytes))
        MetricRow("Contents", "${files(scan.totalFiles)}, ${formatCount(scan.totalDirs)} folders")
        MetricRow("Estimated backup size", formatBytes(scan.estimatedTarBytes))
        BreakdownBar(scan.breakdown, scan.totalBytes)
        PathText(scan.sourcePath)
    }
    if (scan.hasErrors) UnreadableFilesNotice(scan)
    if (scan.totalFiles == 0) Notice("This folder contains no files, so there is nothing to back up.", Tone.ERROR)
    LatestDatabaseCard(scan.latestMsgstore)

    SectionCard(title = "Before you continue") {
        SupportingText(
            "Force-stop WhatsApp: open its App info and tap Force stop. Keep the internet on. If you make a new backup " +
                "inside WhatsApp first, scan again afterwards.",
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SecondaryButton(
                "WhatsApp App info",
                onClick = { graph.permissions.openWhatsAppAppInfo(whatsAppPackageFor(scan.variant)) },
            )
            TextButton(onClick = viewModel::rescan) { Text("Scan again") }
        }
        ConfirmationCheckbox(
            "I've stopped WhatsApp so its files won't change during backup.",
            state.whatsAppStopped,
            viewModel::setWhatsAppStopped,
        )
    }
}

@Composable
private fun UnreadableFilesNotice(scan: ScanResult) = Notice(
    "A backup without them would be incomplete, so it cannot start. Check All Files Access and scan again.",
    Tone.ERROR,
    title = "${scan.errors.size} files or folders cannot be read",
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        scan.errors.take(5).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

private class Segment(val label: String, val bytes: Long, val color: Color)

@Composable
private fun BreakdownBar(breakdown: List<DirBreakdown>, totalBytes: Long) {
    if (totalBytes <= 0) return
    val named = listOf("Databases", "Backups", "Media")
    val colors = listOf(
        MaterialTheme.colorScheme.primary,
        Tone.WARNING.colors().content,
        Tone.ACTIVE.colors().content,
        MaterialTheme.colorScheme.outline,
    )
    val sizes = named.map { name -> breakdown.filter { it.name == name }.sumOf { it.totalBytes } }
    val segments = (named + "Other").zip(sizes + (totalBytes - sizes.sum())).mapIndexed { i, (label, bytes) ->
        Segment(label, bytes, colors[i])
    }
    Row(
        Modifier.fillMaxWidth().height(12.dp).clip(RoundedCornerShape(6.dp)),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        segments.filter { it.bytes > 0 }.forEach { segment ->
            // A floor of 1% keeps small folders visible; the legend has the exact numbers.
            val weight = (segment.bytes.toDouble() / totalBytes).coerceAtLeast(0.01).toFloat()
            Box(Modifier.weight(weight).fillMaxHeight().background(segment.color))
        }
    }
    segments.forEach { segment ->
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(10.dp).background(segment.color, CircleShape))
            MetricRow(segment.label, formatBytes(segment.bytes))
        }
    }
}

@Composable
private fun LatestDatabaseCard(database: MsgstoreInfo?) {
    if (database == null) {
        Notice(
            "This backup may contain media but cannot restore chats from a database. To include chats, open " +
                "WhatsApp › Settings › Chats › Chat backup, back up, and scan again.",
            Tone.WARNING,
            title = "No local chat database found",
        )
        return
    }
    val time = parseTimestamp(database.mtimeIso)
    val old = time != null && Duration.between(time, Instant.now()).toHours() >= 6
    SectionCard(title = "Latest local chat backup") {
        MetricRow("Made", formatTimestamp(database.mtimeIso) ?: "Unknown")
        formatAge(database.mtimeIso)?.let { MetricRow("Age", it) }
        MetricRow("Size", formatBytes(database.size))
        PathText(database.relPath)
        if (old) Notice("Newer messages are not in it. Consider making a fresh backup in WhatsApp first.", Tone.WARNING)
    }
}

// ---------------------------------------------------------------------- step 4

@Composable
private fun ColumnScope.ReviewStep(state: BackupUiState, viewModel: BackupViewModel) {
    val scan = state.scan ?: return
    val location = state.location ?: return
    var advanced by rememberSaveable { mutableStateOf(false) }

    SectionCard(title = "Backup") {
        MetricRow("From", scan.sourcePath)
        MetricRow("To", "${providerLabel(location.providerType)}\n${location.folder.orEmpty().ifEmpty { "My Drive" }}")
        MetricRow("Contents", files(scan.totalFiles))
        MetricRow("Estimated size", formatBytes(scan.estimatedTarBytes))
        OutlinedTextField(
            value = state.deviceName,
            onValueChange = viewModel::setDeviceName,
            label = { Text("Device name") },
            singleLine = true,
            isError = state.deviceName.isBlank(),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = state.label,
            onValueChange = viewModel::setLabel,
            label = { Text("Label (optional)") },
            placeholder = { Text("before reset") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "Hide advanced" else "Advanced") }
        if (advanced) {
            OutlinedTextField(
                value = state.shardMibText,
                onValueChange = viewModel::setShardMib,
                label = { Text("Target shard size (MiB)") },
                supportingText = {
                    Text("At least $MIN_SHARD_MIB. The backup is split into shards of about this size; larger files get their own shard.")
                },
                isError = state.shardMib == null,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    if (state.checkingSpace) LoadingRow("Checking free space…")
    state.spaceError?.let { error ->
        Notice(error, Tone.ERROR, title = "The destination could not be checked") {
            TextButton(onClick = viewModel::checkSpace) { Text("Check again") }
        }
    }
    state.destinationSpace?.let { SpaceBudgetCard("Destination space", it) }
    state.scratchSpace?.let { SpaceBudgetCard("Temporary space on this phone", it) }
    if (state.destinationSpace?.sufficient == false || state.scratchSpace?.sufficient == false) {
        SecondaryButton("Check space again", onClick = viewModel::checkSpace)
    }

    if (scan.latestMsgstore == null) {
        ConfirmationCheckbox(
            "I understand that this backup has no chat database, only files.",
            state.acceptsMissingDatabase,
            viewModel::setAcceptsMissingDatabase,
        )
    }
    state.submitError?.let { Notice(it, Tone.ERROR, title = "The backup could not be created") }
}
