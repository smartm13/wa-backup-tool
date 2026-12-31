package io.github.smartm13.wabackup.engine.orchestrator

import io.github.smartm13.wabackup.engine.adaptive.AdaptiveController
import io.github.smartm13.wabackup.engine.api.JobRecord
import io.github.smartm13.wabackup.engine.api.JobStatus
import io.github.smartm13.wabackup.engine.api.OrchestratorPhase
import io.github.smartm13.wabackup.engine.api.ShardState
import io.github.smartm13.wabackup.engine.api.StorageProvider
import io.github.smartm13.wabackup.engine.io.RESTORE_TEMP_PREFIX
import io.github.smartm13.wabackup.engine.io.deleteQuietly
import io.github.smartm13.wabackup.engine.io.deleteTreeQuietly
import io.github.smartm13.wabackup.engine.io.ensureDirectory
import io.github.smartm13.wabackup.engine.io.resolveRelPath
import io.github.smartm13.wabackup.engine.scan.AdbFallback
import io.github.smartm13.wabackup.engine.scan.WhatsAppScanner
import io.github.smartm13.wabackup.format.CompactJson
import io.github.smartm13.wabackup.format.FileChecksumException
import io.github.smartm13.wabackup.format.FileEntry
import io.github.smartm13.wabackup.format.ShardChecksumException
import io.github.smartm13.wabackup.format.ShardInfo
import io.github.smartm13.wabackup.format.TarEngine
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch

