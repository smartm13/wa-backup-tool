package io.github.smartm13.wabackup.engine.core

import io.github.smartm13.wabackup.engine.api.LockResult
import io.github.smartm13.wabackup.engine.lock.FileRunnerLock
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class FileRunnerLockTest {
    @TempDir
    lateinit var dir: Path
    private val meta get() = dir.resolve("active_job.json")

    /** What the CLI sees from another process: the holder's job id, or `None`. */
    private fun seenByCli(): String = PythonCli.run(
        """
        import sys
        from pathlib import Path
        from wa_backup.runner import get_active_run
        run = get_active_run(state_dir=Path(sys.argv[1]))
        print(run.job_id if run else None)
        """,
        dir,
    ).trim()

    @Test
    fun `acquiring writes metadata, and re-acquiring updates it`() {
        val lock = FileRunnerLock(dir, pid = 4242)
        assertNull(lock.getActiveRun())
        assertEquals(LockResult.Acquired, lock.tryAcquire(jobRecord("a")))
        val first = lock.getActiveRun()!!
        assertEquals(listOf<Any>(4242, "a", "UPLOAD", "WA_a"), listOf(first.pid, first.jobId, first.jobType, first.backupId))

        assertEquals(LockResult.Acquired, lock.tryAcquire(jobRecord("b")))
        assertEquals(LockResult.Acquired, lock.tryAcquire())
        assertEquals("b", lock.getActiveRun()?.jobId)
        lock.updateJob(jobRecord("c"))
        assertTrue("\"job_id\": \"c\"" in readFile(meta))

        lock.release()
        lock.release()
        assertNull(lock.getActiveRun())
        assertFalse(Files.exists(meta))
    }

    @Test
    fun `instances in one process share the lock until the last one releases it`() {
        val first = FileRunnerLock(dir, 1)
        val second = FileRunnerLock(dir, 1)
        first.tryAcquire(jobRecord("a"))
        second.release() // does not hold it
        assertEquals("a", second.getActiveRun()?.jobId)

        assertEquals(LockResult.Acquired, second.tryAcquire())
        first.release()
        assertEquals("a", seenByCli(), "the OS lock must survive the first release")
        second.release()
        assertEquals("None", seenByCli())
    }

    @Test
    fun `metadata left behind by a crash is cleared`() {
        val lock = FileRunnerLock(dir, 1)
        writeFile(dir.resolve("active_job.lock"), "0")
        writeFile(meta, """{"pid": 99, "job_id": "stale"}""")
        assertNull(lock.getActiveRun())
        assertFalse(Files.exists(meta))
    }

    @Test
    fun `a deleted lock file is replaced instead of locking an orphan`() {
        val lock = FileRunnerLock(dir, 1)
        lock.tryAcquire(jobRecord("a"))
        lock.release()
        Files.delete(dir.resolve("active_job.lock"))
        assertEquals(LockResult.Acquired, lock.tryAcquire(jobRecord("b")))
        assertEquals("b", seenByCli())
        lock.release()
    }

    @Test
    fun `excludes the CLI in both directions`() {
        val lock = FileRunnerLock(dir, 1)
        val holder = PythonCli.start(
            """
            import sys
            from pathlib import Path
            from wa_backup.runner import RunnerLock
            lock = RunnerLock(state_dir=Path(sys.argv[1]))
            lock.acquire()
            print("held", flush=True)
            sys.stdin.readline()
            lock.release()
            """,
            dir,
        )
        try {
            assertEquals("held", holder.inputStream.bufferedReader().readLine())
            val busy = lock.tryAcquire(jobRecord("a")) as LockResult.Busy
            assertEquals("ORCHESTRATOR", busy.active.jobType)
            assertTrue(busy.active.pid > 0)
            assertEquals(busy.active, lock.getActiveRun())

            holder.outputStream.use { it.write("\n".toByteArray()) }
            assertEquals(0, holder.waitFor())
        } finally {
            holder.destroyForcibly()
        }
        assertEquals(LockResult.Acquired, lock.tryAcquire(jobRecord("a")))
        assertEquals("a", seenByCli())
        // Inspecting the lock from this process must not drop it (POSIX releases on any close).
        assertEquals("a", FileRunnerLock(dir, 1).getActiveRun()?.jobId)
        assertEquals("a", seenByCli())
        lock.release()
    }
}
