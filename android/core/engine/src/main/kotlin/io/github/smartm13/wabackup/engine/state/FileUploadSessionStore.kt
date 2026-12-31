package io.github.smartm13.wabackup.engine.state

import io.github.smartm13.wabackup.engine.api.UploadSession
import io.github.smartm13.wabackup.engine.api.UploadSessionStore
import io.github.smartm13.wabackup.engine.io.readText
import io.github.smartm13.wabackup.engine.io.writeFileAtomically
import io.github.smartm13.wabackup.format.CompactJson
import java.io.IOException
import java.nio.file.Path
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer

/**
 * Resumable upload sessions in one JSON file. Keep [file] in app-private storage: a session URI
 * authorises writes by itself. Use a single instance per file.
 */
class FileUploadSessionStore(private val file: Path) : UploadSessionStore {
    private val serializer = ListSerializer(UploadSession.serializer())

    // Losing sessions only means that uploads restart, so an unreadable file counts as empty.
    private val sessions: LinkedHashMap<String, UploadSession> by lazy {
        val stored = try {
            CompactJson.decodeFromString(serializer, readText(file))
        } catch (_: IOException) {
            emptyList()
        } catch (_: SerializationException) {
            emptyList()
        }
        stored.associateByTo(LinkedHashMap()) { it.key }
    }

    @Synchronized
    override fun get(key: String): UploadSession? = sessions[key]

    @Synchronized
    override fun put(session: UploadSession) {
        if (sessions.put(session.key, session) != session) persist()
    }

    @Synchronized
    override fun remove(key: String) {
        if (sessions.remove(key) != null) persist()
    }

    @Synchronized
    override fun removeForJob(jobId: String) {
        if (sessions.values.removeAll { it.jobId == jobId }) persist()
    }

    private fun persist() {
        val json = CompactJson.encodeToString(serializer, sessions.values.toList())
        writeFileAtomically(file, json.toByteArray(), ownerOnly = true)
    }
}
