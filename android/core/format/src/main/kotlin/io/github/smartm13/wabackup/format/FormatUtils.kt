package io.github.smartm13.wabackup.format

import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/** 1 MiB streaming buffer, same as `COPY_CHUNK_SIZE` in the CLI. */
internal const val COPY_BUFFER_BYTES: Int = 1024 * 1024

private val UTC_ISO: DateTimeFormatter =
    DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss'+00:00'", Locale.ROOT).withZone(ZoneOffset.UTC)

private val BACKUP_STAMP: DateTimeFormatter =
    DateTimeFormatter.ofPattern("uuuuMMdd_HHmmss", Locale.ROOT)

private val NON_ALPHANUMERIC = Regex("[^A-Za-z0-9]+")
private val BYTE_UNITS = listOf("B", "KiB", "MiB", "GiB", "TiB")
private const val HEX_DIGITS = "0123456789abcdef"

/** Second-precision UTC timestamp, e.g. `2026-12-31T20:15:00+00:00`. */
fun utcNowIso(now: Instant = Instant.now()): String = UTC_ISO.format(now)

/** Human-readable binary size (`24.12 GiB`), including Python's half-even rounding. */
fun formatBytes(numBytes: Long): String {
    var value = numBytes.toDouble()
    var unit = 0
    while (abs(value) >= 1024.0 && unit < BYTE_UNITS.lastIndex) {
        value /= 1024.0
        unit++
    }
    if (unit == 0) return "$numBytes B"
    return "${BigDecimal(value).setScale(2, RoundingMode.HALF_EVEN).toPlainString()} ${BYTE_UNITS[unit]}"
}

/** ASCII letters and digits only, at most 24 characters, never empty. */
fun slugifyDevice(name: String): String =
    NON_ALPHANUMERIC.replace(name, "").take(24).ifEmpty { "Device" }

/** `WA_<YYYYMMDD>_<HHMMSS>_<device_slug>[_<label>]`, stamped in local time like the CLI. */
fun generateBackupId(
    deviceName: String,
    label: String = "",
    now: LocalDateTime = LocalDateTime.now(),
): String {
    val base = "WA_${BACKUP_STAMP.format(now)}_${slugifyDevice(deviceName)}"
    return if (label.isBlank()) base else "${base}_${slugifyDevice(label)}"
}

fun sha256Hex(data: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(data).toHex()

fun md5Hex(data: ByteArray): String = MessageDigest.getInstance("MD5").digest(data).toHex()

data class FileHashes(val sha256: String, val md5: String, val sizeBytes: Long)

/** Streams the file through SHA-256 and MD5 in one pass with a fixed 1 MiB buffer. */
fun computeFileHashes(path: Path): FileHashes {
    val sha256 = MessageDigest.getInstance("SHA-256")
    val md5 = MessageDigest.getInstance("MD5")
    val buffer = ByteArray(COPY_BUFFER_BYTES)
    var total = 0L
    Files.newInputStream(path).use { input ->
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            sha256.update(buffer, 0, read)
            md5.update(buffer, 0, read)
            total += read
        }
    }
    return FileHashes(sha256.digest().toHex(), md5.digest().toHex(), total)
}

internal fun ByteArray.toHex(): String {
    val out = StringBuilder(size * 2)
    for (byte in this) {
        val v = byte.toInt() and 0xFF
        out.append(HEX_DIGITS[v ushr 4]).append(HEX_DIGITS[v and 0x0F])
    }
    return out.toString()
}
