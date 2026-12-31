package io.github.smartm13.wabackup.engine.adaptive

import io.github.smartm13.wabackup.engine.api.PlatformInfo
import java.nio.file.Path
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/** Worker counts at one moment. */
data class WorkerCounts(
    val activePackers: Int,
    val desiredPackers: Int,
    val activeTransfers: Int,
    val desiredTransfers: Int,
)

/**
 * Tunes how many packers and transfers run at once; the CLI's `adaptive.py` for coroutines.
 *
 * - Packers follow queue starvation and backpressure.
 * - Transfers climb while each extra worker adds at least 8% throughput, and back off on throttling.
 * - Free scratch space caps both. Without room for another shard, no packer starts until the packed
 *   shards have drained; one transfer always may run, so that they do.
 *
 * Lowering a limit never interrupts running work; it only delays the next acquisition. Thread-safe.
 */
class AdaptiveController(
    private val platform: PlatformInfo,
    private val scratchRoot: Path,
    maxShardBytes: Long,
    initialPackers: Int = 1,
    maxPackers: Int? = null,
    initialTransfers: Int = 3,
    maxTransfers: Int = MAX_TRANSFERS,
    private val evalIntervalMs: Long = 20_000,
) {
    val maxPackers: Int
    val maxTransfers: Int = maxTransfers.coerceIn(1, MAX_TRANSFERS)
    private val maxShardBytes: Long = maxOf(maxShardBytes, MIN_SHARD_BYTES)

    private val guard = Any()

    /** Changes whenever a waiting worker should look again. */
    private val changes = MutableStateFlow(0L)

    private var packerLimit: Int
    private var transferLimit: Int
    private var activePackers = 0
    private var activeTransfers = 0

    /** Shards that were packed but not transferred yet, and so still occupy scratch space. */
    private var shardsToDrain = 0
    private var isDiskFull = false

    private var windowStartMs = platform.monotonicMs()
    private var windowBytes = 0L
    private var windowShards = 0
    private var windowRateLimits = 0
    private var windowStarvation = 0
    private var windowBackpressure = 0

    private var lastThroughput = 0.0

    /** +1 after probing one more transfer, -1 after stepping down, else 0. */
    private var lastTransferDelta = 0
    private var cooldownUntilMs = Long.MIN_VALUE
    private var rateLimitDebounceUntilMs = Long.MIN_VALUE

    init {
        val cpuCap = (platform.cpuCount / 2).coerceIn(1, MAX_PACKERS)
        this.maxPackers = (maxPackers ?: cpuCap).coerceIn(1, cpuCap)
        packerLimit = initialPackers.coerceIn(1, this.maxPackers)
        transferLimit = initialTransfers.coerceIn(1, this.maxTransfers)
        applyDiskCap()
    }

    /** 0 while scratch space is exhausted and packed shards are waiting to be transferred. */
    val desiredPackers: Int get() = synchronized(guard) { allowedPackers() }
    val desiredTransfers: Int get() = synchronized(guard) { transferLimit }

    fun snapshot(): WorkerCounts =
        synchronized(guard) { WorkerCounts(activePackers, allowedPackers(), activeTransfers, transferLimit) }

    // Zero only while a transfer is still to come: its end calls recordShardTransferred(), which wakes
    // the packers. With nothing left to drain, holding them back would stop the pipeline for good.
    private fun allowedPackers(): Int = if (isDiskFull && shardsToDrain > 0) 0 else packerLimit

    /** Suspends until a packer may start. Pair it with [releasePackerSlot] in a `finally` block. */
    suspend fun acquirePackerSlot() = awaitSlot {
        (activePackers < allowedPackers()).also { free -> if (free) activePackers++ }
    }

    fun releasePackerSlot() = synchronized(guard) {
        activePackers = maxOf(0, activePackers - 1)
        signal()
    }

    /** Suspends until a transfer may start. Pair it with [releaseTransferSlot] in a `finally` block. */
    suspend fun acquireTransferSlot() = awaitSlot {
        (activeTransfers < transferLimit).also { free -> if (free) activeTransfers++ }
    }

    fun releaseTransferSlot() = synchronized(guard) {
        activeTransfers = maxOf(0, activeTransfers - 1)
        signal()
    }

    /** A transfer worker had to wait because no packed shard was ready. */
    fun recordStarvation() {
        synchronized(guard) { windowStarvation++ }
    }

    /** A packer had to wait because the queue was full. */
    fun recordBackpressure() {
        synchronized(guard) { windowBackpressure++ }
    }

    /**
     * The server throttled a transfer. Drops one transfer at once and pauses climbing. Workers that
     * run into the same throttling episode report it within moments of each other, so repeated calls
     * inside the debounce window only extend the pause.
     */
    fun recordRateLimit(retryAfterMs: Long? = null) = synchronized(guard) {
        val now = platform.monotonicMs()
        val retryAfter = (retryAfterMs ?: 0).coerceIn(0, MAX_RETRY_AFTER_MS)
        windowRateLimits++
        if (now >= rateLimitDebounceUntilMs) {
            rateLimitDebounceUntilMs = now + maxOf(RATE_LIMIT_DEBOUNCE_MS, retryAfter)
            if (transferLimit > 1) {
                transferLimit--
                lastTransferDelta = -1
            }
        }
        cooldownUntilMs = now + maxOf(MIN_COOLDOWN_MS, evalIntervalMs * 5 / 2, retryAfter)
        signal()
    }

    /** A shard now waits in scratch space. Call [recordShardTransferred] once it has been removed. */
    fun recordShardPacked() = synchronized(guard) {
        shardsToDrain++
        checkDisk()
        signal()
    }

    /** Records a finished shard and evaluates once the window is long enough. */
    fun recordShardTransferred(rawBytes: Long) = synchronized(guard) {
        shardsToDrain = maxOf(0, shardsToDrain - 1)
        checkDisk()
        signal()
        windowBytes += rawBytes
        windowShards++
        val now = platform.monotonicMs()
        if (now - windowStartMs >= evalIntervalMs && windowShards >= 2) evaluate(now)
    }

    /** Evaluates the current window immediately. */
    fun forceEvaluate() = synchronized(guard) { evaluate(platform.monotonicMs()) }

    private suspend fun awaitSlot(tryTake: () -> Boolean) {
        while (true) {
            // Read before trying: a release between the two then ends the wait below immediately.
            val seen = changes.value
            if (synchronized(guard, tryTake)) return
            changes.first { it != seen }
        }
    }

    private fun signal() {
        changes.value++
    }

    private fun evaluate(now: Long) {
        val throughput = windowBytes * 1000.0 / maxOf(1, now - windowStartMs)
        val starved = windowStarvation > maxOf(2, windowBackpressure * 2)
        val backpressured = windowBackpressure > maxOf(2, windowStarvation * 2)

        if (starved && packerLimit < maxPackers) {
            packerLimit++
        } else if (backpressured && packerLimit > 1) {
            packerLimit--
        }

        if (windowRateLimits == 0 && now >= cooldownUntilMs && windowBytes > 0) {
            val probeFailed = lastTransferDelta > 0 && lastThroughput > 0 && throughput < lastThroughput * MIN_GAIN
            if (probeFailed) {
                if (transferLimit > 1) transferLimit--
                lastTransferDelta = -1
                cooldownUntilMs = now + evalIntervalMs * 2
            } else {
                lastThroughput = throughput
                if (!starved && transferLimit < maxTransfers) {
                    transferLimit++
                    lastTransferDelta = 1
                } else {
                    lastTransferDelta = 0
                }
            }
        }
        applyDiskCap()

        windowStartMs = now
        windowBytes = 0
        windowShards = 0
        windowRateLimits = 0
        windowStarvation = 0
        windowBackpressure = 0
        signal()
    }

    /** Returns the free scratch space beyond the headroom, or `null` if unknown. */
    private fun checkDisk(): Long? {
        val usable = platform.availableBytes(scratchRoot)?.let { it - DISK_HEADROOM_BYTES }
        isDiskFull = usable != null && usable < maxShardBytes
        return usable
    }

    private fun applyDiskCap() {
        val usable = checkDisk() ?: return
        val slots = (maxOf(0, usable) / maxShardBytes).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
        transferLimit = minOf(transferLimit, maxOf(1, slots - 1))
        packerLimit = minOf(packerLimit, maxOf(1, slots - transferLimit))
    }

    companion object {
        const val MAX_PACKERS: Int = 3
        const val MAX_TRANSFERS: Int = 6

        /** Free space that scratch files never use up. */
        const val DISK_HEADROOM_BYTES: Long = 250L * 1024 * 1024

        const val RATE_LIMIT_DEBOUNCE_MS: Long = 10_000

        private const val MIN_SHARD_BYTES = 32L * 1024 * 1024
        private const val MIN_COOLDOWN_MS = 45_000L
        private const val MAX_RETRY_AFTER_MS = 3_600_000L
        private const val MIN_GAIN = 1.08
    }
}
