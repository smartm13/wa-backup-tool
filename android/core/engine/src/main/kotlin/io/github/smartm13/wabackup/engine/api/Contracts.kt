/**
 * Frozen contracts between the engine (3B), cloud providers and auth (3C), and the app (3D).
 *
 * Threading: `suspend` functions are main-safe and cancellable. Everything else marked "Blocking"
 * does disk I/O on the calling thread, so call it from `Dispatchers.IO`.
 */
package io.github.smartm13.wabackup.engine.api

import io.github.smartm13.wabackup.format.BackupSummary
import io.github.smartm13.wabackup.format.DEFAULT_SHARD_BYTES
import io.github.smartm13.wabackup.format.DriveCredentials
import io.github.smartm13.wabackup.format.FileEntry
import io.github.smartm13.wabackup.format.Manifest
import io.github.smartm13.wabackup.format.ScanResult
import io.github.smartm13.wabackup.format.ShardInfo
import io.github.smartm13.wabackup.format.SpaceCheck
import java.io.IOException
import java.nio.file.Path
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// =====================================================================================
// Jobs
// =====================================================================================

/** Names are the exact values stored in the ledger's `status` column (shared with the CLI). */
enum class JobStatus {
    PLANNING,
    QUEUED,
    RUNNING,
    VERIFYING,
    PAUSED,
    COMPLETED,
    FAILED,
}

/** Names are the exact values stored in the ledger's `job_type` column (shared with the CLI). */
enum class JobType {
    UPLOAD,
    DOWNLOAD,
}

/**
 * One row of `jobs`, without `extra_json`: that column can hold a multi-megabyte skip list, which
 * would overflow Android's 2 MB `CursorWindow`. Read it with [JobStore.readExtraJson].
 */
data class JobRecord(
    val jobId: String,
    val jobType: JobType,
    val status: JobStatus,
    val backupId: String,
    /** `"local"` or `"gdrive"`; see [StorageProvider.providerType]. */
    val providerType: String,
    val providerConfigJson: String,
    val remoteMasterPath: String,
    val remoteBackupPath: String,
    val localPath: String,
    val sourceDevice: String,
    val totalFiles: Int,
    val totalBytes: Long,
    val totalShards: Int,
    val completedShards: Int = 0,
    val transferredBytes: Long = 0,
    val createdAt: String,
    val updatedAt: String,
    val errorMessage: String = "",
)

/** What job lists need. Like [JobRecord], it deliberately has no `extra_json`. */
data class JobSummary(
    val jobId: String,
    val jobType: JobType,
    val status: JobStatus,
    val backupId: String,
    val providerType: String,
    val remoteBackupPath: String,
    val localPath: String,
    val sourceDevice: String,
    val totalFiles: Int,
    val totalBytes: Long,
    val totalShards: Int,
    val completedShards: Int,
    val transferredBytes: Long,
    val createdAt: String,
    val updatedAt: String,
    val errorMessage: String = "",
)

/** Names are the exact values stored in the ledger's `job_shards.status` column. */
enum class ShardStatus {
    PENDING,
    DONE,
}

data class ShardState(val info: ShardInfo, val status: ShardStatus) {
    val isDone: Boolean get() = status == ShardStatus.DONE
}

/** Persistent job ledger with the CLI's `jobs.db` schema. Blocking and thread-safe. */
interface JobStore : AutoCloseable {
    /**
     * Inserts the job, its shards and its files in one transaction. Shards listed in
     * [doneShardIndices] start as [ShardStatus.DONE] (merge restores with nothing to extract from
     * them) and are counted in the job's progress.
     */
    fun createJob(
        job: JobRecord,
        shards: List<ShardInfo>,
        files: List<FileEntry>,
        extraJson: String = "{}",
        doneShardIndices: Set<Int> = emptySet(),
    )

    fun getJob(jobId: String): JobRecord?

    /**
     * Returns the full `extra_json`, or `"{}"` for an unknown job.
     *
     * Implementations must read slices of at most [EXTRA_JSON_CHUNK_BYTES] *bytes*
     * (`substr(CAST(extra_json AS BLOB), ?, ?)`) and decode UTF-8 only after joining them. Slicing
     * by characters can exceed the limit and split a code point.
     */
    fun readExtraJson(jobId: String): String

