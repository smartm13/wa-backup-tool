package io.github.smartm13.wabackup.engine.local

import io.github.smartm13.wabackup.engine.api.BackupCatalogEntry
import io.github.smartm13.wabackup.engine.api.PlatformInfo
import io.github.smartm13.wabackup.engine.api.ShardIssue
import io.github.smartm13.wabackup.engine.api.ShardIssueKind
import io.github.smartm13.wabackup.engine.api.StorageErrorKind
import io.github.smartm13.wabackup.engine.api.StorageProvider
import io.github.smartm13.wabackup.engine.api.StorageProviderException
import io.github.smartm13.wabackup.engine.api.TransferSink
import io.github.smartm13.wabackup.engine.io.IO_BUFFER_BYTES
import io.github.smartm13.wabackup.engine.io.deleteQuietly
import io.github.smartm13.wabackup.engine.io.ensureDirectory
import io.github.smartm13.wabackup.engine.io.moveReplacing
import io.github.smartm13.wabackup.engine.io.sha256OfFile
import io.github.smartm13.wabackup.engine.io.toHexString
import io.github.smartm13.wabackup.engine.io.writeFileAtomically
import io.github.smartm13.wabackup.format.BackupState
import io.github.smartm13.wabackup.format.BackupSummary
import io.github.smartm13.wabackup.format.CompactJson
import io.github.smartm13.wabackup.format.DEFAULT_WHATSAPP_VARIANT
import io.github.smartm13.wabackup.format.MsgstoreInfo
import io.github.smartm13.wabackup.format.ShardInfo
import io.github.smartm13.wabackup.format.SpaceCheck
import io.github.smartm13.wabackup.format.Utf8PathComparator
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import kotlin.io.path.readBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

