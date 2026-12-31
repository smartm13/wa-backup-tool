package io.github.smartm13.wabackup.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import io.github.smartm13.wabackup.app.ui.formatBytePair
import io.github.smartm13.wabackup.app.ui.formatTimestamp
import io.github.smartm13.wabackup.app.ui.label
import io.github.smartm13.wabackup.app.ui.providerLabel
import io.github.smartm13.wabackup.app.ui.theme.MetricTextStyle
import io.github.smartm13.wabackup.engine.api.JobStatus
import io.github.smartm13.wabackup.engine.api.JobSummary
import io.github.smartm13.wabackup.engine.api.JobType
import io.github.smartm13.wabackup.engine.api.OrchestratorSnapshot

val JobType.icon: ImageVector
    get() = if (this == JobType.UPLOAD) Icons.Outlined.CloudUpload else Icons.Outlined.CloudDownload

/** Only bytes and shards that are already safe; in-flight data can still be retried. */
@Composable
fun CommittedProgress(
    completedBytes: Long,
    totalBytes: Long,
    completedShards: Int,
    totalShards: Int,
    modifier: Modifier = Modifier,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        LinearProgressIndicator(
            progress = {
                if (totalBytes <= 0) 0f else (completedBytes.toDouble() / totalBytes).coerceIn(0.0, 1.0).toFloat()
            },
            modifier = Modifier.fillMaxWidth().height(8.dp),
        )
        Text(
            "${formatBytePair(completedBytes, totalBytes)} · $completedShards / $totalShards shards verified",
            style = MetricTextStyle,
        )
    }
}

/** The job running right now, as shown on Home and Jobs. */
@Composable
fun ActiveJobHero(snapshot: OrchestratorSnapshot, onView: () -> Unit, modifier: Modifier = Modifier) {
    val type = snapshot.jobType ?: JobType.UPLOAD
    SectionCard(
        modifier = modifier,
        title = "${type.label} in progress",
        icon = type.icon,
        prominent = true,
        trailing = { PhasePill(snapshot.phase) },
    ) {
        if (snapshot.backupId.isNotEmpty()) PathText(snapshot.backupId, maxLines = 1)
        CommittedProgress(
            snapshot.completedBytes, snapshot.totalBytes, snapshot.completedShards, snapshot.totalShards,
        )
        if (snapshot.queuedCount > 0) SupportingText("${snapshot.queuedCount} more queued")
        PrimaryButton("View transfer", onClick = onView)
    }
}

/** One ledger row. [actions] are laid out in a wrapping row. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun JobCard(
    job: JobSummary,
    modifier: Modifier = Modifier,
    title: String = "${job.jobType.label} · ${providerLabel(job.providerType)}",
    actions: @Composable () -> Unit,
) {
    SectionCard(
        modifier = modifier,
        title = title,
        icon = job.jobType.icon,
        trailing = { JobStatusPill(job.status) },
    ) {
        PathText(job.backupId, maxLines = 1)
        if (job.status == JobStatus.COMPLETED) {
            Text(
                "${formatBytePair(job.transferredBytes, job.totalBytes)} · ${job.totalShards} shards",
                style = MetricTextStyle,
            )
        } else {
            CommittedProgress(job.transferredBytes, job.totalBytes, job.completedShards, job.totalShards)
        }
        formatTimestamp(job.updatedAt)?.let { SupportingText("Updated $it") }
        if (job.errorMessage.isNotEmpty() && job.status != JobStatus.COMPLETED) {
            Text(
                job.errorMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = (if (job.status == JobStatus.FAILED) Tone.ERROR else Tone.WARNING).colors().content,
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { actions() }
    }
}

@Composable
fun SecondaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    OutlinedButton(onClick = onClick, modifier = modifier, enabled = enabled) { Text(text) }
}
