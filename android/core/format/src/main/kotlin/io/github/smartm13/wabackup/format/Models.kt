@file:OptIn(ExperimentalSerializationApi::class)

package io.github.smartm13.wabackup.format

import java.math.BigDecimal
import kotlin.math.abs
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonUnquotedLiteral

/** Version written to `manifest.json` / `status.json`. */
const val FORMAT_VERSION: Int = 1

/** 200 MiB: `DEFAULT_SHARD_BYTES` in the Python CLI. */
const val DEFAULT_SHARD_BYTES: Long = 200L * 1024 * 1024

const val DEFAULT_WHATSAPP_VARIANT: String = "com.whatsapp"

/** Matches Python `json.dumps(obj, indent=2, ensure_ascii=False)` byte-for-byte for our models. */
val FormatJson: Json = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = true
    prettyPrint = true
    prettyPrintIndent = "  "
}

/** Matches Python `json.dumps(obj, separators=(",", ":"), ensure_ascii=False)`. */
val CompactJson: Json = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = true
    prettyPrint = false
}

// Property order below is the JSON key order and mirrors the CLI's to_dict() methods.

@Serializable
data class MsgstoreInfo(
    @SerialName("rel_path") val relPath: String,
    @SerialName("size") val size: Long,
    @SerialName("mtime_iso") val mtimeIso: String,
    @Serializable(with = PythonFloatSerializer::class)
    @SerialName("mtime_epoch") val mtimeEpoch: Double = 0.0,
)

@Serializable
data class FileEntry(
    /** POSIX forward-slash path relative to the WhatsApp root. */
    @SerialName("rel_path") val relPath: String,
    @SerialName("size") val size: Long,
    @SerialName("mtime_ns") val mtimeNs: Long,
    @SerialName("shard_index") val shardIndex: Int = -1,
    @SerialName("sha256") val sha256: String = "",
)

@Serializable
data class ShardInfo(
    @SerialName("index") val index: Int,
    @SerialName("filename") val filename: String,
    @SerialName("file_count") val fileCount: Int,
    @SerialName("raw_bytes") val rawBytes: Long,
    @SerialName("tar_bytes") val tarBytes: Long = 0,
    @SerialName("sha256") val sha256: String = "",
    @SerialName("md5") val md5: String = "",
)

/** `manifest.json` */
@Serializable
data class Manifest(
    @SerialName("format_version") val formatVersion: Int = FORMAT_VERSION,
    @SerialName("backup_id") val backupId: String = "",
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("source_device") val sourceDevice: String = "",
    @SerialName("source_path") val sourcePath: String = "",
    @SerialName("whatsapp_variant") val whatsappVariant: String = DEFAULT_WHATSAPP_VARIANT,
    @SerialName("latest_msgstore") val latestMsgstore: MsgstoreInfo? = null,
    @SerialName("target_shard_bytes") val targetShardBytes: Long = DEFAULT_SHARD_BYTES,
    @SerialName("total_files") val totalFiles: Int = 0,
    @SerialName("total_dirs") val totalDirs: Int = 0,
    @SerialName("total_bytes") val totalBytes: Long = 0,
    @SerialName("empty_dirs") val emptyDirs: List<String> = emptyList(),
    @SerialName("shards") val shards: List<ShardInfo> = emptyList(),
    @SerialName("files") val files: List<FileEntry> = emptyList(),
)

/** `status.json`: the atomic completion marker, always written last. */
@Serializable
data class BackupStatus(
    @SerialName("format_version") val formatVersion: Int = FORMAT_VERSION,
    @SerialName("backup_id") val backupId: String = "",
    @SerialName("state") val state: String = BackupState.IN_PROGRESS,
    @SerialName("completed_at") val completedAt: String = "",
    @SerialName("source_device") val sourceDevice: String = "",
    @SerialName("whatsapp_variant") val whatsappVariant: String = DEFAULT_WHATSAPP_VARIANT,
    @SerialName("total_files") val totalFiles: Int = 0,
    @SerialName("total_bytes") val totalBytes: Long = 0,
    @SerialName("shard_count") val shardCount: Int = 0,
    @SerialName("manifest_sha256") val manifestSha256: String = "",
    @SerialName("latest_msgstore_mtime") val latestMsgstoreMtime: String = "",
)

