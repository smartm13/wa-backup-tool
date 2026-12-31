package io.github.smartm13.wabackup.app.ui.screens

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.smartm13.wabackup.app.data.EngineSession
import io.github.smartm13.wabackup.app.di.AppGraph
import io.github.smartm13.wabackup.app.ui.components.ActiveJobHero
import io.github.smartm13.wabackup.app.ui.components.JobCard
import io.github.smartm13.wabackup.app.ui.components.LoadingRow
import io.github.smartm13.wabackup.app.ui.components.Notice
import io.github.smartm13.wabackup.app.ui.components.ScrollingColumn
import io.github.smartm13.wabackup.app.ui.components.SecondaryButton
import io.github.smartm13.wabackup.app.ui.components.SupportingText
import io.github.smartm13.wabackup.app.ui.components.Tone
import io.github.smartm13.wabackup.app.ui.label
import io.github.smartm13.wabackup.app.ui.providerLabel
import io.github.smartm13.wabackup.engine.api.JobStatus
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JobsScreen(graph: AppGraph, session: EngineSession, onOpenJob: (String) -> Unit) {
    val snapshot by session.orchestrator.snapshot.collectAsStateWithLifecycle()
    val service by graph.transfers.state.collectAsStateWithLifecycle()
    val lists by session.jobs.lists.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    LaunchedEffect(session) { session.jobs.refresh() } // The CLI may have changed the shared ledger.

    Scaffold(topBar = { CenterAlignedTopAppBar(title = { Text("Jobs") }) }) { padding ->
        ScrollingColumn(Modifier.padding(padding)) {
            val current = lists
            if (current == null) {
                LoadingRow("Reading job history…")
                return@ScrollingColumn
            }
            current.error?.let { Notice(it, Tone.ERROR, title = "Could not read the job history") }

            val activeId = snapshot.activeJobId?.takeIf { snapshot.isRunning }
            if (activeId != null) ActiveJobHero(snapshot, onView = { onOpenJob(activeId) })

            if (current.queued.isNotEmpty()) {
                SectionTitle("Next up")
                if (!service.running) {
                    SecondaryButton("Start queue", onClick = graph.transfers::startNextQueued)
                }
                current.queued.forEachIndexed { index, job ->
                    JobCard(job, title = "${index + 1}. ${job.jobType.label} · ${providerLabel(job.providerType)}") {
                        SecondaryButton(
                            "Remove from queue",
                            onClick = { scope.launch { session.jobs.removeFromQueue(job.jobId) } },
                        )
                        SecondaryButton("View details", onClick = { onOpenJob(job.jobId) })
                    }
                }
            }

            SectionTitle("History")
            if (current.history.isEmpty()) SupportingText("Finished and paused jobs appear here.")
            current.history.forEach { job ->
                JobCard(job) {
                    if (job.status == JobStatus.COMPLETED) {
                        SecondaryButton(
                            "Deep SHA-256 re-verify",
                            onClick = { session.verifier.start(job.jobId, job.localPath) },
                        )
                    } else {
                        ResumeButton(graph, session, job.jobId)
                    }
                    SecondaryButton("View details", onClick = { onOpenJob(job.jobId) })
                }
            }
        }
    }
    VerifyDialog(session.verifier)
}

@Composable
private fun SectionTitle(text: String) =
    Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
