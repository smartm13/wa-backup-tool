package io.github.smartm13.wabackup.engine.drive

import io.github.smartm13.wabackup.engine.api.StorageErrorKind
import io.github.smartm13.wabackup.engine.api.StorageProviderException
import io.github.smartm13.wabackup.engine.api.TransferSink
import java.io.IOException
import kotlin.random.Random
import kotlinx.coroutines.delay
import kotlinx.serialization.SerializationException
import okhttp3.Response

/** How long to keep trying after transient failures. The count restarts whenever a transfer advances. */
data class RetryPolicy(
    val maxRetries: Int = 10,
    val initialBackoffMs: Long = 1_000,
    val maxBackoffMs: Long = 64_000,
)

/** An HTTP error from Drive. Converted to [StorageProviderException] before leaving the provider. */
internal class DriveHttpException(
    val status: Int,
    val kind: StorageErrorKind,
    val isTransient: Boolean,
    val retryAfterMs: Long?,
    message: String,
) : IOException(message)

/** A failure of the phone's own storage, which retrying the request would not fix. */
internal class LocalIoException(cause: IOException) :
    IOException("Local storage error: ${cause.javaClass.simpleName}: ${cause.message}", cause)

internal inline fun <T> localIo(block: () -> T): T = try {
    block()
} catch (e: IOException) {
    throw LocalIoException(e)
}

private val RATE_LIMIT_REASONS = setOf("rateLimitExceeded", "userRateLimitExceeded", "sharingRateLimitExceeded")
private val DAILY_LIMIT_REASONS = setOf("dailyLimitExceeded")
private val STORAGE_REASONS =
    setOf("storageQuotaExceeded", "quotaExceeded", "teamDriveFileLimitExceeded", "numChildrenInNonRootLimitExceeded")
private val AUTH_REASONS = setOf(
    "authError", "insufficientPermissions", "insufficientScopes", "appNotAuthorizedToFile",
    // The Drive API is not enabled in the user's own Google Cloud project.
    "accessNotConfigured", "SERVICE_DISABLED",
)

internal fun driveHttpException(response: Response): DriveHttpException {
    val error = try {
        DriveJson.decodeFromString<DriveErrorEnvelope>(response.peekBody(64 * 1024).string()).error
    } catch (_: SerializationException) {
        DriveError()
    } catch (_: IOException) {
        DriveError()
    }
    val status = response.code
    val reasons = error.errors.map { it.reason }
    fun has(known: Set<String>) = status == 403 && reasons.any { it in known }

    val (kind, isTransient) = when {
        status == 401 -> StorageErrorKind.AUTH to false
        status == 429 || has(RATE_LIMIT_REASONS) -> StorageErrorKind.RATE_LIMITED to true
        has(STORAGE_REASONS) -> StorageErrorKind.QUOTA_EXCEEDED to false
        has(DAILY_LIMIT_REASONS) -> StorageErrorKind.RATE_LIMITED to false
        has(AUTH_REASONS) -> StorageErrorKind.AUTH to false
        status == 404 -> StorageErrorKind.NOT_FOUND to false
        status == 408 || status >= 500 -> StorageErrorKind.NETWORK to true
        else -> StorageErrorKind.OTHER to false
    }
    val code = (listOf("HTTP $status") + reasons.take(1)).filter { it.isNotEmpty() }.joinToString(" ")
    return DriveHttpException(
        status = status,
        kind = kind,
        isTransient = isTransient,
        retryAfterMs = retryAfterMs(response),
        message = "Google Drive error: ${error.message.ifEmpty { "request failed" }} ($code)",
    )
}

/** `Retry-After` is either a number of seconds or an HTTP date. */
private fun retryAfterMs(response: Response): Long? {
    val seconds = response.header("Retry-After")?.trim()?.toLongOrNull()
    val millis = if (seconds != null) {
        seconds.coerceIn(0, 86_400) * 1000
    } else {
        response.headers.getDate("Retry-After")?.let { it.time - System.currentTimeMillis() }
    }
    return millis?.coerceAtLeast(0)
}

/** Counts consecutive failures of one operation and waits between attempts. */
internal class Backoff(private val policy: RetryPolicy, private val sink: TransferSink) {
    private var failures = 0

    fun reset() {
        failures = 0
    }

    /** Waits before the next attempt, or rethrows [error] if it is permanent or retries are used up. */
    suspend fun onFailure(error: IOException) {
        val kind = when (error) {
            is LocalIoException -> throw error
            is DriveHttpException -> if (error.isTransient) error.kind else throw error
            // From the token endpoint.
            is StorageProviderException ->
                if (error.kind == StorageErrorKind.NETWORK || error.kind == StorageErrorKind.RATE_LIMITED) {
                    error.kind
                } else {
                    throw error
                }
            else -> StorageErrorKind.NETWORK
        }
        val retryAfterMs = (error as? DriveHttpException)?.retryAfterMs
        if (kind == StorageErrorKind.RATE_LIMITED) sink.onRateLimited(retryAfterMs)
        if (failures >= policy.maxRetries) throw error

        val ceiling = (policy.initialBackoffMs shl failures.coerceAtMost(20)).coerceAtMost(policy.maxBackoffMs)
        failures++
        val jittered = ceiling / 2 + Random.nextLong(ceiling / 2 + 1)
        delay(maxOf(jittered, (retryAfterMs ?: 0).coerceAtMost(MAX_RETRY_AFTER_MS)))
    }

    private companion object {
        const val MAX_RETRY_AFTER_MS = 5 * 60_000L
    }
}
