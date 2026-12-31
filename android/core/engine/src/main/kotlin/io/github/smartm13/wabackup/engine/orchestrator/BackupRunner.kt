package io.github.smartm13.wabackup.engine.orchestrator

import io.github.smartm13.wabackup.engine.adaptive.AdaptiveController
import io.github.smartm13.wabackup.engine.api.JobRecord
import io.github.smartm13.wabackup.engine.api.JobStatus
import io.github.smartm13.wabackup.engine.api.OrchestratorPhase
import io.github.smartm13.wabackup.engine.api.StorageProvider
import io.github.smartm13.wabackup.engine.io.deleteQuietly
import io.github.smartm13.wabackup.engine.io.deleteTreeQuietly
import io.github.smartm13.wabackup.engine.io.ensureDirectory
import io.github.smartm13.wabackup.engine.io.readText
import io.github.smartm13.wabackup.engine.io.sha256OfFile
import io.github.smartm13.wabackup.engine.io.writeFileAtomically
import io.github.smartm13.wabackup.format.BackupState
import io.github.smartm13.wabackup.format.BackupStatus
import io.github.smartm13.wabackup.format.CompactJson
import io.github.smartm13.wabackup.format.DEFAULT_SHARD_BYTES
import io.github.smartm13.wabackup.format.FileEntry
import io.github.smartm13.wabackup.format.FormatJson
import io.github.smartm13.wabackup.format.Manifest
import io.github.smartm13.wabackup.format.ShardInfo
import io.github.smartm13.wabackup.format.TarEngine
import io.github.smartm13.wabackup.format.sha256Hex
import io.github.smartm13.wabackup.format.utcNowIso
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException

