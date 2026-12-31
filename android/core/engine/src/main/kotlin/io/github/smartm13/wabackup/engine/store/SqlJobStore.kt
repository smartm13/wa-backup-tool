package io.github.smartm13.wabackup.engine.store

import io.github.smartm13.wabackup.engine.api.JobRecord
import io.github.smartm13.wabackup.engine.api.JobStatus
import io.github.smartm13.wabackup.engine.api.JobStore
import io.github.smartm13.wabackup.engine.api.JobSummary
import io.github.smartm13.wabackup.engine.api.JobType
import io.github.smartm13.wabackup.engine.api.RunnerLock
import io.github.smartm13.wabackup.engine.api.ShardState
import io.github.smartm13.wabackup.engine.api.ShardStatus
import io.github.smartm13.wabackup.engine.api.SqlConnection
import io.github.smartm13.wabackup.engine.api.SqlDriver
import io.github.smartm13.wabackup.engine.api.SqlRow
import io.github.smartm13.wabackup.format.FileEntry
import io.github.smartm13.wabackup.format.ShardInfo
import io.github.smartm13.wabackup.format.utcNowIso
import java.io.ByteArrayOutputStream

/** [JobStore] over the CLI's `jobs.db` schema. Closing it closes [driver]. */
class SqlJobStore(private val driver: SqlDriver) : JobStore {
    init {
        driver.transaction { conn -> SCHEMA.forEach { conn.execute(it) } }
    }

