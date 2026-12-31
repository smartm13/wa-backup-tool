package io.github.smartm13.wabackup.engine.core

import io.github.smartm13.wabackup.engine.adaptive.AdaptiveController
import io.github.smartm13.wabackup.engine.api.ActiveRunInfo
import io.github.smartm13.wabackup.engine.api.BackupJobRequest
import io.github.smartm13.wabackup.engine.api.JobRecord
import io.github.smartm13.wabackup.engine.api.JobStatus
import io.github.smartm13.wabackup.engine.api.JobStore
import io.github.smartm13.wabackup.engine.api.LockResult
import io.github.smartm13.wabackup.engine.api.MergeStrategy
import io.github.smartm13.wabackup.engine.api.OrchestratorPhase
import io.github.smartm13.wabackup.engine.api.PauseReason
import io.github.smartm13.wabackup.engine.api.RestoreJobRequest
import io.github.smartm13.wabackup.engine.api.RunOutcome
import io.github.smartm13.wabackup.engine.api.RunnerLock
import io.github.smartm13.wabackup.engine.api.StorageErrorKind
import io.github.smartm13.wabackup.engine.api.StorageProvider
import io.github.smartm13.wabackup.engine.api.StorageProviderException
import io.github.smartm13.wabackup.engine.local.LocalStorageProvider
import io.github.smartm13.wabackup.engine.lock.FileRunnerLock
import io.github.smartm13.wabackup.engine.orchestrator.DefaultJobOrchestrator
import io.github.smartm13.wabackup.engine.orchestrator.IncompleteScanException
import io.github.smartm13.wabackup.engine.orchestrator.verifyRestoredFiles
import io.github.smartm13.wabackup.engine.scan.WhatsAppScanner
import io.github.smartm13.wabackup.engine.state.FileUploadSessionStore
import io.github.smartm13.wabackup.engine.store.SqlJobStore
import io.github.smartm13.wabackup.format.BackupState
import io.github.smartm13.wabackup.format.BackupSummary
import io.github.smartm13.wabackup.format.FormatJson
import io.github.smartm13.wabackup.format.Manifest
import java.nio.file.Files
import java.nio.file.Path
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** End-to-end runs on real files, a real ledger and the real runner lock. */
class DefaultJobOrchestratorTest {
    @TempDir
    lateinit var dir: Path

    private val platform = JvmPlatformInfo()
    private val local = LocalStorageProvider(platform)
    private val cloud = FakeCloudProvider(local)
    private lateinit var store: SqlJobStore
    private lateinit var orchestrator: DefaultJobOrchestrator
    private lateinit var src: Path

    private val master get() = dir.resolve("master").toString()
    private val scratch get() = dir.resolve("scratch")

    @BeforeEach
    fun setUp() {
        store = SqlJobStore(JdbcSqlDriver(dir.resolve("jobs.db")))
        orchestrator = newOrchestrator()
        src = dir.resolve("src")
        val random = Random(1)
        fun bytes(size: Int) = ByteArray(size).also(random::nextBytes)
        writeFile(src.resolve("Databases/msgstore.db.crypt14"), bytes(200_000))
        writeFile(src.resolve("Backups/wa.db.crypt14"), bytes(500))
        repeat(12) { writeFile(src.resolve("Media/IMG_%02d \uD83D\uDE00.jpg".format(it)), bytes(100_000), T0_NS + it * SECOND_NS) }
        writeFile(src.resolve("Media/empty.txt"), "")
        Files.createDirectories(src.resolve("Media/Sent/Empty"))
    }

    @AfterEach
    fun tearDown() = store.close()

    private fun newOrchestrator(
        lock: RunnerLock = FileRunnerLock(dir.resolve("state"), platform.pid),
        ledger: JobStore = store,
    ) = DefaultJobOrchestrator(
        store = ledger,
        lock = lock,
        providers = { type, _ ->
            when (type) {
                "local" -> local
                "fake_cloud" -> cloud
                else -> throw StorageProviderException(StorageErrorKind.AUTH, "No credentials for $type")
            }
        },
        uploadSessions = FileUploadSessionStore(dir.resolve("sessions.json")),
        platform = platform,
        scratchRoot = scratch,
    )

    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking(Dispatchers.Default) { withTimeout(60_000, block) }

