package io.github.smartm13.wabackup.app.data

import android.os.Build
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import io.github.smartm13.wabackup.engine.api.PlatformInfo
import java.io.File
import java.nio.file.Path

class AndroidPlatformInfo : PlatformInfo {
    override val pid: Int get() = Process.myPid()

    /** `"<manufacturer> <model>"`, without repeating a manufacturer that the model already names. */
    override val deviceName: String =
        if (Build.MODEL.startsWith(Build.MANUFACTURER, ignoreCase = true)) {
            Build.MODEL
        } else {
            "${Build.MANUFACTURER} ${Build.MODEL}"
        }

    override val cpuCount: Int get() = Runtime.getRuntime().availableProcessors()

    override fun monotonicMs(): Long = SystemClock.elapsedRealtime()

    override fun availableBytes(path: Path): Long? = statFs(path)?.availableBytes

    override fun totalBytes(path: Path): Long? = statFs(path)?.totalBytes

    private fun statFs(path: Path): StatFs? {
        var existing: File? = path.toAbsolutePath().toFile()
        while (existing != null && !existing.exists()) existing = existing.parentFile
        return try {
            existing?.let { StatFs(it.path) }
        } catch (_: IllegalArgumentException) {
            null // E.g. the volume was removed.
        }
    }
}