    override fun createJob(
        job: JobRecord,
        shards: List<ShardInfo>,
        files: List<FileEntry>,
        extraJson: String,
        doneShardIndices: Set<Int>,
    ) {
        val done = shards.filter { it.index in doneShardIndices }
        val completedShards = if (done.isEmpty()) job.completedShards else done.size
        val transferredBytes = if (done.isEmpty()) job.transferredBytes else done.sumOf { it.rawBytes }
        driver.transaction { conn ->
            conn.execute(
                "INSERT INTO jobs ($JOB_COLUMNS, extra_json) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                job.jobId, job.jobType.name, job.status.name, job.backupId, job.providerType, job.providerConfigJson,
                job.remoteMasterPath, job.remoteBackupPath, job.localPath, job.sourceDevice,
                job.totalFiles, job.totalBytes, job.totalShards, completedShards, transferredBytes,
                job.createdAt, job.updatedAt, job.errorMessage, extraJson,
            )
            conn.executeBatch(
                "INSERT INTO job_shards (job_id, shard_index, filename, file_count, raw_bytes, tar_bytes, sha256, md5, status) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                shards.asSequence().map { s ->
                    val status = if (s.index in doneShardIndices) ShardStatus.DONE else ShardStatus.PENDING
                    listOf(job.jobId, s.index, s.filename, s.fileCount, s.rawBytes, s.tarBytes, s.sha256, s.md5, status.name)
                },
            )
            conn.executeBatch(
                "INSERT INTO job_files (job_id, shard_index, rel_path, size, mtime_ns, sha256) VALUES (?, ?, ?, ?, ?, ?)",
                files.asSequence().map { f -> listOf(job.jobId, f.shardIndex, f.relPath, f.size, f.mtimeNs, f.sha256) },
            )
        }
    }

    override fun getJob(jobId: String): JobRecord? = driver.withConnection { conn ->
        conn.query("SELECT $JOB_COLUMNS FROM jobs WHERE job_id = ?", jobId, mapper = ::toJob).firstOrNull()
    }

    override fun readExtraJson(jobId: String): String = driver.withConnection { conn ->
        val size = conn.query("SELECT length(CAST(extra_json AS BLOB)) FROM jobs WHERE job_id = ?", jobId) { it.getLong(0) }
            .firstOrNull() ?: return@withConnection EMPTY_JSON
        val out = ByteArrayOutputStream(size.toInt())
        while (out.size() < size) {
            val chunk = conn.query(
                "SELECT substr(CAST(extra_json AS BLOB), ?, ?) FROM jobs WHERE job_id = ?",
                out.size() + 1, JobStore.EXTRA_JSON_CHUNK_BYTES, jobId,
            ) { it.getBlob(0) }.firstOrNull()
            if (chunk == null || chunk.isEmpty()) break // the job was deleted meanwhile
            out.write(chunk, 0, chunk.size)
        }
        if (out.size() == 0) EMPTY_JSON else String(out.toByteArray(), Charsets.UTF_8)
    }

    override fun listJobs(limit: Int): List<JobSummary> = driver.withConnection { conn ->
        conn.query(
            "SELECT $JOB_COLUMNS FROM jobs ORDER BY updated_at DESC, created_at DESC, rowid DESC LIMIT ?",
            limit,
            mapper = ::toJob,
        ).map(::toSummary)
    }

    override fun updateJobStatus(jobId: String, status: JobStatus, errorMessage: String) {
        driver.transaction { conn ->
            conn.execute(
                "UPDATE jobs SET status = ?, error_message = ?, updated_at = ? WHERE job_id = ?",
                status.name, errorMessage, utcNowIso(), jobId,
            )
        }
    }

    override fun enqueueJob(jobId: String) = updateJobStatus(jobId, JobStatus.QUEUED, "")

    override fun getNextQueuedJob(): JobRecord? = driver.withConnection { conn ->
        conn.query(
            "SELECT $JOB_COLUMNS FROM jobs WHERE status = 'QUEUED' ORDER BY created_at ASC, rowid ASC LIMIT 1",
            mapper = ::toJob,
        ).firstOrNull()
    }

    override fun listQueuedJobs(): List<JobSummary> = driver.withConnection { conn ->
        conn.query(
            "SELECT $JOB_COLUMNS FROM jobs WHERE status = 'QUEUED' ORDER BY created_at ASC, rowid ASC",
            mapper = ::toJob,
        ).map(::toSummary)
    }

    override fun getShards(jobId: String): List<ShardState> = driver.withConnection { conn ->
        conn.query(
            "SELECT shard_index, filename, file_count, raw_bytes, tar_bytes, sha256, md5, status " +
                "FROM job_shards WHERE job_id = ? ORDER BY shard_index ASC",
            jobId,
        ) { row ->
            ShardState(
                ShardInfo(
                    index = row.getInt(0),
                    filename = row.getString(1),
                    fileCount = row.getInt(2),
                    rawBytes = row.getLong(3),
                    tarBytes = row.getLong(4),
                    sha256 = row.getString(5),
                    md5 = row.getString(6),
                ),
                if (row.getString(7) == ShardStatus.DONE.name) ShardStatus.DONE else ShardStatus.PENDING,
            )
        }
    }

    override fun getFilesForShard(jobId: String, shardIndex: Int): List<FileEntry> = driver.withConnection { conn ->
        conn.query(
            "SELECT $FILE_COLUMNS FROM job_files WHERE job_id = ? AND shard_index = ? ORDER BY rel_path ASC",
            jobId, shardIndex,
            mapper = ::toFile,
        )
    }

    override fun getAllFiles(jobId: String): List<FileEntry> = driver.withConnection { conn ->
        conn.query(
            "SELECT $FILE_COLUMNS FROM job_files WHERE job_id = ? ORDER BY shard_index ASC, rel_path ASC",
            jobId,
            mapper = ::toFile,
        )
    }

    override fun markShardDone(jobId: String, shard: ShardInfo, updatedFiles: List<FileEntry>) {
        driver.transaction { conn ->
            conn.execute(
                "UPDATE job_shards SET tar_bytes = ?, sha256 = ?, md5 = ?, status = 'DONE' WHERE job_id = ? AND shard_index = ?",
                shard.tarBytes, shard.sha256, shard.md5, jobId, shard.index,
            )
            if (updatedFiles.isNotEmpty()) {
                conn.executeBatch(
                    "UPDATE job_files SET size = ?, mtime_ns = ?, sha256 = ? WHERE job_id = ? AND rel_path = ?",
                    updatedFiles.asSequence().map { listOf(it.size, it.mtimeNs, it.sha256, jobId, it.relPath) },
                )
            }
            recomputeProgress(conn, jobId)
        }
    }

    override fun resetShardPending(jobId: String, shardIndex: Int) {
        driver.transaction { conn ->
            conn.execute(
                "UPDATE job_shards SET status = 'PENDING' WHERE job_id = ? AND shard_index = ?",
                jobId, shardIndex,
            )
            recomputeProgress(conn, jobId)
        }
    }

    override fun deleteJob(jobId: String) {
        // Shards and files go through ON DELETE CASCADE.
        driver.transaction { conn -> conn.execute("DELETE FROM jobs WHERE job_id = ?", jobId) }
    }

    /**
     * Pauses jobs that a dead process left as RUNNING, VERIFYING or PLANNING. Does nothing while any
     * process holds [lock]. Call it once at startup: it also pauses jobs that were created but not
     * started yet.
     *
     * The lock is checked inside the write transaction. A runner takes the lock before it writes its
     * status, so a runner starting right now can only overwrite our result, never the reverse.
     *
     * @return the number of jobs changed.
     */
    fun reconcileInterruptedJobs(lock: RunnerLock): Int = driver.transaction { conn ->
        if (lock.getActiveRun() != null) return@transaction 0
        conn.execute(
            "UPDATE jobs SET status = 'PAUSED', error_message = ?, updated_at = ? " +
                "WHERE status IN ('RUNNING', 'VERIFYING', 'PLANNING')",
            INTERRUPTED_MESSAGE, utcNowIso(),
        )
    }

    override fun close() = driver.close()

    private fun recomputeProgress(conn: SqlConnection, jobId: String) {
        conn.execute(
            "UPDATE jobs SET " +
                "completed_shards = (SELECT COUNT(*) FROM job_shards WHERE job_id = ? AND status = 'DONE'), " +
                "transferred_bytes = (SELECT COALESCE(SUM(raw_bytes), 0) FROM job_shards WHERE job_id = ? AND status = 'DONE'), " +
                "updated_at = ? WHERE job_id = ?",
            jobId, jobId, utcNowIso(), jobId,
        )
    }

    private fun toJob(row: SqlRow): JobRecord = JobRecord(
        jobId = row.getString(0),
        jobType = JobType.valueOf(row.getString(1)),
        status = row.getString(2).let { name -> JobStatus.entries.firstOrNull { it.name == name } ?: JobStatus.FAILED },
        backupId = row.getString(3),
        providerType = row.getString(4),
        providerConfigJson = row.getString(5),
        remoteMasterPath = row.getString(6),
        remoteBackupPath = row.getString(7),
        localPath = row.getString(8),
        sourceDevice = row.getString(9),
        totalFiles = row.getInt(10),
        totalBytes = row.getLong(11),
        totalShards = row.getInt(12),
        completedShards = row.getInt(13),
        transferredBytes = row.getLong(14),
        createdAt = row.getString(15),
        updatedAt = row.getString(16),
        errorMessage = row.getString(17),
    )

    private fun toSummary(job: JobRecord): JobSummary = JobSummary(
        jobId = job.jobId,
        jobType = job.jobType,
        status = job.status,
        backupId = job.backupId,
        providerType = job.providerType,
        remoteBackupPath = job.remoteBackupPath,
        localPath = job.localPath,
        sourceDevice = job.sourceDevice,
        totalFiles = job.totalFiles,
        totalBytes = job.totalBytes,
        totalShards = job.totalShards,
        completedShards = job.completedShards,
        transferredBytes = job.transferredBytes,
        createdAt = job.createdAt,
        updatedAt = job.updatedAt,
        errorMessage = job.errorMessage,
    )

    private fun toFile(row: SqlRow): FileEntry = FileEntry(
        relPath = row.getString(0),
        size = row.getLong(1),
        mtimeNs = row.getLong(2),
        shardIndex = row.getInt(3),
        sha256 = row.getString(4),
    )

    companion object {
        const val INTERRUPTED_MESSAGE: String = "Interrupted by previous shutdown"

        private const val EMPTY_JSON = "{}"

        // Never add extra_json here: a large value overflows Android's 2 MB CursorWindow.
        private const val JOB_COLUMNS =
            "job_id, job_type, status, backup_id, provider_type, provider_config_json, " +
                "remote_master_path, remote_backup_path, local_path, source_device, " +
                "total_files, total_bytes, total_shards, completed_shards, transferred_bytes, " +
                "created_at, updated_at, error_message"

        private const val FILE_COLUMNS = "rel_path, size, mtime_ns, shard_index, sha256"

        /** Identical to `JobStore._init_schema` in the CLI's `db.py`. */
        private val SCHEMA = listOf(
            """
            CREATE TABLE IF NOT EXISTS jobs (
                job_id TEXT PRIMARY KEY,
                job_type TEXT NOT NULL,
                status TEXT NOT NULL,
                backup_id TEXT NOT NULL,
                provider_type TEXT NOT NULL,
                provider_config_json TEXT NOT NULL,
                remote_master_path TEXT NOT NULL,
                remote_backup_path TEXT NOT NULL,
                local_path TEXT NOT NULL,
                source_device TEXT NOT NULL,
                total_files INTEGER NOT NULL,
                total_bytes INTEGER NOT NULL,
                total_shards INTEGER NOT NULL,
                completed_shards INTEGER NOT NULL DEFAULT 0,
                transferred_bytes INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                error_message TEXT NOT NULL DEFAULT '',
                extra_json TEXT NOT NULL DEFAULT '{}'
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS job_shards (
                job_id TEXT NOT NULL,
                shard_index INTEGER NOT NULL,
                filename TEXT NOT NULL,
                file_count INTEGER NOT NULL,
                raw_bytes INTEGER NOT NULL,
                tar_bytes INTEGER NOT NULL DEFAULT 0,
                sha256 TEXT NOT NULL DEFAULT '',
                md5 TEXT NOT NULL DEFAULT '',
                status TEXT NOT NULL DEFAULT 'PENDING',
                PRIMARY KEY (job_id, shard_index),
                FOREIGN KEY (job_id) REFERENCES jobs(job_id) ON DELETE CASCADE
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS job_files (
                job_id TEXT NOT NULL,
                shard_index INTEGER NOT NULL,
                rel_path TEXT NOT NULL,
                size INTEGER NOT NULL,
                mtime_ns INTEGER NOT NULL,
                sha256 TEXT NOT NULL DEFAULT '',
                PRIMARY KEY (job_id, rel_path),
                FOREIGN KEY (job_id) REFERENCES jobs(job_id) ON DELETE CASCADE
            )
            """.trimIndent(),
            """
            CREATE INDEX IF NOT EXISTS idx_job_files_shard
                ON job_files(job_id, shard_index)
            """.trimIndent(),
        )
    }
}
