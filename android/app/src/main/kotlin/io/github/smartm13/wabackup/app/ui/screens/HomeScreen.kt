package io.github.smartm13.wabackup.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.smartm13.wabackup.app.data.EngineSession
import io.github.smartm13.wabackup.app.data.EngineState
import io.github.smartm13.wabackup.app.data.PriorSetup
import io.github.smartm13.wabackup.app.data.VaultState
import io.github.smartm13.wabackup.app.data.release
import io.github.smartm13.wabackup.app.di.AppGraph
import io.github.smartm13.wabackup.app.ui.components.ActiveJobHero
import io.github.smartm13.wabackup.app.ui.components.JobCard
import io.github.smartm13.wabackup.app.ui.components.LoadingRow
import io.github.smartm13.wabackup.app.ui.components.MetricRow
import io.github.smartm13.wabackup.app.ui.components.Notice
import io.github.smartm13.wabackup.app.ui.components.PathText
import io.github.smartm13.wabackup.app.ui.components.PrimaryButton
import io.github.smartm13.wabackup.app.ui.components.ScrollingColumn
import io.github.smartm13.wabackup.app.ui.components.SecondaryButton
import io.github.smartm13.wabackup.app.ui.components.SectionCard
import io.github.smartm13.wabackup.app.ui.components.StatusPill
import io.github.smartm13.wabackup.app.ui.components.SupportingText
import io.github.smartm13.wabackup.app.ui.components.Tone
import io.github.smartm13.wabackup.app.ui.files
import io.github.smartm13.wabackup.app.ui.formatTimestamp
import io.github.smartm13.wabackup.app.ui.providerLabel
import io.github.smartm13.wabackup.format.formatBytes
import io.github.smartm13.wabackup.format.utcNowIso
import java.nio.file.Paths
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    graph: AppGraph,
    onBackup: () -> Unit,
    onRestore: () -> Unit,
    onOpenJob: (String) -> Unit,
    onOpenConfig: () -> Unit,
    onOpenChecklist: () -> Unit,
) {
    val engine by graph.engine.collectAsStateWithLifecycle()
    val session = (engine as? EngineState.Ready)?.session

    Scaffold(topBar = { CenterAlignedTopAppBar(title = { Text("WA Backup Tool") }) }) { padding ->
        ScrollingColumn(Modifier.padding(padding)) {
            if (session == null) {
                // Everything below needs storage access, so this goes first.
                EngineStateCard(graph, engine)
            } else {
                SavedStateNotices(graph, session, onOpenConfig)
                CurrentJobCard(graph, session, onOpenJob)
            }
            UpdateCard(graph)
            QuickAction(
                title = "Back up this phone",
                text = "Copy WhatsApp chats and media to Google Drive or another drive.",
                icon = Icons.Outlined.CloudUpload,
                onClick = onBackup,
            )
            QuickAction(
                title = "Restore on this phone",
                text = "Bring back a verified backup. You can preview changes first.",
                icon = Icons.Outlined.CloudDownload,
                onClick = onRestore,
            )
            if (session != null) {
                StorageHealthCard(graph, session)
                RecentBackupCard(session, onOpenJob)
            }
            QuickAction(
                title = "Offline restore checklist",
                text = "The steps inside WhatsApp that bring your chats back from local files.",
                icon = Icons.Outlined.Checklist,
                onClick = onOpenChecklist,
            )
        }
    }
}

/** Explains why the engine is not available yet, with the one action that fixes it. */
@Composable
fun EngineStateCard(graph: AppGraph, state: EngineState) {
    when (state) {
        EngineState.NeedsPermission -> SectionCard(
            title = "Allow access to your files",
            icon = Icons.Outlined.FolderOpen,
            prominent = true,
        ) {
            Text("WhatsApp keeps its backups in shared storage. Android calls the access this needs “All files access”.")
            SupportingText("It also lets the app check for a setup saved before a reinstall.")
            PrimaryButton("Open All Files Access", onClick = { graph.permissions.openAllFilesAccessSettings() })
        }
        EngineState.Opening -> LoadingRow("Opening saved state…")
        is EngineState.Failed -> Notice(
            state.message,
            Tone.ERROR,
            title = "The saved state could not be opened",
        ) {
            SupportingText("Nothing was deleted.")
            TextButton(onClick = graph::refresh) { Text("Retry") }
        }
        is EngineState.Ready -> Unit
    }
}

