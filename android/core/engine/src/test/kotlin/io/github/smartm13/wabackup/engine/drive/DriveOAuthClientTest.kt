package io.github.smartm13.wabackup.engine.drive

import io.github.smartm13.wabackup.engine.api.OAuthRedirectResult
import io.github.smartm13.wabackup.engine.api.StorageErrorKind
import io.github.smartm13.wabackup.engine.api.StorageProviderException
import io.github.smartm13.wabackup.engine.oauth.DRIVE_SCOPE
import io.github.smartm13.wabackup.engine.oauth.DriveOAuthClient
import io.github.smartm13.wabackup.engine.oauth.LoopbackOAuthWaiter
import io.github.smartm13.wabackup.engine.oauth.PkceChallenge
import io.github.smartm13.wabackup.engine.oauth.TokenManager
import io.github.smartm13.wabackup.format.DriveCredentials
import java.net.HttpURLConnection
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class DriveOAuthClientTest {
    private val now = Instant.parse("2027-01-01T00:00:00Z")
    private val server = MockWebServer()
    private lateinit var client: DriveOAuthClient

    @BeforeEach
    fun start() {
        server.start()
        client = DriveOAuthClient(tokenEndpoint = server.url("/token").toString(), clock = { now })
    }

    @AfterEach
    fun stop() = server.shutdown()

    private fun credentials(expiry: String = "2027-01-01T01:00:00Z") = DriveCredentials(
        remoteName = "gdrive",
        clientId = "client",
        clientSecret = "secret",
        accessToken = "old",
        refreshToken = "refresh",
        expiryIso = expiry,
        rootFolderId = "keep-me",
    )

    private fun tokenResponse(accessToken: String, extra: String = "") =
        FakeDrive.json("""{"access_token":"$accessToken","expires_in":3600,"token_type":"Bearer"$extra}""")

    private fun form(): Map<String, String> {
        val body = server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8()
        val url = "http://form/?$body".toHttpUrl()
        return url.queryParameterNames.associateWith { url.queryParameter(it)!! }
    }

    private suspend fun failure(block: suspend () -> Unit): StorageProviderException {
        try {
            block()
        } catch (e: StorageProviderException) {
            return e
        }
        return fail("Expected a StorageProviderException")
    }

    // ---- Authorisation URL and redirect ----

    @Test
    fun `pkce matches the RFC 7636 example and is unique per attempt`() {
        assertEquals(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            PkceChallenge.challengeFor("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"),
        )
        val first = PkceChallenge.generate()
        val second = PkceChallenge.generate()
        assertTrue(first.codeVerifier.matches(Regex("[A-Za-z0-9_-]{43}")))
        assertFalse(first.codeVerifier == second.codeVerifier || first.state == second.state)
        assertFalse(first.codeVerifier in first.toString())
    }

    @Test
    fun `authorization url has every required parameter`() {
        val pkce = PkceChallenge.generate()
        val url = client.buildAuthorizationUrl("my client", "http://127.0.0.1:5000/", pkce).toHttpUrl()
        assertEquals("https://accounts.google.com/o/oauth2/v2/auth", url.newBuilder().query(null).build().toString())
        val expected = mapOf(
            "client_id" to "my client",
            "redirect_uri" to "http://127.0.0.1:5000/",
            "response_type" to "code",
            "scope" to "https://www.googleapis.com/auth/drive",
            "access_type" to "offline",
            "prompt" to "consent",
            "code_challenge" to pkce.codeChallengeS256,
            "code_challenge_method" to "S256",
            "state" to pkce.state,
        )
        assertEquals(expected, url.queryParameterNames.associateWith { url.queryParameter(it) })
    }

    @Test
    fun `redirect parsing handles success, denial and foreign urls`() {
        val pasted = "  http://127.0.0.1:5000/?state=s1&code=4%2F0Ab%2Bc&scope=x#frag\n"
        assertEquals("4/0Ab+c", (client.parseRedirectUrl(pasted, "s1") as OAuthRedirectResult.Success).code)
        assertEquals("c", (client.parseRedirectUrl("/?code=c&state=s1", "s1") as OAuthRedirectResult.Success).code)
        assertEquals(
            OAuthRedirectResult.Denied("access_denied"),
            client.parseRedirectUrl("http://127.0.0.1:5000/?error=access_denied&state=s1", "s1"),
        )
        for (other in listOf("/?code=c&state=other", "/?code=c", "/?state=s1", "/favicon.ico", "", "/?code=%zz&state=s1")) {
            assertNull(client.parseRedirectUrl(other, "s1"), other)
        }
    }

    // ---- Token endpoint ----

    @Test
    fun `code exchange produces rclone compatible credentials`() = runBlocking {
        server.enqueue(tokenResponse("access", ""","refresh_token":"refresh","scope":"$DRIVE_SCOPE""""))
        val result = client.exchangeAuthorizationCode("id", "secret", "the/code", "http://127.0.0.1:1/", "verifier", "gdrive")
        assertEquals(
            DriveCredentials(
                remoteName = "gdrive",
                clientId = "id",
                clientSecret = "secret",
                accessToken = "access",
                refreshToken = "refresh",
                expiryIso = "2027-01-01T01:00:00Z",
                scope = "drive",
            ),
            result,
        )
        val expectedForm = mapOf(
            "grant_type" to "authorization_code",
            "client_id" to "id",
            "client_secret" to "secret",
            "code" to "the/code",
            "redirect_uri" to "http://127.0.0.1:1/",
            "code_verifier" to "verifier",
        )
        assertEquals(expectedForm, form())
    }

    @Test
    fun `refresh keeps the refresh token and other settings`() = runBlocking {
        server.enqueue(tokenResponse("new"))
        val refreshed = client.refreshAccessToken(credentials())
        assertEquals(credentials().copy(accessToken = "new", expiryIso = "2027-01-01T01:00:00Z"), refreshed)
        assertEquals("refresh_token", form()["grant_type"])
    }

    @Test
    fun `sign-in problems map to AUTH and outages do not`() = runBlocking {
        server.enqueue(FakeDrive.json("""{"error":"invalid_grant","error_description":"Revoked"}""").setResponseCode(400))
        assertEquals(StorageErrorKind.AUTH, failure { client.refreshAccessToken(credentials()) }.kind)
        assertEquals(StorageErrorKind.AUTH, failure { client.refreshAccessToken(credentials().copy(clientId = "")) }.kind)
        assertEquals(StorageErrorKind.AUTH, failure { client.refreshAccessToken(credentials().copy(refreshToken = "")) }.kind)
        assertEquals(1, server.requestCount)

        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(StorageErrorKind.NETWORK, failure { client.refreshAccessToken(credentials()) }.kind)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertEquals(StorageErrorKind.NETWORK, failure { client.refreshAccessToken(credentials()) }.kind)
    }

    // ---- TokenManager ----

    @Test
    fun `parallel 401s refresh once and save the result`() = runBlocking {
        server.enqueue(tokenResponse("new").setBodyDelay(200, TimeUnit.MILLISECONDS))
        val store = MemoryAuthStore(credentials())
        // Two managers, as when two providers use the same remote.
        val managers = List(2) { TokenManager(store, client) { now } }
        val tokens = withContext(Dispatchers.IO) {
            List(16) { async { managers[it % 2].refreshRejected("gdrive", "old").accessToken } }.awaitAll()
        }
        assertEquals(setOf("new"), tokens.toSet())
        assertEquals(1, server.requestCount)
        assertEquals(listOf("new"), store.saves.map { it.accessToken })
    }

    @Test
    fun `tokens are refreshed five minutes early`() = runBlocking {
        suspend fun tokenFor(expiry: String) =
            TokenManager(MemoryAuthStore(credentials(expiry)), client) { now }.credentials("gdrive").accessToken

        assertEquals("old", tokenFor("2027-01-01T00:06:00Z"))
        assertEquals("old", tokenFor("2027-01-01T05:36:00.123456789+05:30"))
        assertEquals("old", tokenFor(""))
        assertEquals("old", tokenFor("0001-01-01T00:00:00Z"))
        assertEquals(0, server.requestCount)
        server.enqueue(tokenResponse("new"))
        assertEquals("new", tokenFor("2027-01-01T00:04:00Z"))
        // The old token still works for a while, so an outage is harmless.
        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals("old", tokenFor("2027-01-01T00:04:00Z"))
        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(StorageErrorKind.NETWORK, failure { tokenFor("2026-12-31T23:00:00Z") }.kind)
    }

    @Test
    fun `an unknown remote is an AUTH error`() = runBlocking {
        assertEquals(StorageErrorKind.AUTH, failure { TokenManager(MemoryAuthStore(), client).credentials("x") }.kind)
    }

    /** Refreshes the token "old" and calls [meanwhile] while Google is still answering. */
    private suspend fun refreshWhile(store: MemoryAuthStore, meanwhile: suspend () -> Unit): Result<DriveCredentials> = coroutineScope {
        server.enqueue(tokenResponse("stale").setBodyDelay(500, TimeUnit.MILLISECONDS))
        val refresh = async(Dispatchers.IO) { runCatching { TokenManager(store, client) { now }.refreshRejected("gdrive", "old") } }
        withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS)!! }
        meanwhile()
        refresh.await()
    }

    @Test
    fun `a refresh never overwrites a newer sign-in`() = runBlocking {
        for (reconnected in listOf(
            credentials().copy(accessToken = "newer", refreshToken = "refresh2"),
            credentials().copy(accessToken = "newer", clientId = "client2"),
        )) {
            val store = MemoryAuthStore(credentials())
            assertEquals(reconnected, refreshWhile(store) { store.save(reconnected) }.getOrThrow())
            assertEquals(reconnected, store.load("gdrive"))
        }
    }

    @Test
    fun `a refresh never brings back a deleted remote`() = runBlocking {
        val store = MemoryAuthStore(credentials())
        val error = refreshWhile(store) { store.delete("gdrive") }.exceptionOrNull() as StorageProviderException
        assertEquals(StorageErrorKind.AUTH, error.kind)
        assertNull(store.load("gdrive"))
    }

    @Test
    fun `a refresh keeps settings edited meanwhile`() = runBlocking {
        val store = MemoryAuthStore(credentials())
        refreshWhile(store) { store.save(credentials().copy(rootFolderId = "edited")) }.getOrThrow()
        assertEquals("edited" to "stale", store.load("gdrive")!!.let { it.rootFolderId to it.accessToken })
    }

    // ---- LoopbackOAuthWaiter ----

    private suspend fun get(url: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        connection.readTimeout = 10_000 // fail rather than hang
        val status = connection.responseCode
        status to (if (status == 200) connection.inputStream else connection.errorStream).use { it.readBytes().toString(Charsets.UTF_8) }
    }

    @Test
    fun `loopback waiter ignores noise and returns the matching redirect`() = runBlocking {
        LoopbackOAuthWaiter().use { waiter ->
            assertTrue(waiter.redirectUri.matches(Regex("http://127\\.0\\.0\\.1:\\d+/")))
            val result = async { waiter.awaitRedirect("good", 20_000) }
            // Browsers open speculative connections that never send anything.
            Socket("127.0.0.1", waiter.redirectUri.toHttpUrl().port).use {
                assertEquals(404, get("${waiter.redirectUri}favicon.ico").first)
                assertEquals(404, get("${waiter.redirectUri}?code=evil&state=bad").first)
                assertFalse(result.isCompleted)
                val (status, page) = get("${waiter.redirectUri}?state=good&code=the-code")
                assertEquals(200, status)
                assertTrue("Sign-in complete \u2014 return to WA Backup Tool" in page)
                assertEquals("the-code", (result.await() as OAuthRedirectResult.Success).code)
            }
        }
    }

    @Test
    fun `slow clients are limited in number and total time`() = runBlocking {
        LoopbackOAuthWaiter(clientDeadlineMs = 1_500).use { waiter ->
            val result = async { waiter.awaitRedirect("good", 20_000) }
            val port = waiter.redirectUri.toHttpUrl().port
            val sockets = List(4) { Socket("127.0.0.1", port) }
            val dripping = launch(Dispatchers.IO) {
                // A timeout per read would never fire.
                while (isActive) {
                    sockets.forEach { runCatching { it.getOutputStream().write('x'.code) } }
                    delay(50)
                }
            }
            try {
                val started = System.nanoTime()
                assertEquals(200, get("${waiter.redirectUri}?state=good&code=c").first)
                val waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                assertTrue(waitedMs >= 1_000, "a fifth client must wait for a free slot, but took $waitedMs ms")
                assertEquals("c", (result.await() as OAuthRedirectResult.Success).code)
            } finally {
                dripping.cancel()
                sockets.forEach(Socket::close)
            }
        }
    }

    @Test
    fun `stopping the loopback waiter disconnects its clients`() = runBlocking {
        for (stop in listOf<suspend (LoopbackOAuthWaiter, Deferred<*>) -> Unit>({ w, _ -> w.close() }, { _, wait -> wait.cancel() })) {
            LoopbackOAuthWaiter(clientDeadlineMs = 60_000).use { waiter ->
                val waiting = async { runCatching { waiter.awaitRedirect("s", 60_000) } }
                Socket("127.0.0.1", waiter.redirectUri.toHttpUrl().port).use { socket ->
                    delay(500) // until it has been accepted
                    stop(waiter, waiting)
                    socket.soTimeout = 5_000
                    val end = withContext(Dispatchers.IO) {
                        try {
                            socket.getInputStream().read()
                        } catch (_: SocketException) {
                            -1 // reset rather than closed
                        }
                    }
                    assertEquals(-1, end)
                    withTimeout(5_000) { waiting.join() }
                }
            }
        }
    }

    @Test
    fun `loopback waiter reports denial and timeout`() = runBlocking {
        LoopbackOAuthWaiter().use { waiter ->
            assertEquals(OAuthRedirectResult.TimedOut, waiter.awaitRedirect("s", 100))
            val result = async { waiter.awaitRedirect("s", 20_000) }
            get("${waiter.redirectUri}?error=access_denied&state=s")
            assertEquals(OAuthRedirectResult.Denied("access_denied"), result.await())
        }
    }

    @Test
    fun `loopback waiter stops when cancelled or closed`() = runBlocking {
        val waiter = LoopbackOAuthWaiter()
        val cancelled = async { waiter.awaitRedirect("s", 60_000) }
        delay(100)
        withTimeout(5_000) { cancelled.cancelAndJoin() }

        val closed = async { runCatching { waiter.awaitRedirect("s", 60_000) } }
        delay(100)
        waiter.close()
        assertTrue(withTimeout(5_000) { closed.await() }.exceptionOrNull() is CancellationException)
    }
}
