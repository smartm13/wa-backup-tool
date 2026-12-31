package io.github.smartm13.wabackup.engine.oauth

import io.github.smartm13.wabackup.engine.api.AuthStore
import io.github.smartm13.wabackup.engine.api.StorageErrorKind
import io.github.smartm13.wabackup.engine.api.StorageProviderException
import io.github.smartm13.wabackup.format.DriveCredentials
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Supplies valid Drive credentials and refreshes each remote at most once at a time, however many
 * transfers are running. Credentials are always read from [authStore], so signing in again or
 * importing a config bundle takes effect immediately.
 */
class TokenManager(
    private val authStore: AuthStore,
    private val oauthClient: DriveOAuthClient = DriveOAuthClient(),
    private val clock: () -> Instant = Instant::now,
) {
    /** Credentials whose access token is valid for at least [EARLY_REFRESH], refreshing if needed. */
    suspend fun credentials(remoteName: String): DriveCredentials {
        val current = load(remoteName)
        if (!needsRefresh(current)) return current
        return lockFor(remoteName).withLock {
            val latest = load(remoteName)
            if (!needsRefresh(latest)) return@withLock latest
            try {
                refreshAndSave(latest)
            } catch (e: StorageProviderException) {
                // Refreshing early is optional while the old token still works.
                val stillUsable = latest.accessToken.isNotEmpty() && expiryOf(latest)?.isAfter(clock()) == true
                if (e.kind == StorageErrorKind.AUTH || !stillUsable) throw e
                latest
            }
        }
    }

    /** Call after HTTP 401. Does nothing if another caller has already replaced [rejectedAccessToken]. */
    suspend fun refreshRejected(remoteName: String, rejectedAccessToken: String): DriveCredentials =
        lockFor(remoteName).withLock {
            val latest = load(remoteName)
            if (latest.accessToken != rejectedAccessToken && !needsRefresh(latest)) latest else refreshAndSave(latest)
        }

    private fun needsRefresh(credentials: DriveCredentials): Boolean {
        if (credentials.accessToken.isEmpty()) return true
        // Without a known expiry, use the token until Drive rejects it.
        val expiry = expiryOf(credentials) ?: return false
        return !clock().plus(EARLY_REFRESH).isBefore(expiry)
    }

    private fun expiryOf(credentials: DriveCredentials): Instant? = try {
        // Instant.parse does not accept rclone's "+05:30" style offsets on Android 11.
        OffsetDateTime.parse(credentials.expiryIso).toInstant()
            .takeIf { it.isAfter(Instant.EPOCH) } // Go writes year 1 for "no expiry".
    } catch (_: DateTimeException) {
        null
    }

    private suspend fun refreshAndSave(credentials: DriveCredentials): DriveCredentials {
        val refreshed = oauthClient.refreshAccessToken(credentials)
        val current = withContext(NonCancellable) {
            // The user may have signed out or signed in again meanwhile, without taking our lock.
            val stored = load(credentials.remoteName)
            if (stored.refreshToken != credentials.refreshToken || stored.clientId != credentials.clientId) {
                return@withContext stored
            }
            // Only the token is ours to change: other settings may have been edited meanwhile.
            val updated = stored.copy(
                accessToken = refreshed.accessToken,
                refreshToken = refreshed.refreshToken,
                tokenType = refreshed.tokenType,
                expiryIso = refreshed.expiryIso,
            )
            storeCall("save") { authStore.save(updated) }
            updated
        }
        val signedInAgain = current.accessToken != refreshed.accessToken
        return if (signedInAgain && needsRefresh(current)) refreshAndSave(current) else current
    }

    private suspend fun load(remoteName: String): DriveCredentials =
        storeCall("read") { authStore.load(remoteName) }
            ?: throw StorageProviderException(
                StorageErrorKind.AUTH,
                "Not signed in to Google Drive remote '$remoteName'",
            )

    private suspend fun <T> storeCall(action: String, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw StorageProviderException(StorageErrorKind.AUTH, "Could not $action the stored Google credentials", e)
    }

    private companion object {
        val EARLY_REFRESH: Duration = Duration.ofMinutes(5)

        // Shared by all instances: two providers for one remote must not refresh at the same time.
        val locks = ConcurrentHashMap<String, Mutex>()

        fun lockFor(remoteName: String): Mutex = locks.computeIfAbsent(remoteName) { Mutex() }
    }
}
