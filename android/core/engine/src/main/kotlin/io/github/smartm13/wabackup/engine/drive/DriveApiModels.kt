package io.github.smartm13.wabackup.engine.drive

import io.github.smartm13.wabackup.format.MsgstoreInfo
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal const val FOLDER_MIME_TYPE: String = "application/vnd.google-apps.folder"

internal val DriveJson: Json = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    explicitNulls = false
}

/** Drive sends 64-bit numbers as JSON strings; the decoder accepts both forms. */
@Serializable
data class DriveFile(
    val id: String = "",
    val name: String = "",
    val mimeType: String = "",
    /** `null` for folders and Google Docs. */
    val size: Long? = null,
    val md5Checksum: String? = null,
    val createdTime: String? = null,
) {
    val isFolder: Boolean get() = mimeType == FOLDER_MIME_TYPE
}

@Serializable
data class DriveFileList(
    val nextPageToken: String? = null,
    val files: List<DriveFile> = emptyList(),
)

/** Body of create requests. */
@Serializable
internal data class DriveFileMetadata(
    val name: String,
    val parents: List<String>,
    val mimeType: String? = null,
)

@Serializable
data class DriveAbout(val storageQuota: DriveStorageQuota = DriveStorageQuota())

@Serializable
data class DriveStorageQuota(
    /** `null` when the account has unlimited storage. */
    val limit: Long? = null,
    /** Across Drive, Gmail and Photos, which share the limit. */
    val usage: Long = 0,
)

@Serializable
data class DriveErrorEnvelope(val error: DriveError = DriveError())

@Serializable
data class DriveError(
    val code: Int = 0,
    val message: String = "",
    val errors: List<DriveErrorDetail> = emptyList(),
)

@Serializable
data class DriveErrorDetail(val reason: String = "", val message: String = "")

/** `manifest.json` without its file list, which can have tens of thousands of entries. */
@Serializable
internal data class ManifestHeader(
    @SerialName("backup_id") val backupId: String = "",
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("source_device") val sourceDevice: String = "",
    @SerialName("whatsapp_variant") val whatsappVariant: String = "",
    @SerialName("latest_msgstore") val latestMsgstore: MsgstoreInfo? = null,
    @SerialName("total_files") val totalFiles: Int = 0,
    @SerialName("total_bytes") val totalBytes: Long = 0,
    @SerialName("shards") val shards: List<ShardSize> = emptyList(),
) {
    @Serializable
    data class ShardSize(
        @SerialName("raw_bytes") val rawBytes: Long = 0,
        @SerialName("tar_bytes") val tarBytes: Long = 0,
    )
}
