package io.github.smartm13.wabackup.app.ui.screens

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import io.github.smartm13.wabackup.app.data.EngineSession
import io.github.smartm13.wabackup.app.data.RestoreExtras
import io.github.smartm13.wabackup.app.di.AppGraph
import io.github.smartm13.wabackup.app.ui.components.CommittedProgress
import io.github.smartm13.wabackup.app.ui.components.ConfirmDialog
import io.github.smartm13.wabackup.app.ui.components.DetailScaffold
import io.github.smartm13.wabackup.app.ui.components.JobStatusPill
import io.github.smartm13.wabackup.app.ui.components.LoadingRow
import io.github.smartm13.wabackup.app.ui.components.MetricRow
import io.github.smartm13.wabackup.app.ui.components.Notice
import io.github.smartm13.wabackup.app.ui.components.PathText
import io.github.smartm13.wabackup.app.ui.components.PhasePill
import io.github.smartm13.wabackup.app.ui.components.PrimaryButton
import io.github.smartm13.wabackup.app.ui.components.SecondaryButton
import io.github.smartm13.wabackup.app.ui.components.SectionCard
import io.github.smartm13.wabackup.app.ui.components.SupportingText
import io.github.smartm13.wabackup.app.ui.components.Tone
import io.github.smartm13.wabackup.app.ui.components.icon
import io.github.smartm13.wabackup.app.ui.formatEta
import io.github.smartm13.wabackup.app.ui.formatSpeed
import io.github.smartm13.wabackup.app.ui.formatTimestamp
import io.github.smartm13.wabackup.app.ui.label
import io.github.smartm13.wabackup.app.ui.providerLabel
import io.github.smartm13.wabackup.app.ui.theme.MetricTextStyle
import io.github.smartm13.wabackup.engine.api.JobRecord
import io.github.smartm13.wabackup.engine.api.JobStatus
import io.github.smartm13.wabackup.engine.api.JobType
import io.github.smartm13.wabackup.engine.api.OrchestratorPhase
import io.github.smartm13.wabackup.engine.api.OrchestratorSnapshot
import io.github.smartm13.wabackup.format.AndroidPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class JobDetailState(
    val loading: Boolean = true,
    val job: JobRecord? = null,
    /** Only for restores. */
    val extras: RestoreExtras? = null,
    val error: String? = null,
    val busy: Boolean = false,
    val removed: Boolean = false,
)

internal class JobDetailViewModel(
    private val graph: AppGraph,
    private val session: EngineSession,
    private val jobId: String,
) : ViewModel() {
    private val _state = MutableStateFlow(JobDetailState())
    val state: StateFlow<JobDetailState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            // The lists reload on every ledger change, so they are also the signal to reload one job.
            session.jobs.lists.collect { reload() }
        }
    }

    private suspend fun reload() = attempt({ error -> _state.update { it.copy(loading = false, error = error) } }) {
        val job = session.jobs.job(jobId)
        val extras = _state.value.extras
            ?: if (job?.jobType == JobType.DOWNLOAD) session.jobs.restoreExtras(jobId) else null
        _state.update { it.copy(loading = false, job = job, extras = extras) }
    }

    fun start() = act { graph.transfers.startOrQueue(session, jobId).getOrThrow() }

    fun removeFromQueue() = act { session.jobs.removeFromQueue(jobId) }

    fun discard() = act {
        session.orchestrator.discardJob(jobId)
        session.jobs.refresh()
        _state.update { it.copy(removed = true) }
    }

    private fun act(block: suspend () -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            attempt({ error -> _state.update { it.copy(error = error) } }, block)
            _state.update { it.copy(busy = false) }
        }
    }
}

