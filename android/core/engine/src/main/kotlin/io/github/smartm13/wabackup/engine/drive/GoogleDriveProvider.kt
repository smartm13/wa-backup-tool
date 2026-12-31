package io.github.smartm13.wabackup.engine.drive

import io.github.smartm13.wabackup.engine.api.BackupCatalogEntry
import io.github.smartm13.wabackup.engine.api.ShardIssue
import io.github.smartm13.wabackup.engine.api.ShardIssueKind
import io.github.smartm13.wabackup.engine.api.StorageErrorKind
import io.github.smartm13.wabackup.engine.api.StorageProvider
import io.github.smartm13.wabackup.engine.api.StorageProviderException
import io.github.smartm13.wabackup.engine.api.TransferSink
import io.github.smartm13.wabackup.engine.api.UploadSessionStore
import io.github.smartm13.wabackup.engine.drive.DriveApiClient.Companion.ANY_TYPE
import io.github.smartm13.wabackup.engine.drive.DriveApiClient.Companion.ONLY_FILES
import io.github.smartm13.wabackup.engine.drive.DriveApiClient.Companion.ONLY_FOLDERS
import io.github.smartm13.wabackup.engine.oauth.TokenManager
import io.github.smartm13.wabackup.format.BackupState
import io.github.smartm13.wabackup.format.BackupStatus
import io.github.smartm13.wabackup.format.BackupSummary
import io.github.smartm13.wabackup.format.CompactJson
import io.github.smartm13.wabackup.format.DEFAULT_WHATSAPP_VARIANT
import io.github.smartm13.wabackup.format.ShardInfo
import io.github.smartm13.wabackup.format.SpaceCheck
import io.github.smartm13.wabackup.format.computeFileHashes
import io.github.smartm13.wabackup.format.md5Hex
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** Exactly the `provider_config_json` of the CLI's rclone provider, so either tool can resume a job. */
@Serializable
data class DriveProviderConfig(
    @SerialName("remote_name") val remoteName: String,
    @SerialName("chunk_size") val chunkSize: String = "64M",
    /** rclone's whole-transfer retries. Kept for the CLI and not used here. */
    @SerialName("retries") val retries: Int = 5,
    /** Consecutive failed requests tolerated by a transfer. */
    @SerialName("low_level_retries") val lowLevelRetries: Int = 10,
) {
    /** [chunkSize] in bytes, rounded down to what Drive accepts. */
    internal fun chunkBytes(): Long {
        val match = CHUNK_SIZE.matchEntire(chunkSize.trim()) ?: return DEFAULT_CHUNK_BYTES
        val number = match.groupValues[1].toLongOrNull() ?: return DEFAULT_CHUNK_BYTES
        val shift = when (match.groupValues[2].uppercase()) {
            "B" -> 0
            "M" -> 20
            "G" -> 30
            else -> 10 // rclone reads a bare number as KiB.
        }
        val bytes = number.coerceAtMost(MAX_CHUNK_BYTES) shl shift
        return bytes.coerceIn(CHUNK_ALIGNMENT, MAX_CHUNK_BYTES) / CHUNK_ALIGNMENT * CHUNK_ALIGNMENT
    }

    internal companion object {
        const val CHUNK_ALIGNMENT: Long = 256L * 1024
        const val DEFAULT_CHUNK_BYTES: Long = 64L shl 20
        const val MAX_CHUNK_BYTES: Long = 1L shl 30
        private val CHUNK_SIZE = Regex("(\\d+)([BKMGbkmg]?)(?:i?[Bb]?)")
    }
}

/**
 * Google Drive through its REST API. Works on the same folders as the CLI's rclone provider: paths
 * are slash-separated and relative to the remote's root.
 *
 * [TransferSink.onBytes] counts only bytes moved by the current call. A file that is already on
 * Drive, or the part of it sent before a restart, is not reported.
 *
 * @param chunkSizeBytes upload chunk size; a multiple of 256 KiB, as Drive requires.
 * @param listingRetryDelayMs pause before shards that look missing or wrong are checked again, since
 *   Drive listings can lag behind uploads.
 */
