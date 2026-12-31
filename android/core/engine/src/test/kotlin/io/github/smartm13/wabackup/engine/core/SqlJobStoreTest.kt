package io.github.smartm13.wabackup.engine.core

import io.github.smartm13.wabackup.engine.api.ActiveRunInfo
import io.github.smartm13.wabackup.engine.api.JobRecord
import io.github.smartm13.wabackup.engine.api.JobStatus
import io.github.smartm13.wabackup.engine.api.LockResult
import io.github.smartm13.wabackup.engine.api.RunnerLock
import io.github.smartm13.wabackup.engine.store.SqlJobStore
import io.github.smartm13.wabackup.format.FileEntry
import io.github.smartm13.wabackup.format.ShardInfo
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SqlJobStoreTest {
    @TempDir
    lateinit var dir: Path
    private lateinit var driver: JdbcSqlDriver
    private lateinit var store: SqlJobStore

    private val shards = listOf(ShardInfo(0, "shard_0000.tar", 2, 30), ShardInfo(1, "shard_0001.tar", 1, 5))
    private val files = listOf(
        FileEntry("Media/\uD83D\uDE00.jpg", 10, T0_NS, 0), // sorts after U+FF5E by UTF-8, before it by UTF-16
        FileEntry("Media/\uFF5E.jpg", 20, T0_NS + 1, 0),
        FileEntry("Media/z.jpg", 5, T0_NS + 2, 1),
    )

    @BeforeEach
    fun open() {
        driver = JdbcSqlDriver(dir.resolve("jobs.db"))
        store = SqlJobStore(driver)
    }

    @AfterEach
    fun close() = store.close()

    private fun create(id: String, status: JobStatus = JobStatus.PLANNING, createdAt: String = "2027-01-01T00:00:00+00:00") =
        store.createJob(jobRecord(id, status, createdAt).copy(totalFiles = 3, totalBytes = 35, totalShards = 2), shards, files)

    @Test
    fun `stores a job and lists files in UTF-8 order`() {
        create("a")

        assertEquals(jobRecord("a").copy(totalFiles = 3, totalBytes = 35, totalShards = 2), store.getJob("a"))
        assertEquals(shards, store.getShards("a").map { it.info })
        assertEquals(listOf(files[1], files[0]), store.getFilesForShard("a", 0))
        assertEquals(listOf(files[1], files[0], files[2]), store.getAllFiles("a"))
        assertEquals("{}", store.readExtraJson("a"))
        assertNull(store.getJob("missing"))
        assertEquals("{}", store.readExtraJson("missing"))
    }

    @Test
    fun `extra_json above the CursorWindow limit is read in chunks without splitting characters`() {
        // 3-byte and 4-byte characters, shifted so that 512 KiB boundaries fall inside them.
        val extra = "{\"skip_rel_paths\":[\"x" + "नमस्ते\uD83D\uDE00".repeat(120_000) + "\"]}"
        assertTrue(extra.toByteArray().size > 2_500_000)
        store.createJob(jobRecord("big"), emptyList(), emptyList(), extra)

        assertEquals(extra, store.readExtraJson("big"))
        // None of these may touch the oversized column; the driver throws if they do.
        assertEquals("big", store.getJob("big")?.jobId)
        assertEquals(listOf("big"), store.listJobs().map { it.jobId })
        store.enqueueJob("big")
        assertEquals("big", store.getNextQueuedJob()?.jobId)
        assertEquals(listOf("big"), store.listQueuedJobs().map { it.jobId })
        assertThrows(IllegalStateException::class.java) {
            driver.withConnection { c -> c.query("SELECT extra_json FROM jobs") { it.getString(0) } }
        }
    }

    @Test
    fun `progress follows finished and reset shards`() {
        create("a")
        val packed = listOf(files[0].copy(size = 11, mtimeNs = 7, sha256 = "f0"))
        store.markShardDone("a", shards[0].copy(tarBytes = 100, sha256 = "s", md5 = "m"), packed)

        assertEquals(1 to 30L, store.getJob("a")!!.let { it.completedShards to it.transferredBytes })
        val done = store.getShards("a").first()
        assertTrue(done.isDone)
        assertEquals(shards[0].copy(tarBytes = 100, sha256 = "s", md5 = "m"), done.info)
        assertEquals(packed.single(), store.getFilesForShard("a", 0).last())

        store.resetShardPending("a", 0)
        assertEquals(0 to 0L, store.getJob("a")!!.let { it.completedShards to it.transferredBytes })
        assertFalse(store.getShards("a").first().isDone)
    }

    @Test
    fun `shards that are done from the start count as progress`() {
        store.createJob(jobRecord("m").copy(totalShards = 2), shards, files, "{}", setOf(1))
        assertEquals(listOf(false, true), store.getShards("m").map { it.isDone })
        assertEquals(1 to 5L, store.getJob("m")!!.let { it.completedShards to it.transferredBytes })
    }

    @Test
    fun `a failed createJob leaves nothing behind`() {
        assertThrows(Exception::class.java) {
            store.createJob(jobRecord("bad"), shards, listOf(files[0], files[0]))
        }
        assertNull(store.getJob("bad"))
        assertTrue(store.getShards("bad").isEmpty())
    }

    @Test
    fun `queue is FIFO and breaks ties by insertion`() {
        create("late", createdAt = "2027-01-01T00:00:09+00:00")
        create("z_first")
        create("a_second")
        listOf("a_second", "late", "z_first").forEach(store::enqueueJob)

        assertEquals("z_first", store.getNextQueuedJob()?.jobId)
        assertEquals(listOf("z_first", "a_second", "late"), store.listQueuedJobs().map { it.jobId })
        assertEquals(2, store.listJobs(limit = 2).size)
    }

    @Test
    fun `deleting a job cascades`() {
        create("a")
        create("b")
        store.deleteJob("a")
        assertTrue(store.getShards("a").isEmpty() && store.getAllFiles("a").isEmpty())
        assertEquals(3, store.getAllFiles("b").size)
    }

    @Test
    fun `reconcile pauses interrupted jobs only while nobody holds the lock`() {
        JobStatus.entries.forEach { create(it.name, it) }
        val lock = StubLock(ActiveRunInfo(1, "RUNNING"))
        assertEquals(0, store.reconcileInterruptedJobs(lock))
        assertEquals(JobStatus.RUNNING, store.getJob("RUNNING")?.status)

        lock.active = null
        assertEquals(3, store.reconcileInterruptedJobs(lock))
        for (status in JobStatus.entries) {
            val job = store.getJob(status.name)!!
            val interrupted = status in setOf(JobStatus.RUNNING, JobStatus.VERIFYING, JobStatus.PLANNING)
            assertEquals(if (interrupted) JobStatus.PAUSED else status, job.status)
            assertEquals(if (interrupted) "Interrupted by previous shutdown" else "", job.errorMessage)
        }
    }

    @Test
    fun `opens a ledger created by the CLI, and the CLI reads it back`() {
        val db = dir.resolve("cli.db")
        PythonCli.run(
            """
            import json, sys
            from wa_backup.db import JobStore
            from wa_backup.models import FileEntry, JobRecord, ShardInfo
            store = JobStore(sys.argv[1])
            extra = json.dumps({"skip_rel_paths": ["Media/नमस्ते 😀 %d.jpg" % i for i in range(40000)]}, ensure_ascii=False)
            job = JobRecord("dn_cli", "DOWNLOAD", "PAUSED", "WA_1", "local", "{}", "m", "m/WA_1", "/dst", "Phone",
                            2, 30, 1, 0, 0, "2026-12-31T00:00:00+00:00", "2026-12-31T00:00:00+00:00", "", extra)
            store.create_job(job, [ShardInfo(0, "shard_0000.tar", 2, 30, 99, "aa", "bb")],
                             [FileEntry("Media/😀.jpg", 10, 1700000000123456789, 0, "h1"), FileEntry("Media/a.jpg", 20, 5, 0, "h2")])
            """,
            db,
        )

        SqlJobStore(JdbcSqlDriver(db)).use { cli ->
            assertEquals(JobStatus.PAUSED, cli.getJob("dn_cli")?.status)
            assertEquals(ShardInfo(0, "shard_0000.tar", 2, 30, 99, "aa", "bb"), cli.getShards("dn_cli").single().info)
            assertEquals(FileEntry("Media/😀.jpg", 10, 1700000000123456789, 0, "h1"), cli.getAllFiles("dn_cli").last())
            val extra = cli.readExtraJson("dn_cli")
            assertTrue(extra.endsWith("Media/नमस्ते 😀 39999.jpg\"]}"), extra.takeLast(60))
            cli.markShardDone("dn_cli", cli.getShards("dn_cli").single().info)
        }

        val schema = "SELECT name, sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY name"
        val seen = PythonCli.run(
            """
            import sqlite3, sys
            from wa_backup.db import JobStore
            job = JobStore(sys.argv[1]).get_job("dn_cli")
            print(job.completed_shards, job.transferred_bytes, len(job.extra_json) > 1000000)
            norm = lambda path: [(n, " ".join(s.split())) for n, s in sqlite3.connect(path).execute(sys.argv[3])]
            print(norm(sys.argv[1]) == norm(sys.argv[2]))
            """,
            db, dir.resolve("jobs.db"), schema,
        )
        assertEquals("1 30 True\nTrue\n", seen)
    }

    private class StubLock(var active: ActiveRunInfo?) : RunnerLock {
        override fun tryAcquire(job: JobRecord?): LockResult = throw UnsupportedOperationException()
        override fun updateJob(job: JobRecord) = Unit
        override fun getActiveRun(): ActiveRunInfo? = active
        override fun release() = Unit
    }
}