    private suspend fun createBackup(provider: StorageProvider, label: String = "", source: Path = src): JobRecord =
        orchestrator.createBackupJob(
            BackupJobRequest(WhatsAppScanner.scanWhatsAppFolder(source.toString()), provider, master, "Test Phone", label, 250_000),
        )

    private suspend fun completeBackup(provider: StorageProvider): BackupSummary {
        assertCompleted(orchestrator.runJob(createBackup(provider).jobId))
        return provider.listBackups(master).single().summary.also { assertEquals(BackupState.COMPLETE, it.state) }
    }

    private suspend fun createRestore(
        backup: BackupSummary,
        provider: StorageProvider,
        dest: Path,
        strategy: MergeStrategy? = null,
        skip: Set<String> = emptySet(),
        staging: Boolean = false,
    ) = orchestrator.createRestoreJob(
        RestoreJobRequest(backup, provider, master, dest.toString(), staging, mergeStrategy = strategy, skipRelPaths = skip),
    )

    private fun assertCompleted(outcome: RunOutcome): JobRecord {
        assertTrue(outcome is RunOutcome.Completed, "$outcome")
        val job = (outcome as RunOutcome.Completed).job
        assertEquals(JobStatus.COMPLETED, job.status)
        assertEquals(job.totalShards to job.totalBytes, job.completedShards to job.transferredBytes)
        assertFalse(Files.exists(scratch.resolve(job.jobId)), "scratch must be cleared")
        return job
    }

    // ------------------------------------------------------------------ round trips

    @Test
    fun `local backup and restore round trip`() = test {
        val backup = completeBackup(local)
        assertEquals(OrchestratorPhase.COMPLETED, orchestrator.snapshot.value.phase)
        assertEquals(1f, orchestrator.snapshot.value.progressFraction)

        val dest = dir.resolve("dest")
        writeFile(dest.resolve("Media/.wa_tmp_99_deadbeef"), "left by a killed restore")
        assertCompleted(orchestrator.runJob(createRestore(backup, local, dest).jobId))
        assertEquals(treeOf(src), treeOf(dest))
        assertTrue(Files.isDirectory(dest.resolve("Media/Sent/Empty")))
        assertEquals(T0_NS + 3 * SECOND_NS, Files.getLastModifiedTime(dest.resolve("Media/IMG_03 \uD83D\uDE00.jpg")).to(TimeUnit.NANOSECONDS))
    }

    @Test
    fun `cloud backup and restore round trip`() = test {
        val backup = completeBackup(cloud)
        assertTrue(backup.shardCount >= 6)
        assertEquals(backup.shardCount, cloud.uploads.size)
        assertEquals(listOf("manifest.json", "manifest.json", "status.json"), cloud.metadataWrites, "status.json must be last")

        val dest = dir.resolve("dest")
        assertCompleted(orchestrator.runJob(createRestore(backup, cloud, dest).jobId))
        assertEquals(treeOf(src), treeOf(dest))
        assertEquals(backup.shardCount, cloud.downloads.size)
    }

    @Test
    fun `scarce scratch space falls back to one shard at a time`() = test {
        platform.freeBytes = 300L * 1024 * 1024
        val maxOnDisk = CopyOnWriteArrayList<Int>()
        fun countTars() = Files.walk(scratch).use { paths -> paths.filter { it.toString().endsWith(".tar") }.count().toInt() }
        cloud.beforeUpload = { maxOnDisk += countTars() }
        val backup = completeBackup(cloud)
        assertEquals(setOf(1), maxOnDisk.toSet())
        assertCompleted(orchestrator.runJob(createRestore(backup, cloud, dir.resolve("dest")).jobId))
        assertEquals(treeOf(src), treeOf(dir.resolve("dest")))
    }

