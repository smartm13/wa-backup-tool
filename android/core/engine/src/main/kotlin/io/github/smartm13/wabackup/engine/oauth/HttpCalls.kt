package io.github.smartm13.wabackup.engine.oauth

import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Executes [request] and hands the open response to [read], all on an I/O thread. Cancelling the
 * coroutine aborts the socket, and this function returns only after [read] and any request body
 * have stopped, so callers can safely close the files those were using.
 */
internal suspend fun <T> OkHttpClient.executeCancellable(request: Request, read: (Response) -> T): T =
    withContext(Dispatchers.IO) {
        val call = newCall(request)
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            val result = try {
                Result.success(call.execute().use(read))
            } catch (e: Throwable) {
                Result.failure(e)
            }
            result.fold(
                onSuccess = { continuation.resume(it) },
                onFailure = { continuation.resumeWithException(it) },
            )
        }
    }
