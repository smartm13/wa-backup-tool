package io.github.smartm13.wabackup.engine.core

import io.github.smartm13.wabackup.engine.api.PlatformInfo
import java.nio.file.Files
import java.nio.file.Path

/** Real JVM values, except where a test sets [freeBytes] or [clockMs]. */
class JvmPlatformInfo(
    override val cpuCount: Int = 8,
    @Volatile var freeBytes: Long? = 100L * 1024 * 1024 * 1024,
    @Volatile var clockMs: Long? = null,
) : PlatformInfo {
    override val pid: Int = ProcessHandle.current().pid().toInt()
    override val deviceName: String = "JVM Test"

    override fun monotonicMs(): Long = clockMs ?: (System.nanoTime() / 1_000_000)

    override fun availableBytes(path: Path): Long? = freeBytes

    override fun totalBytes(path: Path): Long? {
        var existing = path.toAbsolutePath()
        while (!Files.exists(existing)) existing = existing.parent ?: return null
        return Files.getFileStore(existing).totalSpace
    }
}