    @Test
    fun `a job created by the CLI runs here and restores there`() = test {
        val jobId = PythonCli.run(
            """
            import sys
            from pathlib import Path
            from wa_backup.db import JobStore
            from wa_backup.engine import BackupOrchestrator
            from wa_backup.providers.local import LocalFileSystemProvider
            from wa_backup.scanner import scan_whatsapp_folder
            db, src, master = sys.argv[1:]
            orch = BackupOrchestrator(JobStore(db), scratch_root=Path(db).parent / "py_scratch")
            print(orch.create_job(scan_whatsapp_folder(src), LocalFileSystemProvider(), master, "CLI", target_shard_bytes=250000).job_id)
            """,
            dir.resolve("jobs.db"), src, master,
        ).trim()
        assertCompleted(orchestrator.runJob(jobId))

        PythonCli.run(
            """
            import sys
            from pathlib import Path
            from wa_backup.db import JobStore
            from wa_backup.engine import RestoreOrchestrator
            from wa_backup.providers.local import LocalFileSystemProvider
            db, master, dest = sys.argv[1:]
            prov = LocalFileSystemProvider()
            orch = RestoreOrchestrator(JobStore(db), scratch_root=Path(db).parent / "py_scratch")
            job = orch.create_job(prov.list_backups(master)[0], prov, master, dest)
            assert orch.run_job(job.job_id, provider=prov)[1]["ok"]
            """,
            dir.resolve("jobs.db"), master, dir.resolve("cli_dest"),
        )
        assertEquals(treeOf(src), treeOf(dir.resolve("cli_dest")))
    }

    // ------------------------------------------------------------------ pausing

    @Test
    fun `a paused backup resumes without repacking or re-uploading`() = test {
        val job = createBackup(cloud)
        val stuck = CompletableDeferred<Unit>()
        cloud.beforeUpload = {
            if (cloud.uploads.size >= 2) {
                stuck.complete(Unit)
                awaitCancellation()
            }
        }
        val running = async { orchestrator.runJob(job.jobId) }
        stuck.await()
        // Wait until some shards are packed but not uploaded.
        orchestrator.snapshot.first { it.queueDepth >= 2 || it.completedShards + it.queueDepth + it.activeTransfers >= it.totalShards }
        orchestrator.pause(PauseReason.FGS_TIMEOUT)

        val outcome = running.await() as RunOutcome.Paused
        assertEquals(PauseReason.FGS_TIMEOUT, outcome.reason)
        assertEquals(JobStatus.PAUSED, outcome.job.status)
        assertTrue(orchestrator.snapshot.value.isPaused)
        assertNull(FileRunnerLock(dir.resolve("state"), 1).getActiveRun(), "the lock must be free")
        assertEquals(BackupState.IN_PROGRESS, cloud.listBackups(master).single().summary.state)
        val uploadedBefore = cloud.uploads.toSet()

        // Delete the sources of everything already packed: only reuse can finish the job now.
        val packed = fileNames(scratch.resolve(job.jobId)).filter { it.endsWith(".tar.json") }.map { it.removeSuffix(".json") }
        assertTrue(packed.isNotEmpty())
        val original = treeOf(src)
        for (shard in store.getShards(job.jobId).map { it.info }.filter { it.filename in packed || it.filename in uploadedBefore }) {
            store.getFilesForShard(job.jobId, shard.index).forEach { Files.delete(src.resolve(it.relPath)) }
        }

        cloud.beforeUpload = {}
        cloud.uploads.clear()
        orchestrator = newOrchestrator() // as after a restart
        assertCompleted(orchestrator.runJob(job.jobId))
        assertTrue(cloud.uploads.none { it in uploadedBefore }, "finished shards must not be uploaded again")

        assertCompleted(orchestrator.runJob(createRestore(cloud.listBackups(master).single().summary, cloud, dir.resolve("dest")).jobId))
        assertEquals(original, treeOf(dir.resolve("dest")))
    }

    @Test
    fun `a paused restore resumes`() = test {
        val backup = completeBackup(cloud)
        val dest = dir.resolve("dest")
        val job = createRestore(backup, cloud, dest)
        val stuck = CompletableDeferred<Unit>()
        cloud.beforeDownload = {
            if (cloud.downloads.size >= 3) {
                stuck.complete(Unit)
                awaitCancellation()
            }
        }
        val running = async { orchestrator.runJob(job.jobId) }
        stuck.await()
        orchestrator.snapshot.first { it.completedShards >= 1 }
        orchestrator.pause(PauseReason.USER)
        assertTrue(running.await() is RunOutcome.Paused)
        assertTrue(store.getJob(job.jobId)!!.completedShards in 1 until backup.shardCount)

        cloud.beforeDownload = {}
        assertCompleted(orchestrator.runJob(job.jobId))
        assertEquals(backup.shardCount, cloud.downloads.size, "every shard is downloaded exactly once")
        assertEquals(treeOf(src), treeOf(dest))
    }

