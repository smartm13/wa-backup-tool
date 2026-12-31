package io.github.smartm13.wabackup.app.ui

import io.github.smartm13.wabackup.engine.api.JobStatus
import io.github.smartm13.wabackup.engine.api.JobType
import io.github.smartm13.wabackup.engine.api.OrchestratorPhase
import io.github.smartm13.wabackup.engine.api.PauseReason
import io.github.smartm13.wabackup.format.formatBytes
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

private val BYTE_UNITS = listOf("B", "KiB", "MiB", "GiB", "TiB")

/** `12.4 / 25.0 GiB`: both numbers in the unit of [total]. */
fun formatBytePair(done: Long, total: Long): String {
    var unit = 0
    var divisor = 1.0
    while (total / divisor >= 1024 && unit < BYTE_UNITS.lastIndex) {
        divisor *= 1024
        unit++
    }
    return if (unit == 0) {
        "$done / $total B"
    } else {
        String.format(Locale.getDefault(), "%.1f / %.1f %s", done / divisor, total / divisor, BYTE_UNITS[unit])
    }
}

/** `null` when nothing is moving. */
fun formatSpeed(bytesPerSecond: Double): String? =
    if (bytesPerSecond >= 1) "${formatBytes(bytesPerSecond.toLong())}/s" else null

fun formatEta(seconds: Long): String {
    val hours = seconds / 3600
    val minutes = seconds % 3600 / 60
    return when {
        hours > 0 -> String.format(Locale.ROOT, "%dh %02dm", hours, minutes)
        minutes > 0 -> String.format(Locale.ROOT, "%dm %02ds", minutes, seconds % 60)
        else -> "${seconds}s"
    }
}

fun formatCount(value: Int): String = String.format(Locale.getDefault(), "%,d", value)

fun files(count: Int): String = "${formatCount(count)} ${if (count == 1) "file" else "files"}"

/** Local date and time for a manifest timestamp; `null` if it is empty or malformed. */
fun formatTimestamp(iso: String): String? = parseTimestamp(iso)?.let(::formatInstant)

fun formatMtimeNs(mtimeNs: Long): String =
    formatInstant(Instant.ofEpochSecond(Math.floorDiv(mtimeNs, 1_000_000_000L)))

/** `3 hours ago`, or `null` for a bad timestamp. */
fun formatAge(iso: String, now: Instant = Instant.now()): String? {
    val age = Duration.between(parseTimestamp(iso) ?: return null, now)
    fun ago(count: Long, unit: String) = "$count $unit${if (count == 1L) "" else "s"} ago"
    return when {
        age.toMinutes() < 1 -> "just now"
        age.toHours() < 1 -> ago(age.toMinutes(), "minute")
        age.toHours() < 48 -> ago(age.toHours(), "hour")
        else -> ago(age.toDays(), "day")
    }
}

fun parseTimestamp(iso: String): Instant? = try {
    if (iso.isEmpty()) null else OffsetDateTime.parse(iso).toInstant()
} catch (_: DateTimeException) {
    try {
        LocalDateTime.parse(iso).toInstant(ZoneOffset.UTC)
    } catch (_: DateTimeException) {
        null
    }
}

private fun formatInstant(instant: Instant): String =
    DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
        .withZone(ZoneId.systemDefault())
        .format(instant)

val OrchestratorPhase.label: String
    get() = when (this) {
        OrchestratorPhase.IDLE -> "Idle"
        OrchestratorPhase.PLANNING -> "Planning"
        OrchestratorPhase.PIPELINE -> "Transferring"
        OrchestratorPhase.PACKING -> "Packing"
        OrchestratorPhase.UPLOADING -> "Uploading"
        OrchestratorPhase.DOWNLOADING -> "Downloading"
        OrchestratorPhase.EXTRACTING -> "Extracting"
        OrchestratorPhase.VERIFYING -> "Verifying"
        OrchestratorPhase.FINALIZING -> "Finalizing"
        OrchestratorPhase.PAUSED -> "Paused"
        OrchestratorPhase.COMPLETED -> "Complete"
        OrchestratorPhase.FAILED -> "Failed"
    }

val JobStatus.label: String
    get() = when (this) {
        JobStatus.PLANNING -> "Not started"
        JobStatus.QUEUED -> "Queued"
        JobStatus.RUNNING -> "Running"
        JobStatus.VERIFYING -> "Verifying"
        JobStatus.PAUSED -> "Paused"
        JobStatus.COMPLETED -> "Complete"
        JobStatus.FAILED -> "Failed"
    }

val JobType.label: String
    get() = when (this) {
        JobType.UPLOAD -> "Backup"
        JobType.DOWNLOAD -> "Restore"
    }

/** A full sentence. */
val PauseReason.label: String
    get() = when (this) {
        PauseReason.USER -> "You paused this transfer."
        PauseReason.FGS_TIMEOUT -> "Android limits background transfers to 6 hours a day."
        PauseReason.NETWORK -> "The network connection was lost."
        PauseReason.AUTH -> "Google Drive needs you to sign in again."
    }

fun providerLabel(providerType: String): String = when (providerType) {
    "local" -> "Local storage"
    "gdrive" -> "Google Drive"
    else -> providerType
}

fun variantLabel(variant: String): String = when {
    "w4b" in variant -> "WhatsApp Business"
    "legacy" in variant -> "WhatsApp (legacy folder)"
    else -> "WhatsApp"
}