@Composable
fun JobDetailScreen(
    graph: AppGraph,
    session: EngineSession,
    jobId: String,
    onBack: () -> Unit,
    onOpenChecklist: () -> Unit,
) {
    val viewModel = screenViewModel { JobDetailViewModel(graph, session, jobId) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val latest by session.orchestrator.snapshot.collectAsStateWithLifecycle()
    val service by graph.transfers.state.collectAsStateWithLifecycle()
    var confirmRemoval by rememberSaveable { mutableStateOf(false) }

    val job = state.job
    val live = latest.takeIf { it.activeJobId == jobId && it.isRunning }

    DisposableEffect(state.removed) {
        if (state.removed) onBack()
        onDispose { }
    }
    KeepScreenOn(session, active = live != null)

    DetailScaffold(
        title = job?.jobType?.label ?: "Transfer",
        subtitle = job?.backupId,
        onBack = onBack,
        actions = {
            if (job != null && live == null) {
                IconButton(onClick = { confirmRemoval = true }) {
                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "Remove job")
                }
            }
        },
        footer = if (job == null || job.status == JobStatus.COMPLETED && live == null) {
            null
        } else {
            {
                when {
                    live != null -> PrimaryButton(
                        if (service.pausing) "Pausing…" else "Pause",
                        onClick = { graph.transfers.pause(session) },
                        busy = service.pausing,
                    )
                    job.status == JobStatus.QUEUED && service.running ->
                        PrimaryButton("Remove from queue", onClick = viewModel::removeFromQueue, busy = state.busy)
                    else -> PrimaryButton(
                        when {
                            service.running -> "Add to queue"
                            job.completedShards == 0 -> "Start"
                            else -> "Resume"
                        },
                        onClick = viewModel::start,
                        busy = state.busy || service.pausing,
                    )
                }
            }
        },
    ) {
        state.error?.let { Notice(it, Tone.ERROR) }
        if (job == null) {
            if (state.loading) LoadingRow("Loading…") else Notice("This job is no longer in the history.", Tone.WARNING)
            return@DetailScaffold
        }
        if (live != null) LiveTransferCard(live) else StoredProgressCard(job)
        if (live != null) KeepScreenOnRow(session)
        if (job.status == JobStatus.COMPLETED && live == null) CompletedCards(session, job, state.extras, onOpenChecklist)
        DetailsCard(job, state.extras)
    }

    if (confirmRemoval) {
        ConfirmDialog(
            title = "Remove this job?",
            text = "Its history and progress on this phone are deleted. Files already backed up or restored stay where they are, " +
                "but an unfinished transfer can no longer be resumed.",
            confirmLabel = "Remove",
            destructive = true,
            onConfirm = {
                confirmRemoval = false
                viewModel.discard()
            },
            onDismiss = { confirmRemoval = false },
        )
    }
    VerifyDialog(session.verifier)
}

@Composable
private fun LiveTransferCard(snapshot: OrchestratorSnapshot) {
    val type = snapshot.jobType ?: JobType.UPLOAD
    SectionCard(
        title = if (type == JobType.UPLOAD) "Backing up" else "Restoring",
        icon = type.icon,
        prominent = true,
        trailing = { PhasePill(snapshot.phase) },
    ) {
        CommittedProgress(
            snapshot.completedBytes, snapshot.totalBytes, snapshot.completedShards, snapshot.totalShards,
        )
        MetricRow("Speed", formatSpeed(snapshot.speedBps) ?: "Calculating…")
        MetricRow("Time left", snapshot.etaSeconds?.let(::formatEta) ?: "Calculating…")
        if (snapshot.desiredPackers + snapshot.desiredTransfers > 0) PipelineChip(snapshot, type)
        if (snapshot.message.isNotEmpty()) SupportingText(snapshot.message)
        if (snapshot.phase == OrchestratorPhase.VERIFYING || snapshot.phase == OrchestratorPhase.FINALIZING) {
            SupportingText("The transfer has finished. It is complete only after this check passes.")
        }
        if (snapshot.queuedCount > 0) SupportingText("${snapshot.queuedCount} more queued after this one")
    }
}

/** `P:2/3 U:2/2 Q:4`; `D` replaces `U` in a restore, which has no packers. */
@Composable
private fun PipelineChip(snapshot: OrchestratorSnapshot, type: JobType) {
    var explain by rememberSaveable { mutableStateOf(false) }
    val upload = type == JobType.UPLOAD
    val transfers = "${snapshot.activeTransfers}/${snapshot.desiredTransfers}"
    val workers = "${snapshot.activePackers}/${snapshot.desiredPackers}"
    AssistChip(
        onClick = { explain = true },
        label = {
            Text(
                if (upload) "P:$workers U:$transfers Q:${snapshot.queueDepth}" else "D:$transfers Q:${snapshot.queueDepth}",
                style = MetricTextStyle,
            )
        },
        trailingIcon = { Icon(Icons.Outlined.Info, contentDescription = "Explain these numbers") },
    )
    if (explain) {
        AlertDialog(
            onDismissRequest = { explain = false },
            title = { Text("How the transfer adapts") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (upload) {
                        Text("P $workers: shards being packed now / the current target.")
                        Text("U $transfers: shards being uploaded now / the current target.")
                        Text("Q ${snapshot.queueDepth}: packed shards waiting to upload.")
                    } else {
                        Text("D $transfers: shards being downloaded now / the current target.")
                        Text("Q ${snapshot.queueDepth}: downloaded shards waiting to be extracted.")
                    }
                    SupportingText(
                        "The targets rise while that makes the transfer faster, and drop when the server asks to slow " +
                            "down or space runs low. Q is not the list of queued jobs.",
                    )
                }
            },
            confirmButton = { TextButton(onClick = { explain = false }) { Text("Got it") } },
        )
    }
}

@Composable
private fun StoredProgressCard(job: JobRecord) {
    SectionCard(
        title = when {
            job.status != JobStatus.COMPLETED -> "Saved progress"
            job.jobType == JobType.UPLOAD -> "Backup complete"
            else -> "Files restored and verified"
        },
        icon = job.jobType.icon,
        prominent = true,
        trailing = { JobStatusPill(job.status) },
    ) {
        CommittedProgress(job.transferredBytes, job.totalBytes, job.completedShards, job.totalShards)
        if (job.status != JobStatus.COMPLETED) {
            if (job.errorMessage.isNotEmpty()) {
                Notice(job.errorMessage, if (job.status == JobStatus.FAILED) Tone.ERROR else Tone.WARNING)
            }
            if (job.completedShards > 0) {
                SupportingText("${job.completedShards} shards are verified and will not be transferred again.")
            }
        }
    }
}

