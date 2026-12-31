package io.github.smartm13.wabackup.engine.drive

import io.github.smartm13.wabackup.engine.api.AuthStore
import io.github.smartm13.wabackup.engine.api.TransferSink
import io.github.smartm13.wabackup.engine.api.UploadSession
import io.github.smartm13.wabackup.engine.api.UploadSessionStore
import io.github.smartm13.wabackup.format.DriveCredentials
import io.github.smartm13.wabackup.format.md5Hex
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer

/** An in-memory Drive v3 server. [intercept] may answer a request first to inject a failure. */
internal class FakeDrive : Dispatcher(), AutoCloseable {
    class Node(val id: String, val name: String, val parentId: String, val isFolder: Boolean, var content: ByteArray) {
        /** Overrides the reported checksum; empty leaves it out. */
        var md5: String? = null
        var createdTime = "2027-01-01T00:00:00.%03dZ".format(id.removePrefix("id").toInt())
    }

    class Session(val name: String, val parentId: String, val existingId: String?, val total: Int) {
        val received = Buffer()
    }

    val server = MockWebServer().also { it.dispatcher = this }
    val nodes = CopyOnWriteArrayList<Node>()
    val sessions = ConcurrentHashMap<String, Session>()
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    var quotaJson = """{"limit":"1000","usage":"400"}"""
    var pageSize = 1000
    var newestFirst = false
    var intercept: (RecordedRequest) -> MockResponse? = { null }

    val apiUrl: String get() = server.url("/drive/v3").toString()
    val uploadUrl: String get() = server.url("/upload/drive/v3").toString()

    override fun close() = server.shutdown()

    @Synchronized
    fun addFolder(name: String, parentId: String = "root"): Node = add(name, parentId, true, ByteArray(0))

    @Synchronized
    fun addFile(name: String, parentId: String, content: ByteArray): Node = add(name, parentId, false, content)

    private fun add(name: String, parentId: String, isFolder: Boolean, content: ByteArray): Node =
        Node("id${nodes.size + 1}", name, parentId, isFolder, content).also { nodes += it }

    fun files(name: String): List<Node> = nodes.filter { it.name == name }

    fun count(method: String, pathPart: String): Int =
        requests.count { it.method == method && pathPart in it.path.orEmpty() }

    @Synchronized
    override fun dispatch(request: RecordedRequest): MockResponse {
        requests += request
        intercept(request)?.let { return it }
        val url = request.requestUrl!!
        val path = url.encodedPath
        val id = url.pathSegments.last()
        return when {
            path == "/drive/v3/about" -> json("""{"storageQuota":$quotaJson}""")
            path == "/drive/v3/files" && request.method == "GET" ->
                list(url.queryParameter("q")!!, url.queryParameter("pageToken")?.toInt() ?: 0)
            path == "/drive/v3/files" -> {
                val body = metadata(request.body.readUtf8())
                json(describe(addFolder(body.first, body.second)).toString())
            }
            path.startsWith("/drive/v3/files/") -> {
                val node = nodes.firstOrNull { it.id == id } ?: return error(404, "notFound")
                if (url.queryParameter("alt") == "media") media(node, request) else json(describe(node).toString())
            }
            path.startsWith("/upload/") -> upload(request, id.takeIf { it != "files" }, url.queryParameter("uploadType")!!)
            path.startsWith("/session/") -> session(id, request)
            else -> MockResponse().setResponseCode(500)
        }
    }

    private fun list(query: String, from: Int): MockResponse {
        val parent = Regex("'([^']*)' in parents").find(query)!!.groupValues[1]
        if (parent != "root" && nodes.none { it.id == parent }) return error(404, "notFound")
        val names = Regex("name = '((?:[^'\\\\]|\\\\.)*)'").findAll(query)
            .map { it.groupValues[1].replace("\\'", "'").replace("\\\\", "\\") }.toSet()
        val matches = nodes.filter { node ->
            node.parentId == parent && (names.isEmpty() || node.name in names) &&
                !("mimeType = " in query && !node.isFolder) && !("mimeType != " in query && node.isFolder)
        }.let { if (newestFirst) it.reversed() else it }
        return json(
            buildJsonObject {
                put("files", JsonArray(matches.drop(from).take(pageSize).map(::describe)))
                if (from + pageSize < matches.size) put("nextPageToken", JsonPrimitive("${from + pageSize}"))
            }.toString(),
        )
    }

    private fun describe(node: Node): JsonObject = buildJsonObject {
        put("id", JsonPrimitive(node.id))
        put("name", JsonPrimitive(node.name))
        put("createdTime", JsonPrimitive(node.createdTime))
        put("mimeType", JsonPrimitive(if (node.isFolder) FOLDER_MIME_TYPE else "application/octet-stream"))
        if (!node.isFolder) {
            put("size", JsonPrimitive(node.content.size.toString()))
            val md5 = node.md5 ?: md5Hex(node.content)
            if (md5.isNotEmpty()) put("md5Checksum", JsonPrimitive(md5))
        }
    }