/** Packs, uploads, verifies and finalises one backup; the CLI's `BackupOrchestrator.run_job`. */
internal class BackupRunner(
    env: RunnerEnvironment,
    job: JobRecord,
    provider: StorageProvider,
    tracker: ProgressTracker,
) : JobRunner(env, job, provider, tracker) {
    private val sourceRoot: Path = Paths.get(job.localPath)
    private val manifestPath = provider.join(job.remoteBackupPath, "manifest.json")
    private val statusPath = provider.join(job.remoteBackupPath, "status.json")
    private lateinit var extra: BackupExtra

    override suspend fun run() {
        extra = CompactJson.decodeFromString(BackupExtra.serializer(), env.store.readExtraJson(job.jobId))
        val shards = env.store.getShards(job.jobId)
        requireIntact(shards.size)
        tracker.begin(shards)

        provider.ensureDir(job.remoteBackupPath)
        provider.ensureDir(shardsDir)
        if (shards.none { it.isDone }) {
            // Makes an interrupted backup visible as IN_PROGRESS.
            provider.writeBytes(manifestPath, encodeManifest(shards.map { it.info }, env.store.getAllFiles(job.jobId)))
        }

        val pending = shards.filterNot { it.isDone }.map { it.info }
        when {
            pending.isEmpty() -> Unit
            provider.directLocalPath(shardsDir) != null -> packDirectly(pending)
            else -> packAndUpload(pending)
        }
        verifyShards()
        finish()
    }

    // ------------------------------------------------------------------ local destination

    private suspend fun packDirectly(pending: List<ShardInfo>) {
        for (shard in pending) {
            tracker.enter(OrchestratorPhase.PACKING, "Packing ${shard.filename} (${shard.fileCount} files)")
            val target = checkNotNull(provider.directLocalPath(provider.join(shardsDir, shard.filename)))
            val (packed, files) = pack(shard, target) { tracker.moved(shard, it) }
            markDone(packed, files)
        }
    }

    // ------------------------------------------------------------------ remote destination

    private suspend fun packAndUpload(pending: List<ShardInfo>) {
        ensureDirectory(scratchDir)
        val maxShardBytes = pending.maxOf { it.rawBytes }
        val transfers = initialTransfers(maxShardBytes)
        if (transfers == 1) {
            // Too little scratch space for a pipeline: keep one shard on disk at a time.
            for (shard in pending) {
                tracker.enter(OrchestratorPhase.PACKING, "Packing ${shard.filename} (${shard.fileCount} files)")
                val packed = packToScratch(shard)
                tracker.enter(OrchestratorPhase.UPLOADING, "Uploading ${shard.filename}")
                upload(packed, null)
            }
            return
        }

        val controller = AdaptiveController(
            platform = env.platform,
            scratchRoot = env.scratchRoot,
            maxShardBytes = maxShardBytes,
            initialPackers = if (pending.sumOf { it.fileCount } / pending.size >= MANY_FILES_PER_SHARD) 2 else 1,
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
        val packedShards = Channel<PackedShard>(QUEUE_CAPACITY)

        val packers = List(controller.maxPackers) {
            launch {
                while (true) {
                    controller.acquirePackerSlot()
                    try {
                        val shard = pending.getOrNull(nextShard.getAndIncrement()) ?: break
                        val packed = packToScratch(shard)
                        controller.recordShardPacked()
                        tracker.queueChanged(+1) // before sending, or the receiver could count it first
                        if (packedShards.trySend(packed).isFailure) {
                            controller.recordBackpressure()
                            packedShards.send(packed)
                        }
                    } finally {
                        controller.releasePackerSlot()
                    }
                }
            }
        }
        launch {
            packers.joinAll()
            packedShards.close()
        }
        repeat(controller.maxTransfers) {
            launch {
                while (true) {
                    controller.acquireTransferSlot()
                    try {
                        var received = packedShards.tryReceive()
                        if (received.isFailure && !received.isClosed) {
                            controller.recordStarvation()
                            received = packedShards.receiveCatching()
                        }
                        val packed = received.getOrNull() ?: break
                        tracker.queueChanged(-1)
                        upload(packed, controller)
                        controller.recordShardTransferred(packed.shard.rawBytes)
                    } finally {
                        controller.releaseTransferSlot()
                    }
                }
            }
        }
    }

    private suspend fun upload(packed: PackedShard, controller: AdaptiveController?) {
        val shard = packed.shard
        val tar = scratchDir.resolve(shard.filename)
        val resumeKey = "${job.jobId}/${shard.filename}"
        reportingRateLimits(controller) {
            provider.uploadFile(
                localPath = tar,
                remotePath = provider.join(shardsDir, shard.filename),
                expectedMd5 = shard.md5,
                resumeKey = resumeKey,
                sink = sinkFor(shard, controller),
            )
        }
        markDone(shard, packed.files)
        env.uploadSessions.remove(resumeKey)
        deleteQuietly(sidecarOf(tar))
        deleteQuietly(tar)
        scratchSpace.shardRemoved()
    }

    // ------------------------------------------------------------------ packing

    /**
     * Packs into scratch, or reuses what an earlier run packed. Reuse matters for more than speed: an
     * interrupted resumable upload can continue only with byte-identical content.
     */
    private suspend fun packToScratch(shard: ShardInfo): PackedShard {
        val tar = scratchDir.resolve(shard.filename)
        findReusable(shard, tar)?.let {
            scratchSpace.reserve(0)
            return it
        }
        deleteQuietly(sidecarOf(tar)) // an old sidecar must never describe a new TAR
        deleteQuietly(tar)

        val estimate = shard.rawBytes + shard.fileCount * PAX_OVERHEAD_BYTES + TAR_BLOCK_BYTES
        scratchSpace.reserve(estimate)
        val packed = try {
            pack(shard, tar)
        } finally {
            scratchSpace.written(estimate)
        }
        val sidecar = CompactJson.encodeToString(PackedShard.serializer(), packed)
        writeFileAtomically(sidecarOf(tar), sidecar.toByteArray(Charsets.UTF_8))
        return packed
    }

    private suspend fun findReusable(shard: ShardInfo, tar: Path): PackedShard? {
        val sidecar = sidecarOf(tar)
        if (!Files.isRegularFile(tar) || !Files.isRegularFile(sidecar)) return null
        val packed = try {
            CompactJson.decodeFromString(PackedShard.serializer(), readText(sidecar))
        } catch (_: SerializationException) {
            return null
        }
        val planned = env.store.getFilesForShard(job.jobId, shard.index)
        val context = currentCoroutineContext()
        return packed.takeIf {
            it.shard.index == shard.index &&
                it.files.map(FileEntry::relPath) == planned.map(FileEntry::relPath) &&
                it.shard.tarBytes == Files.size(tar) &&
                it.shard.sha256 == sha256OfFile(tar) { context.ensureActive() }
        }
    }

    private suspend fun pack(shard: ShardInfo, target: Path, onBytes: (Long) -> Unit = {}): PackedShard {
        val context = currentCoroutineContext()
        context.ensureActive()
        val files = env.store.getFilesForShard(job.jobId, shard.index)
        val (packed, packedFiles) = TarEngine.writeShardTar(sourceRoot, shard, files, target) { bytes ->
            context.ensureActive()
            onBytes(bytes)
        }
        return PackedShard(packed, packedFiles)
    }

    private fun sidecarOf(tar: Path): Path = tar.resolveSibling("${tar.fileName}.json")

    // ------------------------------------------------------------------ completion

    private suspend fun verifyShards() {
        env.store.updateJobStatus(job.jobId, JobStatus.VERIFYING)
        tracker.enter(OrchestratorPhase.VERIFYING, "Verifying all shards on the destination")
        val shards = env.store.getShards(job.jobId).map { it.info }
        requireIntact(shards.size) // no shards would mean no issues
        val issues = provider.verifyRemoteShards(shardsDir, shards)
        if (issues.isEmpty()) return

        // Resuming the job repacks and uploads exactly these shards.
        issues.map { it.shardIndex }.distinct().forEach { env.store.resetShardPending(job.jobId, it) }
        if (provider.exists(statusPath)) {
            // Re-running a finished backup found damage, so it must stop claiming to be COMPLETE.
            val status = BackupStatus(backupId = job.backupId, state = BackupState.IN_PROGRESS)
            provider.writeBytes(statusPath, encodeStatus(status))
        }
        throw IOException(
            "Destination shard verification failed (${issues.size} issue(s)); backup NOT marked COMPLETE. " +
                "Resume to repair it: ${issues.take(5).joinToString("; ") { it.detail }}",
        )
    }

    private suspend fun finish() {
        tracker.enter(OrchestratorPhase.FINALIZING, "Writing manifest")
        val shards = env.store.getShards(job.jobId).map { it.info }
        val files = env.store.getAllFiles(job.jobId)
        requireIntact(shards.size)
        val manifest = encodeManifest(shards, files)
        provider.writeBytes(manifestPath, manifest)
        requireIntact(shards.size) // writing may have taken a while

        // The completion marker: nothing may be written to the backup after it.
        val status = BackupStatus(
            backupId = job.backupId,
            state = BackupState.COMPLETE,
            completedAt = utcNowIso(),
            sourceDevice = job.sourceDevice,
            whatsappVariant = extra.variant,
            totalFiles = files.size,
            totalBytes = files.sumOf { it.size },
            shardCount = shards.size,
            manifestSha256 = sha256Hex(manifest),
            latestMsgstoreMtime = extra.latestMsgstore?.mtimeIso.orEmpty(),
        )
        provider.writeBytes(statusPath, encodeStatus(status))

        env.store.updateJobStatus(job.jobId, JobStatus.COMPLETED)
        env.uploadSessions.removeForJob(job.jobId)
        deleteTreeQuietly(scratchDir)
    }

    private fun encodeManifest(shards: List<ShardInfo>, files: List<FileEntry>): ByteArray {
        val manifest = Manifest(
            backupId = job.backupId,
            createdAt = job.createdAt,
            sourceDevice = job.sourceDevice,
            sourcePath = job.localPath,
            whatsappVariant = extra.variant,
            latestMsgstore = extra.latestMsgstore,
            targetShardBytes = extra.targetShardBytes.takeIf { it > 0 } ?: DEFAULT_SHARD_BYTES,
            totalFiles = files.size,
            totalDirs = extra.totalDirs,
            totalBytes = files.sumOf { it.size },
            emptyDirs = extra.emptyDirs,
            shards = shards,
            files = files,
        )
        return FormatJson.encodeToString(Manifest.serializer(), manifest).toByteArray(Charsets.UTF_8)
    }

    private fun encodeStatus(status: BackupStatus): ByteArray =
        FormatJson.encodeToString(BackupStatus.serializer(), status).toByteArray(Charsets.UTF_8)

    private companion object {
        const val MANY_FILES_PER_SHARD = 400
        const val PAX_OVERHEAD_BYTES = 2048L
        const val TAR_BLOCK_BYTES = 10_240L
    }
}