@Composable
private fun CompletedCards(session: EngineSession, job: JobRecord, extras: RestoreExtras?, onOpenChecklist: () -> Unit) {
    if (extras != null) {
        if (extras.usesStaging) {
            Notice(
                "The files are in a staging folder. Move them with a computer before opening WhatsApp.",
                Tone.WARNING,
                title = "Staged files verified · Move still required",
            )
            AdbScriptCard(
                remember(job, extras) {
                    session.whatsApp.adbMoveScript(job.localPath, extras.finalDestination, job.totalFiles)
                },
            )
        } else if (job.localPath != extras.finalDestination) {
            Notice(
                "WhatsApp does not read from this folder. To use these files, they have to be moved to ${extras.finalDestination}.",
                Tone.WARNING,
                title = "Restored to a custom folder",
            )
        }
        SectionCard(title = "Bring your chats back", icon = Icons.Outlined.Checklist) {
            Text("Once the files are in WhatsApp's folder, WhatsApp still has to import them. The checklist walks you through it.")
            PrimaryButton("Continue to WhatsApp checklist", onClick = onOpenChecklist)
        }
    }
    SecondaryButton(
        if (extras == null) "Re-verify the files on this phone" else "Deep SHA-256 re-verify",
        onClick = { session.verifier.start(job.jobId, job.localPath) },
    )
}

@Composable
private fun AdbScriptCard(script: String) {
    val context = LocalContext.current
    var expanded by rememberSaveable { mutableStateOf(false) }
    SectionCard(title = "ADB move commands", icon = Icons.Outlined.Computer) {
        SupportingText("Run these on a computer with USB debugging enabled. Your existing folder is moved aside, not deleted.")
        if (expanded) {
            Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
                SelectionContainer {
                    Text(
                        script,
                        style = MetricTextStyle,
                        softWrap = false,
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(12.dp),
                    )
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SecondaryButton("Copy", onClick = { copyToClipboard(context, "ADB move commands", script) })
            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide" else "Show commands") }
        }
    }
}

@Composable
private fun DetailsCard(job: JobRecord, extras: RestoreExtras?) {
    SectionCard(title = "Details") {
        MetricRow("Storage", providerLabel(job.providerType))
        MetricRow("Backup folder", job.remoteBackupPath)
        MetricRow(if (job.jobType == JobType.UPLOAD) "Source" else "Destination", job.localPath)
        if (extras?.usesStaging == true) MetricRow("Final folder", extras.finalDestination)
        when (extras?.mergeStrategy) {
            "override_name" -> MetricRow("Merge", "Override by Name")
            "override_date" -> MetricRow("Merge", "Override by Date")
        }
        if (job.sourceDevice.isNotEmpty()) MetricRow("Backed up from", job.sourceDevice)
        MetricRow("Created", formatTimestamp(job.createdAt) ?: job.createdAt)
        MetricRow("Updated", formatTimestamp(job.updatedAt) ?: job.updatedAt)
        MetricRow("Job ID", job.jobId)
    }
}

@Composable
private fun KeepScreenOnRow(session: EngineSession) {
    val prefs by session.settings.prefs.collectAsStateWithLifecycle()
    val viewModel = screenViewModel { PrefsWriter(session) }
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Keep screen on", style = MaterialTheme.typography.bodyLarge)
            SupportingText("Only while this screen is open. The transfer also runs with the screen off.")
        }
        Switch(
            checked = prefs.keepScreenOn,
            onCheckedChange = { on -> viewModel.update { it.copy(keepScreenOn = on) } },
        )
    }
}

@Composable
private fun KeepScreenOn(session: EngineSession, active: Boolean) {
    val prefs by session.settings.prefs.collectAsStateWithLifecycle()
    val view = LocalView.current
    val keepOn = active && prefs.keepScreenOn
    DisposableEffect(view, keepOn) {
        view.keepScreenOn = keepOn
        onDispose { view.keepScreenOn = false }
    }
}

/** Saves preferences in a scope that outlives recomposition. */
internal class PrefsWriter(private val session: EngineSession) : ViewModel() {
    fun update(transform: (AndroidPrefs) -> AndroidPrefs) {
        viewModelScope.launch { attempt({ }) { session.settings.updatePrefs(transform) } }
    }
}

/** [sensitive] text is hidden from the clipboard preview and from keyboard history. */
internal fun copyToClipboard(context: Context, label: String, text: String, sensitive: Boolean = false) {
    val clip = ClipData.newPlainText(label, text)
    if (sensitive) {
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
    checkNotNull(context.getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
}