/** Wire values of `status.json` `state` and [BackupSummary.state]. */
object BackupState {
    const val COMPLETE: String = "COMPLETE"
    const val IN_PROGRESS: String = "IN_PROGRESS"
    const val CORRUPT: String = "CORRUPT"
}

@Serializable
data class BackupSummary(
    @SerialName("backup_id") val backupId: String,
    /** Full provider path to the backup folder. */
    @SerialName("remote_folder") val remoteFolder: String,
    /** One of [BackupState]. */
    @SerialName("state") val state: String,
    @SerialName("source_device") val sourceDevice: String = "",
    @SerialName("whatsapp_variant") val whatsappVariant: String = DEFAULT_WHATSAPP_VARIANT,
    @SerialName("completed_at") val completedAt: String = "",
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("total_files") val totalFiles: Int = 0,
    @SerialName("total_bytes") val totalBytes: Long = 0,
    @SerialName("shard_count") val shardCount: Int = 0,
    @SerialName("largest_shard_bytes") val largestShardBytes: Long = 0,
    @SerialName("latest_msgstore_mtime") val latestMsgstoreMtime: String = "",
    @SerialName("manifest_sha256") val manifestSha256: String = "",
)

@Serializable
data class SpaceCheck(
    @SerialName("target_path") val targetPath: String,
    @SerialName("required_bytes") val requiredBytes: Long,
    @SerialName("available_bytes") val availableBytes: Long?,
    @SerialName("total_bytes") val totalBytes: Long?,
    @SerialName("sufficient") val sufficient: Boolean,
    @SerialName("note") val note: String = "",
)

/** Per top-level folder totals (`FolderBreakdown` in the CLI). */
@Serializable
data class DirBreakdown(
    @SerialName("name") val name: String,
    @SerialName("file_count") val fileCount: Int,
    @SerialName("total_bytes") val totalBytes: Long,
)

@Serializable
data class ScanResult(
    @SerialName("source_path") val sourcePath: String,
    @SerialName("variant") val variant: String,
    @SerialName("files") val files: List<FileEntry>,
    @SerialName("empty_dirs") val emptyDirs: List<String>,
    @SerialName("total_dirs") val totalDirs: Int,
    @SerialName("total_bytes") val totalBytes: Long,
    @SerialName("estimated_tar_bytes") val estimatedTarBytes: Long,
    @SerialName("breakdown") val breakdown: List<DirBreakdown>,
    @SerialName("latest_msgstore") val latestMsgstore: MsgstoreInfo?,
    @SerialName("errors") val errors: List<String> = emptyList(),
    @SerialName("largest_file_bytes") val largestFileBytes: Long = 0,
) {
    val totalFiles: Int get() = files.size
    val hasErrors: Boolean get() = errors.isNotEmpty()
}

/** The CLI's `config.json`. Exactly these five keys; anything Android-only goes in [AndroidPrefs]. */
@Serializable
data class ToolSettings(
    @SerialName("default_provider") val defaultProvider: String = "",
    @SerialName("default_rclone_remote") val defaultRcloneRemote: String = "",
    @SerialName("default_master_dir") val defaultMasterDir: String = "",
    @SerialName("default_shard_mib") val defaultShardMib: Int = 256,
    @SerialName("max_parallel_jobs") val maxParallelJobs: Int = 1,
)

/** Android-only preferences. Never exported in a config bundle. */
@Serializable
data class AndroidPrefs(
    val checklistState: Map<String, Boolean> = emptyMap(),
    val keepScreenOn: Boolean = false,
    val lastExternalStatePath: String = "",
)

/** Writes doubles the way Python's `repr(float)` does (`1798684512.0`, not `1.798684512E9`). */
internal object PythonFloatSerializer : KSerializer<Double> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("io.github.smartm13.wabackup.format.PythonFloat", PrimitiveKind.DOUBLE)

    override fun deserialize(decoder: Decoder): Double = decoder.decodeDouble()

    override fun serialize(encoder: Encoder, value: Double) {
        val magnitude = abs(value)
        val plainNotation = magnitude >= 1e-4 && magnitude < 1e16
        if (encoder is JsonEncoder && plainNotation) {
            val plain = BigDecimal(value.toString()).toPlainString()
            encoder.encodeJsonElement(JsonUnquotedLiteral(if ('.' in plain) plain else "$plain.0"))
        } else {
            encoder.encodeDouble(value)
        }
    }
}