/** Internal storage, microSD, USB OTG and other mounted drives; the CLI's `providers/local.py`. */
class LocalStorageProvider(
    private val platform: PlatformInfo,
    private val rootHint: String = "",
) : StorageProvider {
    override val providerType: String = PROVIDER_TYPE

    override val displayName: String = "Local File System (Internal / SD / USB OTG)"

    override fun configJson(): String = CompactJson.encodeToString(Config.serializer(), Config(rootHint))

    override fun join(base: String, vararg parts: String): String = Paths.get(base, *parts).toString()

    override fun directLocalPath(remotePath: String): Path = Paths.get(remotePath)

    override suspend fun ensureDir(remoteDir: String) = io("Cannot create folder $remoteDir") {
        ensureDirectory(Paths.get(remoteDir))
    }

    override suspend fun listDirs(remoteDir: String): List<String> = io("Cannot list $remoteDir") {
        val dir = Paths.get(remoteDir)
        if (!Files.isDirectory(dir)) return@io emptyList()
        Files.newDirectoryStream(dir).use { stream ->
            stream.filter { Files.isDirectory(it) }.map { it.fileName.toString() }.sortedWith(Utf8PathComparator)
        }
    }

    override suspend fun exists(remotePath: String): Boolean = io("Cannot access $remotePath") {
        Files.exists(Paths.get(remotePath))
    }

    override suspend fun uploadFile(
        localPath: Path,
        remotePath: String,
        expectedMd5: String,
        resumeKey: String,
        sink: TransferSink,
    ) = io("Cannot copy to $remotePath") {
        copyVerified(localPath, Paths.get(remotePath), expectedMd5, sink)
    }

    override suspend fun downloadFile(remotePath: String, localPath: Path, sink: TransferSink) =
        io("Cannot copy from $remotePath") {
            copyVerified(Paths.get(remotePath), localPath, "", sink)
        }

    override suspend fun writeBytes(remotePath: String, data: ByteArray) = io("Cannot write $remotePath") {
        writeFileAtomically(Paths.get(remotePath), data, tmpSuffix = PART_SUFFIX)
    }

    override suspend fun readBytes(remotePath: String): ByteArray? = io("Cannot read $remotePath") {
        val path = Paths.get(remotePath)
        if (Files.isRegularFile(path)) path.readBytes() else null
    }

    override suspend fun checkSpace(remoteDir: String, requiredBytes: Long): SpaceCheck =
        io("Cannot inspect disk space at $remoteDir") {
            val path = Paths.get(remoteDir)
            val available = platform.availableBytes(path)
            SpaceCheck(
                targetPath = remoteDir,
                requiredBytes = requiredBytes,
                availableBytes = available,
                totalBytes = platform.totalBytes(path),
                sufficient = available != null && available >= requiredBytes,
                note = when {
                    available == null -> "Could not inspect disk space at $remoteDir"
                    available < requiredBytes -> "Short by ${requiredBytes - available} bytes on the filesystem of $remoteDir"
                    else -> ""
                },
            )
        }

    /** Checks existence, size and, because the files are local, the SHA-256 of every shard. */
    override suspend fun verifyRemoteShards(shardsDir: String, shards: List<ShardInfo>): List<ShardIssue> =
        io("Cannot verify shards in $shardsDir") {
            val base = Paths.get(shardsDir)
            shards.mapNotNull { shard ->
                ensureActive()
                checkShard(base.resolve(shard.filename), shard) { ensureActive() }
            }
        }

    private fun checkShard(path: Path, shard: ShardInfo, checkpoint: () -> Unit): ShardIssue? {
        fun issue(kind: ShardIssueKind, detail: String) = ShardIssue(shard.index, shard.filename, kind, detail)

        if (!Files.isRegularFile(path)) {
            return issue(ShardIssueKind.MISSING, "Missing shard on destination: ${shard.filename}")
        }
        val size = Files.size(path)
        if (shard.tarBytes != 0L && size != shard.tarBytes) {
            return issue(
                ShardIssueKind.SIZE_MISMATCH,
                "Shard size mismatch for ${shard.filename}: expected ${shard.tarBytes}, got $size",
            )
        }
        if (shard.sha256.isNotEmpty()) {
            val actual = sha256OfFile(path) { checkpoint() }
            if (!actual.equals(shard.sha256, ignoreCase = true)) {
                // ShardIssueKind has one kind for every digest mismatch.
                return issue(
                    ShardIssueKind.MD5_MISMATCH,
                    "Shard SHA-256 mismatch for ${shard.filename}: expected ${shard.sha256}, got $actual",
                )
            }
        }
        return null
    }

    override suspend fun listBackups(masterDir: String): List<BackupCatalogEntry> =
        listDirs(masterDir).asReversed().mapNotNull { name ->
            val folder = join(masterDir, name)
            summarizeBackup(
                folderName = name,
                folder = folder,
                statusJson = readBytes(join(folder, "status.json")),
                manifestJson = readBytes(join(folder, "manifest.json")),
            )?.let { BackupCatalogEntry(it) }
        }

    private fun CoroutineScope.copyVerified(source: Path, target: Path, expectedMd5: String, sink: TransferSink) {
        val src = source.toAbsolutePath().normalize()
        val dst = target.toAbsolutePath().normalize()
        if (src == dst) return
        dst.parent?.let(::ensureDirectory)
        val part = dst.resolveSibling("${dst.fileName}$PART_SUFFIX")
        try {
            val md5 = MessageDigest.getInstance("MD5")
            val buffer = ByteArray(IO_BUFFER_BYTES)
            Files.newInputStream(src).use { input ->
                FileOutputStream(part.toFile()).use { out ->
                    while (true) {
                        ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        md5.update(buffer, 0, read)
                        sink.onBytes(read.toLong())
                    }
                    out.fd.sync()
                }
            }
            val actual = md5.digest().toHexString()
            if (expectedMd5.isNotEmpty() && !actual.equals(expectedMd5, ignoreCase = true)) {
                throw StorageProviderException(
                    StorageErrorKind.INTEGRITY, "MD5 mismatch for ${dst.fileName}: expected $expectedMd5, got $actual",
                )
            }
            moveReplacing(part, dst)
        } catch (t: Throwable) {
            deleteQuietly(part)
            throw t
        }
    }

    private suspend fun <T> io(failure: String, block: suspend CoroutineScope.() -> T): T = withContext(Dispatchers.IO) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: StorageProviderException) {
            throw e
        } catch (e: IOException) {
            throw StorageProviderException(kindOf(e), "$failure: ${e.message}", e)
        } catch (e: DirectoryIteratorException) {
            throw StorageProviderException(kindOf(e.cause!!), "$failure: ${e.cause?.message}", e)
        } catch (e: SecurityException) {
            throw StorageProviderException(StorageErrorKind.OTHER, "$failure: ${e.message}", e)
        } catch (e: InvalidPathException) {
            throw StorageProviderException(StorageErrorKind.OTHER, "$failure: ${e.message}", e)
        }
    }

    private fun kindOf(e: IOException): StorageErrorKind = when {
        e is NoSuchFileException || e is FileNotFoundException -> StorageErrorKind.NOT_FOUND
        NO_SPACE_MESSAGES.any { e.message.orEmpty().contains(it, ignoreCase = true) } -> StorageErrorKind.QUOTA_EXCEEDED
        else -> StorageErrorKind.OTHER
    }

    @Serializable
    private data class Config(@SerialName("root_hint") val rootHint: String = "")

    companion object {
        const val PROVIDER_TYPE: String = "local"

        private const val PART_SUFFIX = ".part"
        private val NO_SPACE_MESSAGES = listOf("No space left", "ENOSPC", "not enough space")

        /** Recreates the provider of a stored job from [configJson]. */
        fun fromConfigJson(configJson: String, platform: PlatformInfo): LocalStorageProvider {
            val config = try {
                CompactJson.decodeFromString(Config.serializer(), configJson)
            } catch (_: SerializationException) {
                Config()
            }
            return LocalStorageProvider(platform, config.rootHint)
        }
    }
}

