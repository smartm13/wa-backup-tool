package io.github.smartm13.wabackup.engine.drive

import io.github.smartm13.wabackup.engine.api.TransferSink
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Maps logical paths to Drive ids. Paths follow the CLI: slash-separated and relative to the remote's
 * root, with an optional `remoteName:` prefix.
 *
 * Folder ids are cached. Creation is serialised per path, because Drive would happily create two
 * folders with the same name.
 */
internal class DrivePathResolver(private val remoteName: String, private val api: DriveApiClient) {
    private val folderIds = ConcurrentHashMap<String, String>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    fun segments(remotePath: String): List<String> =
        remotePath.removePrefix("$remoteName:").split('/').filter { it.isNotEmpty() }

    /**
     * Calls [block] with the id of the folder at [path], or returns `null` if it does not exist and
     * [create] is false. If Drive reports 404, a cached id may be stale, so it starts over once.
     */
    suspend fun <T> inFolder(
        path: List<String>,
        create: Boolean,
        sink: TransferSink = TransferSink.None,
        block: suspend (folderId: String) -> T,
    ): T? {
        try {
            return block(resolve(path, create, sink) ?: return null)
        } catch (e: DriveHttpException) {
            if (e.status != 404) throw e
            folderIds.clear()
        }
        return block(resolve(path, create, sink) ?: return null)
    }

    private suspend fun resolve(path: List<String>, create: Boolean, sink: TransferSink): String? {
        var parentId = api.retrying(sink) { api.rootId() }
        // Including the root keeps ids apart if the remote is reconfigured.
        var key = parentId
        for (name in path) {
            key = "$key/$name"
            parentId = folderIds[key] ?: resolveChild(key, parentId, name, create, sink) ?: return null
        }
        return parentId
    }

    private suspend fun resolveChild(
        key: String,
        parentId: String,
        name: String,
        create: Boolean,
        sink: TransferSink,
    ): String? = locks.computeIfAbsent(key) { Mutex() }.withLock {
        folderIds[key]?.let { return@withLock it }
        // The lookup is part of the retry: a failed create may still have reached Drive.
        val folder = api.retrying(sink) {
            api.findChild(parentId, name, DriveApiClient.ONLY_FOLDERS)
                ?: if (create) api.createFolder(parentId, name) else null
        }
        folder?.id?.also { folderIds[key] = it }
    }
}