class GoogleDriveProvider(
    config: DriveProviderConfig,
    tokenManager: TokenManager,
    private val sessionStore: UploadSessionStore,
    apiBaseUrl: String = "https://www.googleapis.com/drive/v3",
    uploadBaseUrl: String = "https://www.googleapis.com/upload/drive/v3",
    private val chunkSizeBytes: Long = config.chunkBytes(),
    private val retryPolicy: RetryPolicy = RetryPolicy(maxRetries = config.lowLevelRetries),
    private val listingRetryDelayMs: Long = 3_000,
) : StorageProvider {
    private val config = config.copy(remoteName = config.remoteName.trimEnd(':'))
    private val remoteName = this.config.remoteName
    private val api = DriveApiClient(remoteName, tokenManager, apiBaseUrl, uploadBaseUrl, retryPolicy)
    private val resolver = DrivePathResolver(remoteName, api)

    init {
        require(chunkSizeBytes > 0 && chunkSizeBytes % DriveProviderConfig.CHUNK_ALIGNMENT == 0L) {
            "chunkSizeBytes must be a multiple of 256 KiB"
        }
    }

    override val providerType: String = PROVIDER_TYPE

    override val displayName: String = "Google Drive ('$remoteName')"

    override fun configJson(): String = CompactJson.encodeToString(DriveProviderConfig.serializer(), config)

    override fun join(base: String, vararg parts: String): String =
        (listOf(base) + parts).map { it.trim('/') }.filter { it.isNotEmpty() }.joinToString("/")

    override suspend fun ensureDir(remoteDir: String) = guarded {
        resolver.inFolder(resolver.segments(remoteDir), create = true) {}
        Unit
    }

    override suspend fun listDirs(remoteDir: String): List<String> = guarded {
        subfolders(remoteDir).map { it.name }.sorted()
    }

    /** One folder per name, choosing the oldest like path lookups do. */
    private suspend fun subfolders(remoteDir: String): List<DriveFile> =
        resolver.inFolder(resolver.segments(remoteDir), create = false) { id ->
            api.retrying { api.listChildren(id, ONLY_FOLDERS) }
        }.orEmpty().distinctBy { it.name }

    override suspend fun exists(remotePath: String): Boolean = guarded {
        val path = resolver.segments(remotePath)
        path.isEmpty() || findIn(path.dropLast(1), path.last(), ANY_TYPE) != null
    }

    // ---- Transfers ----

    override suspend fun uploadFile(
        localPath: Path,
        remotePath: String,
        expectedMd5: String,
        resumeKey: String,
        sink: TransferSink,
    ) = guarded {
        val (folder, name) = splitFilePath(remotePath)
        val total = localIo { Files.size(localPath) }
        val md5 = expectedMd5.ifEmpty { localIo { computeFileHashes(localPath).md5 } }.lowercase()

        val (parentId, existing) = checkNotNull(
            resolver.inFolder(folder, create = true, sink = sink) { id ->
                id to api.retrying(sink) { api.findChild(id, name, ONLY_FILES) }
            },
        )
        if (existing != null && existing.size == total && existing.md5Checksum.equals(md5, ignoreCase = true)) {
            if (resumeKey.isNotEmpty()) sessionStore.remove(resumeKey)
            sink.onMessage("$name is already on Google Drive")
            return@guarded
        }

        val uploaded = localIo { FileChannel.open(localPath, StandardOpenOption.READ) }.use { channel ->
            // Replacing by id, because uploading again would leave two files with the same name.
            val request = UploadRequest(channel, total, md5, name, parentId, existing?.id, resumeKey)
            ResumableUpload(api, sessionStore, chunkSizeBytes, retryPolicy, request, sink).run()
        }
        verifyStored(uploaded, name, total, md5, sink)
    }

    private suspend fun verifyStored(
        reported: DriveFile,
        name: String,
        size: Long,
        md5: String,
        sink: TransferSink = TransferSink.None,
    ) {
        val file = if (reported.size != null && reported.md5Checksum != null) {
            reported
        } else {
            api.retrying(sink) { api.getFile(reported.id) }
        }
        if (file.size != size || !file.md5Checksum.equals(md5, ignoreCase = true)) {
            throw StorageProviderException(
                StorageErrorKind.INTEGRITY,
                "Google Drive stored $name incorrectly: expected $size bytes with MD5 $md5, " +
                    "got ${file.size} bytes with MD5 ${file.md5Checksum}",
            )
        }
    }

    override suspend fun downloadFile(remotePath: String, localPath: Path, sink: TransferSink) = guarded {
        val (folder, name) = splitFilePath(remotePath)
        val listed = findIn(folder, name, ONLY_FILES, sink)
            ?: throw StorageProviderException(StorageErrorKind.NOT_FOUND, "$remotePath is not on Google Drive")
        // Listings can lag behind, so ask for the file itself before giving up on its checksum.
        val file = if (listed.md5Checksum.isNullOrEmpty()) api.retrying(sink) { api.getFile(listed.id) } else listed
        val part = localPath.resolveSibling("${localPath.fileName}.part")
        try {
            localIo {
                localPath.toAbsolutePath().parent?.let { Files.createDirectories(it) }
                FileChannel.open(
                    part,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                )
            }.use { channel -> Download(file, channel, sink).run() }
            localIo {
                Files.move(part, localPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            // Only present after a failure. The next call cannot tell whether it is still current.
            localIo { Files.deleteIfExists(part) }
        }
        Unit
    }

    private inner class Download(
        private val file: DriveFile,
        private val channel: FileChannel,
        sink: TransferSink,
    ) {
        private val size = file.size
            ?: throw StorageProviderException(StorageErrorKind.OTHER, "${file.name} has no downloadable content")
        private val expectedMd5 = file.md5Checksum?.takeIf { it.isNotEmpty() }
            ?: throw StorageProviderException(
                StorageErrorKind.INTEGRITY,
                "Google Drive reports no checksum for ${file.name}, so a download could not be verified",
            )
        private val meter = TransferMeter(sink)
        private val backoff = Backoff(retryPolicy, sink)
        private val digest = MessageDigest.getInstance("MD5")
        private var offset = 0L

        suspend fun run() {
            var bestOffset = 0L
            do {
                val error = try {
                    api.download(file.id, offset, ::receive)
                    if (offset < size) IOException("the download ended early") else null
                } catch (e: IOException) {
                    e
                }
                // A connection lost after the last byte does not matter.
                if (error != null && offset != size) {
                    if (offset > bestOffset) backoff.reset()
                    backoff.onFailure(error)
                }
                bestOffset = maxOf(bestOffset, offset)
            } while (offset < size)

            val md5 = md5Hex()
            if (offset != size || !expectedMd5.equals(md5, ignoreCase = true)) {
                throw StorageProviderException(
                    StorageErrorKind.INTEGRITY,
                    "Download of ${file.name} is corrupt: expected $size bytes with MD5 $expectedMd5, " +
                        "got $offset bytes with MD5 $md5",
                )
            }
        }

        private fun receive(response: Response) {
            val continues = response.code == 206 &&
                response.header("Content-Range").orEmpty().startsWith("bytes $offset-")
            if (!continues) restart()
            // After 416, or a range we did not ask for, request the whole file next time.
            if (response.code != 200 && !continues) return

            val input = checkNotNull(response.body).byteStream()
            val buffer = ByteArray(IO_BUFFER_BYTES)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) return
                localIo {
                    val bytes = ByteBuffer.wrap(buffer, 0, read)
                    var position = offset
                    while (bytes.hasRemaining()) position += channel.write(bytes, position)
                }
                digest.update(buffer, 0, read)
                offset += read
                meter.moveTo(offset)
            }
        }

        private fun restart() {
            localIo { channel.truncate(0) }
            digest.reset()
            offset = 0
            meter.moveTo(0)
        }

        private fun md5Hex(): String =
            digest.digest().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }

    // ---- Small metadata files ----

    override suspend fun writeBytes(remotePath: String, data: ByteArray) = guarded {
        val (folder, name) = splitFilePath(remotePath)
        val type = if (name.endsWith(".json")) JSON_FILE else DriveApiClient.OCTET_STREAM
        val content = data.toRequestBody(type)
        val stored = checkNotNull(
            resolver.inFolder(folder, create = true) { parentId ->
                // The lookup is part of the retry: a failed create may still have reached Drive.
                api.retrying {
                    val existing = api.findChild(parentId, name, ONLY_FILES)
                    if (existing != null) {
                        api.updateSmallFile(existing.id, content)
                    } else {
                        api.createSmallFile(parentId, name, content)
                    }
                }
            },
        )
        verifyStored(stored, name, data.size.toLong(), md5Hex(data))
    }

    override suspend fun readBytes(remotePath: String): ByteArray? = guarded {
        val (folder, name) = splitFilePath(remotePath)
        findIn(folder, name, ONLY_FILES)?.let { readContent(it) }
    }

    /** `null` if the file was deleted after it was listed. */
    private suspend fun readContent(file: DriveFile): ByteArray? {
        var content = ByteArray(0)
        try {
            api.retrying { api.download(file.id, 0) { content = checkNotNull(it.body).bytes() } }
        } catch (e: DriveHttpException) {
            if (e.status == 404) return null
            throw e
        }
        return content
    }

    // ---- Checks ----

    override suspend fun checkSpace(remoteDir: String, requiredBytes: Long): SpaceCheck = guarded {
        val target = "$remoteName:${resolver.segments(remoteDir).joinToString("/")}"
        if (api.retrying { api.isSharedDrive() }) {
            return@guarded SpaceCheck(target, requiredBytes, null, null, true, "Shared drives do not report free space.")
        }
        val quota = api.retrying { api.about() }.storageQuota
        val limit = quota.limit
            ?: return@guarded SpaceCheck(
                target, requiredBytes, null, null, true, "Google Drive reported unlimited/unspecified free quota.",
            )
        val available = (limit - quota.usage).coerceAtLeast(0)
        val sufficient = available >= requiredBytes
        SpaceCheck(
            targetPath = target,
            requiredBytes = requiredBytes,
            availableBytes = available,
            totalBytes = limit,
            sufficient = sufficient,
            note = if (sufficient) "" else "Insufficient Google Drive quota!",
        )
    }

    override suspend fun verifyRemoteShards(shardsDir: String, shards: List<ShardInfo>): List<ShardIssue> = guarded {
        if (shards.isEmpty()) return@guarded emptyList()
        if (auditShards(shardsDir, shards).isEmpty()) return@guarded emptyList()
        delay(listingRetryDelayMs)
        auditShards(shardsDir, shards)
    }

    private suspend fun auditShards(shardsDir: String, shards: List<ShardInfo>): List<ShardIssue> {
        val files = resolver.inFolder(resolver.segments(shardsDir), create = false) { id ->
            api.retrying { api.listChildren(id, ONLY_FILES, fields = "id,name,size,md5Checksum,createdTime") }
        }.orEmpty()
        val byName = HashMap<String, DriveFile>()
        for (file in files) byName.putIfAbsent(file.name, file) // Oldest first, like path lookups.

        return shards.mapNotNull { shard ->
            val remote = byName[shard.filename]
            val remoteMd5 = remote?.md5Checksum.orEmpty()
            fun issue(kind: ShardIssueKind, detail: String) = ShardIssue(shard.index, shard.filename, kind, detail)
            when {
                remote == null -> issue(ShardIssueKind.MISSING, "Not found on Google Drive")
                remote.size != shard.tarBytes ->
                    issue(ShardIssueKind.SIZE_MISMATCH, "Expected ${shard.tarBytes} bytes, got ${remote.size}")
                shard.md5.isNotEmpty() && !remoteMd5.equals(shard.md5, ignoreCase = true) ->
                    issue(ShardIssueKind.MD5_MISMATCH, "Expected MD5 ${shard.md5}, got ${remoteMd5.ifEmpty { "none" }}")
                else -> null
            }
        }
    }

    // ---- Catalog ----

    override suspend fun listBackups(masterDir: String): List<BackupCatalogEntry> = guarded {
        val permits = Semaphore(CATALOG_CONCURRENCY)
        val folders = subfolders(masterDir).sortedByDescending { it.name }
        coroutineScope {
            folders.map { folder -> async { permits.withPermit { catalogEntry(masterDir, folder) } } }.awaitAll()
        }.filterNotNull()
    }

    private suspend fun catalogEntry(masterDir: String, folder: DriveFile): BackupCatalogEntry? {
        val files = api.retrying {
            api.listChildren(folder.id, "(name = '$STATUS_FILE' or name = '$MANIFEST_FILE') and $ONLY_FILES")
        }
        val statusBytes = files.firstOrNull { it.name == STATUS_FILE }?.let { readContent(it) }
        val manifestBytes = files.firstOrNull { it.name == MANIFEST_FILE }?.let { readContent(it) }
        if (statusBytes == null && manifestBytes == null) return null

        val status = statusBytes?.let { decodeOrNull<BackupStatus>(it) }
        val manifest = manifestBytes?.let { decodeOrNull<ManifestHeader>(it) }
        val variant = status?.whatsappVariant.orEmpty()
            .ifEmpty { manifest?.whatsappVariant.orEmpty() }
            .ifEmpty { DEFAULT_WHATSAPP_VARIANT }
        val largestShard = manifest?.shards?.maxOfOrNull { if (it.tarBytes > 0) it.tarBytes else it.rawBytes } ?: 0
        val remoteFolder = join(masterDir, folder.name)

        val summary = if (status?.state == BackupState.COMPLETE) {
            // An unreadable manifest cannot match either.
            val consistent = manifestBytes == null ||
                (manifest?.backupId == status.backupId && manifest.shards.size == status.shardCount)
            BackupSummary(
                backupId = status.backupId.ifEmpty { folder.name },
                remoteFolder = remoteFolder,
                state = if (consistent) BackupState.COMPLETE else BackupState.CORRUPT,
                sourceDevice = status.sourceDevice,
                whatsappVariant = variant,
                completedAt = status.completedAt,
                createdAt = manifest?.createdAt.orEmpty(),
                totalFiles = status.totalFiles,
                totalBytes = status.totalBytes,
                shardCount = status.shardCount,
                largestShardBytes = largestShard,
                latestMsgstoreMtime = status.latestMsgstoreMtime,
                manifestSha256 = status.manifestSha256,
            )
        } else {
            BackupSummary(
                backupId = manifest?.backupId.orEmpty().ifEmpty { folder.name },
                remoteFolder = remoteFolder,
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
        return BackupCatalogEntry(summary, providerFolderId = folder.id)
    }

    /** One damaged file must not hide the other backups. */
    private inline fun <reified T> decodeOrNull(bytes: ByteArray): T? = try {
        DriveJson.decodeFromString<T>(bytes.toString(Charsets.UTF_8))
    } catch (_: SerializationException) {
        null
    }

    // ---- Helpers ----

    private suspend fun findIn(
        folder: List<String>,
        name: String,
        filter: String,
        sink: TransferSink = TransferSink.None,
    ): DriveFile? = resolver.inFolder(folder, create = false, sink = sink) { id ->
        api.retrying(sink) { api.findChild(id, name, filter) }
    }

    private fun splitFilePath(remotePath: String): Pair<List<String>, String> {
        val path = resolver.segments(remotePath)
        if (path.isEmpty()) throw StorageProviderException(StorageErrorKind.OTHER, "'$remotePath' is not a file path")
        return path.dropLast(1) to path.last()
    }

    /** Runs on an I/O thread and converts every failure to [StorageProviderException]. */
    private suspend fun <T> guarded(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: StorageProviderException) {
            throw e
        } catch (e: DriveHttpException) {
            throw StorageProviderException(e.kind, e.message.orEmpty(), e)
        } catch (e: LocalIoException) {
            throw StorageProviderException(StorageErrorKind.OTHER, e.message.orEmpty(), e)
        } catch (e: IOException) {
            throw StorageProviderException(StorageErrorKind.NETWORK, "Could not reach Google Drive: ${e.message}", e)
        } catch (e: Exception) {
            throw StorageProviderException(StorageErrorKind.OTHER, "Unexpected Google Drive failure: ${e.message}", e)
        }
    }

    companion object {
        const val PROVIDER_TYPE: String = "gdrive"

        private const val STATUS_FILE = "status.json"
        private const val MANIFEST_FILE = "manifest.json"
        private const val CATALOG_CONCURRENCY = 4
        private val JSON_FILE = "application/json".toMediaType()

        /** Recreates the provider of a stored job from its [configJson], whichever tool wrote it. */
        fun fromConfigJson(
            configJson: String,
            tokenManager: TokenManager,
            sessionStore: UploadSessionStore,
        ): GoogleDriveProvider {
            val config = try {
                DriveJson.decodeFromString<DriveProviderConfig>(configJson)
            } catch (e: SerializationException) {
                throw StorageProviderException(StorageErrorKind.OTHER, "Invalid Google Drive configuration", e)
            }
            return GoogleDriveProvider(config, tokenManager, sessionStore)
        }
    }
}