    /** Most recently updated first. */
    fun listJobs(limit: Int = 50): List<JobSummary>

    fun updateJobStatus(jobId: String, status: JobStatus, errorMessage: String = "")

    /** Sets [JobStatus.QUEUED] and clears the error message. */
    fun enqueueJob(jobId: String)

    /** Oldest queued job by creation time. */
    fun getNextQueuedJob(): JobRecord?

    fun listQueuedJobs(): List<JobSummary>

    /** Ordered by shard index. */
    fun getShards(jobId: String): List<ShardState>

    /** Ordered by `rel_path` (UTF-8 bytes), which is the member order inside the shard TAR. */
    fun getFilesForShard(jobId: String, shardIndex: Int): List<FileEntry>

    /** Ordered by shard index, then `rel_path`. */
    fun getAllFiles(jobId: String): List<FileEntry>

    /**
     * Records digests, marks the shard done, stores the as-packed size, mtime and hash of
     * [updatedFiles], and recomputes the job's progress, all in one transaction.
     */
    fun markShardDone(jobId: String, shard: ShardInfo, updatedFiles: List<FileEntry> = emptyList())

    /** Returns a shard to [ShardStatus.PENDING], e.g. after remote verification rejected it. */
    fun resetShardPending(jobId: String, shardIndex: Int)

    fun deleteJob(jobId: String)

    companion object {
        const val EXTRA_JSON_CHUNK_BYTES: Int = 512 * 1024
    }
}

// =====================================================================================
// SQL abstraction: android.database.sqlite on devices, sqlite-jdbc in JVM tests
// =====================================================================================

/** Blocking and thread-safe. Implementations enable foreign keys on every connection. */
interface SqlDriver : AutoCloseable {
    /** Runs [block] on a connection without an explicit transaction. */
    fun <T> withConnection(block: (SqlConnection) -> T): T

    /** Runs [block] in a write transaction: commits on return, rolls back if it throws. Not nestable. */
    fun <T> transaction(block: (SqlConnection) -> T): T
}

/**
 * Bind arguments may be `null`, `String`, `Int`, `Long`, `Double` or `ByteArray`. Android binds query
 * arguments as text, so in [query] compare numbers only against columns with INTEGER affinity.
 */
interface SqlConnection {
    /** Runs a single statement and returns the number of affected rows (0 for DDL). */
    fun execute(sql: String, vararg args: Any?): Int

    /** Runs one compiled statement per element of [rows]. */
    fun executeBatch(sql: String, rows: Sequence<List<Any?>>)

    /** Maps every row. The [SqlRow] is valid only during the [mapper] call. */
    fun <T> query(sql: String, vararg args: Any?, mapper: (SqlRow) -> T): List<T>
}

/** The current result row. Column indices start at 0. */
interface SqlRow {
    fun isNull(column: Int): Boolean
    fun getString(column: Int): String
    fun getLong(column: Int): Long
    fun getInt(column: Int): Int
    fun getDouble(column: Int): Double
    fun getBlob(column: Int): ByteArray

    /** @throws IllegalArgumentException if the result has no such column. */
    fun columnIndex(name: String): Int
}

// =====================================================================================
// Cross-process runner lock
// =====================================================================================

/** Contents of `active_job.json`, field-compatible with the CLI. */
@Serializable
data class ActiveRunInfo(
    @SerialName("pid") val pid: Int,
    @SerialName("job_id") val jobId: String,
    /** A [JobType] name, or `ORCHESTRATOR` / `JOB` when written by the CLI without a job. */
    @SerialName("job_type") val jobType: String = "JOB",
    @SerialName("backup_id") val backupId: String = "",
    @SerialName("started_at") val startedAt: String = "",
    @SerialName("updated_at") val updatedAt: String = "",
    @SerialName("max_parallel_jobs") val maxParallelJobs: Int = 1,
    @SerialName("completed_shards") val completedShards: Int = 0,
    @SerialName("total_shards") val totalShards: Int = 0,
    @SerialName("transferred_bytes") val transferredBytes: Long = 0,
    @SerialName("total_bytes") val totalBytes: Long = 0,
    @SerialName("status") val status: String = "RUNNING",
)

sealed interface LockResult {
    data object Acquired : LockResult

    /** Another orchestrator, possibly the CLI in Termux, holds the lock. */
    data class Busy(val active: ActiveRunInfo) : LockResult
}