// Every field is optional because the CLI reads these documents with dict.get(). The file list of a
// manifest is skipped while parsing instead of being materialised for each listed backup.

@Serializable
private data class StatusHeader(
    @SerialName("backup_id") val backupId: String? = null,
    @SerialName("state") val state: String? = null,
    @SerialName("completed_at") val completedAt: String? = null,
    @SerialName("source_device") val sourceDevice: String? = null,
    @SerialName("whatsapp_variant") val whatsappVariant: String? = null,
    @SerialName("total_files") val totalFiles: Int = 0,
    @SerialName("total_bytes") val totalBytes: Long = 0,
    @SerialName("shard_count") val shardCount: Int? = null,
    @SerialName("manifest_sha256") val manifestSha256: String? = null,
    @SerialName("latest_msgstore_mtime") val latestMsgstoreMtime: String? = null,
)

@Serializable
private data class ManifestHeader(
    @SerialName("backup_id") val backupId: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("source_device") val sourceDevice: String? = null,
    @SerialName("whatsapp_variant") val whatsappVariant: String? = null,
    @SerialName("latest_msgstore") val latestMsgstore: MsgstoreInfo? = null,
    @SerialName("total_files") val totalFiles: Int = 0,
    @SerialName("total_bytes") val totalBytes: Long = 0,
    @SerialName("shards") val shards: List<ShardInfo> = emptyList(),
)

/**
 * Classifies one backup folder as described at [StorageProvider.listBackups], or returns `null` if
 * it is not a backup. Unlike the CLI, an unparsable document affects only its own folder: a broken
 * `status.json` counts as IN_PROGRESS, and a broken manifest next to a COMPLETE status as CORRUPT.
 */
fun summarizeBackup(folderName: String, folder: String, statusJson: ByteArray?, manifestJson: ByteArray?): BackupSummary? {
    if (statusJson == null && manifestJson == null) return null
    val status = statusJson?.let { parseOrNull(StatusHeader.serializer(), it) }
    val manifest = manifestJson?.let { parseOrNull(ManifestHeader.serializer(), it) }
    val variant = status?.whatsappVariant?.ifEmpty { null }
        ?: manifest?.whatsappVariant?.ifEmpty { null }
        ?: DEFAULT_WHATSAPP_VARIANT
    val largestShard = manifest?.shards?.maxOfOrNull { if (it.tarBytes != 0L) it.tarBytes else it.rawBytes } ?: 0

    if (status?.state == BackupState.COMPLETE) {
        val consistent = manifestJson == null ||
            (manifest != null && manifest.backupId == status.backupId && manifest.shards.size == status.shardCount)
        return BackupSummary(
            backupId = status.backupId ?: folderName,
            remoteFolder = folder,
            state = if (consistent) BackupState.COMPLETE else BackupState.CORRUPT,
            sourceDevice = status.sourceDevice.orEmpty(),
            whatsappVariant = variant,
            completedAt = status.completedAt.orEmpty(),
            createdAt = manifest?.createdAt.orEmpty(),
            totalFiles = status.totalFiles,
            totalBytes = status.totalBytes,
            shardCount = status.shardCount ?: 0,
            largestShardBytes = largestShard,
            latestMsgstoreMtime = status.latestMsgstoreMtime.orEmpty(),
            manifestSha256 = status.manifestSha256.orEmpty(),
        )
    }
    return BackupSummary(
        backupId = manifest?.backupId ?: folderName,
        remoteFolder = folder,
        state = BackupState.IN_PROGRESS,
        sourceDevice = manifest?.sourceDevice.orEmpty(),
        whatsappVariant = variant,
        createdAt = manifest?.createdAt.orEmpty(),
        totalFiles = manifest?.totalFiles ?: 0,
        totalBytes = manifest?.totalBytes ?: 0,
        shardCount = manifest?.shards?.size ?: 0,
        largestShardBytes = largestShard,
        latestMsgstoreMtime = manifest?.latestMsgstore?.mtimeIso.orEmpty(),
    )
}

private fun <T> parseOrNull(serializer: kotlinx.serialization.KSerializer<T>, json: ByteArray): T? = try {
    CompactJson.decodeFromString(serializer, String(json, Charsets.UTF_8))
} catch (_: SerializationException) {
    null
}
