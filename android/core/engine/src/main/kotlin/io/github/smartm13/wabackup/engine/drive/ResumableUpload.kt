package io.github.smartm13.wabackup.engine.drive

import io.github.smartm13.wabackup.engine.api.StorageErrorKind
import io.github.smartm13.wabackup.engine.api.StorageProviderException
import io.github.smartm13.wabackup.engine.api.TransferSink
import io.github.smartm13.wabackup.engine.api.UploadSession
import io.github.smartm13.wabackup.engine.api.UploadSessionStore
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import okhttp3.MediaType
import okhttp3.RequestBody
import okio.BufferedSink

internal const val IO_BUFFER_BYTES: Int = 256 * 1024

/**
 * Turns absolute file positions into [TransferSink.onBytes] deltas, so that a resend is reported as a
 * negative delta instead of being counted twice.
 */
internal class TransferMeter(private val sink: TransferSink) {
    private var position = 0L

    /** Sets the starting point without reporting it: those bytes moved in an earlier run. */
    fun startAt(newPosition: Long) {
        position = newPosition
    }

    fun moveTo(newPosition: Long) {
        val delta = newPosition - position
        position = newPosition
        if (delta != 0L) sink.onBytes(delta)
    }
}

/** Streams part of a file through one small buffer. Repeatable, since it reads by position. */
private class FileChunkBody(
    private val channel: FileChannel,
    private val offset: Long,
    private val length: Long,
    private val meter: TransferMeter,
) : RequestBody() {
    override fun contentType(): MediaType = DriveApiClient.OCTET_STREAM

    override fun contentLength(): Long = length

    override fun writeTo(sink: BufferedSink) {
        val buffer = ByteArray(IO_BUFFER_BYTES)
        val end = offset + length
        var position = offset
        meter.moveTo(position)
        while (position < end) {
            val wanted = minOf(buffer.size.toLong(), end - position).toInt()
            val read = localIo {
                channel.read(ByteBuffer.wrap(buffer, 0, wanted), position).also {
                    if (it < 0) throw IOException("the file became shorter during the upload")
                }
            }
            sink.write(buffer, 0, read)
            position += read
            meter.moveTo(position)
        }
    }
}

/** What to upload and where. */
internal class UploadRequest(
    val channel: FileChannel,
    val totalBytes: Long,
    /** Lowercase. */
    val md5: String,
    val name: String,
    val parentId: String,
    /** The file to replace, or `null` to create one. */
    val existingId: String?,
    /** Empty disables resuming. */
    val resumeKey: String,
)

/** Runs one Drive resumable upload to completion, continuing a stored session if there is one. */
internal class ResumableUpload(
    private val api: DriveApiClient,
    private val sessions: UploadSessionStore,
    private val chunkBytes: Long,
    retryPolicy: RetryPolicy,
    private val request: UploadRequest,
    private val sink: TransferSink,
) {
    private val total = request.totalBytes
    private val meter = TransferMeter(sink)
    private val backoff = Backoff(retryPolicy, sink)
    private var existingId = request.existingId

    suspend fun run(): DriveFile {
        var session = storedSession()
        var isFirstReply = session != null
        // After a restart or a failure only the server knows how much it has.
        var askStatus = session != null
        var offset = 0L
        var bestOffset = 0L
        var restarts = 0

        while (true) {
            val reply = try {
                val active = session ?: startSession().also { session = it }
                if (askStatus || total == 0L) {
                    api.uploadStatus(active.sessionUri, total)
                } else {
                    val length = minOf(chunkBytes, total - offset)
                    val chunk = FileChunkBody(request.channel, offset, length, meter)
                    api.uploadChunk(active.sessionUri, chunk, offset, total)
                }
            } catch (e: IOException) {
                backoff.onFailure(e)
                askStatus = session != null
                continue
            }

            when (reply) {
                is UploadReply.Complete -> {
                    forgetSession()
                    if (!isFirstReply) meter.moveTo(total)
                    return reply.file
                }

                is UploadReply.Expired -> {
                    // Drive also forgets sessions that completed, e.g. if we died before seeing the reply.
                    val stored = api.retrying(sink) {
                        api.findChild(request.parentId, request.name, DriveApiClient.ONLY_FILES)
                    }
                    forgetSession()
                    if (stored != null && stored.size == total && stored.md5Checksum.equals(request.md5, ignoreCase = true)) {
                        if (!isFirstReply) meter.moveTo(total)
                        return stored
                    }
                    // Anything else by that name has to be replaced, not joined by a duplicate.
                    if (stored != null) existingId = stored.id
                    if (++restarts > MAX_RESTARTS) {
                        throw StorageProviderException(
                            StorageErrorKind.OTHER,
                            "Google Drive keeps rejecting the upload of ${request.name}",
                        )
                    }
                    session = null
                    askStatus = false
                    offset = 0
                    bestOffset = 0
                    meter.moveTo(0)
                }

                is UploadReply.Incomplete -> {
                    val wasStatus = askStatus
                    offset = reply.nextOffset.coerceIn(0, total)
                    if (isFirstReply) meter.startAt(offset) else meter.moveTo(offset)
                    session = session?.copy(confirmedBytes = offset)?.also(::saveSession)
                    // Everything is stored but not finalised yet: ask again.
                    askStatus = offset == total
                    if (offset > bestOffset) {
                        bestOffset = offset
                        backoff.reset()
                    } else if (!wasStatus || askStatus) {
                        backoff.onFailure(IOException("Google Drive did not accept the data sent"))
                    }
                }
            }
            isFirstReply = false
        }
    }

    private suspend fun startSession(): UploadSession {
        val uri = api.startUpload(request.parentId, request.name, existingId, total)
        return UploadSession(
            key = request.resumeKey,
            jobId = request.resumeKey.substringBefore('/'),
            sessionUri = uri,
            totalBytes = total,
            md5 = request.md5,
            createdAtEpochMs = System.currentTimeMillis(),
        ).also(::saveSession)
    }

    /** A session for different content (a repacked shard) is useless. */
    private fun storedSession(): UploadSession? {
        if (request.resumeKey.isEmpty()) return null
        val stored = sessions.get(request.resumeKey) ?: return null
        if (stored.totalBytes == total && stored.md5.equals(request.md5, ignoreCase = true)) return stored
        forgetSession()
        return null
    }

    private fun saveSession(session: UploadSession) {
        if (request.resumeKey.isNotEmpty()) sessions.put(session)
    }

    private fun forgetSession() {
        if (request.resumeKey.isNotEmpty()) sessions.remove(request.resumeKey)
    }

    private companion object {
        const val MAX_RESTARTS = 3
    }
}
