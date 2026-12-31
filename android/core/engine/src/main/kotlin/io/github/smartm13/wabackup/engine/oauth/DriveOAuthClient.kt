package io.github.smartm13.wabackup.engine.oauth

import io.github.smartm13.wabackup.engine.api.OAuthRedirectResult
import io.github.smartm13.wabackup.engine.api.StorageErrorKind
import io.github.smartm13.wabackup.engine.api.StorageProviderException
import io.github.smartm13.wabackup.format.DriveCredentials
import java.io.IOException
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Full Drive access. The narrower `drive.file` scope would hide backups created by the CLI, because
 * it only exposes files created with the same OAuth client.
 */
const val DRIVE_SCOPE: String = "https://www.googleapis.com/auth/drive"

/** One-time secrets of a single sign-in attempt (RFC 7636). */
class PkceChallenge(
    val codeVerifier: String,
    val codeChallengeS256: String,
    /** Ties the redirect to this attempt. */
    val state: String,
) {
    override fun toString(): String = "PkceChallenge(<redacted>)"

    companion object {
        fun generate(random: SecureRandom = SecureRandom()): PkceChallenge {
            val verifier = randomToken(random)
            return PkceChallenge(verifier, challengeFor(verifier), randomToken(random))
        }

        internal fun challengeFor(codeVerifier: String): String =
            base64Url(MessageDigest.getInstance("SHA-256").digest(codeVerifier.toByteArray(Charsets.US_ASCII)))

        private fun randomToken(random: SecureRandom): String =
            base64Url(ByteArray(32).also(random::nextBytes))

        private fun base64Url(bytes: ByteArray): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}

/**
 * Google OAuth 2.0 for "Desktop app" clients. Stateless: [TokenManager] decides when to refresh and
 * stores the result.
 */
class DriveOAuthClient(
    private val tokenEndpoint: String = "https://oauth2.googleapis.com/token",
    private val authorizationEndpoint: String = "https://accounts.google.com/o/oauth2/v2/auth",
    private val clock: () -> Instant = Instant::now,
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    fun buildAuthorizationUrl(
        clientId: String,
        redirectUri: String,
        pkce: PkceChallenge,
        scope: String = DRIVE_SCOPE,
    ): String = authorizationEndpoint.toHttpUrl().newBuilder()
        .addQueryParameter("client_id", clientId)
        .addQueryParameter("redirect_uri", redirectUri)
        .addQueryParameter("response_type", "code")
        .addQueryParameter("scope", scope)
        .addQueryParameter("access_type", "offline")
        // Without this Google omits the refresh token when the user has consented before.
        .addQueryParameter("prompt", "consent")
        .addQueryParameter("code_challenge", pkce.codeChallengeS256)
        .addQueryParameter("code_challenge_method", "S256")
        .addQueryParameter("state", pkce.state)
        .build()
        .toString()

    /**
     * Reads the outcome from a redirect: the URL pasted by the user, or the request target seen by
     * [LoopbackOAuthWaiter].
     *
     * @return `null` if this is not the redirect we are waiting for, i.e. its `state` is missing or
     *   different, or it has neither `code` nor `error`.
     */
    fun parseRedirectUrl(urlString: String, expectedState: String): OAuthRedirectResult? =
        parseOAuthRedirect(urlString, expectedState)

    /** @throws StorageProviderException */
    suspend fun exchangeAuthorizationCode(
        clientId: String,
        clientSecret: String,
        code: String,
        redirectUri: String,
        codeVerifier: String,
        remoteName: String,
    ): DriveCredentials {
        val token = postToken(
            "grant_type" to "authorization_code",
            "client_id" to clientId,
            "client_secret" to clientSecret,
            "code" to code,
            "redirect_uri" to redirectUri,
            "code_verifier" to codeVerifier,
        )
        if (token.refreshToken.isEmpty()) {
            throw StorageProviderException(StorageErrorKind.AUTH, "Google did not return a refresh token. Sign in again.")
        }
        return DriveCredentials(
            remoteName = remoteName,
            clientId = clientId,
            clientSecret = clientSecret,
            accessToken = token.accessToken,
            refreshToken = token.refreshToken,
            tokenType = token.tokenType,
            expiryIso = expiryOf(token),
            scope = toRcloneScope(token.scope),
        )
    }

    /** @throws StorageProviderException with [StorageErrorKind.AUTH] if the user must sign in again. */
    suspend fun refreshAccessToken(credentials: DriveCredentials): DriveCredentials {
        if (credentials.refreshToken.isEmpty()) {
            throw StorageProviderException(
                StorageErrorKind.AUTH,
                "Google Drive remote '${credentials.remoteName}' has no refresh token. Sign in again.",
            )
        }
        if (credentials.clientId.isEmpty()) {
            throw StorageProviderException(
                StorageErrorKind.AUTH,
                "Google Drive remote '${credentials.remoteName}' has no client_id, so its sign-in cannot be " +
                    "renewed here. Sign in with your own OAuth client.",
            )
        }
        val token = postToken(
            "grant_type" to "refresh_token",
            "client_id" to credentials.clientId,
            "client_secret" to credentials.clientSecret,
            "refresh_token" to credentials.refreshToken,
        )
        return credentials.copy(
            accessToken = token.accessToken,
            refreshToken = token.refreshToken.ifEmpty { credentials.refreshToken },
            tokenType = token.tokenType,
            expiryIso = expiryOf(token),
        )
    }

    private fun expiryOf(token: TokenResponse): String =
        if (token.expiresIn > 0) clock().plusSeconds(token.expiresIn).toString() else ""

    private suspend fun postToken(vararg fields: Pair<String, String>): TokenResponse {
        val form = FormBody.Builder()
        for ((name, value) in fields) if (value.isNotEmpty()) form.add(name, value)
        val request = Request.Builder().url(tokenEndpoint).post(form.build()).build()
        val (status, body) = try {
            http.executeCancellable(request) { it.code to it.body?.string().orEmpty() }
        } catch (e: IOException) {
            throw StorageProviderException(StorageErrorKind.NETWORK, "Could not reach Google sign-in: ${e.message}", e)
        }
        if (status != 200) throw tokenError(status, body)
        // Parser messages quote their input, which here contains secrets, so they are dropped.
        return decodeOrNull<TokenResponse>(body)?.takeIf { it.accessToken.isNotEmpty() }
            ?: throw StorageProviderException(StorageErrorKind.NETWORK, "Unexpected response from Google sign-in")
    }

    private fun tokenError(status: Int, body: String): StorageProviderException {
        val error = decodeOrNull<TokenError>(body) ?: TokenError()
        val detail = listOf(error.error, error.description).filter { it.isNotEmpty() }.joinToString(": ")
            .ifEmpty { "HTTP $status" }
        return when {
            error.error == "invalid_grant" -> StorageProviderException(
                StorageErrorKind.AUTH,
                "Google Drive sign-in has expired or was revoked. Sign in again. ($detail)",
            )
            error.error in CLIENT_ERRORS ->
                StorageProviderException(StorageErrorKind.AUTH, "Google rejected the OAuth client ($detail)")
            status == 429 ->
                StorageProviderException(StorageErrorKind.RATE_LIMITED, "Google sign-in is rate limited ($detail)")
            status == 408 || status >= 500 ->
                StorageProviderException(StorageErrorKind.NETWORK, "Google sign-in is unavailable ($detail)")
            else -> StorageProviderException(StorageErrorKind.OTHER, "Google sign-in failed ($detail)")
        }
    }

    private inline fun <reified T> decodeOrNull(body: String): T? = try {
        TOKEN_JSON.decodeFromString<T>(body)
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private companion object {
        val TOKEN_JSON = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
        }
        val CLIENT_ERRORS = setOf("invalid_client", "unauthorized_client", "deleted_client", "admin_policy_enforced")
    }
}

/** rclone stores scopes comma-separated and without the URL prefix, e.g. `drive`. */
private fun toRcloneScope(scope: String): String =
    scope.ifEmpty { DRIVE_SCOPE }.split(' ').filter { it.isNotEmpty() }
        .joinToString(",") { it.removePrefix("https://www.googleapis.com/auth/") }

/** See [DriveOAuthClient.parseRedirectUrl]. */
internal fun parseOAuthRedirect(url: String, expectedState: String): OAuthRedirectResult? {
    val query = url.trim().substringAfter('?', "").substringBefore('#')
    val params = HashMap<String, String>()
    for (pair in query.split('&')) {
        val value = try {
            // The overload taking a Charset is missing on Android 11.
            URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
        } catch (_: IllegalArgumentException) {
            return null
        }
        params.putIfAbsent(pair.substringBefore('='), value)
    }
    if (expectedState.isEmpty() || params["state"] != expectedState) return null
    val error = params["error"].orEmpty()
    val code = params["code"].orEmpty()
    return when {
        error.isNotEmpty() -> OAuthRedirectResult.Denied(error)
        code.isNotEmpty() -> OAuthRedirectResult.Success(code)
        else -> null
    }
}

@Serializable
private class TokenResponse(
    @SerialName("access_token") val accessToken: String = "",
    @SerialName("refresh_token") val refreshToken: String = "",
    @SerialName("token_type") val tokenType: String = "Bearer",
    @SerialName("expires_in") val expiresIn: Long = 0,
    @SerialName("scope") val scope: String = "",
)

@Serializable
private class TokenError(
    @SerialName("error") val error: String = "",
    @SerialName("error_description") val description: String = "",
)