/** Downloads, extracts and verifies one restore; the CLI's `RestoreOrchestrator.run_job`. */
internal class RestoreRunner(
    env: RunnerEnvironment,
    job: JobRecord,
    provider: StorageProvider,
    tracker: ProgressTracker,
) : JobRunner(env, job, provider, tracker) {
    private class DownloadedShard(val shard: ShardInfo, val tar: Path)

    private val destRoot: Path = Paths.get(job.localPath)
    private lateinit var files: List<FileEntry>
    private lateinit var filesByShard: Map<Int, List<FileEntry>>
    private lateinit var skipRelPaths: Set<String>

    override suspend fun run() {
        val extra = CompactJson.decodeFromString(RestoreExtra.serializer(), env.store.readExtraJson(job.jobId))
        files = env.store.getAllFiles(job.jobId)
        filesByShard = files.groupBy { it.shardIndex }
        env.store.getShards(job.jobId).let { planned ->
            requireIntact(planned.size)
            planned.forEach { requireContained(it.info) }
        }
        if (extra.useStagingAdb) {
            AdbFallback.requireSafePath(job.localPath)
            AdbFallback.requireSafePath(finalDest(extra))
        }

        ensureDirectory(destRoot)
        sweepStaleTempFiles()
        for (emptyDir in extra.emptyDirs) ensureDirectory(resolveRelPath(destRoot, emptyDir))
        skipRelPaths = dropVanishedSkips(extra.skipRelPaths)

        val shards = env.store.getShards(job.jobId)
        tracker.begin(shards)
        val pending = shards.filterNot(ShardState::isDone).map { it.info }
        when {
            pending.isEmpty() -> Unit
            provider.directLocalPath(shardsDir) != null -> extractDirectly(pending)
            else -> downloadAndExtract(pending)
        }
        requireIntact(env.store.getShards(job.jobId).size)
        verify()
        if (extra.useStagingAdb) saveMoveScript(extra)
        requireIntact(shards.size)

        env.store.updateJobStatus(job.jobId, JobStatus.COMPLETED)
        deleteTreeQuietly(scratchDir)
    }

    // ------------------------------------------------------------------ preparation

    /** The manifest is untrusted, and its shard names become paths in scratch and below [shardsDir]. */
    private fun requireContained(shard: ShardInfo) {
        val name = shard.filename
        val isBasename = name.isNotEmpty() && '/' !in name && '\\' !in name && name != "." && name != ".."
        val contained = isBasename && try {
            val root = scratchDir.normalize()
            val path = scratchDir.resolve(name).normalize()
            path != root && path.startsWith(root)
        } catch (_: InvalidPathException) {
            false
        }
        if (!contained) throw IOException("Unsafe shard filename in the backup manifest (shard ${shard.index})")
    }

    /** Removes what a killed restore left behind. We hold the runner lock, so nobody is using them. */
    private suspend fun sweepStaleTempFiles() {
        val context = currentCoroutineContext()
        Files.walkFileTree(destRoot.toRealPath(), object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                context.ensureActive()
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (file.fileName.toString().startsWith(RESTORE_TEMP_PREFIX)) deleteQuietly(file)
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException) = FileVisitResult.CONTINUE

            override fun postVisitDirectory(dir: Path, exc: IOException?) = FileVisitResult.CONTINUE
        })
    }

    /**
     * A merge keeps some existing files, but the user may have deleted one since the preview. Such a
     * file is now "only in the backup": restore it, even if its shard was marked done for that reason.
     */
    private fun dropVanishedSkips(requested: List<String>): Set<String> {
        if (requested.isEmpty()) return emptySet()
        val (present, vanished) = requested.partition { Files.isRegularFile(resolveRelPath(destRoot, it)) }
        if (vanished.isNotEmpty()) resetShardsOf(vanished.toHashSet())
        return present.toHashSet()
    }

    private fun resetShardsOf(relPaths: Set<String>) {
        filesByShard.filterValues { shardFiles -> shardFiles.any { it.relPath in relPaths } }.keys
            .forEach { env.store.resetShardPending(job.jobId, it) }
    }

    // ------------------------------------------------------------------ local source

    private suspend fun extractDirectly(pending: List<ShardInfo>) {
        for (shard in pending) {
            tracker.enter(OrchestratorPhase.EXTRACTING, "Verifying and extracting ${shard.filename} (${shard.fileCount} files)")
            val tar = checkNotNull(provider.directLocalPath(provider.join(shardsDir, shard.filename)))
            extract(shard, tar) { tracker.moved(shard, it) }
        }
    }

    // ------------------------------------------------------------------ remote source

    private suspend fun downloadAndExtract(pending: List<ShardInfo>) {
        ensureDirectory(scratchDir)
        val maxShardBytes = pending.maxOf(::downloadSize)
        val transfers = initialTransfers(maxShardBytes)
        if (transfers == 1) {
            // Too little scratch space for a pipeline: keep one shard on disk at a time.
            for (shard in pending) {
                tracker.enter(OrchestratorPhase.DOWNLOADING, "Downloading ${shard.filename}")
                val downloaded = download(shard, null)
                tracker.enter(OrchestratorPhase.EXTRACTING, "Verifying and extracting ${shard.filename}")
                extractDownloaded(downloaded)
            }
            return
        }

        val controller = AdaptiveController(
            platform = env.platform,
            scratchRoot = env.scratchRoot,
            maxShardBytes = maxShardBytes,
            maxPackers = 1,
            initialTransfers = transfers,
        )
        tracker.attach(controller)
        tracker.enter(OrchestratorPhase.PIPELINE)
        try {
            runPipeline(pending, controller)
        } finally {
            tracker.attach(null)
        }
    }

    private suspend fun runPipeline(pending: List<ShardInfo>, controller: AdaptiveController) = coroutineScope {
        val nextShard = AtomicInteger()
        val downloadedShards = Channel<DownloadedShard>(QUEUE_CAPACITY)
        val downloaders = List(controller.maxTransfers) {
            launch {
                while (true) {
                    controller.acquireTransferSlot()
                    try {
                        val shard = pending.getOrNull(nextShard.getAndIncrement()) ?: break
                        val downloaded = download(shard, controller)
                        tracker.queueChanged(+1) // before sending, or the receiver could count it first
                        downloadedShards.send(downloaded)
                    } finally {
                        controller.releaseTransferSlot()
                    }
                }
            }
        }
        launch {
            downloaders.joinAll()
            downloadedShards.close()
        }
        // Extraction is sequential: flash storage gains nothing from interleaved small-file writes.
        for (downloaded in downloadedShards) {
            tracker.queueChanged(-1)
            tracker.message("Extracting ${downloaded.shard.filename}")
            extractDownloaded(downloaded)
            controller.recordShardTransferred(downloaded.shard.rawBytes)
        }
    }

    private suspend fun download(shard: ShardInfo, controller: AdaptiveController?): DownloadedShard {
        val tar = scratchDir.resolve(shard.filename)
        // Providers replace the target only once complete, and extraction checks the SHA-256 anyway.
        if (shard.sha256.isNotEmpty() && Files.isRegularFile(tar) && Files.size(tar) == shard.tarBytes) {
            scratchSpace.reserve(0)
            return DownloadedShard(shard, tar)
        }
        val size = downloadSize(shard)
        scratchSpace.reserve(size)
        try {
            reportingRateLimits(controller) {
                provider.downloadFile(provider.join(shardsDir, shard.filename), tar, sinkFor(shard, controller))
            }
        } finally {
            scratchSpace.written(size)
        }
        return DownloadedShard(shard, tar)
    }

    private suspend fun extractDownloaded(downloaded: DownloadedShard) {
        try {
            extract(downloaded.shard, downloaded.tar)
        } catch (e: ShardChecksumException) {
            deleteQuietly(downloaded.tar) // a damaged download must not be reused
            throw e
        } catch (e: FileChecksumException) {
            deleteQuietly(downloaded.tar)
            throw e
        }
        deleteQuietly(downloaded.tar)
        scratchSpace.shardRemoved()
    }

    private fun downloadSize(shard: ShardInfo): Long = if (shard.tarBytes > 0) shard.tarBytes else shard.rawBytes

    private suspend fun extract(shard: ShardInfo, tar: Path, onBytes: (Long) -> Unit = {}) {
        val context = currentCoroutineContext()
        context.ensureActive()
        // Every file of the shard, even without a hash: extraction rejects members not listed here.
        val expected = filesByShard[shard.index].orEmpty().associate { it.relPath to it.sha256 }
        if (expected.isEmpty()) throw IOException("The backup manifest lists no files for ${shard.filename}")
        TarEngine.extractShardTar(
            tarPath = tar,
            destRoot = destRoot,
            pid = env.platform.pid,
            expectedSha256 = shard.sha256,
            expectedFileHashes = expected,
            skipRelPaths = skipRelPaths,
        ) { bytes ->
            context.ensureActive()
            onBytes(bytes)
        }
        markDone(shard)
    }

    // ------------------------------------------------------------------ completion

    private suspend fun verify() {
        env.store.updateJobStatus(job.jobId, JobStatus.VERIFYING)
        tracker.enter(OrchestratorPhase.VERIFYING, "Checking restored files")
        val result = verifyRestoredFiles(destRoot, files, deepSha256 = false, skipRelPaths = skipRelPaths)
        if (result.ok) return
        val bad = result.missing + result.mismatched
        resetShardsOf(bad.toHashSet()) // so that resuming extracts them again
        throw IOException(
            "Post-restore verification failed: ${result.missing.size} missing, ${result.mismatched.size} mismatched. " +
                "Resume to repair: ${bad.take(5).joinToString("; ")}",
        )
    }

    private fun saveMoveScript(extra: RestoreExtra) {
        tracker.enter(OrchestratorPhase.FINALIZING, "Writing ADB move script")
        AdbFallback.saveAdbMoveScript(
            scriptPath = AdbFallback.scriptPathFor(destRoot),
            stagingWhatsappDir = job.localPath,
            finalWhatsappDir = finalDest(extra),
            expectedFileCount = files.size,
        )
    }

    private fun finalDest(extra: RestoreExtra) = extra.finalWhatsappDest.ifEmpty { WhatsAppScanner.DEFAULT_WHATSAPP_DEST }
}
