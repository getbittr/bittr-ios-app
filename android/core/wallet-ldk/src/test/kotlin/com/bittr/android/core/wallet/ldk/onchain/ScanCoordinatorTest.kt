package com.bittr.android.core.wallet.ldk.onchain

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Single-flight scanning, and the watchdog that must not flag the wrong scan.
 *
 * The watchdog tests are the controls for the iOS defect this class fixes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ScanCoordinatorTest {

    @Test
    fun `concurrent callers produce exactly one scan and all get the outcome`() = runTest {
        val coordinator = ScanCoordinator(this)
        val scans = AtomicInteger(0)
        val release = CompletableDeferred<Unit>()

        val callers = (1..5).map {
            async {
                coordinator.fullScan {
                    scans.incrementAndGet()
                    release.await()
                    true
                }
            }
        }

        // Let all five reach the gate before any scan can finish. `runCurrent`,
        // not `advanceUntilIdle`: the latter advances virtual time through every
        // pending task, which includes this coordinator's 180-second watchdog —
        // so it would fire the timeout in a test that is not about the timeout.
        testScheduler.runCurrent()
        release.complete(Unit)

        val outcomes = callers.map { it.await() }
        assertEquals("Exactly one scan must have run", 1, scans.get())
        assertTrue("Every caller must be told the outcome", outcomes.all { it })
        assertTrue(coordinator.hasBeenScanned)
        assertFalse(coordinator.isScanning)
    }

    @Test
    fun `a failed scan does not set hasBeenScanned`() = runTest {
        val coordinator = ScanCoordinator(this)
        assertFalse(coordinator.fullScan { false })
        assertFalse(
            "hasBeenScanned gates the send screen — a failed scan must not open it",
            coordinator.hasBeenScanned,
        )
    }

    @Test
    fun `a hung scan is given up on, and the next caller starts a fresh one`() = runTest {
        val coordinator = ScanCoordinator(this, timeoutMillis = 1_000L)
        var abandoned = 0
        coordinator.onAbandoned = { abandoned++ }
        val releaseHung = CompletableDeferred<Unit>()
        var hungGeneration = -1L

        val caller = async { coordinator.fullScan { hungGeneration = it; releaseHung.await(); true } }
        advanceTimeBy(600L)
        val joined = async { coordinator.fullScan { error("joins the running scan") } }
        advanceTimeBy(500L)

        assertFalse("told at the timeout", caller.await())
        assertFalse("and so is one that joined later", joined.await())
        assertEquals(1, abandoned)
        assertTrue(coordinator.timedOut)
        assertFalse(coordinator.isScanning)
        assertFalse(coordinator.isCurrent(hungGeneration))

        val releaseFresh = CompletableDeferred<Unit>()
        val fresh = async { coordinator.fullScan { releaseFresh.await(); true } }
        testScheduler.runCurrent()
        assertFalse("the new scan isn't the one that timed out", coordinator.timedOut)

        releaseHung.complete(Unit)
        testScheduler.runCurrent()
        assertFalse("the late result doesn't count", coordinator.hasBeenScanned)
        assertTrue("and doesn't end the new scan", coordinator.isScanning)

        releaseFresh.complete(Unit)
        assertTrue(fresh.await())
        assertTrue(coordinator.hasBeenScanned)
    }

    @Test
    fun `a finished scan's watchdog gives up on nothing`() = runTest {
        val coordinator = ScanCoordinator(this, timeoutMillis = 1_000L)
        assertTrue(coordinator.fullScan { true })
        advanceTimeBy(600L)

        val release = CompletableDeferred<Unit>()
        val next = async { coordinator.fullScan { release.await(); true } }
        advanceTimeBy(700L)
        assertTrue(coordinator.isScanning)
        assertFalse(coordinator.timedOut)

        release.complete(Unit)
        assertTrue(next.await())
    }

    @Test
    fun `a light sync stands down while a full scan is running`() = runTest {
        val coordinator = ScanCoordinator(this)
        val release = CompletableDeferred<Unit>()

        val caller = async { coordinator.fullScan { release.await(); true } }
        testScheduler.runCurrent()

        assertFalse(
            "Both paths applyUpdate and persist against the same Wallet",
            coordinator.mayLightSync(),
        )

        release.complete(Unit)
        caller.await()
        assertTrue(coordinator.mayLightSync())
    }

    @Test
    fun `clear forgets the scan state`() = runTest {
        val coordinator = ScanCoordinator(this)
        coordinator.fullScan { true }
        assertTrue(coordinator.hasBeenScanned)

        coordinator.clear()

        assertFalse(coordinator.hasBeenScanned)
        assertFalse(coordinator.isScanning)
        assertFalse(coordinator.timedOut)
    }

    // --- The light-sync claim (PR #99) ---------------------------------------

    @Test
    fun `a light sync claim is refused while another is held, and given again once released`() = runTest {
        val scans = ScanCoordinator(this)
        val first = scans.claimLightSync()!!
        assertFalse(first.replacesHungSync)

        assertEquals(null, scans.claimLightSync())

        scans.endLightSync(first)
        val second = scans.claimLightSync()!!
        assertFalse("the first ended rather than hung", second.replacesHungSync)
    }

    @Test
    fun `a claim held for two minutes counts as hung and is taken over`() = runTest {
        var now = 0L
        val scans = ScanCoordinator(this, nowMillis = { now })
        val hung = scans.claimLightSync()!!

        now += ScanCoordinator.LIGHT_SYNC_CLAIM_LIMIT_MILLIS - 1
        assertEquals("not yet hung", null, scans.claimLightSync())

        now += 1
        val takeover = scans.claimLightSync()!!
        assertTrue(takeover.replacesHungSync)

        // The hung one ending late must not release the claim that replaced it.
        scans.endLightSync(hung)
        assertEquals(null, scans.claimLightSync())

        scans.endLightSync(takeover)
        assertTrue(scans.claimLightSync() != null)
    }

    @Test
    fun `a hung light sync is taken over only while no earlier taken-over one is still stuck`() = runTest {
        var now = 0L
        val scans = ScanCoordinator(this, nowMillis = { now })
        val first = scans.claimLightSync()!!

        now += ScanCoordinator.LIGHT_SYNC_CLAIM_LIMIT_MILLIS
        val second = scans.claimLightSync()!!

        now += ScanCoordinator.LIGHT_SYNC_CLAIM_LIMIT_MILLIS
        assertEquals("the first still blocks a thread", null, scans.claimLightSync())

        scans.endLightSync(first)
        val third = scans.claimLightSync()!!
        assertTrue(third.replacesHungSync)
        scans.endLightSync(second)
        scans.endLightSync(third)
        assertTrue(scans.claimLightSync() != null)
    }

    @Test
    fun `a stuck light sync is released by a successful full scan, and only then`() = runTest {
        var now = 0L
        val scans = ScanCoordinator(this, nowMillis = { now })
        val first = scans.claimLightSync()!!
        now += ScanCoordinator.LIGHT_SYNC_CLAIM_LIMIT_MILLIS
        assertFalse("it can still be taken over", scans.lightSyncIsStuck)
        val second = scans.claimLightSync()!!
        assertFalse("not yet hung", scans.lightSyncIsStuck)
        now += ScanCoordinator.LIGHT_SYNC_CLAIM_LIMIT_MILLIS
        assertTrue(scans.lightSyncIsStuck)

        scans.fullScan { false }
        assertTrue(scans.lightSyncIsStuck)
        scans.fullScan { true }
        assertFalse(scans.lightSyncIsStuck)

        val third = scans.claimLightSync()!!
        assertFalse(third.replacesHungSync)
        now += ScanCoordinator.LIGHT_SYNC_CLAIM_LIMIT_MILLIS
        scans.endLightSync(first)
        assertTrue("the second's thread is still blocked", scans.lightSyncIsStuck)
        scans.endLightSync(second)
        assertFalse(scans.lightSyncIsStuck)
        assertTrue(scans.claimLightSync()!!.replacesHungSync)
    }

    @Test
    fun `a stored scan brought up to date counts as scanned, and a rescan request undoes it`() = runTest {
        val scans = ScanCoordinator(this)

        scans.markPreviouslyScanned()
        assertTrue(scans.hasBeenScanned)

        scans.markNeedsFullScan()
        assertFalse(scans.hasBeenScanned)
    }

    /** As on iOS, a light sync still running when the wallet is torn down keeps its claim. */
    @Test
    fun `clearing the scan state keeps a held light sync claim`() = runTest {
        val scans = ScanCoordinator(this)
        scans.claimLightSync()!!

        scans.clear()

        assertEquals(null, scans.claimLightSync())
    }

    /** A scan that outlived a teardown says nothing about the wallet opened after it. */
    @Test
    fun `a scan that ends after a clear does not mark the next wallet scanned`() = runTest {
        val scans = ScanCoordinator(this)
        val gate = CompletableDeferred<Unit>()
        var generation = -1L
        val scan = async { scans.fullScan { scanGeneration -> generation = scanGeneration; gate.await(); true } }
        testScheduler.runCurrent()
        assertTrue(scans.isCurrent(generation))

        scans.clear()
        assertFalse(scans.isCurrent(generation))
        gate.complete(Unit)
        scan.await()

        assertFalse(scans.hasBeenScanned)
    }
}
