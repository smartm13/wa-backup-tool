package io.github.smartm13.wabackup.engine.orchestrator

import io.github.smartm13.wabackup.engine.adaptive.AdaptiveController
import io.github.smartm13.wabackup.engine.api.JobRecord
import io.github.smartm13.wabackup.engine.api.OrchestratorPhase
import io.github.smartm13.wabackup.engine.api.OrchestratorSnapshot
import io.github.smartm13.wabackup.engine.api.PlatformInfo
import io.github.smartm13.wabackup.engine.api.ShardState
import io.github.smartm13.wabackup.format.ShardInfo
import java.util.ArrayDeque
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** Turns the callbacks of one running job into throttled [OrchestratorSnapshot]s. Thread-safe. */
internal class ProgressTracker(
    private val job: JobRecord,
    private val platform: PlatformInfo,
    private val snapshots: MutableStateFlow<OrchestratorSnapshot>,
) {
    private class Sample(val timeMs: Long, val movedBytes: Long)

    private var phase = OrchestratorPhase.PLANNING
    private var message = ""
    private var completedShards = job.completedShards
    private var completedBytes = job.transferredBytes
    private var queueDepth = 0
    private var controller: AdaptiveController? = null

    /** Bytes moved for shards that are not finished yet. */
    private val inFlight = HashMap<Int, Long>()
    private val rawBytes = HashMap<Int, Long>()

    private var movedBytes = 0L
    private val samples = ArrayDeque<Sample>()
    private var speedBps = 0.0
    private var lastPublishMs = Long.MIN_VALUE

    init {
        publish()
    }

    @Synchronized
    fun begin(shards: List<ShardState>) {
        val done = shards.filter { it.isDone }
        completedShards = done.size
        completedBytes = done.sumOf { it.info.rawBytes }
        shards.forEach { rawBytes[it.info.index] = it.info.rawBytes }
        publish()
    }

    @Synchronized
    fun enter(newPhase: OrchestratorPhase, newMessage: String = "") {
        phase = newPhase
        message = newMessage
        publish()
    }

    @Synchronized
    fun message(text: String) {
        message = text
        publish() // often the last event before a long wait, so it must not be throttled away
    }

    /** Shows the worker counts of [active] until called with `null`. */
    @Synchronized
    fun attach(active: AdaptiveController?) {
        controller = active
        queueDepth = 0
        publish()
    }

    @Synchronized
    fun queueChanged(delta: Int) {
        queueDepth = maxOf(0, queueDepth + delta)
        publish()
    }

    @Synchronized
    fun moved(shard: ShardInfo, delta: Long) {
        inFlight[shard.index] = maxOf(0, (inFlight[shard.index] ?: 0) + delta)
        movedBytes += delta
        publishThrottled()
    }

    @Synchronized
    fun shardDone(shard: ShardInfo) {
        inFlight.remove(shard.index)
        completedShards++
        completedBytes += shard.rawBytes
        publish()
    }

    private fun publishThrottled() {
        if (platform.monotonicMs() - lastPublishMs >= PUBLISH_INTERVAL_MS) publish()
    }

    private fun publish() {
        val now = platform.monotonicMs()
        lastPublishMs = now
        updateSpeed(now)
        // TAR headers make a shard larger than its raw bytes, so cap what is in flight.
        val inFlightBytes = inFlight.entries.sumOf { (index, bytes) -> minOf(bytes, rawBytes[index] ?: bytes) }
        val done = completedBytes + inFlightBytes
        val workers = controller?.snapshot()
        snapshots.update {
            OrchestratorSnapshot(
                activeJobId = job.jobId,
                phase = phase,
                backupId = job.backupId,
                jobType = job.jobType,
                completedShards = completedShards,
                totalShards = job.totalShards,
                completedBytes = done,
                totalBytes = job.totalBytes,
                speedBps = speedBps,
                etaSeconds = if (speedBps >= 1) (maxOf(0, job.totalBytes - done) / speedBps).toLong() else null,
                activePackers = workers?.activePackers ?: 0,
                desiredPackers = workers?.desiredPackers ?: 0,
                activeTransfers = workers?.activeTransfers ?: 0,
                desiredTransfers = workers?.desiredTransfers ?: 0,
                queueDepth = queueDepth,
                message = message,
                queuedCount = it.queuedCount,
            )
        }
    }

    private fun updateSpeed(now: Long) {
        samples.addLast(Sample(now, movedBytes))
        while (samples.size > 2 && now - samples.peekFirst()!!.timeMs > SPEED_WINDOW_MS) samples.pollFirst()
        val oldest = samples.peekFirst()!!
        val elapsed = now - oldest.timeMs
        if (elapsed >= MIN_SPEED_SPAN_MS) speedBps = maxOf(0, movedBytes - oldest.movedBytes) * 1000.0 / elapsed
    }

    private companion object {
        const val PUBLISH_INTERVAL_MS = 200L
        const val SPEED_WINDOW_MS = 10_000L
        const val MIN_SPEED_SPAN_MS = 500L
    }
}