/**
 * Exclusive lock on `active_job.lock` (a byte-range lock, which the CLI also takes) with metadata in
 * `active_job.json`. The OS releases it if the process dies. Blocking, but never waits for the lock.
 */
interface RunnerLock {
    /** Re-entrant within this instance: acquiring again only updates the metadata. */
    fun tryAcquire(job: JobRecord? = null): LockResult

    /** Rewrites the metadata when the holder moves on to another queued job. */
    fun updateJob(job: JobRecord)

    /** The current holder in any process, or `null`. Clears metadata left behind by a crash. */
    fun getActiveRun(): ActiveRunInfo?

    /** No-op if not held. */
    fun release()
}

// =====================================================================================
// Storage providers
// =====================================================================================

enum class StorageErrorKind {
    /** Credentials missing, expired or revoked. Pauses the job with [PauseReason.AUTH]. */
    AUTH,

    /** Connectivity lost and retries exhausted. Pauses the job with [PauseReason.NETWORK]. */
    NETWORK,
    RATE_LIMITED,

    /** The destination is out of space. */
    QUOTA_EXCEEDED,
    NOT_FOUND,

    /** Downloaded or uploaded bytes do not match the expected size or digest. */
    INTEGRITY,
    OTHER,
}

/** The only exception type (besides cancellation) that [StorageProvider] functions throw. */
class StorageProviderException(
    val kind: StorageErrorKind,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** Transfer callbacks. May be called from any thread; implementations must be fast. */
interface TransferSink {
    /** Bytes moved since the last call. Negative when a retry resumes from an earlier offset. */
    fun onBytes(delta: Long)

    /** The server throttled us; the adaptive controller lowers concurrency. */
    fun onRateLimited(retryAfterMs: Long? = null)

    fun onMessage(message: String)

    /** Ignores everything. */
    object None : TransferSink {
        override fun onBytes(delta: Long) = Unit
        override fun onRateLimited(retryAfterMs: Long?) = Unit
        override fun onMessage(message: String) = Unit
    }
}

enum class ShardIssueKind {
    MISSING,
    SIZE_MISMATCH,
    MD5_MISMATCH,
}

/** One shard that failed remote verification. The orchestrator resets it to PENDING. */
data class ShardIssue(
    val shardIndex: Int,
    val filename: String,
    val kind: ShardIssueKind,
    val detail: String,
)

data class BackupCatalogEntry(
    val summary: BackupSummary,
    /** Provider-specific folder handle such as a Drive file id, or `null` if paths are enough. */
    val providerFolderId: String? = null,
)

/** Paths are provider-defined strings; build them only with [join]. */
interface StorageProvider {
    /** `"local"` or `"gdrive"`, as stored in the ledger. */
    val providerType: String

    val displayName: String

    /** Enough configuration for [StorageProviderFactory] to recreate this provider. No secrets. */
    fun configJson(): String

    fun join(base: String, vararg parts: String): String

    /**
     * The on-disk path when this provider is local storage, else `null`. Shards are then packed to
     * and extracted from it directly, skipping scratch space.
     */
    fun directLocalPath(remotePath: String): Path? = null

    /** Creates the folder and its parents. */
    suspend fun ensureDir(remoteDir: String)

    /** Sorted names of immediate subfolders; empty if [remoteDir] does not exist. */
    suspend fun listDirs(remoteDir: String): List<String>

    suspend fun exists(remotePath: String): Boolean

    /**
     * Uploads and verifies a file, replacing any existing one.
     *
     * @param resumeKey stable key for this upload across restarts (see [UploadSession.key]); empty
     *   disables resuming.
     */
    suspend fun uploadFile(
        localPath: Path,
        remotePath: String,
        expectedMd5: String = "",
        resumeKey: String = "",
        sink: TransferSink = TransferSink.None,
    )

    /** Downloads to [localPath], replacing it only once complete. */
    suspend fun downloadFile(
        remotePath: String,
        localPath: Path,
        sink: TransferSink = TransferSink.None,
    )

    /** Atomically writes a small metadata file (`manifest.json`, `status.json`). */
    suspend fun writeBytes(remotePath: String, data: ByteArray)

    /** Reads a small metadata file, or returns `null` if it does not exist. */
    suspend fun readBytes(remotePath: String): ByteArray?

    suspend fun checkSpace(remoteDir: String, requiredBytes: Long): SpaceCheck

    /**
     * Checks that every shard exists with its exact `tar_bytes`, and its MD5 where the backend
     * exposes one. An empty list means all shards are good.
     */
    suspend fun verifyRemoteShards(shardsDir: String, shards: List<ShardInfo>): List<ShardIssue>

    /**
     * Lists backups under [masterDir], newest folder name first, classified as the CLI does:
     * - no `status.json` and no `manifest.json`: not a backup, omitted;
     * - `status.json` state is COMPLETE: COMPLETE, or CORRUPT if a manifest exists and its
     *   `backup_id` or shard count disagrees;
     * - anything else: IN_PROGRESS.
     *
     * Failures propagate as [StorageProviderException]; they never look like "no backups".
     */
    suspend fun listBackups(masterDir: String): List<BackupCatalogEntry>
}

/** Recreates the provider of a stored job so that it can resume after a restart. */
fun interface StorageProviderFactory {
    /** @throws StorageProviderException if the type is unknown or its credentials are gone. */
    fun create(providerType: String, configJson: String): StorageProvider
}

// =====================================================================================
// Resumable uploads
// =====================================================================================

/** A Drive resumable upload session that survives process death. */
@Serializable
data class UploadSession(
    /** Equals the `resumeKey` given to [StorageProvider.uploadFile], e.g. `"<jobId>/<shard filename>"`. */
    @SerialName("key") val key: String,
    @SerialName("job_id") val jobId: String,
    @SerialName("session_uri") val sessionUri: String,
    @SerialName("total_bytes") val totalBytes: Long,
    /** MD5 of the file being uploaded. If the shard was repacked differently, start over. */
    @SerialName("md5") val md5: String,
    @SerialName("confirmed_bytes") val confirmedBytes: Long = 0,
    @SerialName("created_at_epoch_ms") val createdAtEpochMs: Long,
) {
    /** Redacted: the session URI alone authorises writes. */
    override fun toString(): String =
        "UploadSession(key=$key, confirmedBytes=$confirmedBytes, totalBytes=$totalBytes, sessionUri=<redacted>)"
}

/** Blocking and thread-safe. */
interface UploadSessionStore {
    fun get(key: String): UploadSession?
    fun put(session: UploadSession)
    fun remove(key: String)
    fun removeForJob(jobId: String)
}

// =====================================================================================
// Authentication
// =====================================================================================

/** Encrypted-at-rest storage for Drive credentials, keyed by [DriveCredentials.remoteName]. */
interface AuthStore {
    suspend fun listRemotes(): List<String>
    suspend fun load(remoteName: String): DriveCredentials?

    /** Inserts or atomically replaces; also called after every token refresh. */
    suspend fun save(credentials: DriveCredentials)
    suspend fun delete(remoteName: String)
}

sealed interface OAuthRedirectResult {
    class Success(val code: String) : OAuthRedirectResult {
        override fun toString(): String = "Success(code=<redacted>)"
    }

    /** The user declined, or the authorisation server returned an `error` parameter. */
    data class Denied(val error: String) : OAuthRedirectResult

    data object TimedOut : OAuthRedirectResult
}

/** Listens for a single OAuth redirect. Closing it cancels a pending wait. */
interface OAuthRedirectWaiter : AutoCloseable {
    /** Put this in the authorisation URL. Valid from construction until [close]. */
    val redirectUri: String

    /** Waits for a redirect carrying [expectedState]; requests with another state are ignored. */
    suspend fun awaitRedirect(expectedState: String, timeoutMs: Long): OAuthRedirectResult
}

// =====================================================================================
// Platform
// =====================================================================================

/** Facts the engine cannot get from APIs shared by the JVM and Android. */
interface PlatformInfo {
    /** `android.os.Process.myPid()` on Android. */
    val pid: Int
    val deviceName: String
    val cpuCount: Int

    /** Monotonic clock that keeps counting in deep sleep (`SystemClock.elapsedRealtime()`). */
    fun monotonicMs(): Long

    /** Free bytes on the filesystem holding [path] or its nearest existing parent; `null` if unknown. */
    fun availableBytes(path: Path): Long?

    fun totalBytes(path: Path): Long?
}

// =====================================================================================
// Orchestrator
// =====================================================================================

enum class PauseReason {
    USER,

    /** Android 15 stops `dataSync` foreground services after 6 hours in a 24-hour period. */
    FGS_TIMEOUT,
    NETWORK,
    AUTH,
}

enum class OrchestratorPhase {
    IDLE,
    PLANNING,

    /** Packing and uploading, or downloading and extracting, at the same time. */
    PIPELINE,
    PACKING,
    UPLOADING,
    DOWNLOADING,
    EXTRACTING,
    VERIFYING,
    FINALIZING,
    PAUSED,
    COMPLETED,
    FAILED,
}

/** Immutable state for the UI and the foreground notification. */
data class OrchestratorSnapshot(
    val activeJobId: String? = null,
    val phase: OrchestratorPhase = OrchestratorPhase.IDLE,
    val backupId: String = "",
    val jobType: JobType? = null,
    val completedShards: Int = 0,
    val totalShards: Int = 0,
    val completedBytes: Long = 0,
    val totalBytes: Long = 0,
    val speedBps: Double = 0.0,
    /** `null` until the speed is known. */
    val etaSeconds: Long? = null,
    val activePackers: Int = 0,
    val desiredPackers: Int = 0,
    val activeTransfers: Int = 0,
    val desiredTransfers: Int = 0,
    /** Shards waiting between the packing and transfer stages. */
    val queueDepth: Int = 0,
    val message: String = "",
    val isPaused: Boolean = false,
    val pauseReason: PauseReason? = null,
    val errorMessage: String? = null,
    /** Jobs waiting behind the active one. */
    val queuedCount: Int = 0,
) {
    val isRunning: Boolean
        get() = when (phase) {
            OrchestratorPhase.IDLE,
            OrchestratorPhase.PAUSED,
            OrchestratorPhase.COMPLETED,
            OrchestratorPhase.FAILED,
            -> false
            else -> true
        }

    /** 0.0 to 1.0. */
    val progressFraction: Float
        get() = if (totalBytes <= 0) 0f else (completedBytes.toDouble() / totalBytes).coerceIn(0.0, 1.0).toFloat()
}

data class BackupJobRequest(
    val scan: ScanResult,
    val provider: StorageProvider,
    val masterDir: String,
    val deviceName: String,
    val label: String = "",
    val targetShardBytes: Long = DEFAULT_SHARD_BYTES,
    /** Otherwise unreadable files abort the backup, since it would not be lossless. */
    val allowScanErrors: Boolean = false,
)

data class RestoreJobRequest(
    /** Must be COMPLETE. */
    val backup: BackupSummary,
    val provider: StorageProvider,
    val masterDir: String,
    val localDestDir: String,
    /** Restore to a staging folder and generate the ADB move script. */
    val useStagingAdb: Boolean = false,
    /** Where WhatsApp expects its data when [useStagingAdb] is set. */
    val finalWhatsappDest: String = "",
    /** `null` restores every file. */
    val mergeStrategy: MergeStrategy? = null,
    /** Usually [MergePreview.skipRelPaths] for [mergeStrategy]. */
    val skipRelPaths: Set<String> = emptySet(),
    /** An already verified manifest, to avoid downloading it twice. */
    val manifest: Manifest? = null,
)

sealed interface RunOutcome {
    data class Completed(val job: JobRecord) : RunOutcome
    data class Paused(val job: JobRecord, val reason: PauseReason) : RunOutcome
    data class Failed(val job: JobRecord, val message: String) : RunOutcome

    /** Another process holds the [RunnerLock]; the job was queued and that process may run it. */
    data class Queued(val jobId: String, val active: ActiveRunInfo) : RunOutcome
}

/** Creates and runs jobs one at a time. A single instance is shared by the service and the UI. */
interface JobOrchestrator {
    val snapshot: StateFlow<OrchestratorSnapshot>

    /** Plans shards and stores the job as [JobStatus.PLANNING]. Does not start it. */
    suspend fun createBackupJob(request: BackupJobRequest): JobRecord

    /** Downloads and verifies the manifest if needed and stores the job. Does not start it. */
    suspend fun createRestoreJob(request: RestoreJobRequest): JobRecord

    /** Compares [localDestDir] with the backup without changing anything. */
    suspend fun previewMerge(
        backup: BackupSummary,
        provider: StorageProvider,
        localDestDir: String,
    ): MergePreview

    /**
     * Runs or resumes a job, then drains the queue. Returns the outcome of [jobId] itself; queued
     * jobs report through [snapshot] and the ledger. Cancelling the caller pauses the running job
     * as [PauseReason.USER].
     */
    suspend fun runJob(jobId: String): RunOutcome

    /** Queues a job behind the active one. */
    suspend fun enqueue(jobId: String)

    /** Stops the active job at a resumable point and returns once it has stopped. No-op when idle. */
    suspend fun pause(reason: PauseReason)

    /** Pauses the job if active, then deletes its ledger rows, scratch files and upload sessions. */
    suspend fun discardJob(jobId: String)
}

// =====================================================================================
// Merge restore preview
// =====================================================================================

enum class MergeStrategy(
    /** Value stored in `extra_json.merge_strategy`, shared with the CLI. */
    val wireName: String,
) {
    /** The backup's copy always wins for paths that exist in both. */
    OVERRIDE_NAME("override_name"),

    /** Existing files are kept when newer, or when same-sized and within 2 seconds. */
    OVERRIDE_DATE("override_date"),
    ;

    companion object {
        fun fromWireName(value: String): MergeStrategy? = entries.firstOrNull { it.wireName == value }
    }
}

enum class MergeBucket {
    /** Only in the backup. */
    ADDED,

    /** In both; the backup's copy replaces the existing file. */
    OVERRIDDEN,

    /** In both; the existing file is kept. */
    SKIPPED,

    /** Only on the device; never modified. */
    UNTOUCHED,
}

/** One file in a preview list. The side that does not have the file is `null`. */
data class MergeSampleItem(
    val relPath: String,
    val backupSize: Long?,
    val backupMtimeNs: Long?,
    val existingSize: Long?,
    val existingMtimeNs: Long?,
)

data class MergeStrategyReport(
    val strategy: MergeStrategy,
    val addedCount: Int = 0,
    val addedBytes: Long = 0,
    val overriddenCount: Int = 0,
    val overriddenBytes: Long = 0,
    val skippedCount: Int = 0,
    val skippedBytes: Long = 0,
    /** Part of [skippedCount]: the existing file is newer. */
    val skippedNewerCount: Int = 0,
    /** Part of [skippedCount]: same size and time. */
    val skippedIdenticalCount: Int = 0,
    val untouchedCount: Int = 0,
    val untouchedBytes: Long = 0,
    /** Newer files kept under `Databases/` or `Backups/`; worth a warning, since chats would not be restored. */
    val skippedDbFiles: List<String> = emptyList(),
    /** Additional disk space needed. */
    val netExtraBytes: Long = 0,
    val shardsToDownload: Int = 0,
    val totalShards: Int = 0,
) {
    fun count(bucket: MergeBucket): Int = when (bucket) {
        MergeBucket.ADDED -> addedCount
        MergeBucket.OVERRIDDEN -> overriddenCount
        MergeBucket.SKIPPED -> skippedCount
        MergeBucket.UNTOUCHED -> untouchedCount
    }

    fun bytes(bucket: MergeBucket): Long = when (bucket) {
        MergeBucket.ADDED -> addedBytes
        MergeBucket.OVERRIDDEN -> overriddenBytes
        MergeBucket.SKIPPED -> skippedBytes
        MergeBucket.UNTOUCHED -> untouchedBytes
    }
}

/** Dry-run result for both strategies, so the UI can switch between them instantly. */
interface MergePreview {
    val nameReport: MergeStrategyReport
    val dateReport: MergeStrategyReport

    fun report(strategy: MergeStrategy): MergeStrategyReport = when (strategy) {
        MergeStrategy.OVERRIDE_NAME -> nameReport
        MergeStrategy.OVERRIDE_DATE -> dateReport
    }

    /** One page of a bucket in `rel_path` order; empty when [offset] is past the end. */
    fun samples(strategy: MergeStrategy, bucket: MergeBucket, offset: Int, limit: Int): List<MergeSampleItem>

    /** Everything in [MergeBucket.SKIPPED], for [RestoreJobRequest.skipRelPaths]. */
    fun skipRelPaths(strategy: MergeStrategy): Set<String>
}
