package io.github.smartm13.wabackup.engine.drive

import io.github.smartm13.wabackup.engine.api.StorageErrorKind
import io.github.smartm13.wabackup.engine.api.StorageProviderException
import io.github.smartm13.wabackup.engine.api.TransferSink
import io.github.smartm13.wabackup.engine.oauth.TokenManager
import io.github.smartm13.wabackup.engine.oauth.executeCancellable
import io.github.smartm13.wabackup.format.DriveCredentials
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** Escapes a value for a single-quoted string in a Drive `q` expression. */
internal fun escapeDriveQuery(value: String): String = value.replace("\\", "\\\\").replace("'", "\\'")

/** Drive's reply to a request on a resumable upload session. */
internal sealed interface UploadReply {
    /** Bytes before [nextOffset] are stored. */
    class Incomplete(val nextOffset: Long) : UploadReply
    class Complete(val file: DriveFile) : UploadReply

    /** The session is gone; start a new one. */
    data object Expired : UploadReply
}

/**
 * Drive v3 REST calls. Every call is a single attempt that refreshes the access token once on HTTP
 * 401; wrap calls in [retrying] to survive transient failures.
 */
internal class DriveApiClient(
    private val remoteName: String,
    private val tokens: TokenManager,
    apiBaseUrl: String,
    uploadBaseUrl: String,
    private val retryPolicy: RetryPolicy,
) {
    private val apiBase = apiBaseUrl.toHttpUrl()
    private val uploadBase = uploadBaseUrl.toHttpUrl()

    suspend fun <T> retrying(sink: TransferSink = TransferSink.None, block: suspend () -> T): T {
        val backoff = Backoff(retryPolicy, sink)
        while (true) {
            try {
                return block()
            } catch (e: IOException) {
                backoff.onFailure(e)
            }
        }
    }

    /** The folder that logical paths start from, as rclone interprets the same settings. */
    suspend fun rootId(): String {
        val credentials = tokens.credentials(remoteName)
        return credentials.rootFolderId.ifEmpty { credentials.teamDrive.ifEmpty { "root" } }
    }

    suspend fun isSharedDrive(): Boolean = tokens.credentials(remoteName).teamDrive.isNotEmpty()

    // ---- Metadata ----

    /**
     * All pages of a folder listing, oldest file first. [filter] is an extra `q` condition, and
     * [fields] must include `id` and `createdTime`.
     *
     * Files created in the same millisecond are ordered by id. Drive cannot sort by id itself, and
     * without a tie-breaker two lookups could pick different duplicates.
     */
    suspend fun listChildren(parentId: String, filter: String, fields: String = FILE_FIELDS): List<DriveFile> {
        val files = ArrayList<DriveFile>()
        var pageToken: String? = null
        do {
            val page = listPage("'${escapeDriveQuery(parentId)}' in parents and trashed = false and $filter", fields, pageToken)
            files += page.files
            pageToken = page.nextPageToken?.takeIf { it.isNotEmpty() }
        } while (pageToken != null)
        return files.sortedWith(OLDEST_FIRST)
    }

    private suspend fun listPage(query: String, fields: String, pageToken: String?): DriveFileList = send(
        build = { credentials ->
            val url = apiUrl("files")
                .addQueryParameter("q", query)
                .addQueryParameter("fields", "nextPageToken,files($fields)")
                .addQueryParameter("orderBy", "createdTime")
                .addQueryParameter("pageSize", "1000")
                .addQueryParameter("includeItemsFromAllDrives", "true")
            if (credentials.teamDrive.isNotEmpty()) {
                url.addQueryParameter("corpora", "drive").addQueryParameter("driveId", credentials.teamDrive)
            }
            if (pageToken != null) url.addQueryParameter("pageToken", pageToken)
            Request.Builder().url(url.build())
        },
        read = ::decode,
    )

    /**
     * The child called exactly [name], or `null`. Drive allows duplicate names; every lookup picks
     * the oldest so that readers and writers agree on the file. [filter] is an extra `q` condition.
     */
    suspend fun findChild(parentId: String, name: String, filter: String): DriveFile? =
        // Drive's own comparison is more lenient than ours, so check again.
        listChildren(parentId, "name = '${escapeDriveQuery(name)}' and $filter").firstOrNull { it.name == name }

    suspend fun getFile(fileId: String): DriveFile = send(
        build = { Request.Builder().url(fileUrl(fileId).addQueryParameter("fields", FILE_FIELDS).build()) },
        read = ::decode,
    )

    suspend fun createFolder(parentId: String, name: String): DriveFile = send(
        build = {
            Request.Builder()
                .url(apiUrl("files").addQueryParameter("fields", FILE_FIELDS).build())
                .post(jsonBody(DriveFileMetadata(name, listOf(parentId), FOLDER_MIME_TYPE)))
        },
        read = ::decode,
    )

    suspend fun about(): DriveAbout = send(
        build = { Request.Builder().url(apiUrl("about").addQueryParameter("fields", "storageQuota").build()) },
        read = ::decode,
    )

    // ---- Content ----

    /** Streams file content from [offset]. [read] sees 200, 206 or 416. */
    suspend fun download(fileId: String, offset: Long, read: (Response) -> Unit) = send(
        isExpected = { it == 200 || it == 206 || it == 416 },
        build = {
            val request = Request.Builder()
                .url(fileUrl(fileId).addQueryParameter("alt", "media").build())
                // Stops OkHttp from negotiating gzip, which would break offsets and sizes.
                .header("Accept-Encoding", "identity")
            if (offset > 0) request.header("Range", "bytes=$offset-")
            request
        },
        read = read,
    )

    /** Creates a small file in one request. */
    suspend fun createSmallFile(parentId: String, name: String, content: RequestBody): DriveFile = send(
        build = {
            val body = MultipartBody.Builder()
                .setType("multipart/related".toMediaType())
                .addPart(jsonBody(DriveFileMetadata(name, listOf(parentId))))
                .addPart(content)
                .build()
            Request.Builder().url(uploadUrl(null, "multipart")).post(body)
        },
        read = ::decode,
    )

    /** Replaces the content of an existing small file in one request. */
    suspend fun updateSmallFile(fileId: String, content: RequestBody): DriveFile = send(
        build = { Request.Builder().url(uploadUrl(fileId, "media")).patch(content) },
        read = ::decode,
    )

    // ---- Resumable uploads ----

    /** Opens a session that replaces [existingId], or creates [name] in [parentId]. Returns its URI. */
    suspend fun startUpload(parentId: String, name: String, existingId: String?, totalBytes: Long): String = send(
        build = {
            val request = Request.Builder()
                .url(uploadUrl(existingId, "resumable"))
                .header("X-Upload-Content-Type", OCTET_STREAM.toString())
                .header("X-Upload-Content-Length", totalBytes.toString())
            if (existingId != null) {
                request.patch("{}".toRequestBody(JSON))
            } else {
                request.post(jsonBody(DriveFileMetadata(name, listOf(parentId))))
            }
        },
        read = { response ->
            response.header("Location")
                ?: throw StorageProviderException(StorageErrorKind.OTHER, "Google Drive returned no upload session")
        },
    )

    /** Sends [chunk], which starts at [offset]. */
    suspend fun uploadChunk(sessionUri: String, chunk: RequestBody, offset: Long, totalBytes: Long): UploadReply {
        val range = "$offset-${offset + chunk.contentLength() - 1}"
        return putToSession(sessionUri, chunk, "bytes $range/$totalBytes")
    }

    /** Asks how much of the upload is stored. For an empty file this also completes it. */
    suspend fun uploadStatus(sessionUri: String, totalBytes: Long): UploadReply =
        putToSession(sessionUri, ByteArray(0).toRequestBody(), "bytes */$totalBytes")

    private suspend fun putToSession(sessionUri: String, body: RequestBody, contentRange: String): UploadReply = send(
        isExpected = { it in 200..299 || it == 308 || it == 400 || it == 404 || it == 410 },
        build = { Request.Builder().url(sessionUri).header("Content-Range", contentRange).put(body) },
        read = { response ->
            when (response.code) {
                308 -> UploadReply.Incomplete(nextOffset(response.header("Range")))
                400, 404, 410 -> UploadReply.Expired
                else -> UploadReply.Complete(decode(response))
            }
        },
    )

    /** `bytes=0-N` means N+1 bytes are stored. The header is absent if there are none. */
    private fun nextOffset(range: String?): Long =
        range?.substringAfterLast('-')?.trim()?.toLongOrNull()?.plus(1) ?: 0

    // ---- Plumbing ----

    private fun apiUrl(path: String): HttpUrl.Builder =
        apiBase.newBuilder().addPathSegment(path).addQueryParameter("supportsAllDrives", "true")

    private fun fileUrl(fileId: String): HttpUrl.Builder = apiUrl("files").addPathSegment(fileId)

    private fun uploadUrl(fileId: String?, uploadType: String): HttpUrl {
        val url = uploadBase.newBuilder().addPathSegment("files")
        if (fileId != null) url.addPathSegment(fileId)
        return url.addQueryParameter("uploadType", uploadType)
            .addQueryParameter("supportsAllDrives", "true")
            .addQueryParameter("fields", FILE_FIELDS)
            .build()
    }

    private fun jsonBody(metadata: DriveFileMetadata): RequestBody =
        DriveJson.encodeToString(DriveFileMetadata.serializer(), metadata).toRequestBody(JSON)

    private inline fun <reified T> decode(response: Response): T =
        DriveJson.decodeFromString<T>(response.body?.string().orEmpty())

    private suspend fun <T> send(
        isExpected: (Int) -> Boolean = { it in 200..299 },
        build: (DriveCredentials) -> Request.Builder,
        read: (Response) -> T,
    ): T {
        suspend fun attempt(credentials: DriveCredentials): T {
            val request = build(credentials).header("Authorization", "Bearer ${credentials.accessToken}").build()
            return HTTP.executeCancellable(request) { response ->
                if (!isExpected(response.code)) throw driveHttpException(response)
                read(response)
            }
        }
        val credentials = tokens.credentials(remoteName)
        return try {
            attempt(credentials)
        } catch (e: DriveHttpException) {
            if (e.status != 401) throw e
            attempt(tokens.refreshRejected(remoteName, credentials.accessToken))
        }
    }

    companion object {
        const val FILE_FIELDS: String = "id,name,mimeType,size,md5Checksum,createdTime"
        const val ONLY_FOLDERS: String = "mimeType = '$FOLDER_MIME_TYPE'"
        const val ONLY_FILES: String = "mimeType != '$FOLDER_MIME_TYPE'"
        const val ANY_TYPE: String = "trashed = false"
        val OCTET_STREAM = "application/octet-stream".toMediaType()
        private val JSON = "application/json; charset=utf-8".toMediaType()

        // Drive always sends createdTime as UTC with milliseconds, so it sorts as text.
        private val OLDEST_FIRST: Comparator<DriveFile> =
            compareBy<DriveFile, String?>(nullsLast()) { it.createdTime }.thenBy { it.id }

        /** Shared by all providers so that they reuse connections. */
        private val HTTP: OkHttpClient by lazy {
            OkHttpClient.Builder()
                // One connection per transfer: HTTP/2 would squeeze all shards through a single one.
                .protocols(listOf(Protocol.HTTP_1_1))
                .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
                // Retries are ours, because a blind resend could repeat a chunk or duplicate a file.
                .retryOnConnectionFailure(false)
                // 308 means "Resume Incomplete" here, not a redirect.
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .build()
        }
    }
}
