package io.github.smartm13.wabackup.engine.drive

import io.github.smartm13.wabackup.engine.api.ShardIssueKind
import io.github.smartm13.wabackup.engine.api.StorageErrorKind
import io.github.smartm13.wabackup.engine.api.StorageProviderException
import io.github.smartm13.wabackup.engine.api.UploadSession
import io.github.smartm13.wabackup.engine.oauth.DriveOAuthClient
import io.github.smartm13.wabackup.engine.oauth.TokenManager
import io.github.smartm13.wabackup.format.BackupState
import io.github.smartm13.wabackup.format.BackupStatus
import io.github.smartm13.wabackup.format.DriveCredentials
import io.github.smartm13.wabackup.format.FormatJson
import io.github.smartm13.wabackup.format.Manifest
import io.github.smartm13.wabackup.format.ShardInfo
import io.github.smartm13.wabackup.format.md5Hex
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class GoogleDriveProviderTest {
    @TempDir
    lateinit var temp: Path

    private val drive = FakeDrive()
    private val sessions = MemorySessionStore()
    private val sink = RecordingSink()
    private val content = Random(7).nextBytes(2 * CHUNK + 1000)
    private val md5 = md5Hex(content)

    @AfterEach
    fun stop() = drive.close()

    private fun provider(
        credentials: DriveCredentials = CREDENTIALS,
        store: MemoryAuthStore = MemoryAuthStore(credentials),
        maxRetries: Int = 4,
    ) = GoogleDriveProvider(
        config = DriveProviderConfig("gdrive"),
        tokenManager = TokenManager(store, DriveOAuthClient(tokenEndpoint = drive.server.url("/token").toString())),
        sessionStore = sessions,
        apiBaseUrl = drive.apiUrl,
        uploadBaseUrl = drive.uploadUrl,
        chunkSizeBytes = CHUNK.toLong(),
        retryPolicy = RetryPolicy(maxRetries, initialBackoffMs = 1, maxBackoffMs = 2),
        listingRetryDelayMs = 1,
    )

    private fun localFile(bytes: ByteArray = content): Path = Files.write(temp.resolve("shard.tar"), bytes)

    private suspend fun failure(block: suspend () -> Unit): StorageProviderException {
        try {
            block()
        } catch (e: StorageProviderException) {
            return e
        }
        return fail("Expected a StorageProviderException")
    }

    /** Answers the first [times] requests matching [predicate] with [response]. */
    private fun inject(times: Int = 1, predicate: (RecordedRequest) -> Boolean, response: (RecordedRequest) -> MockResponse) {
        val left = AtomicInteger(times)
        drive.intercept = { if (predicate(it) && left.getAndDecrement() > 0) response(it) else null }
    }

    private fun RecordedRequest.isPut(rangeStart: String) =
        method == "PUT" && getHeader("Content-Range").orEmpty().startsWith("bytes $rangeStart")

    private fun ranges(): List<String?> = drive.requests.filter { it.method == "PUT" }.map { it.getHeader("Content-Range") }

    // ---- Configuration and paths ----

    @Test
    fun `config json is identical to the CLI and holds no secrets`() {
        assertEquals(
            """{"remote_name":"gdrive","chunk_size":"64M","retries":5,"low_level_retries":10}""",
            provider().configJson(),
        )
        assertEquals("gdrive", provider().providerType)
        assertEquals(64L shl 20, DriveProviderConfig("x").chunkBytes())
        assertEquals(128L shl 20, DriveProviderConfig("x", "128Mi").chunkBytes())
        assertEquals(512L shl 10, DriveProviderConfig("x", "600").chunkBytes())
        assertEquals("a/b/c", provider().join("/a/", "b", "", "/c"))
        assertEquals("b", provider().join("", "b"))
    }

    @Test
    fun `paths resolve with or without the remote prefix and with quotes`() = runBlocking {
        val folder = drive.addFolder("It's a \\ folder")
        drive.addFile("f.txt", folder.id, "hi".toByteArray())
        assertArrayEquals("hi".toByteArray(), provider().readBytes("gdrive:It's a \\ folder/f.txt"))
        assertTrue(provider().exists("/It's a \\ folder/f.txt"))
        assertFalse(provider().exists("It's a \\ folder/other"))
        assertNull(provider().readBytes("nowhere/f.txt"))
        assertEquals(emptyList<String>(), provider().listDirs("nowhere"))
    }

    @Test
    fun `parallel workers create each folder once`() = runBlocking {
        val provider = provider()
        withContext(Dispatchers.IO) { List(12) { async { provider.ensureDir("Wa/B1/shards") } }.awaitAll() }
        assertEquals(listOf("Wa", "B1", "shards"), drive.nodes.map { it.name })
    }

    @Test
    fun `a folder deleted behind our back is created again`() = runBlocking {
        val provider = provider()
        provider.ensureDir("Wa/B1")
        drive.nodes.clear()
        provider.writeBytes("Wa/B1/x.json", "1".toByteArray())
        assertEquals(listOf("Wa", "B1", "x.json"), drive.nodes.map { it.name })
    }

    @Test
    fun `root folder and shared drive settings are respected`() = runBlocking {
        drive.addFolder("inside", drive.addFolder("custom-root").id)
        assertEquals(listOf("inside"), provider(CREDENTIALS.copy(rootFolderId = "id1")).listDirs(""))
        assertEquals(listOf("inside"), provider(CREDENTIALS.copy(teamDrive = "id1")).listDirs(""))
        val url = drive.requests.last().requestUrl!!
        assertEquals("id1", url.queryParameter("driveId"))
        assertEquals("true", url.queryParameter("supportsAllDrives"))
        assertEquals("true", url.queryParameter("includeItemsFromAllDrives"))
    }

    // ---- Uploads ----

    @Test
    fun `upload sends aligned chunks and forgets the session`() = runBlocking {
        provider().uploadFile(localFile(), "Wa/shard.tar", md5, "job/shard.tar", sink)
        val total = content.size
        val expected = listOf(
            "bytes 0-${CHUNK - 1}/$total",
            "bytes $CHUNK-${2 * CHUNK - 1}/$total",
            "bytes ${2 * CHUNK}-${total - 1}/$total",
        )
        assertEquals(expected, ranges())
        assertArrayEquals(content, drive.files("shard.tar").single().content)
        assertEquals(total.toLong(), sink.deltas.sum())
        assertTrue(sessions.sessions.isEmpty())
    }

    @Test
    fun `308 without Range resends from zero`() = runBlocking {
        inject(predicate = { it.isPut("0-") }) { MockResponse().setResponseCode(308) }
        provider().uploadFile(localFile(), "shard.tar", md5, "", sink)
        assertEquals(2, ranges().count { it!!.startsWith("bytes 0-") })
        assertArrayEquals(content, drive.files("shard.tar").single().content)
        assertTrue(sink.deltas.any { it == -CHUNK.toLong() })
        assertEquals(content.size.toLong(), sink.deltas.sum())
    }

    @Test
    fun `308 with a partial Range continues after the stored bytes`() = runBlocking {
        val stored = 1000
        inject(predicate = { it.isPut("0-") }) {
            drive.sessions.getValue("s1").received.write(content, 0, stored)
            MockResponse().setResponseCode(308).setHeader("Range", "bytes=0-${stored - 1}")
        }
        provider().uploadFile(localFile(), "shard.tar", md5, "", sink)
        assertTrue(ranges()[1]!!.startsWith("bytes $stored-"))
        assertArrayEquals(content, drive.files("shard.tar").single().content)
        assertEquals(content.size.toLong(), sink.deltas.sum())
    }

    @Test
    fun `a dropped connection is recovered with a status query`() = runBlocking {
        inject(predicate = { it.isPut("$CHUNK-") }) {
            drive.sessions.getValue("s1").received.write(content, CHUNK, 5000)
            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        }
        provider().uploadFile(localFile(), "shard.tar", md5, "", sink)
        assertEquals("bytes */${content.size}", ranges()[2])
        assertTrue(ranges()[3]!!.startsWith("bytes ${CHUNK + 5000}-"))
        assertArrayEquals(content, drive.files("shard.tar").single().content)
        assertEquals(content.size.toLong(), sink.deltas.sum())
    }

    @Test
    fun `a stored session continues after a restart`() = runBlocking {
        val uri = drive.openSession(FakeDrive.Session("shard.tar", "root", null, content.size))
        drive.sessions.getValue("s1").received.write(content, 0, CHUNK)
        sessions.put(UploadSession("job/shard.tar", "job", uri, content.size.toLong(), md5.uppercase(), 0, 0))
        provider().uploadFile(localFile(), "shard.tar", md5, "job/shard.tar", sink)
        assertEquals("bytes */${content.size}", ranges().first())
        assertEquals(0, drive.count("POST", "/upload/"))
        assertEquals((content.size - CHUNK).toLong(), sink.deltas.sum())
        assertArrayEquals(content, drive.files("shard.tar").single().content)
    }

    @Test
    fun `a stored session for different content is not used`() = runBlocking {
        val uri = drive.openSession(FakeDrive.Session("shard.tar", "root", null, content.size))
        sessions.put(UploadSession("job/shard.tar", "job", uri, content.size.toLong(), "0".repeat(32), 0, 0))
        provider().uploadFile(localFile(), "shard.tar", md5, "job/shard.tar", sink)
        assertEquals(1, drive.count("POST", "/upload/"))
        assertEquals(0, drive.count("PUT", "/session/s1"))
    }

    @Test
    fun `an expired session is replaced`() = runBlocking {
        inject(predicate = { it.isPut("$CHUNK-") }) { FakeDrive.error(410, "gone") }
        provider().uploadFile(localFile(), "shard.tar", md5, "job/shard.tar", sink)
        assertEquals(2, drive.count("POST", "/upload/"))
        assertArrayEquals(content, drive.files("shard.tar").single().content)
        assertEquals(content.size.toLong(), sink.deltas.sum())
        assertTrue(sessions.sessions.isEmpty())
    }

    /** As after a crash: the session is gone, and the first listing does not show [stored] yet. */
    private suspend fun resumeWithExpiredSession(stored: ByteArray) {
        drive.addFile("shard.tar", "root", stored)
        val uri = drive.server.url("/session/gone").toString()
        sessions.put(UploadSession("job/shard.tar", "job", uri, content.size.toLong(), md5, 0, 0))
        inject(predicate = { "name = 'shard.tar'" in it.requestUrl!!.queryParameter("q").orEmpty() }) {
            FakeDrive.json("""{"files":[]}""")
        }
        provider().uploadFile(localFile(), "shard.tar", md5, "job/shard.tar", sink)
        assertArrayEquals(content, drive.files("shard.tar").single().content)
        assertTrue(sessions.sessions.isEmpty())
    }

    @Test
    fun `an upload that completed before its session expired is adopted`() = runBlocking {
        resumeWithExpiredSession(content)
        assertEquals(0, drive.count("POST", "") + drive.count("PATCH", ""))
        assertTrue(sink.deltas.isEmpty())
    }

    @Test
    fun `a different file found after a session expired is replaced, not duplicated`() = runBlocking {
        resumeWithExpiredSession("other".toByteArray())
        assertEquals(0 to 1, drive.count("POST", "") to drive.count("PATCH", ""))
    }

    @Test
    fun `an interrupted upload keeps its session`() = runBlocking {
        inject(times = 100, predicate = { it.method == "PUT" && !it.isPut("0-") }) { MockResponse().setResponseCode(503) }
        val error = failure { provider().uploadFile(localFile(), "shard.tar", md5, "job/shard.tar", sink) }
        assertEquals(StorageErrorKind.NETWORK, error.kind)
        assertEquals(CHUNK.toLong(), sessions.get("job/shard.tar")!!.confirmedBytes)
        assertEquals("job", sessions.get("job/shard.tar")!!.jobId)
    }

    @Test
    fun `identical files are skipped and different ones replaced by id`() = runBlocking {
        val existing = drive.addFile("shard.tar", "root", content)
        provider().uploadFile(localFile(), "shard.tar", md5.uppercase(), "", sink)
        assertEquals(0, drive.count("PATCH", "") + drive.count("POST", ""))
        assertTrue(sink.deltas.isEmpty())

        existing.content = "old".toByteArray()
        provider().uploadFile(localFile(), "shard.tar", "", "", sink)
        assertEquals(1, drive.count("PATCH", "/files/${existing.id}"))
        assertArrayEquals(content, drive.files("shard.tar").single().content)
    }

    @Test
    fun `a wrong checksum after the upload is an INTEGRITY error`() = runBlocking {
        val error = failure { provider().uploadFile(localFile(), "shard.tar", "0".repeat(32)) }
        assertEquals(StorageErrorKind.INTEGRITY, error.kind)
    }

    @Test
    fun `an empty file can be uploaded and downloaded`() = runBlocking {
        provider().uploadFile(localFile(ByteArray(0)), "empty", sink = sink)
        provider().downloadFile("empty", temp.resolve("out"))
        assertEquals(0, Files.size(temp.resolve("out")))
    }

    @Test
    fun `rate limits back off and are reported`() = runBlocking {
        val responses = listOf(
            FakeDrive.error(429, "rateLimitExceeded").setHeader("Retry-After", "1"),
            FakeDrive.error(403, "userRateLimitExceeded"),
        ).iterator()
        inject(times = 2, predicate = { it.method == "PUT" }) { responses.next() }
        val started = System.nanoTime()
        provider().uploadFile(localFile(), "shard.tar", md5, "", sink)
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) >= 1000)
        assertEquals(listOf(1000L, -1L), sink.rateLimits)
        assertArrayEquals(content, drive.files("shard.tar").single().content)
    }

    @Test
    fun `permanent errors are not retried`() = runBlocking {
        val kinds = mapOf(
            "storageQuotaExceeded" to StorageErrorKind.QUOTA_EXCEEDED,
            "accessNotConfigured" to StorageErrorKind.AUTH,
            "somethingElse" to StorageErrorKind.OTHER,
        )
        for ((reason, kind) in kinds) {
            drive.requests.clear()
            inject(times = 100, predicate = { it.method == "POST" }) { FakeDrive.error(403, reason) }
            assertEquals(kind, failure { provider().uploadFile(localFile(), "shard.tar", md5) }.kind)
            assertEquals(1, drive.count("POST", ""))
        }
    }

    @Test
    fun `cancelling stops a stalled upload quickly`() = runBlocking {
        inject(times = 100, predicate = { it.method == "PUT" }) { MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        val job = launch { provider().uploadFile(localFile(), "shard.tar", md5, "job/shard.tar", sink) }
        withTimeout(10_000) { while (drive.count("PUT", "") == 0) delay(10) }
        withTimeout(5_000) { job.cancelAndJoin() }
        assertEquals(setOf("job/shard.tar"), sessions.sessions.keys.toSet())
        Files.delete(temp.resolve("shard.tar")) // Fails on Windows if the file is still open.
    }

    // ---- Authentication ----

    @Test
    fun `parallel requests share one refresh after 401`() = runBlocking {
        val refreshes = AtomicInteger()
        drive.intercept = {
            when {
                it.path == "/token" -> {
                    refreshes.incrementAndGet()
                    FakeDrive.json("""{"access_token":"fresh","expires_in":3600}""")
                }
                it.getHeader("Authorization") != "Bearer fresh" -> FakeDrive.error(401, "authError")
                else -> null
            }
        }
        val store = MemoryAuthStore(CREDENTIALS)
        val provider = provider(store = store)
        withContext(Dispatchers.IO) { List(8) { async { provider.listDirs("") } }.awaitAll() }
        assertEquals(1, refreshes.get())
        assertEquals("fresh", store.load("gdrive")!!.accessToken)
    }

    @Test
    fun `a token rejected twice is an AUTH error`() = runBlocking {
        drive.intercept = {
            if (it.path == "/token") {
                FakeDrive.json("""{"access_token":"fresh","expires_in":3600}""")
            } else {
                FakeDrive.error(401, "authError")
            }
        }
        assertEquals(StorageErrorKind.AUTH, failure { provider().listBackups("Wa") }.kind)
        assertEquals(1, drive.count("POST", "/token"))
    }

    // ---- Downloads ----

    private fun partialDownload(): MockResponse = MockResponse()
        .setBody(Buffer().write(content))
        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)

    private fun RecordedRequest.isMedia() = "alt=media" in path.orEmpty()

    @Test
    fun `a dropped download resumes with a range request`() = runBlocking {
        drive.addFile("shard.tar", "root", content)
        inject(predicate = { it.isMedia() }) { partialDownload() }
        val target = temp.resolve("new/dir/out.tar")
        provider().downloadFile("shard.tar", target, sink)
        assertArrayEquals(content, Files.readAllBytes(target))
        assertFalse(Files.exists(temp.resolve("new/dir/out.tar.part")))
        val media = drive.requests.filter { it.isMedia() }
        assertEquals("identity", media[0].getHeader("Accept-Encoding"))
        assertNull(media[0].getHeader("Range"))
        assertTrue(media[1].getHeader("Range")!!.matches(Regex("bytes=[1-9]\\d*-")))
        assertEquals(content.size.toLong(), sink.deltas.sum())
    }

    @Test
    fun `a download restarts when the server ignores the range`() = runBlocking {
        drive.addFile("shard.tar", "root", content)
        val calls = AtomicInteger()
        drive.intercept = {
            when {
                !it.isMedia() -> null
                calls.getAndIncrement() == 0 -> partialDownload()
                else -> MockResponse().setBody(Buffer().write(content))
            }
        }
        val target = Files.write(temp.resolve("out.tar"), "previous".toByteArray())
        provider().downloadFile("shard.tar", target, sink)
        assertArrayEquals(content, Files.readAllBytes(target))
        assertTrue(sink.deltas.any { it < 0 })
        assertEquals(content.size.toLong(), sink.deltas.sum())
    }

    @Test
    fun `failed downloads leave the previous file alone`() = runBlocking {
        val target = Files.write(temp.resolve("out.tar"), "previous".toByteArray())
        assertEquals(StorageErrorKind.NOT_FOUND, failure { provider().downloadFile("shard.tar", target) }.kind)

        drive.addFile("shard.tar", "root", content).md5 = "0".repeat(32)
        assertEquals(StorageErrorKind.INTEGRITY, failure { provider().downloadFile("shard.tar", target) }.kind)

        inject(times = 100, predicate = { it.isMedia() }) { MockResponse().setResponseCode(500) }
        assertEquals(StorageErrorKind.NETWORK, failure { provider().downloadFile("shard.tar", target) }.kind)
        assertArrayEquals("previous".toByteArray(), Files.readAllBytes(target))
        assertFalse(Files.exists(temp.resolve("out.tar.part")))
    }

    @Test
    fun `a download without a checksum to verify it is refused`() = runBlocking {
        val target = Files.write(temp.resolve("out.tar"), "previous".toByteArray())
        drive.addFile("shard.tar", "root", content).md5 = ""
        assertEquals(StorageErrorKind.INTEGRITY, failure { provider().downloadFile("shard.tar", target) }.kind)
        assertArrayEquals("previous".toByteArray(), Files.readAllBytes(target))
        assertEquals(0, drive.requests.count { it.isMedia() })
    }

    // ---- Metadata files ----

    @Test
    fun `metadata files are updated in place`() = runBlocking {
        val provider = provider()
        for (name in listOf("manifest.json", "status.json")) {
            provider.writeBytes("Wa/B1/$name", "first".toByteArray())
            provider.writeBytes("Wa/B1/$name", "second \u00e9".toByteArray())
            assertEquals(1, drive.files(name).size)
            assertArrayEquals("second \u00e9".toByteArray(), provider.readBytes("Wa/B1/$name"))
        }
    }

    @Test
    fun `a create whose response was lost does not leave a duplicate`() = runBlocking {
        inject(predicate = { "uploadType=multipart" in it.path.orEmpty() }) {
            drive.addFile("status.json", "root", "half".toByteArray())
            MockResponse().setResponseCode(503)
        }
        provider().writeBytes("status.json", "done".toByteArray())
        assertArrayEquals("done".toByteArray(), drive.files("status.json").single().content)
    }

    @Test
    fun `existing duplicates resolve to the oldest file`() = runBlocking {
        drive.addFile("status.json", "root", "a".toByteArray())
        drive.addFile("status.json", "root", "b".toByteArray())
        assertArrayEquals("a".toByteArray(), provider().readBytes("status.json"))
        provider().writeBytes("status.json", "c".toByteArray())
        assertEquals(listOf("c", "b"), drive.files("status.json").map { String(it.content) })
    }

    @Test
    fun `duplicates resolve to the same file whatever order Drive lists them in`() = runBlocking {
        val first = drive.addFile("status.json", "root", "first".toByteArray())
        val second = drive.addFile("status.json", "root", "second".toByteArray())
        suspend fun read() = listOf(false, true).map { reversed ->
            drive.newestFirst = reversed
            String(provider().readBytes("status.json")!!)
        }
        assertEquals(listOf("first", "first"), read())
        second.createdTime = first.createdTime
        assertEquals(listOf("first", "first"), read(), "the id breaks a tie")
        first.createdTime = "2027-01-02T00:00:00.000Z"
        assertEquals(listOf("second", "second"), read())
    }

    // ---- Checks ----

    @Test
    fun `checkSpace reports quota and unlimited storage`() = runBlocking {
        val check = provider().checkSpace("/Wa/", 600)
        assertEquals(listOf("gdrive:Wa", 600L, 1000L), listOf(check.targetPath, check.availableBytes, check.totalBytes))
        assertTrue(check.sufficient)
        assertFalse(provider().checkSpace("Wa", 601).sufficient)

        drive.quotaJson = """{"usage":"400"}"""
        val unlimited = provider().checkSpace("Wa", Long.MAX_VALUE)
        assertTrue(unlimited.sufficient)
        assertNull(unlimited.availableBytes)
    }

    private fun shard(index: Int, bytes: ByteArray) =
        ShardInfo(index, "shard_000$index.tar", 1, 1, bytes.size.toLong(), "", md5Hex(bytes).uppercase())

    @Test
    fun `verifyRemoteShards finds every kind of damage across pages`() = runBlocking {
        val shards = List(4) { shard(it, ByteArray(10) { _ -> it.toByte() }) }
        val folder = drive.addFolder("shards")
        drive.addFile("shard_0000.tar", folder.id, ByteArray(10))
        drive.addFile("shard_0001.tar", folder.id, ByteArray(9))
        drive.addFile("shard_0002.tar", folder.id, ByteArray(10))
        drive.pageSize = 1
        val issues = provider().verifyRemoteShards("shards", shards)
        assertEquals(
            listOf(1 to ShardIssueKind.SIZE_MISMATCH, 2 to ShardIssueKind.MD5_MISMATCH, 3 to ShardIssueKind.MISSING),
            issues.map { it.shardIndex to it.kind },
        )
        assertEquals(4, provider().verifyRemoteShards("nowhere", shards).size)
    }

    @Test
    fun `verifyRemoteShards rejects a shard without a checksum`() = runBlocking {
        val folder = drive.addFolder("shards")
        drive.addFile("shard_0000.tar", folder.id, ByteArray(10)).md5 = ""
        val shard = shard(0, ByteArray(10))
        assertEquals(ShardIssueKind.MD5_MISMATCH, provider().verifyRemoteShards("shards", listOf(shard)).single().kind)
        assertTrue(provider().verifyRemoteShards("shards", listOf(shard.copy(md5 = ""))).isEmpty(), "nothing to compare")
    }

    @Test
    fun `verifyRemoteShards tolerates a lagging listing`() = runBlocking {
        val folder = drive.addFolder("shards")
        drive.addFile("shard_0000.tar", folder.id, ByteArray(10))
        inject(predicate = { "'${folder.id}' in parents" in it.requestUrl!!.queryParameter("q").orEmpty() }) {
            FakeDrive.json("""{"files":[]}""")
        }
        assertEquals(emptyList<Any>(), provider().verifyRemoteShards("shards", listOf(shard(0, ByteArray(10)))))
    }

    @Test
    fun `listBackups classifies like the CLI, newest first`() = runBlocking {
        val master = drive.addFolder("Wa")
        fun backup(name: String, manifest: String?, status: String?) {
            val folder = drive.addFolder(name, master.id)
            manifest?.let { drive.addFile("manifest.json", folder.id, it.toByteArray()) }
            status?.let { drive.addFile("status.json", folder.id, it.toByteArray()) }
        }
        fun manifest(id: String) = FormatJson.encodeToString(
            Manifest.serializer(),
            Manifest(backupId = id, createdAt = "created", totalFiles = 3, shards = listOf(shard(0, ByteArray(10)))),
        )
        fun status(id: String, shards: Int = 1, state: String = BackupState.COMPLETE) = FormatJson.encodeToString(
            BackupStatus.serializer(),
            BackupStatus(backupId = id, state = state, shardCount = shards, sourceDevice = "Pixel"),
        )
        backup("WA_1", manifest("WA_1"), status("WA_1"))
        backup("WA_2", manifest("WA_2"), null)
        backup("WA_3", manifest("WA_3"), status("WA_3", shards = 2))
        backup("WA_4", manifest("other"), status("WA_4"))
        backup("WA_5", null, null)
        backup("WA_6", "{broken", status("WA_6"))
        backup("WA_7", null, status("WA_7"))
        backup("WA_8", null, status("WA_8", state = BackupState.IN_PROGRESS))

        val entries = provider().listBackups("Wa")
        val expected = listOf(
            "WA_8" to BackupState.IN_PROGRESS,
            "WA_7" to BackupState.COMPLETE,
            "WA_6" to BackupState.CORRUPT,
            "WA_4" to BackupState.CORRUPT,
            "WA_3" to BackupState.CORRUPT,
            "WA_2" to BackupState.IN_PROGRESS,
            "WA_1" to BackupState.COMPLETE,
        )
        assertEquals(expected, entries.map { it.summary.backupId to it.summary.state })
        val complete = entries.last()
        assertEquals("Wa/WA_1", complete.summary.remoteFolder)
        assertEquals(10, complete.summary.largestShardBytes)
        assertEquals("created", complete.summary.createdAt)
        assertEquals("Pixel", complete.summary.sourceDevice)
        assertEquals(drive.files("WA_1").single().id, complete.providerFolderId)
    }

    @Test
    fun `listBackups reports failures instead of an empty list`() = runBlocking {
        val folder = drive.addFolder("WA_1", drive.addFolder("Wa").id)
        assertEquals(0, provider().listBackups("nowhere").size)
        inject(times = 100, predicate = { "'${folder.id}'" in it.requestUrl!!.queryParameter("q").orEmpty() }) {
            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        }
        assertEquals(StorageErrorKind.NETWORK, failure { provider(maxRetries = 1).listBackups("Wa") }.kind)
    }

    private companion object {
        const val CHUNK = 256 * 1024
        val CREDENTIALS = DriveCredentials(
            remoteName = "gdrive",
            clientId = "client",
            clientSecret = "secret",
            accessToken = "token",
            refreshToken = "refresh",
        )
    }
}
