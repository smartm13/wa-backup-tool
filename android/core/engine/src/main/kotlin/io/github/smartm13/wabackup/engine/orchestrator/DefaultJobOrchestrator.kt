package io.github.smartm13.wabackup.engine.orchestrator

import io.github.smartm13.wabackup.engine.api.ActiveRunInfo
import io.github.smartm13.wabackup.engine.api.BackupJobRequest
import io.github.smartm13.wabackup.engine.api.JobOrchestrator
import io.github.smartm13.wabackup.engine.api.JobRecord
import io.github.smartm13.wabackup.engine.api.JobStatus
import io.github.smartm13.wabackup.engine.api.JobStore
import io.github.smartm13.wabackup.engine.api.JobType
import io.github.smartm13.wabackup.engine.api.LockResult
import io.github.smartm13.wabackup.engine.api.MergePreview
import io.github.smartm13.wabackup.engine.api.OrchestratorPhase
import io.github.smartm13.wabackup.engine.api.OrchestratorSnapshot
import io.github.smartm13.wabackup.engine.api.PauseReason
import io.github.smartm13.wabackup.engine.api.PlatformInfo
import io.github.smartm13.wabackup.engine.api.RestoreJobRequest
import io.github.smartm13.wabackup.engine.api.RunOutcome
import io.github.smartm13.wabackup.engine.api.RunnerLock
import io.github.smartm13.wabackup.engine.api.StorageErrorKind
import io.github.smartm13.wabackup.engine.api.StorageProvider
import io.github.smartm13.wabackup.engine.api.StorageProviderException
import io.github.smartm13.wabackup.engine.api.StorageProviderFactory
import io.github.smartm13.wabackup.engine.api.UploadSessionStore
import io.github.smartm13.wabackup.engine.io.deleteTreeQuietly
import io.github.smartm13.wabackup.engine.io.randomHex
import io.github.smartm13.wabackup.engine.merge.MergeAnalyzer
import io.github.smartm13.wabackup.engine.scan.AdbFallback
import io.github.smartm13.wabackup.engine.scan.WhatsAppScanner
import io.github.smartm13.wabackup.engine.state.AuthStoreLockedException
import io.github.smartm13.wabackup.format.BackupState
import io.github.smartm13.wabackup.format.BackupSummary
import io.github.smartm13.wabackup.format.CompactJson
import io.github.smartm13.wabackup.format.TarEngine
import io.github.smartm13.wabackup.format.Utf8PathComparator
import io.github.smartm13.wabackup.format.generateBackupId
import io.github.smartm13.wabackup.format.utcNowIso
import java.io.IOException
import java.nio.file.Path
import java.nio.file.Paths
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Some source paths could not be read, so a backup would not be lossless. */
class IncompleteScanException(val errors: List<String>) : IOException(
    "Refusing to create a backup with ${errors.size} unreadable path(s) (lossless guarantee violated): " +
        errors.take(5).joinToString("; "),
)

/**
 * The [JobOrchestrator] for the ledger in [store].
 *
 * Paused and failed jobs keep their scratch files, so resuming does not repack finished shards.
 * After the job given to [runJob] completes or fails, queued jobs run in FIFO order under the same
 * lock. A failed job does not stop the queue; a paused one does.
 *
 * @param providers must also accept the `configJson` of jobs created by the CLI.
 * @param scratchRoot each job uses the subfolder named after its id.
 */
