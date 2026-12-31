package io.github.smartm13.wabackup.app.service

import android.content.Context
import androidx.core.content.ContextCompat
import io.github.smartm13.wabackup.app.data.EngineSession
import io.github.smartm13.wabackup.engine.api.JobStatus
import io.github.smartm13.wabackup.engine.api.PauseReason
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class TransferServiceState(
    /** The foreground service is running jobs, or about to. */
    val running: Boolean = false,
    val pausing: Boolean = false,
    /** Why the last run could not start or stopped unexpectedly. */
    val error: String? = null,
    /** Something the user should know although the transfer itself is fine. */
    val warning: String? = null,
)

/** The transfer service did not start. The message is written for the user. */
class TransferStartException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The UI's handle on [MigrationForegroundService]. Start transfers from the main thread. */
class TransferController(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(TransferServiceState())
    val state: StateFlow<TransferServiceState> = _state.asStateFlow()

    /** Android resets the 6-hour `dataSync` allowance while the app is visible. */
    @Volatile
    var appVisible: Boolean = false

    /** Completed by the service once Android let it enter the foreground, or refused. Main thread only. */
    private var pendingStart: CompletableDeferred<Result<Unit>>? = null

    private val folderChanges = Mutex()

    /**
     * Starts [jobId], or queues it behind the job that is already running.
     *
     * Success means that the service really is in the foreground: Android can still refuse after
     * accepting the start request, e.g. when the daily allowance is used up. On failure the job has
     * not run and is still in the ledger; its message can be shown to the user.
     */
    suspend fun startOrQueue(session: EngineSession, jobId: String): Result<Unit> {
        if (!_state.value.running) return startJobChecked(jobId)
        try {
            session.orchestrator.enqueue(jobId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.failure(e)
        }
        session.jobs.refresh()
        // Covers the active job finishing just before the new entry was written.
        val started = startJobChecked(null)
        // If the service is still busy, it finds the new entry by itself.
        return if (_state.value.running) Result.success(Unit) else started
    }

    /** From a button: a failure is reported through [state]. */
    fun startNextQueued() {
        scope.launch(Dispatchers.Main.immediate) {
            startJobChecked(null).onFailure { onServiceError(it.message.orEmpty()) }
        }
    }

    /** Keeps a job that could not be started resumable, with the reason in the ledger and on screen. */
    suspend fun keepForResume(session: EngineSession, jobId: String, reason: String) {
        onServiceError(reason)
        withContext(Dispatchers.IO) {
            val status = session.jobStore.getJob(jobId)?.status
            // A start that was only slow may have begun meanwhile.
            if (status == JobStatus.PLANNING || status == JobStatus.QUEUED) {
                session.jobStore.updateJobStatus(jobId, JobStatus.PAUSED, reason)
            }
        }
        session.jobs.refresh()
    }

    /**
     * Runs [block] while the service holds back new jobs. A restore can then be started before the
     * folder it replaces is deleted, yet not write anything until that has freed its space.
     */
    suspend fun <T> holdingBackJobs(block: suspend () -> T): T = folderChanges.withLock { block() }

    internal suspend fun awaitFolderChanges() = folderChanges.withLock { }

    fun pause(session: EngineSession) {
        if (_state.value.pausing) return
        _state.update { it.copy(pausing = true) }
        scope.launch {
            try {
                session.orchestrator.pause(PauseReason.USER)
            } finally {
                _state.update { it.copy(pausing = false) }
                session.jobs.refresh()
            }
        }
    }

    fun clearError() = _state.update { it.copy(error = null) }

    fun showWarning(message: String) = _state.update { it.copy(warning = message) }

    fun clearWarning() = _state.update { it.copy(warning = null) }

    internal fun onServiceStarted() = _state.update { it.copy(running = true) }

    internal fun onForegroundEntered() {
        pendingStart?.complete(Result.success(Unit))
    }

    /** Whoever is waiting for the start reports the failure; otherwise it is reported here. */
    internal fun onForegroundRefused(message: String, cause: Exception) {
        val reported = pendingStart?.complete(Result.failure(TransferStartException(message, cause))) ?: false
        if (!reported) onServiceError(message)
    }

    internal fun onServiceStopped() = _state.update { it.copy(running = false) }

    internal fun onServiceError(message: String) = _state.update { it.copy(error = message) }

    /** Starts the service for [jobId], or for the queue if it is `null`, and waits until it is in the foreground. */
    private suspend fun startJobChecked(jobId: String?): Result<Unit> {
        val wasRunning = _state.value.running
        val confirmation = pendingStart?.takeIf { it.isActive }
            ?: CompletableDeferred<Result<Unit>>().also { pendingStart = it }
        _state.update { it.copy(running = true, error = null) }
        try {
            ContextCompat.startForegroundService(context, MigrationForegroundService.runIntent(context, jobId))
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException: the app is no longer in the foreground.
            return notStarted(wasRunning, "Android did not allow the transfer to start. Keep the app open and try again.", e)
        } catch (e: SecurityException) {
            return notStarted(wasRunning, "Android blocked the transfer service: ${e.message ?: "permission denied"}", e)
        }
        return withTimeoutOrNull(START_TIMEOUT_MS) { confirmation.await() }
            ?: notStarted(wasRunning, "Android did not start the transfer in time. Try again.", null)
    }

    private fun notStarted(wasRunning: Boolean, message: String, cause: Exception?): Result<Unit> {
        val failure = Result.failure<Unit>(TransferStartException(message, cause))
        pendingStart?.complete(failure)
        pendingStart = null
        _state.update { it.copy(running = wasRunning) }
        return failure
    }

    private companion object {
        const val START_TIMEOUT_MS = 10_000L
    }
}
