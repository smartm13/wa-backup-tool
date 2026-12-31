package io.github.smartm13.wabackup.engine.lock

import io.github.smartm13.wabackup.engine.api.ActiveRunInfo
import io.github.smartm13.wabackup.engine.api.JobRecord
import io.github.smartm13.wabackup.engine.api.LockResult
import io.github.smartm13.wabackup.engine.api.RunnerLock
import io.github.smartm13.wabackup.engine.io.deleteQuietly
import io.github.smartm13.wabackup.engine.io.ensureDirectory
import io.github.smartm13.wabackup.engine.io.readText
import io.github.smartm13.wabackup.engine.io.writeFileAtomically
import io.github.smartm13.wabackup.format.FormatJson
import io.github.smartm13.wabackup.format.utcNowIso
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.serialization.SerializationException

/**
 * [RunnerLock] on byte 0 of `active_job.lock`, the same range the CLI locks.
 *
 * POSIX record locks belong to the process, and closing *any* descriptor of the file drops them. All
 * instances for one directory therefore share a single channel that stays open for the life of the
 * process. They also share the lock: within this process acquiring is re-entrant across instances,
 * and the OS lock is released when the last instance that acquired it calls [release].
 *
 * @param pid the current process id, written to `active_job.json`.
 */
class FileRunnerLock(
    stateDir: Path,
    private val pid: Int,
    private val maxParallelJobs: Int = 1,
) : RunnerLock {
    private val slot: LockSlot

    init {
        ensureDirectory(stateDir)
        slot = LockSlot.forDirectory(stateDir.toRealPath())
    }

    override fun tryAcquire(job: JobRecord?): LockResult = synchronized(slot) {
        val firstHolder = !slot.held
        if (firstHolder) {
            if (!slot.tryLock()) return LockResult.Busy(slot.readMetadata() ?: UNKNOWN_HOLDER)
            slot.startedAt = utcNowIso()
        }
        slot.holders.add(this)
        if (firstHolder || job != null) slot.publish(describe(job))
        LockResult.Acquired
    }

    override fun updateJob(job: JobRecord) = synchronized(slot) {
        if (this in slot.holders) slot.publish(describe(job))
    }

    override fun getActiveRun(): ActiveRunInfo? = synchronized(slot) {
        when {
            slot.held -> slot.info
            !Files.exists(slot.lockPath) -> null
            slot.tryLock() -> {
                slot.unlock() // also deletes metadata left behind by a crash
                null
            }
            else -> slot.readMetadata() ?: UNKNOWN_HOLDER
        }
    }

    override fun release() = synchronized(slot) {
        if (slot.holders.remove(this) && slot.holders.isEmpty()) slot.unlock()
    }

    private fun describe(job: JobRecord?) = ActiveRunInfo(
        pid = pid,
        jobId = job?.jobId.orEmpty(),
        jobType = job?.jobType?.name ?: "ORCHESTRATOR",
        backupId = job?.backupId.orEmpty(),
        startedAt = slot.startedAt,
        updatedAt = utcNowIso(),
        maxParallelJobs = maxParallelJobs,
        completedShards = job?.completedShards ?: 0,
        totalShards = job?.totalShards ?: 0,
        transferredBytes = job?.transferredBytes ?: 0,
        totalBytes = job?.totalBytes ?: 0,
    )

    /** Process-wide state of one lock file. Every access is synchronised on the slot itself. */
    private class LockSlot(directory: Path) {
        val lockPath: Path = directory.resolve("active_job.lock")
        private val metaPath: Path = directory.resolve("active_job.json")

        val holders = HashSet<FileRunnerLock>()
        var held = false
            private set
        var info: ActiveRunInfo? = null
            private set
        var startedAt = ""

        private var channel: FileChannel? = null
        private var channelFileKey: Any? = null
        private var fileLock: FileLock? = null

        fun tryLock(): Boolean {
            val lock = try {
                openChannel().tryLock(0L, 1L, false) ?: return false
            } catch (_: OverlappingFileLockException) {
                null // This JVM already holds it through a channel we do not own: re-entrant.
            }
            fileLock = lock
            held = true
            return true
        }

        fun unlock() {
            deleteQuietly(metaPath) // while the lock still protects it
            info = null
            held = false
            fileLock?.release() // the channel stays open on purpose
            fileLock = null
        }

        fun publish(newInfo: ActiveRunInfo) {
            info = newInfo
            try {
                writeFileAtomically(metaPath, FormatJson.encodeToString(ActiveRunInfo.serializer(), newInfo).toByteArray())
            } catch (_: IOException) {
                // Informational only; the OS lock is what excludes other runners.
            }
        }

        fun readMetadata(): ActiveRunInfo? = try {
            FormatJson.decodeFromString(ActiveRunInfo.serializer(), readText(metaPath))
        } catch (_: IOException) {
            null
        } catch (_: SerializationException) {
            null
        }

        /** Called only while the lock is not held, so replacing the channel cannot drop it. */
        private fun openChannel(): FileChannel {
            channel?.let { current ->
                if (current.isOpen && Files.exists(lockPath) && fileKey() == channelFileKey) return current
                current.close() // The file was deleted or replaced; others would lock the new one.
            }
            val opened = FileChannel.open(
                lockPath, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE,
            )
            channel = opened
            channelFileKey = fileKey()
            if (opened.size() == 0L) opened.write(ByteBuffer.wrap(byteArrayOf('0'.code.toByte())))
            return opened
        }

        private fun fileKey(): Any? = Files.readAttributes(lockPath, BasicFileAttributes::class.java).fileKey()

        companion object {
            private val slots = HashMap<Path, LockSlot>()

            fun forDirectory(realDirectory: Path): LockSlot =
                synchronized(slots) { slots.getOrPut(realDirectory) { LockSlot(realDirectory) } }
        }
    }

    private companion object {
        /** The lock is taken, but its holder has not written readable metadata. */
        val UNKNOWN_HOLDER = ActiveRunInfo(pid = 0, jobId = "unknown")
    }
}