@Composable
private fun SavedStateNotices(graph: AppGraph, session: EngineSession, onOpenConfig: () -> Unit) {
    val corrupt by graph.corruptLedger.collectAsStateWithLifecycle()
    corrupt?.let {
        Notice(
            "The damaged file was kept as ${it.name}. Backups on your drives are not affected.",
            Tone.WARNING,
            title = "The job history was damaged, so a new one was started",
        )
    }

    val prior by graph.priorSetup.collectAsStateWithLifecycle()
    val vault by session.vault.state.collectAsStateWithLifecycle()
    val setup = prior
    if (setup != null) {
        ReinstallBanner(setup, vault, onReview = onOpenConfig, onDismiss = graph::dismissPriorSetup)
    } else if (vault == VaultState.LOCKED) {
        Notice("Enter your passphrase to use Google Drive again.", Tone.WARNING, title = "Saved connection is locked") {
            TextButton(onClick = onOpenConfig) { Text("Unlock saved connection") }
        }
    } else if (vault == VaultState.CORRUPT) {
        Notice("Google Drive cannot be used until you reset them. Nothing was deleted.", Tone.ERROR, title = "Saved connections are damaged") {
            TextButton(onClick = onOpenConfig) { Text("Open Config") }
        }
    }
}

@Composable
private fun ReinstallBanner(setup: PriorSetup, vault: VaultState, onReview: () -> Unit, onDismiss: () -> Unit) {
    val jobs = if (setup.recoveredJobs == 1) "1 job recovered" else "${setup.recoveredJobs} jobs recovered"
    val drive = when {
        !setup.hasCredentials -> null
        vault == VaultState.LOCKED -> "Google Drive connection is locked"
        vault == VaultState.CORRUPT -> "Google Drive connection is damaged"
        else -> "Google Drive connection found"
    }
    val locked = setup.hasCredentials && vault == VaultState.LOCKED
    SectionCard(title = "Previous setup found on this phone", icon = Icons.Outlined.History, prominent = true) {
        Text(listOfNotNull("Preferences".takeIf { setup.hasSettings }, jobs, drive).joinToString(" · "))
        PrimaryButton(if (locked) "Unlock saved connection" else "Review setup", onClick = onReview)
        TextButton(onClick = onDismiss) { Text("Dismiss") }
    }
}

@Composable
private fun CurrentJobCard(graph: AppGraph, session: EngineSession, onOpenJob: (String) -> Unit) {
    val snapshot by session.orchestrator.snapshot.collectAsStateWithLifecycle()
    val lists by session.jobs.lists.collectAsStateWithLifecycle()
    val activeId = snapshot.activeJobId
    if (snapshot.isRunning && activeId != null) {
        ActiveJobHero(snapshot, onView = { onOpenJob(activeId) })
        return
    }
    val next = lists?.queued?.firstOrNull()
    val resumable = lists?.resumable
    when {
        next != null -> JobCard(next, title = "Next in the queue") {
            SecondaryButton("Start queue", onClick = graph.transfers::startNextQueued)
            SecondaryButton("View", onClick = { onOpenJob(next.jobId) })
        }
        resumable != null -> JobCard(resumable, title = "Unfinished ${if (resumable.jobType.name == "UPLOAD") "backup" else "restore"}") {
            ResumeButton(graph, session, resumable.jobId)
            SecondaryButton("View transfer", onClick = { onOpenJob(resumable.jobId) })
        }
    }
}

/** Only there when a new version can be installed. Everything else about updates is in Config. */
@Composable
private fun UpdateCard(graph: AppGraph) {
    val status by graph.appUpdater.status.collectAsStateWithLifecycle()
    val release = status.release ?: return
    SectionCard(title = "Update available: v${release.versionName}", icon = Icons.Outlined.SystemUpdate) {
        UpdateActions(graph, status)
    }
}

