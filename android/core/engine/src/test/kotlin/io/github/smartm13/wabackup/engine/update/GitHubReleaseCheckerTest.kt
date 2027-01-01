package io.github.smartm13.wabackup.engine.update

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.io.path.readBytes
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class GitHubReleaseCheckerTest {
    @TempDir
    lateinit var dir: Path

    private val server = MockWebServer()
    private val responses = HashMap<String, MockResponse>()
    private lateinit var checker: GitHubReleaseChecker

    private val apkName = "wa-backup-tool-v0.2.0-android.apk"
    private val apk = ByteArray(300_000) { (it * 31 % 251).toByte() }
    private val apkSha256 = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }
    private val dest: Path get() = dir.resolve("updates").resolve(apkName)
    private val part: Path get() = dest.resolveSibling("$apkName.part")

    @BeforeEach
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                responses[request.path] ?: MockResponse().setResponseCode(404)
        }
        server.start()
        checker = GitHubReleaseChecker(server.url("/").toString())
    }

    @AfterEach
    fun stop() = server.shutdown()

    private fun asset(name: String, size: Int = 10) =
        """{"name":"$name","size":$size,"browser_download_url":"${server.url("/dl/$name")}","uploader":{"id":1}}"""

    private fun publish(
        tag: String = "v0.2.0",
        assets: List<String> = listOf(asset("SHA256SUMS.txt"), asset(apkName, apk.size)),
        flags: String = """"draft":false,"prerelease":false""",
    ) {
        responses[LATEST] = MockResponse().setBody(
            """{"tag_name":"$tag","name":"WA Backup Tool $tag","body":"## Changes\n- Faster","html_url":"https://github.com/r/$tag",""" +
                """$flags,"assets":[${assets.joinToString()}]}""",
        )
    }

    private fun serveApk(bytes: ByteArray = apk, checksums: String? = "$apkSha256  $apkName\n") {
        responses["/dl/$apkName"] = MockResponse().setBody(Buffer().write(bytes))
        if (checksums != null) responses["/dl/SHA256SUMS.txt"] = MockResponse().setBody(checksums)
    }

    private fun update(checksumUrl: String? = server.url("/dl/SHA256SUMS.txt").toString()) = ReleaseUpdateInfo(
        tagName = "v0.2.0",
        versionName = "0.2.0",
        releaseName = "WA Backup Tool v0.2.0",
        releaseNotes = "",
        htmlUrl = "",
        apkAssetName = apkName,
        apkDownloadUrl = server.url("/dl/$apkName").toString(),
        apkSizeBytes = apk.size.toLong(),
        checksumUrl = checksumUrl,
    )

    private suspend fun failure(block: suspend () -> Unit): IOException {
        try {
            block()
        } catch (e: IOException) {
            return e
        }
        return fail("Expected an IOException")
    }

    // ---- Versions ----

    @Test
    fun `a higher version is newer`() {
        assertTrue(compareSemver("0.1.0", "v0.1.1") < 0)
        assertTrue(compareSemver("0.1.0", "0.2.0") < 0)
        assertTrue(compareSemver("0.9.0", "0.10.0") < 0)
        assertTrue(isNewerVersion("0.1.0", "V1.0.0"))
    }

    @Test
    fun `the same or a lower version is not newer`() {
        assertEquals(0, compareSemver("0.1.0", "v0.1.0"))
        assertEquals(0, compareSemver("v1.2", "1.2.0+build.7"))
        assertTrue(compareSemver("0.2.0", "v0.1.9") > 0)
        assertTrue(compareSemver("0.10.0", "0.9.0") > 0)
        assertFalse(isNewerVersion("0.1.0", "v0.1.0"))
        assertFalse(isNewerVersion("0.1.0", "nightly"))
    }

    @Test
    fun `a pre-release comes before its release`() {
        assertTrue(isNewerVersion("0.2.0-rc.1", "v0.2.0"))
        assertFalse(isNewerVersion("0.2.0", "v0.2.0-rc.1"))
        assertTrue(isNewerVersion("0.1.0", "v0.2.0-rc.1"))
        assertTrue(isNewerVersion("0.2.0-rc.2", "0.2.0-rc.10"))
        assertTrue(isNewerVersion("0.2.0-rc", "0.2.0-rc.1"))
    }

    // ---- Checking ----

    @Test
    fun `finds a newer release with its apk and checksums`() = runBlocking {
        publish()

        val update = checker.checkLatestRelease("0.1.0")

        assertEquals(
            ReleaseUpdateInfo(
                tagName = "v0.2.0",
                versionName = "0.2.0",
                releaseName = "WA Backup Tool v0.2.0",
                releaseNotes = "## Changes\n- Faster",
                htmlUrl = "https://github.com/r/v0.2.0",
                apkAssetName = apkName,
                apkDownloadUrl = server.url("/dl/$apkName").toString(),
                apkSizeBytes = apk.size.toLong(),
                checksumUrl = server.url("/dl/SHA256SUMS.txt").toString(),
            ),
            update,
        )
        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("application/vnd.github+json", request.getHeader("Accept"))
        assertEquals("wa-backup-tool-android", request.getHeader("User-Agent"))
    }

    @Test
    fun `prefers the android apk and its own checksum file`() = runBlocking {
        publish(assets = listOf(asset("other.apk"), asset("other.apk.sha256"), asset(apkName), asset("$apkName.sha256")))

        val update = checker.checkLatestRelease("0.1.0")!!

        assertEquals(apkName, update.apkAssetName)
        assertEquals(server.url("/dl/$apkName.sha256").toString(), update.checksumUrl)
    }

    @Test
    fun `accepts null texts and a release without checksums`() = runBlocking {
        responses[LATEST] = MockResponse().setBody(
            """{"tag_name":"v0.2.0","name":null,"body":null,"assets":[${asset("app.apk")}]}""",
        )

        val update = checker.checkLatestRelease("0.1.0")!!

        assertEquals("v0.2.0", update.releaseName)
        assertEquals("", update.releaseNotes)
        assertNull(update.checksumUrl)
    }

    @Test
    fun `returns null when up to date`() = runBlocking {
        publish()
        assertNull(checker.checkLatestReleaseOrThrow("0.2.0"))
        assertNull(checker.checkLatestReleaseOrThrow("0.3.0"))
    }

    @Test
    fun `returns null when nothing has been released`() = runBlocking {
        assertNull(checker.checkLatestRelease("0.1.0"))
        assertNull(checker.checkLatestReleaseOrThrow("0.1.0"))
    }

    @Test
    fun `ignores drafts, pre-releases and releases without an apk`() = runBlocking {
        publish(flags = """"draft":true,"prerelease":false""")
        assertNull(checker.checkLatestReleaseOrThrow("0.1.0"))
        publish(flags = """"draft":false,"prerelease":true""")
        assertNull(checker.checkLatestReleaseOrThrow("0.1.0"))
        publish(assets = listOf(asset("SHA256SUMS.txt")))
        assertNull(checker.checkLatestReleaseOrThrow("0.1.0"))
    }

    @Test
    fun `a failed check is silent or reported, depending on who asked`() = runBlocking {
        val failures = listOf(
            MockResponse().setResponseCode(500),
            MockResponse().setBody("<html>"),
            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START),
        )
        for (response in failures) {
            responses[LATEST] = response
            assertNull(checker.checkLatestRelease("0.1.0"))
            assertNotNull(failure { checker.checkLatestReleaseOrThrow("0.1.0") })
        }
    }

    @Test
    fun `explains the rate limit`() = runBlocking {
        responses[LATEST] = MockResponse().setResponseCode(403).setHeader("X-RateLimit-Remaining", "0")
        assertTrue("Try again later" in failure { checker.checkLatestReleaseOrThrow("0.1.0") }.message!!)
    }

    // ---- Downloading ----

    @Test
    fun `downloads and verifies an apk`() = runBlocking {
        serveApk(checksums = "${"0".repeat(64)}  other.apk\n${apkSha256.uppercase()} *$apkName\n")
        val progress = ArrayList<Pair<Long, Long>>()

        val file = checker.downloadAndVerifyApk(update(), dest) { done, total -> progress += done to total }

        assertEquals(dest, file)
        assertArrayEquals(apk, file.readBytes())
        assertFalse(Files.exists(part))
        assertEquals(0L to apk.size.toLong(), progress.first())
        assertEquals(apk.size.toLong() to apk.size.toLong(), progress.last())
        assertEquals(progress.sortedBy { it.first }, progress)
    }

    @Test
    fun `accepts a checksum file with only a hash`() = runBlocking {
        serveApk(checksums = "$apkSha256\n")
        assertArrayEquals(apk, checker.downloadAndVerifyApk(update(), dest).readBytes())
    }

    @Test
    fun `downloads without verification when the release has no checksums`() = runBlocking {
        serveApk(checksums = null)
        assertArrayEquals(apk, checker.downloadAndVerifyApk(update(checksumUrl = null), dest).readBytes())
    }

    @Test
    fun `rejects a tampered apk and deletes it`() = runBlocking {
        serveApk(bytes = apk.copyOf().also { it[150_000] = (it[150_000] + 1).toByte() })

        val error = failure { checker.downloadAndVerifyApk(update(), dest) }

        assertEquals("APK SHA-256 checksum mismatch", error.message)
        assertFalse(Files.exists(part))
        assertFalse(Files.exists(dest))
    }

    @Test
    fun `does not download an apk that cannot be verified`() = runBlocking {
        serveApk(checksums = "$apkSha256  other.apk\n")
        failure { checker.downloadAndVerifyApk(update(), dest) }
        serveApk(checksums = null)
        responses.remove("/dl/SHA256SUMS.txt")
        failure { checker.downloadAndVerifyApk(update(), dest) }

        val paths = List(server.requestCount) { server.takeRequest().path }
        assertEquals(listOf("/dl/SHA256SUMS.txt", "/dl/SHA256SUMS.txt"), paths)
        assertFalse(Files.exists(dest))
    }

    @Test
    fun `deletes the partial file when the connection breaks`() = runBlocking {
        serveApk()
        responses["/dl/$apkName"] = MockResponse().setBody(Buffer().write(apk))
            .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)

        failure { checker.downloadAndVerifyApk(update(), dest) }

        assertFalse(Files.exists(part))
        assertFalse(Files.exists(dest))
    }

    private companion object {
        const val LATEST = "/repos/smartm13/wa-backup-tool/releases/latest"
    }
}
