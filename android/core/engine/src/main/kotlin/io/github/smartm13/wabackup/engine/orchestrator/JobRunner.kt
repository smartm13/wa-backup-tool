package io.github.smartm13.wabackup.engine.orchestrator

import io.github.smartm13.wabackup.engine.adaptive.AdaptiveController
import io.github.smartm13.wabackup.engine.api.JobRecord
import io.github.smartm13.wabackup.engine.api.JobStore
import io.github.smartm13.wabackup.engine.api.PlatformInfo
import io.github.smartm13.wabackup.engine.api.RunnerLock
import io.github.smartm13.wabackup.engine.api.StorageErrorKind
import io.github.smartm13.wabackup.engine.api.StorageProvider
import io.github.smartm13.wabackup.engine.api.StorageProviderException
import io.github.smartm13.wabackup.engine.api.TransferSink
import io.github.smartm13.wabackup.engine.api.UploadSessionStore
import io.github.smartm13.wabackup.format.FileEntry
import io.github.smartm13.wabackup.format.ShardInfo
import io.github.smartm13.wabackup.format.formatBytes
import java.io.IOException
import java.nio.file.Path
import kotlinx.coroutines.delay

internal class RunnerEnvironment(
    val store: JobStore,
    val lock: RunnerLock,
    val uploadSessions: UploadSessionStore,
    val platform: PlatformInfo,
    val scratchRoot: Path,
) {
    fun scratchDir(jobId: String): Path = scratchRoot.resolve(jobId)
}

/** What backups and restores have in common. One instance runs one job once. */
internal abstract class JobRunner(
    protected val env: RunnerEnvironment,
    protected val job: JobRecord,
    protected val provider: StorageProvider,
    protected val tracker: ProgressTracker,
) {
    protected val scratchDir: Path = env.scratchDir(job.jobId)
    protected val shardsDir: String = provider.join(job.remoteBackupPath, "shards")
    protected val scratchSpace = ScratchSpace(env.platform, env.scratchRoot)

    /** Runs to completion, or throws and leaves the job resumable. Expects an I/O dispatcher. */
    abstract suspend fun run()

    /**
     * Call after reading the job's rows and before acting on them. Deleting a job removes all its rows
     * at once, so if the job still exists now, what was read before is complete.
     */
    protected fun requireIntact(shardCount: Int) =
        check(env.store.getJob(job.jobId) != null && shardCount == job.totalShards) { "Job was deleted or incomplete" }

    protected fun markDone(shard: ShardInfo, updatedFiles: List<FileEntry> = emptyList()) {
        env.store.markShardDone(job.jobId, shard, updatedFiles)
        tracker.shardDone(shard)
        env.store.getJob(job.jobId)?.let(env.lock::updateJob)
    }

    /** The CLI's `choose_worker_count`: how many transfers the scratch disk can feed, at most 3. */
    protected fun initialTransfers(maxShardBytes: Long): Int {
        val free = env.platform.availableBytes(env.scratchRoot) ?: return DEFAULT_TRANSFERS
        val unit = maxOf(maxShardBytes, 64L * 1024 * 1024)
        return (DEFAULT_TRANSFERS downTo 1).firstOrNull { (it + 1) * unit + WORKER_HEADROOM_BYTES <= free } ?: 1
    }

    protected fun sinkFor(shard: ShardInfo, controller: AdaptiveController?): TransferSink = object : TransferSink {
        override fun onBytes(delta: Long) = tracker.moved(shard, delta)

        override fun onRateLimited(retryAfterMs: Long?) {
            controller?.recordRateLimit(retryAfterMs)
        }

        override fun onMessage(message: String) = tracker.message("${shard.filename}: $message")
    }

    protected suspend fun <T> reportingRateLimits(controller: AdaptiveController?, transfer: suspend () -> T): T = try {
        transfer()
    } catch (e: StorageProviderException) {
        if (e.kind == StorageErrorKind.RATE_LIMITED) controller?.recordRateLimit()
        throw e
    }

    protected companion object {
        /** Shards waiting between the two pipeline stages. */
        const val QUEUE_CAPACITY = 2
        const val DEFAULT_TRANSFERS = 3
        private const val WORKER_HEADROOM_BYTES = 200L * 1024 * 1024
    }
}

/**
 * Delays writing another shard to scratch while that could fill the disk. Shards already there are
 * freed by the next pipeline stage, so waiting always ends.
 */
internal class ScratchSpace(private val platform: PlatformInfo, private val root: Path) {
    private var reservedBytes = 0L
    private var shardsOnDisk = 0

    /** Suspends until [bytes] fit, then counts one more shard on disk. */
    suspend fun reserve(bytes: Long) {
        while (!tryReserve(bytes)) delay(POLL_MS)
    }

    @Synchronized
    private fun tryReserve(bytes: Long): Boolean {
        val free = platform.availableBytes(root)
        if (free != null && free - reservedBytes - AdaptiveController.DISK_HEADROOM_BYTES < bytes) {
            if (shardsOnDisk > 0) return false
            // Nothing left to wait for. Use the headroom if that is enough.
            if (free < bytes) {
                throw IOException("Not enough free space for temporary files: need ${formatBytes(bytes)}, have ${formatBytes(free)}")
            }
        }
        reservedBytes += bytes
        shardsOnDisk++
        return true
    }

    /** The reserved [bytes] are now real usage, or were never needed. */
    @Synchronized
    fun written(bytes: Long) {
        reservedBytes -= bytes
    }

    @Synchronized
    fun shardRemoved() {
        shardsOnDisk--
    }

    private companion object {
        const val POLL_MS = 250L
    }
}
