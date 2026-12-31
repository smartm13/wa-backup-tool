package io.github.smartm13.wabackup.engine.orchestrator

import io.github.smartm13.wabackup.format.DEFAULT_SHARD_BYTES
import io.github.smartm13.wabackup.format.DEFAULT_WHATSAPP_VARIANT
import io.github.smartm13.wabackup.format.FileEntry
import io.github.smartm13.wabackup.format.MsgstoreInfo
import io.github.smartm13.wabackup.format.ShardInfo
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** `extra_json` of UPLOAD jobs, with the CLI's keys. */
@Serializable
internal data class BackupExtra(
    @SerialName("variant") val variant: String = DEFAULT_WHATSAPP_VARIANT,
    @SerialName("total_dirs") val totalDirs: Int = 0,
    @SerialName("empty_dirs") val emptyDirs: List<String> = emptyList(),
    @SerialName("latest_msgstore") val latestMsgstore: MsgstoreInfo? = null,
    @SerialName("target_shard_bytes") val targetShardBytes: Long = DEFAULT_SHARD_BYTES,
)

/** `extra_json` of DOWNLOAD jobs, with the CLI's keys. */
@Serializable
internal data class RestoreExtra(
    @SerialName("empty_dirs") val emptyDirs: List<String> = emptyList(),
    @SerialName("use_staging_adb") val useStagingAdb: Boolean = false,
    @SerialName("final_whatsapp_dest") val finalWhatsappDest: String = "",
    @SerialName("latest_msgstore") val latestMsgstore: MsgstoreInfo? = null,
    @SerialName("adb_script_path") val adbScriptPath: String = "",
    @SerialName("merge_strategy") val mergeStrategy: String = "",
    @SerialName("skip_rel_paths") val skipRelPaths: List<String> = emptyList(),
)

/** `<shard>.tar.json`, written next to a packed TAR once that TAR is complete. */
@Serializable
internal data class PackedShard(
    @SerialName("shard") val shard: ShardInfo,
    @SerialName("files") val files: List<FileEntry>,
)
