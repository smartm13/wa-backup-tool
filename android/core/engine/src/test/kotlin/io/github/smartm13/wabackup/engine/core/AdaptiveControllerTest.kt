package io.github.smartm13.wabackup.engine.core

import io.github.smartm13.wabackup.engine.adaptive.AdaptiveController
import java.nio.file.Paths
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AdaptiveControllerTest {
    private val mib = 1024L * 1024
    private val platform = JvmPlatformInfo(freeBytes = 20 * 1024 * mib, clockMs = 0)

    private fun controller(
        packers: Int = 1,
        transfers: Int = 3,
        maxPackers: Int? = 3,
        maxTransfers: Int = 6,
        on: JvmPlatformInfo = platform,
    ) = AdaptiveController(on, Paths.get("scratch"), 256 * mib, packers, maxPackers, transfers, maxTransfers, evalIntervalMs = 10_000)

    private fun AdaptiveController.window(totalMib: Long) {
        platform.clockMs = platform.clockMs!! + 10_000
        repeat(2) { recordShardTransferred(totalMib * mib / 2) }
    }

    @Test
    fun `transfers climb on gains and step back on a plateau`() {
        val ctrl = controller()
        ctrl.window(100)
        assertEquals(4, ctrl.desiredTransfers)
        ctrl.window(140)
        assertEquals(5, ctrl.desiredTransfers)
        ctrl.window(142)
        assertEquals(4, ctrl.desiredTransfers)
        // Rests for two windows, then probes again.
        ctrl.window(300)
        assertEquals(4, ctrl.desiredTransfers)
        ctrl.window(300)
        assertEquals(5, ctrl.desiredTransfers)
    }

    @Test
    fun `the gain threshold is eight percent`() {
        for ((second, expected) in listOf(107L to 3, 109L to 5)) {
            val ctrl = controller()
            ctrl.window(100)
            ctrl.window(second)
            assertEquals(expected, ctrl.desiredTransfers, "$second MiB after 100 MiB")
        }
    }

    @Test
    fun `a window needs both enough time and two shards`() {
        val ctrl = controller()
        platform.clockMs = 9_999
        repeat(3) { ctrl.recordShardTransferred(mib) }
        assertEquals(3, ctrl.desiredTransfers)
        val single = controller()
        platform.clockMs = 30_000
        single.recordShardTransferred(mib)
        assertEquals(3, single.desiredTransfers)
        single.recordShardTransferred(mib)
        assertEquals(4, single.desiredTransfers)
    }

    @Test
    fun `workers hitting the same rate limit count once`() {
        val ctrl = controller(transfers = 5)
        repeat(5) { ctrl.recordRateLimit() }
        assertEquals(4, ctrl.desiredTransfers)
        platform.clockMs = AdaptiveController.RATE_LIMIT_DEBOUNCE_MS
        ctrl.recordRateLimit()
        assertEquals(3, ctrl.desiredTransfers)

        // No climbing for max(45 s, 2.5 windows) after the last report.
        repeat(4) { ctrl.window(100) }
        assertEquals(3, ctrl.desiredTransfers)
        ctrl.window(100)
        assertEquals(4, ctrl.desiredTransfers)
    }

    @Test
    fun `transfers never drop below one`() {
        val ctrl = controller(transfers = 2)
        repeat(4) {
            ctrl.recordRateLimit()
            platform.clockMs = platform.clockMs!! + 60_000
        }
        assertEquals(1, ctrl.desiredTransfers)
    }

    @Test
    fun `packers follow starvation and backpressure`() {
        val ctrl = controller()
        repeat(5) { ctrl.recordStarvation() }
        ctrl.window(200)
        assertEquals(2, ctrl.desiredPackers)
        assertEquals(3, ctrl.desiredTransfers, "starved transfers must not grow")
        repeat(5) { ctrl.recordBackpressure() }
        ctrl.forceEvaluate()
        assertEquals(1, ctrl.desiredPackers)
    }

    @Test
    fun `low disk space clamps workers but keeps one of each`() {
        val ctrl = controller(packers = 2, transfers = 4)
        assertEquals(4, ctrl.desiredTransfers)
        platform.freeBytes = 800 * mib
        ctrl.forceEvaluate()
        assertEquals(1 to 1, ctrl.desiredTransfers to ctrl.desiredPackers)
        platform.freeBytes = 0
        ctrl.forceEvaluate()
        assertEquals(1 to 1, ctrl.desiredTransfers to ctrl.desiredPackers)
        platform.freeBytes = null
        ctrl.forceEvaluate()
        assertEquals(1, ctrl.desiredTransfers)
    }

    @Test
    fun `without room for another shard packers wait for the queue to drain`() = runTest {
        val ctrl = controller(packers = 2)
        ctrl.recordShardPacked()
        ctrl.recordShardPacked()
        assertEquals(2, ctrl.desiredPackers, "there is plenty of space")

        platform.freeBytes = AdaptiveController.DISK_HEADROOM_BYTES + 256 * mib - 1
        ctrl.forceEvaluate()
        assertEquals(0 to 1, ctrl.desiredPackers to ctrl.desiredTransfers)
        val packer = async { ctrl.acquirePackerSlot() }
        ctrl.acquireTransferSlot() // one transfer may always run
        runCurrent()
        ctrl.recordShardTransferred(mib)
        runCurrent()
        assertFalse(packer.isCompleted, "one shard is still waiting")
        ctrl.recordShardTransferred(mib)
        runCurrent()
        assertTrue(packer.isCompleted, "nothing is left to drain, so waiting on would be a deadlock")
        ctrl.releasePackerSlot()

        ctrl.recordShardPacked()
        assertEquals(0, ctrl.desiredPackers)
        platform.freeBytes = 20 * 1024 * mib
        ctrl.recordShardPacked()
        assertEquals(1, ctrl.desiredPackers, "space came back")
    }

    @Test
    fun `limits respect the CPU and the absolute maxima`() {
        fun packersFor(cpus: Int) = controller(packers = 9, maxPackers = null, on = JvmPlatformInfo(cpus, clockMs = 0)).maxPackers
        assertEquals(listOf(1, 1, 2, 3, 3), listOf(1, 2, 4, 6, 16).map(::packersFor))
        assertEquals(6, controller(transfers = 50, maxTransfers = 50).desiredTransfers)
    }

    @Test
    fun `slots suspend at the limit and wake on release`() = runTest {
        val ctrl = controller(transfers = 1, maxTransfers = 1)
        ctrl.acquireTransferSlot()
        val waiting = async { ctrl.acquireTransferSlot() }
        val cancelled = launch { ctrl.acquireTransferSlot() }
        runCurrent()
        assertFalse(waiting.isCompleted)
        cancelled.cancel()
        ctrl.releaseTransferSlot()
        runCurrent()
        assertTrue(waiting.isCompleted)
        assertEquals(1, ctrl.snapshot().activeTransfers)
        ctrl.releaseTransferSlot()
        assertEquals(0, ctrl.snapshot().activeTransfers)
    }
}
