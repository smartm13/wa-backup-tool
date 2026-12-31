package io.github.smartm13.wabackup.app.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import io.github.smartm13.wabackup.app.WaBackupApp
import io.github.smartm13.wabackup.app.data.EngineSession
import io.github.smartm13.wabackup.app.data.EngineState
import io.github.smartm13.wabackup.app.di.AppGraph
import io.github.smartm13.wabackup.app.ui.label
import io.github.smartm13.wabackup.engine.api.JobType
import io.github.smartm13.wabackup.engine.api.OrchestratorPhase
import io.github.smartm13.wabackup.engine.api.OrchestratorSnapshot
import io.github.smartm13.wabackup.engine.api.PauseReason
import io.github.smartm13.wabackup.engine.api.RunOutcome
import java.util.ArrayDeque
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Keeps the process alive while the shared orchestrator runs jobs. All fields are confined to the
 * main thread. It is not restarted after process death: the ledger keeps the job resumable and the
 * user resumes it from the app.
 */
class MigrationForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val graph: AppGraph get() = (application as WaBackupApp).graph
    private val transfers: TransferController get() = graph.transfers
    private lateinit var notifications: TransferNotifications

    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLockRenewedAt = 0L
    private var wifiLock: WifiManager.WifiLock? = null

    private val requests = ArrayDeque<String>()
    private var commandCount = 0
    private var latestStartId = 0
    private var runLoop: Job? = null
    private var currentJobId: String? = null
    private val reported = HashSet<Pair<String, OrchestratorPhase>>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifications = TransferNotifications(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        transfers.onServiceStarted()
        // Every startForegroundService() call must be answered with startForeground(), even to stop.
        if (!enterForeground(intent?.getStringExtra(EXTRA_JOB_ID))) {
            finish()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_PAUSE) {
            readySession()?.let(transfers::pause)
        } else {
            commandCount++
            intent?.getStringExtra(EXTRA_JOB_ID)?.let(::request)
            if (runLoop?.isActive != true) runLoop = scope.launch { runJobs() }
        }
        if (runLoop?.isActive != true) finish()
        return START_NOT_STICKY
    }

    /** Android 15+: the `dataSync` allowance is used up, and the app crashes unless we stop at once. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        graph.appScope.launch(Dispatchers.Main) {
            withTimeoutOrNull(TIMEOUT_GRACE_MS) {
                readySession()?.orchestrator?.pause(PauseReason.FGS_TIMEOUT)
            }
            finish()
            stopSelf()
        }
    }

    override fun onDestroy() {
        // If a job is somehow still running, cancelling its caller pauses it.
        scope.cancel()
        releaseLocks()
        transfers.onServiceStopped()
        readySession()?.jobs?.refresh()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ running jobs

    private fun request(jobId: String) {
        if (runLoop?.isActive != true) {
            requests.add(jobId)
            return
        }
        if (jobId == currentJobId) return
        scope.launch {
            readySession()?.orchestrator?.enqueue(jobId)
            commandCount++ // Makes the run loop look at the queue again.
        }
    }

    private suspend fun runJobs() {
        val session = withTimeoutOrNull(ENGINE_WAIT_MS) {
            graph.engine.filterIsInstance<EngineState.Ready>().first().session
        }
        if (session == null) {
            transfers.onServiceError("Allow All Files Access, then start the transfer again.")
            finish()
            return
        }

        val watcher = scope.launch { watch(session) }
        val results = scope.launch { session.orchestrator.snapshot.drop(1).collect(::reportFinished) }
        try {
            while (true) {
                val seen = commandCount
                val jobId = requests.poll()
                    ?: withContext(Dispatchers.IO) { session.jobStore.getNextQueuedJob()?.jobId }
                if (jobId == null) {
                    if (commandCount == seen) break else continue
                }
                if (!runOne(session, jobId)) break
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            transfers.onServiceError(e.message ?: "The transfer stopped unexpectedly.")
        } finally {
            watcher.cancel()
            results.cancel()
            finish()
        }
    }

    /** Returns `false` if the queue should not continue. */
    private suspend fun runOne(session: EngineSession, jobId: String): Boolean {
        currentJobId = jobId
        notifications.clearResult(jobId)
        reported.removeAll { it.first == jobId }
        val outcome = try {
            transfers.awaitFolderChanges()
            session.orchestrator.runJob(jobId)
        } finally {
            currentJobId = null
            session.jobs.refresh()
        }
        return when (outcome) {
            is RunOutcome.Completed -> true
            is RunOutcome.Failed -> {
                report(jobId, OrchestratorPhase.FAILED, "Transfer failed", outcome.message)
                true
            }
            is RunOutcome.Paused -> {
                if (outcome.reason != PauseReason.USER) {
                    val saved = "${outcome.job.completedShards} verified shards are saved."
                    val title = if (outcome.reason == PauseReason.FGS_TIMEOUT) {
                        "Android paused this background transfer"
                    } else {
                        "Transfer paused"
                    }
                    notifications.showResult(jobId, title, "${outcome.reason.label} $saved Tap to resume.")
                }
                false
            }
            is RunOutcome.Queued -> {
                transfers.onServiceError(
                    "Another process (PID ${outcome.active.pid}) is running a transfer. This one was queued.",
                )
                false
            }
        }
    }

    private fun reportFinished(snapshot: OrchestratorSnapshot) {
        val jobId = snapshot.activeJobId ?: return
        when (snapshot.phase) {
            OrchestratorPhase.COMPLETED -> {
                val isRestore = snapshot.jobType == JobType.DOWNLOAD
                report(
                    jobId,
                    snapshot.phase,
                    if (isRestore) "Files restored and verified" else "Backup complete",
                    if (isRestore) "Tap for the next steps in WhatsApp." else snapshot.backupId,
                )
            }
            OrchestratorPhase.FAILED ->
                report(jobId, snapshot.phase, "Transfer failed", snapshot.errorMessage ?: snapshot.message)
            else -> Unit
        }
    }

    private fun report(jobId: String, phase: OrchestratorPhase, title: String, text: String) {
        if (reported.add(jobId to phase)) notifications.showResult(jobId, title, text)
    }

    /** Once a second: notification, locks, and the voluntary stop before Android's 6-hour limit. */
    private suspend fun watch(session: EngineSession) {
        var allowanceStart = SystemClock.elapsedRealtime()
        var shown: Pair<OrchestratorSnapshot, Boolean>? = null
        while (scope.isActive) {
            val snapshot = session.orchestrator.snapshot.value
            if (snapshot.isRunning) holdLocks() else releaseLocks()

            val current = snapshot to transfers.state.value.pausing
            if (current != shown) {
                shown = current
                notifications.updateOngoing(notifications.ongoing(snapshot, currentJobId, current.second))
            }

            val now = SystemClock.elapsedRealtime()
            if (transfers.appVisible) allowanceStart = now
            if (now - allowanceStart >= CHECKPOINT_AFTER_MS) {
                allowanceStart = now
                // Separate coroutine: pausing ends the run, which cancels this one.
                graph.appScope.launch { session.orchestrator.pause(PauseReason.FGS_TIMEOUT) }
            }
            delay(1_000)
        }
    }

    // ------------------------------------------------------------------ foreground state and locks

    private fun enterForeground(jobId: String?): Boolean = try {
        ServiceCompat.startForeground(
            this,
            TransferNotifications.NOTIFICATION_ONGOING,
            notifications.ongoing(
                readySession()?.orchestrator?.snapshot?.value,
                currentJobId ?: jobId,
                transfers.state.value.pausing,
            ),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        transfers.onForegroundEntered()
        true
    } catch (e: IllegalStateException) {
        // ForegroundServiceStartNotAllowedException, e.g. the daily allowance is used up.
        transfers.onForegroundRefused("Android did not allow a background transfer. Open the app and try again.", e)
        false
    } catch (e: SecurityException) {
        transfers.onForegroundRefused("Android blocked the background transfer: ${e.message ?: "permission denied"}", e)
        false
    }

    /** Stops unless another start command is on its way; that one still needs a startForeground() call. */
    private fun finish() {
        releaseLocks()
        transfers.onServiceStopped()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(latestStartId)
    }

    /** Timed, so a bug can never drain the battery for longer than [WAKE_LOCK_MS]. */
    private fun holdLocks() {
        val now = SystemClock.elapsedRealtime()
        val lock = wakeLock ?: checkNotNull(getSystemService(PowerManager::class.java))
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WaBackup:transfer")
            .apply { setReferenceCounted(false) }
            .also { wakeLock = it }
        if (!lock.isHeld || now - wakeLockRenewedAt > WAKE_LOCK_MS / 2) {
            lock.acquire(WAKE_LOCK_MS)
            wakeLockRenewedAt = now
        }

        @Suppress("DEPRECATION") // Its replacement, LOW_LATENCY, only works with the screen on.
        val wifi = wifiLock ?: checkNotNull(applicationContext.getSystemService(WifiManager::class.java))
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "WaBackup:transfer")
            .apply { setReferenceCounted(false) }
            .also { wifiLock = it }
        if (!wifi.isHeld) wifi.acquire()
    }

    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
    }

    private fun readySession(): EngineSession? = (graph.engine.value as? EngineState.Ready)?.session

    companion object {
        private const val ACTION_RUN = "io.github.smartm13.wabackup.app.RUN"
        private const val ACTION_PAUSE = "io.github.smartm13.wabackup.app.PAUSE"
        private const val EXTRA_JOB_ID = "job_id"

        private const val WAKE_LOCK_MS = 10 * 60 * 1000L
        private const val ENGINE_WAIT_MS = 15_000L
        private const val TIMEOUT_GRACE_MS = 3_000L
        private const val CHECKPOINT_AFTER_MS = (5 * 60 + 45) * 60 * 1000L

        /** Runs [jobId], or the oldest queued job when it is `null`. */
        fun runIntent(context: Context, jobId: String?): Intent =
            Intent(context, MigrationForegroundService::class.java).setAction(ACTION_RUN).putExtra(EXTRA_JOB_ID, jobId)

        fun pauseIntent(context: Context): Intent =
            Intent(context, MigrationForegroundService::class.java).setAction(ACTION_PAUSE)
    }
}