    @Test
    fun `cancelling the caller pauses the job`() = test {
        val job = createBackup(cloud)
        val stuck = CompletableDeferred<Unit>()
        cloud.beforeUpload = {
            stuck.complete(Unit)
            awaitCancellation()
        }
        val caller = launch { orchestrator.runJob(job.jobId) }
        stuck.await()
        caller.cancelAndJoin()
        assertEquals(JobStatus.PAUSED, store.getJob(job.jobId)?.status)
        assertEquals("Paused by user", store.getJob(job.jobId)?.errorMessage)
        orchestrator.pause(PauseReason.USER) // no-op when idle

        cloud.beforeUpload = {}
        assertCompleted(orchestrator.runJob(job.jobId))
    }

    @Test
    fun `network and sign-in problems pause, other errors fail`() = test {
        val job = createBackup(cloud)
        fun failWith(kind: StorageErrorKind) {
            cloud.beforeUpload = { throw StorageProviderException(kind, "simulated $kind") }
        }
        failWith(StorageErrorKind.NETWORK)
        assertEquals(PauseReason.NETWORK, (orchestrator.runJob(job.jobId) as RunOutcome.Paused).reason)
        assertEquals("Paused: simulated NETWORK", store.getJob(job.jobId)?.errorMessage)
        failWith(StorageErrorKind.AUTH)
        assertEquals(PauseReason.AUTH, (orchestrator.runJob(job.jobId) as RunOutcome.Paused).reason)
        failWith(StorageErrorKind.QUOTA_EXCEEDED)
        assertEquals("simulated QUOTA_EXCEEDED", (orchestrator.runJob(job.jobId) as RunOutcome.Failed).message)
        assertEquals(JobStatus.FAILED, store.getJob(job.jobId)?.status)
        cloud.beforeUpload = {}
        assertCompleted(orchestrator.runJob(job.jobId))

        store.createJob(jobRecord("gone").copy(providerType = "gdrive"), emptyList(), emptyList())
        assertEquals(PauseReason.AUTH, (orchestrator.runJob("gone") as RunOutcome.Paused).reason)
    }

    // ------------------------------------------------------------------ integrity

    @Test
    fun `corrupted remote shards block completion and are repaired on resume`() = test {
        val job = createBackup(cloud)
        cloud.beforeVerify = { shards ->
            Files.write(shards.resolve("shard_0001.tar"), byteArrayOf(1, 2, 3))
            Files.delete(shards.resolve("shard_0003.tar"))
        }
        val failed = orchestrator.runJob(job.jobId) as RunOutcome.Failed
        assertTrue("2 issue(s)" in failed.message, failed.message)
        assertEquals(listOf(1, 3), store.getShards(job.jobId).filterNot { it.isDone }.map { it.info.index })
        assertEquals(BackupState.IN_PROGRESS, cloud.listBackups(master).single().summary.state)

        cloud.beforeVerify = {}
        cloud.uploads.clear()
        assertCompleted(orchestrator.runJob(job.jobId))
        assertEquals(listOf("shard_0001.tar", "shard_0003.tar"), cloud.uploads.sorted())
        assertEquals(BackupState.COMPLETE, cloud.listBackups(master).single().summary.state)

        // Damage found when re-running a finished backup takes the COMPLETE marker away.
        cloud.beforeVerify = { Files.delete(it.resolve("shard_0000.tar")) }
        assertTrue(orchestrator.runJob(job.jobId) is RunOutcome.Failed)
        assertEquals(BackupState.IN_PROGRESS, cloud.listBackups(master).single().summary.state)
    }

    @Test
    fun `a corrupted shard is never extracted`() = test {
        val backup = completeBackup(local)
        val shard = Path.of(backup.remoteFolder, "shards", "shard_0000.tar")
        val good = Files.readAllBytes(shard)
        Files.write(shard, good.clone().also { it[1000] = (it[1000] + 1).toByte() })
        val dest = dir.resolve("dest")
        val job = createRestore(backup, local, dest)
        assertTrue(orchestrator.runJob(job.jobId) is RunOutcome.Failed)
        assertFalse(Files.exists(dest.resolve("Databases/msgstore.db.crypt14")))
        Files.write(shard, good)
        assertCompleted(orchestrator.runJob(job.jobId))
    }