@Composable
private fun QuickAction(title: String, text: String, icon: ImageVector, onClick: () -> Unit) {
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Row(
            Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                SupportingText(text)
            }
        }
    }
}

private data class HealthCheck(val target: String, val ok: Boolean, val message: String)

private data class HealthReport(val checkedAt: String, val checks: List<HealthCheck>)

/** Probes detected WhatsApp folders, or only their parent so that no folder is created. */
private suspend fun checkStorage(session: EngineSession): HealthReport {
    val sources = session.whatsApp.detectSources()
    val checks = if (sources.isEmpty()) {
        val parent = "/sdcard/Android/media"
        val probe = session.whatsApp.probeWrite(parent)
        val message = if (probe.ok) "Parent folder is writable; WhatsApp has no folder here yet" else probe.message
        listOf(HealthCheck(parent, probe.ok, message))
    } else {
        sources.map { source ->
            val probe = session.whatsApp.probeWrite(source.path)
            HealthCheck(source.path, probe.ok, probe.message)
        }
    }
    return HealthReport(utcNowIso(), checks)
}

@Composable
private fun StorageHealthCard(graph: AppGraph, session: EngineSession) {
    val scope = rememberCoroutineScope()
    var report by remember { mutableStateOf<HealthReport?>(null) }
    var checking by remember { mutableStateOf(false) }
    val hasAccess = graph.permissions.hasAllFilesAccess()
    val freeBytes = remember(report) { session.platform.availableBytes(Paths.get("/sdcard")) }

    SectionCard(
        title = "Storage access",
        icon = Icons.Outlined.Storage,
        trailing = {
            if (hasAccess) StatusPill("Allowed", Tone.VERIFIED) else StatusPill("Not allowed", Tone.ERROR)
        },
    ) {
        MetricRow("Free on this phone", freeBytes?.let(::formatBytes) ?: "Unknown")
        when (val current = report) {
            null -> SupportingText("Check that this app can write to WhatsApp's folder. The test file is deleted at once.")
            else -> {
                current.checks.forEach { check ->
                    PathText(check.target)
                    StatusPill(if (check.ok) "Direct write works" else "Direct write blocked", if (check.ok) Tone.VERIFIED else Tone.WARNING)
                    SupportingText(check.message)
                }
                if (current.checks.any { !it.ok }) {
                    SupportingText("You can still restore: files are staged elsewhere and moved with a computer.")
                }
                SupportingText("Checked ${formatTimestamp(current.checkedAt).orEmpty()}")
            }
        }
        if (checking) LoadingRow("Checking…")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SecondaryButton(
                "Run checks",
                enabled = !checking,
                onClick = {
                    checking = true
                    scope.launch {
                        try {
                            report = checkStorage(session)
                        } finally {
                            checking = false
                        }
                    }
                },
            )
            TextButton(onClick = { graph.permissions.openAllFilesAccessSettings() }) { Text("Settings") }
        }
    }
}

@Composable
private fun RecentBackupCard(session: EngineSession, onOpenJob: (String) -> Unit) {
    val lists by session.jobs.lists.collectAsStateWithLifecycle()
    val backup = lists?.latestBackup ?: return
    SectionCard(
        title = "Recent backup",
        icon = Icons.Outlined.History,
        trailing = { StatusPill("Complete", Tone.VERIFIED) },
    ) {
        PathText(backup.backupId, maxLines = 1)
        MetricRow("Saved to", providerLabel(backup.providerType))
        MetricRow("Finished", formatTimestamp(backup.updatedAt) ?: "Unknown")
        MetricRow("Size", "${formatBytes(backup.totalBytes)}, ${files(backup.totalFiles)}")
        SupportingText("From this phone's history. The drive was not checked just now.")
        SecondaryButton("View details", onClick = { onOpenJob(backup.jobId) })
    }
}