    private fun media(node: Node, request: RecordedRequest): MockResponse {
        val from = request.getHeader("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toInt()
            ?: return MockResponse().setBody(Buffer().write(node.content))
        val size = node.content.size
        return MockResponse().setResponseCode(206)
            .setHeader("Content-Range", "bytes $from-${size - 1}/$size")
            .setBody(Buffer().write(node.content, from, size - from))
    }

    private fun upload(request: RecordedRequest, existingId: String?, type: String): MockResponse = when (type) {
        "media" -> {
            val node = nodes.first { it.id == existingId }
            node.content = request.body.readByteArray()
            json(describe(node).toString())
        }
        "multipart" -> {
            val boundary = request.getHeader("Content-Type")!!.substringAfter("boundary=").trim('"')
            val parts = request.body.readString(Charsets.ISO_8859_1).split("--$boundary")
                .filter { "\r\n\r\n" in it }.map { it.substringAfter("\r\n\r\n").removeSuffix("\r\n") }
            val (name, parent) = metadata(parts[0])
            json(describe(addFile(name, parent, parts[1].toByteArray(Charsets.ISO_8859_1))).toString())
        }
        else -> {
            val total = request.getHeader("X-Upload-Content-Length")!!.toInt()
            val (name, parent) = if (existingId == null) metadata(request.body.readUtf8()) else "" to ""
            MockResponse().setHeader("Location", openSession(Session(name, parent, existingId, total)))
        }
    }

    fun openSession(session: Session): String {
        val key = "s${sessions.size + 1}"
        sessions[key] = session
        return server.url("/session/$key").toString()
    }

    private fun session(key: String, request: RecordedRequest): MockResponse {
        val session = sessions[key] ?: return error(404, "notFound")
        val range = request.getHeader("Content-Range")!!
        if (!range.startsWith("bytes */")) {
            val start = range.removePrefix("bytes ").substringBefore('-').toLong()
            if (start != session.received.size) return error(400, "invalidRange")
            session.received.writeAll(request.body)
        }
        if (session.received.size < session.total) {
            val response = MockResponse().setResponseCode(308)
            if (session.received.size > 0) response.setHeader("Range", "bytes=0-${session.received.size - 1}")
            return response
        }
        val content = session.received.clone().readByteArray()
        val node = if (session.existingId == null) {
            addFile(session.name, session.parentId, content)
        } else {
            nodes.first { it.id == session.existingId }.also { it.content = content }
        }
        return json(describe(node).toString())
    }

    private fun metadata(body: String): Pair<String, String> {
        val json = DriveJson.parseToJsonElement(body).jsonObject
        return json["name"]!!.jsonPrimitive.content to json["parents"]!!.jsonArray[0].jsonPrimitive.content
    }

    companion object {
        fun json(body: String): MockResponse = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

        fun error(status: Int, reason: String): MockResponse = json(
            """{"error":{"code":$status,"message":"injected","errors":[{"reason":"$reason","message":"injected"}]}}""",
        ).setResponseCode(status)
    }
}

internal class MemoryAuthStore(vararg credentials: DriveCredentials) : AuthStore {
    private val remotes = ConcurrentHashMap(credentials.associateBy { it.remoteName })
    val saves = CopyOnWriteArrayList<DriveCredentials>()

    override suspend fun listRemotes(): List<String> = remotes.keys.sorted()
    override suspend fun load(remoteName: String): DriveCredentials? = remotes[remoteName]
    override suspend fun save(credentials: DriveCredentials) {
        remotes[credentials.remoteName] = credentials
        saves += credentials
    }

    override suspend fun delete(remoteName: String) {
        remotes.remove(remoteName)
    }
}

internal class MemorySessionStore : UploadSessionStore {
    val sessions = ConcurrentHashMap<String, UploadSession>()
    override fun get(key: String): UploadSession? = sessions[key]
    override fun put(session: UploadSession) {
        sessions[session.key] = session
    }

    override fun remove(key: String) {
        sessions.remove(key)
    }

    override fun removeForJob(jobId: String) {
        sessions.values.removeIf { it.jobId == jobId }
    }
}

internal class RecordingSink : TransferSink {
    val deltas = CopyOnWriteArrayList<Long>()
    val rateLimits = CopyOnWriteArrayList<Long>()
    val messages = CopyOnWriteArrayList<String>()

    override fun onBytes(delta: Long) {
        deltas += delta
    }

    override fun onRateLimited(retryAfterMs: Long?) {
        rateLimits += retryAfterMs ?: -1
    }

    override fun onMessage(message: String) {
        messages += message
    }
}
