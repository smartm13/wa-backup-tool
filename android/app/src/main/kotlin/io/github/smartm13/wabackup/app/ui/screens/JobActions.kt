package io.github.smartm13.wabackup.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.smartm13.wabackup.app.data.EngineSession
import io.github.smartm13.wabackup.app.data.JobVerifier
import io.github.smartm13.wabackup.app.di.AppGraph
import io.github.smartm13.wabackup.app.ui.components.LoadingRow
import io.github.smartm13.wabackup.app.ui.components.MetricRow
import io.github.smartm13.wabackup.app.ui.components.Notice
import io.github.smartm13.wabackup.app.ui.components.PathText
import io.github.smartm13.wabackup.app.ui.components.SecondaryButton
import io.github.smartm13.wabackup.app.ui.components.SupportingText
import io.github.smartm13.wabackup.app.ui.components.Tone
import io.github.smartm13.wabackup.app.ui.formatCount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** A ViewModel with constructor arguments, scoped to the current destination. */
@Composable
internal inline fun <reified VM : ViewModel> screenViewModel(crossinline create: () -> VM): VM =
    viewModel(factory = viewModelFactory { initializer { create() } })

internal fun Throwable.userMessage(): String = message?.takeIf { it.isNotBlank() } ?: javaClass.simpleName

/** Runs [block], reporting failures but never swallowing cancellation. */
internal suspend fun attempt(onError: (String) -> Unit, block: suspend () -> Unit) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onError(e.userMessage())
    }
}

/** Resumes a job, or queues it when another one is running. Disabled while a pause is in progress. */
@Composable
internal fun ResumeButton(graph: AppGraph, session: EngineSession, jobId: String) {
    val service by graph.transfers.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    SecondaryButton(
        if (service.running) "Add to queue" else "Resume",
        enabled = !service.pausing,
        onClick = {
            scope.launch { attempt({ error = it }) { graph.transfers.startOrQueue(session, jobId).getOrThrow() } }
        },
    )
    error?.let { Notice(it, Tone.ERROR) }
}

/** Progress and result of [JobVerifier], wherever it was started. */
@Composable
internal fun VerifyDialog(verifier: JobVerifier) {
    val run = verifier.run.collectAsStateWithLifecycle().value ?: return
    val report = run.report
    AlertDialog(
        onDismissRequest = { if (!run.isRunning) verifier.dismiss() },
        title = {
            Text(
                when {
                    run.isRunning -> "Checking every file"
                    report == null -> "Could not check the files"
                    report.ok -> "All files match"
                    else -> "Some files do not match"
                },
            )
        },
        text = {
            Column(
                Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PathText(run.target)
                when {
                    run.isRunning && run.total == 0 -> LoadingRow("Reading the file list…")
                    run.isRunning -> {
                        LinearProgressIndicator(
                            progress = { run.checked.toFloat() / run.total },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        MetricRow("Checked", "${formatCount(run.checked)} / ${formatCount(run.total)}")
                        SupportingText("SHA-256 is computed for each file, so this can take a while.")
                    }
                    report != null -> {
                        MetricRow("SHA-256 verified", formatCount(report.verified))
                        MetricRow("Preserved by merge", formatCount(report.preserved))
                        MetricRow("Missing", formatCount(report.missing))
                        MetricRow("Mismatched", formatCount(report.mismatched))
                        if (report.preserved > 0) {
                            SupportingText("Preserved files were yours before the restore; only their presence is checked.")
                        }
                        if (!report.ok) {
                            SupportingText("WhatsApp changes and deletes its own files in normal use, so differences are expected once it has run.")
                        }
                        report.problems.forEach { PathText(it) }
                    }
                    else -> Notice(run.error.orEmpty(), Tone.ERROR)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = verifier::dismiss) { Text(if (run.isRunning) "Stop" else "Close") }
        },
    )
}
