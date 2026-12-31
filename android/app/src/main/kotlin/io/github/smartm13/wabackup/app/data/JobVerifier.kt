package io.github.smartm13.wabackup.app.data

import io.github.smartm13.wabackup.engine.api.JobStore
import io.github.smartm13.wabackup.engine.api.JobType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class VerifyRun(
    val jobId: String,
    val target: String,
    val checked: Int = 0,
    val total: Int = 0,
    val report: VerifyReport? = null,
    val error: String? = null,
) {
    val isRunning: Boolean get() = report == null && error == null
}

/** Re-hashes one job's files at a time. Runs in the app scope, so leaving the screen does not stop it. */
class JobVerifier(
    private val store: JobStore,
    private val files: WhatsAppFiles,
    private val extras: suspend (String) -> RestoreExtras,
    private val scope: CoroutineScope,
) {
    private val _run = MutableStateFlow<VerifyRun?>(null)
    val run: StateFlow<VerifyRun?> = _run.asStateFlow()
    private var work: Job? = null

    /** Main thread only. Ignored while another check is running. */
    fun start(jobId: String, root: String) {
        if (_run.value?.isRunning == true) return
        val pending = VerifyRun(jobId, root)
        _run.value = pending
        work = scope.launch {
            _run.value = try {
                pending.copy(report = verify(jobId, root))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                pending.copy(error = e.message ?: "Verification failed")
            }
        }
    }

    /** Cancels a running check and forgets the result. */
    fun dismiss() {
        work?.cancel()
        work = null
        _run.value = null
    }

    private suspend fun verify(jobId: String, root: String): VerifyReport {
        val (job, expected) = withContext(Dispatchers.IO) { store.getJob(jobId) to store.getAllFiles(jobId) }
        val preserved = if (job?.jobType == JobType.DOWNLOAD) extras(jobId).skippedPaths else emptySet()
        _run.update { it?.copy(total = expected.size) }
        return files.verify(root, expected, preserved) { checked ->
            if (checked % PROGRESS_STEP == 0) _run.update { it?.copy(checked = checked) }
        }
    }

    private companion object {
        const val PROGRESS_STEP = 50
    }
}