class DefaultJobOrchestrator(
    private val store: JobStore,
    private val lock: RunnerLock,
    private val providers: StorageProviderFactory,
    uploadSessions: UploadSessionStore,
    private val platform: PlatformInfo,
    scratchRoot: Path,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : JobOrchestrator {
    private val env = RunnerEnvironment(store, lock, uploadSessions, platform, scratchRoot)
    private val snapshots = MutableStateFlow(OrchestratorSnapshot())
    override val snapshot: StateFlow<OrchestratorSnapshot> = snapshots.asStateFlow()

    /**
     * Guards [session] and which job it works on. Choosing a job, queueing one and deleting one all
     * happen under this lock, so a job can never be deleted between being chosen and being started.
     */
    private val sessionMutex = Mutex()
    private var session: Session? = null

    /** One [runJob] call that holds the runner lock, including the queue it drains. */
    private class Session(job: JobRecord) {
        val finished = CompletableDeferred<Unit>()

        /** From the moment a job is chosen until its outcome is recorded. Requires [sessionMutex]. */
        var activeJob: JobRecord? = job
        private var work: Job? = null

        @get:Synchronized
        var pauseReason: PauseReason? = null
            private set

        /** Returns false if the session was paused before the job could start. */
        @Synchronized
        fun attach(newWork: Job): Boolean {
            work = newWork
            return pauseReason == null
        }

        @Synchronized
        fun requestPause(reason: PauseReason) {
            if (pauseReason == null) pauseReason = reason
            work?.cancel()
        }
    }

    // ------------------------------------------------------------------ creating jobs

    override suspend fun createBackupJob(request: BackupJobRequest): JobRecord = withContext(ioDispatcher) {
        val scan = request.scan
        if (scan.hasErrors && !request.allowScanErrors) throw IncompleteScanException(scan.errors)
        val (shards, files) = TarEngine.planShards(scan.files, request.targetShardBytes)
        val backupId = generateBackupId(request.deviceName, request.label)
        val now = utcNowIso()
        val job = JobRecord(
            jobId = "up_${randomHex(10)}",
            jobType = JobType.UPLOAD,
            status = JobStatus.PLANNING,
            backupId = backupId,
            providerType = request.provider.providerType,
            providerConfigJson = request.provider.configJson(),
            remoteMasterPath = request.masterDir,
            remoteBackupPath = request.provider.join(request.masterDir, backupId),
            localPath = scan.sourcePath,
            sourceDevice = request.deviceName,
            totalFiles = files.size,
            totalBytes = scan.totalBytes,
            totalShards = shards.size,
            createdAt = now,
            updatedAt = now,
        )
        val extra = BackupExtra(
            variant = scan.variant,
            totalDirs = scan.totalDirs,
            emptyDirs = scan.emptyDirs,
            latestMsgstore = scan.latestMsgstore,
            targetShardBytes = request.targetShardBytes,
        )
        store.createJob(job, shards, files, CompactJson.encodeToString(BackupExtra.serializer(), extra))
        job
    }

    override suspend fun createRestoreJob(request: RestoreJobRequest): JobRecord = withContext(ioDispatcher) {
        val backup = request.backup
        require(backup.state == BackupState.COMPLETE) {
            "Backup '${backup.backupId}' is not COMPLETE (state=${backup.state}) and cannot be restored."
        }
        val finalDest = request.finalWhatsappDest.ifEmpty { WhatsAppScanner.defaultDestForVariant(backup.whatsappVariant) }
        if (request.useStagingAdb) {
            // Now, rather than after hours of restoring.
            AdbFallback.requireSafePath(request.localDestDir)
            AdbFallback.requireSafePath(finalDest)
        }
        val manifest = request.manifest ?: loadVerifiedManifest(backup, request.provider)
        val skip = request.skipRelPaths
        val fullySkipped = if (skip.isEmpty()) {
            emptySet()
        } else {
            manifest.files.groupBy { it.shardIndex }.filterValues { files -> files.all { it.relPath in skip } }.keys
        }
        val now = utcNowIso()
        val job = JobRecord(
            jobId = "dn_${randomHex(10)}",
            jobType = JobType.DOWNLOAD,
            status = JobStatus.PLANNING,
            backupId = backup.backupId,
            providerType = request.provider.providerType,
            providerConfigJson = request.provider.configJson(),
            remoteMasterPath = request.masterDir,
            remoteBackupPath = backup.remoteFolder,
            localPath = request.localDestDir,
            sourceDevice = backup.sourceDevice.ifEmpty { manifest.sourceDevice },
            totalFiles = manifest.files.size,
            totalBytes = manifest.totalBytes,
            totalShards = manifest.shards.size,
            createdAt = now,
            updatedAt = now,
        )
        val extra = RestoreExtra(
            emptyDirs = manifest.emptyDirs,
            useStagingAdb = request.useStagingAdb,
            finalWhatsappDest = finalDest,
            latestMsgstore = manifest.latestMsgstore,
            mergeStrategy = request.mergeStrategy?.wireName.orEmpty(),
            skipRelPaths = skip.sortedWith(Utf8PathComparator),
        )
        store.createJob(
            job, manifest.shards, manifest.files, CompactJson.encodeToString(RestoreExtra.serializer(), extra), fullySkipped,
        )
        checkNotNull(store.getJob(job.jobId))
    }

    override suspend fun previewMerge(
        backup: BackupSummary,
        provider: StorageProvider,
        localDestDir: String,
    ): MergePreview = withContext(ioDispatcher) {
        val manifest = loadVerifiedManifest(backup, provider)
        MergeAnalyzer.analyzeMergePreview(MergeAnalyzer.scanExistingTreeMetadata(Paths.get(localDestDir)), manifest)
    }

    // ------------------------------------------------------------------ running jobs

    override suspend fun runJob(jobId: String): RunOutcome {
        val job: JobRecord
        val own: Session
        sessionMutex.withLock {
            job = withContext(ioDispatcher) { store.getJob(jobId) } ?: throw IllegalArgumentException("Job not found: $jobId")
            session?.let { running ->
                // Queueing the active job behind itself would run it twice.
                val isActive = running.activeJob?.jobId == jobId
                return queueBehind(jobId, describe(running), enqueue = !isActive)
            }
            own = Session(job)
            session = own
        }

        try {
            val lockResult = acquireLock(job)
            if (lockResult is LockResult.Busy) {
                return sessionMutex.withLock {
                    own.activeJob = null
                    queueBehind(jobId, lockResult.active, enqueue = lockResult.active.jobId != jobId)
                }
            }

            val outcome = execute(job, own)
            if (outcome !is RunOutcome.Paused) drainQueue(own)
            return outcome
        } finally {
            withContext(NonCancellable) {
                sessionMutex.withLock { close(own) }
                own.finished.complete(Unit)
            }
        }
    }

    /**
     * Another process that only asks who is running holds the lock for an instant. Queueing behind it
     * would strand the job, because nobody is there to run the queue.
     */
    private suspend fun acquireLock(job: JobRecord): LockResult {
        repeat(LOCK_RETRIES) {
            val result = withContext(ioDispatcher) { lock.tryAcquire(job) }
            if (result !is LockResult.Busy) return result
            delay(LOCK_RETRY_DELAY_MS)
        }
        return withContext(ioDispatcher) { lock.tryAcquire(job) }
    }

    override suspend fun enqueue(jobId: String) {
        sessionMutex.withLock {
            if (session?.activeJob?.jobId != jobId) withContext(ioDispatcher) { store.enqueueJob(jobId) }
            refreshQueuedCount()
        }
    }

    override suspend fun pause(reason: PauseReason) {
        // Under the mutex, so that a session which is told to pause does not choose another job.
        val running = sessionMutex.withLock { session?.also { it.requestPause(reason) } } ?: return
        running.finished.await()
    }

    override suspend fun discardJob(jobId: String) {
        while (true) {
            val running = sessionMutex.withLock {
                val current = session?.takeIf { it.activeJob?.jobId == jobId }
                if (current == null) deleteInactive(jobId) else current.requestPause(PauseReason.USER)
                current
            } ?: return
            // Then look again: someone may have started the job once more.
            running.finished.await()
        }
    }

    /** Requires [sessionMutex], which keeps the job from being started meanwhile. */
    private suspend fun deleteInactive(jobId: String) {
        val active = withContext(ioDispatcher) { lock.getActiveRun() }
        // While we hold the lock ourselves, its metadata may still name the job that ran before.
        val runsElsewhere = active?.jobId == jobId && (session == null || active.pid != platform.pid)
        check(!runsElsewhere) { "Job $jobId is running in another process (PID ${active?.pid})" }
        withContext(NonCancellable + ioDispatcher) {
            store.deleteJob(jobId)
            env.uploadSessions.removeForJob(jobId)
            deleteTreeQuietly(env.scratchDir(jobId))
            snapshots.update { if (it.activeJobId == jobId) OrchestratorSnapshot() else it }
            refreshQueuedCount()
        }
    }

    /** Runs queued jobs until the queue is empty or something pauses the session. */
    private suspend fun drainQueue(own: Session) {
        while (true) {
            val next = sessionMutex.withLock {
                if (own.pauseReason != null) {
                    close(own)
                    return
                }
                val queued = withContext(ioDispatcher) { store.getNextQueuedJob() }
                // Close within the same critical section: a job queued a moment later finds no session
                // and starts its own, instead of waiting behind one that has stopped looking.
                if (queued == null) close(own)
                own.activeJob = queued
                queued
            } ?: return
            withContext(ioDispatcher) { lock.updateJob(next) }
            if (execute(next, own) is RunOutcome.Paused) return
        }
    }

    /** Requires [sessionMutex]. */
    private suspend fun close(own: Session) {
        if (session !== own) return
        withContext(NonCancellable + ioDispatcher) { lock.release() }
        session = null
    }

    /** Requires [sessionMutex]. */
    private suspend fun queueBehind(jobId: String, active: ActiveRunInfo, enqueue: Boolean): RunOutcome.Queued {
        if (enqueue) withContext(ioDispatcher) { store.enqueueJob(jobId) }
        refreshQueuedCount()
        return RunOutcome.Queued(jobId, active)
    }

    private suspend fun refreshQueuedCount() {
        val count = withContext(ioDispatcher) { store.listQueuedJobs().size }
        snapshots.update { it.copy(queuedCount = count) }
    }

    /** Requires [sessionMutex]. */
    private suspend fun describe(running: Session): ActiveRunInfo {
        withContext(ioDispatcher) { lock.getActiveRun() }?.let { return it }
        val job = running.activeJob
        return ActiveRunInfo(pid = platform.pid, jobId = job?.jobId.orEmpty(), jobType = job?.jobType?.name ?: "JOB")
    }

    /**
     * Runs one job and records how it ended. Pausing and cancelling the caller both cancel the work
     * and wait until it has stopped before the status is written.
     */
    private suspend fun execute(job: JobRecord, own: Session): RunOutcome = supervisorScope {
        val work = async(ioDispatcher, start = CoroutineStart.LAZY) {
            store.updateJobStatus(job.jobId, JobStatus.RUNNING)
            snapshots.update { it.copy(queuedCount = store.listQueuedJobs().size) }
            val tracker = ProgressTracker(job, platform, snapshots)
            val provider = providers.create(job.providerType, job.providerConfigJson)
            when (job.jobType) {
                JobType.UPLOAD -> BackupRunner(env, job, provider, tracker)
                JobType.DOWNLOAD -> RestoreRunner(env, job, provider, tracker)
            }.run()
        }
        if (!own.attach(work)) work.cancel()

        val failure = try {
            work.await()
            null
        } catch (t: Throwable) {
            t
        }
        val callerCancelled = !isActive
        val outcome = withContext(NonCancellable + ioDispatcher) {
            work.cancelAndJoin()
            // From here on the job is no longer active and may be queued or deleted again.
            sessionMutex.withLock {
                conclude(job, failure, own.pauseReason ?: if (callerCancelled) PauseReason.USER else null).also {
                    own.activeJob = null
                    // A job started a moment later must get its own session, not queue behind this one.
                    if (it is RunOutcome.Paused) close(own)
                }
            }
        }
        ensureActive()
        outcome
    }

    private fun conclude(job: JobRecord, failure: Throwable?, requestedPause: PauseReason?): RunOutcome {
        fun current() = store.getJob(job.jobId) ?: job

        // The pause may have arrived after the work was already complete.
        if (failure == null || current().status == JobStatus.COMPLETED) {
            snapshots.update {
                it.copy(
                    phase = OrchestratorPhase.COMPLETED,
                    completedShards = it.totalShards,
                    completedBytes = it.totalBytes,
                    etaSeconds = 0,
                    message = "",
                )
            }
            return RunOutcome.Completed(current())
        }

        val detail = failure.message ?: failure.javaClass.simpleName
        val pause = requestedPause ?: pauseReasonFor(failure)
        if (pause != null) {
            val message = when (pause) {
                PauseReason.USER -> "Paused by user"
                PauseReason.FGS_TIMEOUT -> "Paused: Android's daily limit for background transfers was reached"
                PauseReason.NETWORK -> if (requestedPause == null) "Paused: $detail" else "Paused: network unavailable"
                PauseReason.AUTH -> if (requestedPause == null) "Paused: $detail" else "Paused: sign-in required"
            }
            store.updateJobStatus(job.jobId, JobStatus.PAUSED, message)
            snapshots.update {
                it.stopped(job, OrchestratorPhase.PAUSED).copy(message = message, isPaused = true, pauseReason = pause)
            }
            return RunOutcome.Paused(current(), pause)
        }
        store.updateJobStatus(job.jobId, JobStatus.FAILED, detail)
        snapshots.update { it.stopped(job, OrchestratorPhase.FAILED).copy(message = detail, errorMessage = detail) }
        return RunOutcome.Failed(current(), detail)
    }

    private fun OrchestratorSnapshot.stopped(job: JobRecord, phase: OrchestratorPhase) = copy(
        activeJobId = job.jobId,
        backupId = job.backupId,
        jobType = job.jobType,
        phase = phase,
        speedBps = 0.0,
        etaSeconds = null,
    )

    private fun pauseReasonFor(failure: Throwable): PauseReason? {
        for (cause in generateSequence(failure) { it.cause }.take(MAX_CAUSE_DEPTH)) {
            when {
                cause is AuthStoreLockedException -> return PauseReason.AUTH
                cause is StorageProviderException && cause.kind == StorageErrorKind.AUTH -> return PauseReason.AUTH
                cause is StorageProviderException && cause.kind == StorageErrorKind.NETWORK -> return PauseReason.NETWORK
            }
        }
        return null
    }

    private companion object {
        const val MAX_CAUSE_DEPTH = 8
        const val LOCK_RETRIES = 2
        const val LOCK_RETRY_DELAY_MS = 30L
    }
}