    @Test
    fun `only complete backups with an authentic manifest can be restored`() = test {
        val backup = completeBackup(local)
        val dest = dir.resolve("dest")
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { createRestore(backup.copy(state = BackupState.CORRUPT), local, dest) }
        }
        val manifest = Path.of(backup.remoteFolder, "manifest.json")
        Files.write(manifest, readFile(manifest).replace("Test Phone", "Evil Phone").toByteArray())
        val error = assertThrows(StorageProviderException::class.java) { runBlocking { createRestore(backup, local, dest) } }
        assertEquals(StorageErrorKind.INTEGRITY, error.kind)
    }

    @Test
    fun `scan errors refuse a backup unless allowed`() = test {
        val scan = WhatsAppScanner.scanWhatsAppFolder(src.toString()).copy(errors = listOf("Directory unreadable: x"))
        val request = BackupJobRequest(scan, local, master, "P")
        assertThrows(IncompleteScanException::class.java) { runBlocking { orchestrator.createBackupJob(request) } }
        assertEquals(JobStatus.PLANNING, orchestrator.createBackupJob(request.copy(allowScanErrors = true)).status)
    }

    @Test
    fun `deep verification finds what size checks miss`() = test {
        val scanned = createBackup(local)
        assertCompleted(orchestrator.runJob(scanned.jobId))
        val files = store.getAllFiles(scanned.jobId)
        assertTrue(verifyRestoredFiles(src, files, deepSha256 = true).ok)

        val db = src.resolve("Databases/msgstore.db.crypt14")
        Files.write(db, Files.readAllBytes(db).also { it[5] = (it[5] + 1).toByte() })
        Files.delete(src.resolve("Backups/wa.db.crypt14"))
        assertTrue(verifyRestoredFiles(src, files, deepSha256 = false).mismatched.isEmpty())
        val deep = verifyRestoredFiles(src, files, deepSha256 = true)
        assertEquals(listOf("Databases/msgstore.db.crypt14") to listOf("Backups/wa.db.crypt14"), deep.mismatched to deep.missing)
        val skipping = verifyRestoredFiles(src, files, true, setOf("Databases/msgstore.db.crypt14"))
        assertEquals(1 to 0, skipping.skippedPreservedFiles to skipping.mismatched.size)
    }

    // ------------------------------------------------------------------ merging

    private fun seedExisting(dest: Path) {
        writeFile(dest.resolve("Databases/msgstore.db.crypt14"), "NEWER_DB", T0_NS + 500 * SECOND_NS)
        writeFile(dest.resolve("Media/IMG_00 \uD83D\uDE00.jpg"), "STALE", T0_NS - 500 * SECOND_NS)
        writeFile(dest.resolve("Media/only_on_device.txt"), "KEEP")
    }

    @Test
    fun `merge restores honour both strategies`() = test {
        val backup = completeBackup(cloud)
        for (strategy in MergeStrategy.entries) {
            val dest = dir.resolve(strategy.wireName)
            seedExisting(dest)
            cloud.downloads.clear()
            val preview = orchestrator.previewMerge(backup, cloud, dest.toString())
            assertTrue(cloud.downloads.isEmpty(), "a preview must not download shards")
            val report = preview.report(strategy)
            assertEquals(1, report.untouchedCount)

            val job = createRestore(backup, cloud, dest, strategy, preview.skipRelPaths(strategy))
            assertCompleted(orchestrator.runJob(job.jobId))
            assertEquals(report.shardsToDownload, cloud.downloads.size)

            val expected = treeOf(src).toMutableMap()
            expected["Media/only_on_device.txt"] = "KEEP".toByteArray().asList()
            if (strategy == MergeStrategy.OVERRIDE_DATE) expected["Databases/msgstore.db.crypt14"] = "NEWER_DB".toByteArray().asList()
            assertEquals(expected, treeOf(dest), strategy.wireName)
        }
    }

    @Test
    fun `a merge into an identical tree downloads nothing`() = test {
        val backup = completeBackup(cloud)
        val dest = dir.resolve("dest")
        assertCompleted(orchestrator.runJob(createRestore(backup, cloud, dest).jobId))
        cloud.downloads.clear()

        val preview = orchestrator.previewMerge(backup, cloud, dest.toString())
        assertEquals(0, preview.dateReport.shardsToDownload)
        val job = createRestore(backup, cloud, dest, MergeStrategy.OVERRIDE_DATE, preview.skipRelPaths(MergeStrategy.OVERRIDE_DATE))
        assertEquals(job.totalShards, job.completedShards)

        // A kept file deleted after the preview comes back from the backup.
        val vanished = dest.resolve("Media/IMG_05 \uD83D\uDE00.jpg")
        Files.delete(vanished)
        assertCompleted(orchestrator.runJob(job.jobId))
        assertEquals(1, cloud.downloads.size)
        assertEquals(treeOf(src), treeOf(dest))
    }

    @Test
    fun `a staging restore writes the ADB script`() = test {
        val backup = completeBackup(local)
        val staging = dir.resolve("staging/WhatsApp")
        assertCompleted(orchestrator.runJob(createRestore(backup, local, staging, staging = true).jobId))
        val script = readFile(dir.resolve("staging/move_to_whatsapp_adb.sh"))
        assertTrue("Expected file count: ${backup.totalFiles}" in script)
        assertTrue(WhatsAppScanner.DEFAULT_WHATSAPP_DEST in script)
    }

    // ------------------------------------------------------------------ queue

    @Test
    fun `queued jobs run in FIFO order under the same lock`() = test {
        val small = dir.resolve("small").also { writeFile(it.resolve("a.txt"), "a") }
        val first = createBackup(cloud, "first")
        val second = createBackup(cloud, "second", small)
        val broken = createBackup(cloud, "broken", dir.resolve("vanishing").also { writeFile(it.resolve("x"), "x") })
        val last = createBackup(cloud, "last", small)
        Files.delete(dir.resolve("vanishing/x"))

        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val order = CopyOnWriteArrayList<String>()
        cloud.beforeUpload = { path ->
            order.addIfAbsent(path.substringAfter("TestPhone_").takeWhile(Char::isLetter))
            started.complete(Unit)
            gate.await()
        }
        val running = async { orchestrator.runJob(first.jobId) }
        started.await()
        assertEquals(first.jobId, (orchestrator.runJob(second.jobId) as RunOutcome.Queued).active.jobId)
        orchestrator.enqueue(broken.jobId)
        orchestrator.enqueue(last.jobId)
        assertTrue(orchestrator.runJob(first.jobId) is RunOutcome.Queued)
        assertEquals(JobStatus.RUNNING, store.getJob(first.jobId)?.status, "the active job must not queue behind itself")
        assertEquals(3, orchestrator.snapshot.value.queuedCount)

        gate.complete(Unit)
        assertEquals(first.jobId, assertCompleted(running.await()).jobId)
        assertEquals(listOf("first", "second", "last"), order)
        assertEquals(
            listOf(JobStatus.COMPLETED, JobStatus.FAILED, JobStatus.COMPLETED),
            listOf(second, broken, last).map { store.getJob(it.jobId)?.status },
        )
        assertEquals(0, orchestrator.snapshot.value.queuedCount)
        assertNull(FileRunnerLock(dir.resolve("state"), 1).getActiveRun())
    }

    @Test
    fun `pausing does not start queued jobs`() = test {
        val first = createBackup(cloud, "first")
        val second = createBackup(cloud, "second")
        val started = CompletableDeferred<Unit>()
        cloud.beforeUpload = {
            started.complete(Unit)
            awaitCancellation()
        }
        val running = async { orchestrator.runJob(first.jobId) }
        started.await()
        orchestrator.enqueue(second.jobId)
        orchestrator.pause(PauseReason.USER)
        assertTrue(running.await() is RunOutcome.Paused)
        assertEquals(JobStatus.QUEUED, store.getJob(second.jobId)?.status)
    }

    @Test
    fun `a job is queued while another process holds the lock`() = test {
        val holder = ActiveRunInfo(pid = 77, jobId = "cli_job")
        orchestrator = newOrchestrator(object : RunnerLock {
            override fun tryAcquire(job: JobRecord?): LockResult = LockResult.Busy(holder)
            override fun updateJob(job: JobRecord) = Unit
            override fun getActiveRun(): ActiveRunInfo = holder
            override fun release() = Unit
        })
        val job = createBackup(local)
        assertEquals(RunOutcome.Queued(job.jobId, holder), orchestrator.runJob(job.jobId))
        assertEquals(JobStatus.QUEUED, store.getJob(job.jobId)?.status)
    }

    @Test
    fun `a failed job does not strand the queue`() = test {
        val broken = createBackup(cloud, "broken")
        val queued = createBackup(cloud, "queued", dir.resolve("small").also { writeFile(it.resolve("a.txt"), "a") })
        orchestrator.enqueue(queued.jobId)
        cloud.beforeUpload = { path ->
            if ("broken" in path) throw StorageProviderException(StorageErrorKind.QUOTA_EXCEEDED, "full")
        }
        assertTrue(orchestrator.runJob(broken.jobId) is RunOutcome.Failed)
        assertEquals(JobStatus.COMPLETED, store.getJob(queued.jobId)?.status)
        assertNull(FileRunnerLock(dir.resolve("state"), 1).getActiveRun())
    }

    @Test
    fun `a lock that is busy for a moment does not queue the job`() = test {
        val attempts = AtomicInteger()
        fun busyFor(times: Int): RunnerLock {
            attempts.set(0)
            val real = FileRunnerLock(dir.resolve("state"), platform.pid)
            return object : RunnerLock by real {
                override fun tryAcquire(job: JobRecord?): LockResult =
                    if (attempts.incrementAndGet() <= times) LockResult.Busy(ActiveRunInfo(77, "probe")) else real.tryAcquire(job)
            }
        }
        orchestrator = newOrchestrator(busyFor(2))
        assertCompleted(orchestrator.runJob(createBackup(local, "a").jobId))
        assertEquals(3, attempts.get())

        orchestrator = newOrchestrator(busyFor(3))
        assertTrue(orchestrator.runJob(createBackup(local, "b").jobId) is RunOutcome.Queued)
        assertEquals(3, attempts.get())
    }

    // ------------------------------------------------------------------ discarding

    private fun completeBackups() = Files.walk(dir.resolve("master")).use { paths ->
        paths.filter { it.fileName.toString() == "status.json" }.map { it.parent.fileName.toString() }.toArray().toList()
    }

    @Test
    fun `discarding a job at the moment it leaves the queue never completes an empty backup`() = test {
        val first = createBackup(cloud, "first", dir.resolve("small").also { writeFile(it.resolve("a.txt"), "a") })
        val second = createBackup(cloud, "second")
        lateinit var discarding: Job
        val scope = this
        val racing = object : JobStore by store {
            override fun getNextQueuedJob(): JobRecord? = store.getNextQueuedJob()?.also {
                if (it.jobId == second.jobId) {
                    discarding = scope.launch { orchestrator.discardJob(second.jobId) }
                    Thread.sleep(300) // the row has been read; let the discard get as far as it can
                }
            }
        }
        orchestrator = newOrchestrator(ledger = racing)
        orchestrator.enqueue(second.jobId)
        assertCompleted(orchestrator.runJob(first.jobId))
        discarding.join()

        assertNull(store.getJob(second.jobId))
        assertEquals(listOf<Any>(first.backupId), completeBackups())
        assertFalse(Files.exists(scratch.resolve(second.jobId)))
    }

    @Test
    fun `discarding a queued job leaves the running one alone`() = test {
        val first = createBackup(cloud, "first")
        val second = createBackup(cloud, "second")
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        cloud.beforeUpload = {
            started.complete(Unit)
            gate.await()
        }
        val running = async { orchestrator.runJob(first.jobId) }
        started.await()
        orchestrator.enqueue(second.jobId)
        orchestrator.discardJob(second.jobId)
        assertNull(store.getJob(second.jobId))
        assertEquals(0, orchestrator.snapshot.value.queuedCount)
        gate.complete(Unit)
        assertCompleted(running.await())
        assertEquals(listOf<Any>(first.backupId), completeBackups())
    }

    @Test
    fun `a backup deleted from the ledger while running is never finalised`() = test {
        val duringUpload = createBackup(cloud, "upload")
        var verified = false
        cloud.beforeUpload = { store.deleteJob(duringUpload.jobId) }
        cloud.beforeVerify = { verified = true }
        assertEquals("Job was deleted or incomplete", (orchestrator.runJob(duringUpload.jobId) as RunOutcome.Failed).message)
        assertFalse(verified)

        val duringVerify = createBackup(cloud, "verify")
        cloud.beforeUpload = {}
        cloud.beforeVerify = { store.deleteJob(duringVerify.jobId) }
        cloud.metadataWrites.clear()
        assertEquals("Job was deleted or incomplete", (orchestrator.runJob(duringVerify.jobId) as RunOutcome.Failed).message)
        assertEquals(listOf("manifest.json"), cloud.metadataWrites, "only the initial manifest")
        assertTrue(completeBackups().isEmpty())
    }

    @Test
    fun `a restore deleted from the ledger while running does not complete`() = test {
        val job = createRestore(completeBackup(cloud), cloud, dir.resolve("dest"))
        cloud.beforeDownload = { store.deleteJob(job.jobId) }
        assertEquals("Job was deleted or incomplete", (orchestrator.runJob(job.jobId) as RunOutcome.Failed).message)
    }

    // ------------------------------------------------------------------ untrusted manifests

    private fun manifestOf(backup: BackupSummary) =
        FormatJson.decodeFromString(Manifest.serializer(), readFile(Path.of(backup.remoteFolder, "manifest.json")))

    @Test
    fun `shard filenames cannot leave the scratch folder`() = test {
        val backup = completeBackup(cloud)
        val manifest = manifestOf(backup)
        writeFile(dir.resolve("scratch/victim.tar"), "keep")
        for (name in listOf("../victim.tar", "..\\victim.tar", "/etc/passwd", "sub/x.tar", "..", ".", "")) {
            for (provider in listOf(cloud, local)) {
                val evil = manifest.copy(shards = manifest.shards.map { if (it.index == 1) it.copy(filename = name) else it })
                val request = RestoreJobRequest(backup, provider, master, dir.resolve("dest").toString(), manifest = evil)
                val outcome = orchestrator.runJob(orchestrator.createRestoreJob(request).jobId) as RunOutcome.Failed
                assertTrue("Unsafe shard filename" in outcome.message, "$name: ${outcome.message}")
            }
        }
        assertTrue(cloud.downloads.isEmpty())
        assertFalse(Files.exists(dir.resolve("dest")))
        assertEquals("keep", readFile(dir.resolve("scratch/victim.tar")))
    }

    @Test
    fun `files are restored only if the manifest lists them, with or without a hash`() = test {
        val backup = completeBackup(cloud)
        val manifest = manifestOf(backup)
        suspend fun restore(name: String, edited: Manifest) = orchestrator.runJob(
            orchestrator.createRestoreJob(RestoreJobRequest(backup, cloud, master, dir.resolve(name).toString(), manifest = edited)).jobId,
        )
        assertCompleted(restore("unhashed", manifest.copy(files = manifest.files.map { it.copy(sha256 = "") })))
        assertEquals(treeOf(src), treeOf(dir.resolve("unhashed")))

        val hidden = manifest.files.last { file -> manifest.files.count { it.shardIndex == file.shardIndex } > 1 }
        val outcome = restore("hidden", manifest.copy(files = manifest.files - hidden)) as RunOutcome.Failed
        assertTrue("not listed" in outcome.message, outcome.message)
        assertFalse(Files.exists(dir.resolve("hidden").resolve(hidden.relPath)))
    }

    @Test
    fun `a staging folder that ADB cannot address is refused up front`() = test {
        val backup = completeBackup(local)
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                orchestrator.createRestoreJob(RestoreJobRequest(backup, local, master, "/sdcard/a\nreboot", useStagingAdb = true))
            }
        }
    }

    @Test
    fun `a pipeline whose disk fills up drains and finishes`() = test {
        cloud.beforeUpload = { platform.freeBytes = AdaptiveController.DISK_HEADROOM_BYTES + 5L * 1024 * 1024 }
        val backup = completeBackup(cloud)
        assertEquals(backup.shardCount, cloud.uploads.size)
    }

    @Test
    fun `discarding the active job stops it and removes its traces`() = test {
        val job = createBackup(cloud)
        val started = CompletableDeferred<Unit>()
        cloud.beforeUpload = {
            started.complete(Unit)
            awaitCancellation()
        }
        val running = async { orchestrator.runJob(job.jobId) }
        started.await()
        orchestrator.discardJob(job.jobId)
        assertTrue(running.await() is RunOutcome.Paused)
        assertNull(store.getJob(job.jobId))
        assertFalse(Files.exists(scratch.resolve(job.jobId)))
        assertNull(orchestrator.snapshot.value.activeJobId)
    }
}
