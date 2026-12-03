package com.bittr.android.core.wallet.ldk.onchain

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `startBDK()` + `BackgroundSync`, driven on virtual time with no BDK.
 *
 * The loop is the piece that was missing after BIT-124 — `BdkWalletFactory.open`
 * and [OnchainSync] both existed with no caller — so what is asserted here is
 * the *sequence*: what has to succeed before the timer starts, what the timer
 * does, and what happens on the way out. All of it on the JVM, because
 * [OnchainSyncLoop] names no BDK type and [OnchainSync] is instantiated over
 * `String`.
 *
 * Three of these are negative controls rather than coverage:
 *
 * - `a failed full scan starts no light-sync timer` fails if the `return` after
 *   [OnchainLoopEvent.FullScanFailed] is softened into a fall-through. A light
 *   sync only revisits scripts the wallet has revealed, so a timer on an
 *   unscanned wallet is round trips that cannot find anything.
 * - `a second run does not re-scan` fails if `hasBeenScanned` is dropped. A node
 *   restart inside one process would otherwise pay for a second full scan.
 * - `cancellation clears the scan state before closing the wallet` fails if the
 *   teardown is written in the iOS listing's order. The generation bump has to
 *   land while the flags still describe a live wallet.
 *
 * BIT-144 added a fourth: the balance read borrows this loop's clock rather than
 * bringing a timer of its own, and `the balance read runs after each sync, not
 * before` fails if it is hoisted above the sync. `OnchainSync` runs the closure
 * scan at the end of a sync that applied, and the read's last cache write clears
 * the very outpoint that scan is about to need.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OnchainSyncLoopTest {

    /** A recording [OnchainWalletPort]. Idempotent, like `didStartBDK`. */
    private class FakeWallet(private var canOpen: Boolean = true) : OnchainWalletPort {

        val calls = mutableListOf<String>()
        var isOpen = false

        fun refuseToOpen() { canOpen = false }
        fun allowToOpen() { canOpen = true }

        override fun open(): Boolean {
            calls += "open"
            if (!canOpen) return false
            isOpen = true
            return true
        }

        override fun close() {
            calls += "close"
            isOpen = false
        }
    }

    /**
     * The minimum [OnchainSyncPort] this test needs: applies unless told not to.
     *
     * [OnchainSyncTest] is where the sequence inside a single sync is asserted.
     * What matters here is only whether it reported success.
     */
    private class StubPort : OnchainSyncPort<String, String, String, String> {

        var wallet: String? = "wallet"
        var applies = true
        var fullScans = 0
        var onFullScan: () -> Unit = {}
        var lightSyncs = 0

        override fun currentWallet(): String? = wallet

        override fun startFullScan(wallet: String): String = "full-scan-request"

        override fun fullScan(request: String, parameters: FullScanParameters): String {
            fullScans += 1
            onFullScan()
            if (!applies) throw IllegalStateException("electrum unreachable")
            return "update"
        }

        override fun startSyncWithRevealedSpks(wallet: String): String = "sync-request"

        override fun sync(request: String, parameters: LightSyncParameters): String {
            lightSyncs += 1
            if (!applies) throw IllegalStateException("electrum unreachable")
            return "update"
        }

        override fun applyUpdate(wallet: String, update: String) = Unit

        override fun persist(wallet: String) = Unit

        override fun reconnectElectrum() = Unit
        override fun forgetElectrum() = Unit
    }

    /** A [BdkScanRecord] in memory. */
    private class FakeRecord(var fullScanStored: Boolean = false) : BdkScanRecord {
        override var rebuildRequested = false
        override val hasStoredFullScan: Boolean get() = fullScanStored
        override var databaseCreatedAt: Long? = 1_000L
        override fun storeFullScanCompletion(scannedDatabaseCreatedAt: Long?) {
            fullScanStored = scannedDatabaseCreatedAt == databaseCreatedAt
        }
        override fun clearFullScanCompletion() { fullScanStored = false }
        override fun requestRebuild() { rebuildRequested = true; fullScanStored = false }
        override fun clearRebuildRequest() { rebuildRequested = false }
    }

    private class Fixture(val scope: TestScope, canOpen: Boolean = true) {

        val wallet = FakeWallet(canOpen)
        val port = StubPort()
        val scans = ScanCoordinator(scope, nowMillis = { scope.testScheduler.currentTime })
        val record = FakeRecord()
        val events = mutableListOf<OnchainLoopEvent>()
        var reopens = 0

        fun loop(
            balances: WalletBalanceRead? = null,
            foregroundReturns: kotlinx.coroutines.flow.Flow<Unit>? = null,
            syncNode: (() -> Unit)? = null,
            lightSyncScope: CoroutineScope = scope,
        ) = OnchainSyncLoop(
            wallet = wallet,
            sync = OnchainSync(
                port,
                scans,
                closures = null,
                record = record,
                reopenWallet = {
                    reopens += 1
                    // The open after a rebuild request builds the wallet from scratch.
                    record.clearRebuildRequest()
                    true
                },
            ),
            scans = scans,
            record = record,
            balances = balances,
            foregroundReturns = foregroundReturns,
            syncNode = syncNode,
            lightSyncScope = lightSyncScope,
            report = { events += it },
        )
    }

    // ---- Home's pull-to-refresh: a rebuild. ----

    @Test
    fun `rebuild now rebuilds the wallet, scans it in full and answers with the balance read`() = runTest {
        val fixture = Fixture(this)
        var reads = 0
        val loop = fixture.loop(balances = { reads += 1; true })
        val runner = launch { loop.run() }
        runCurrent()
        assertEquals("after the node sync, and after the scan", 2, reads)
        assertEquals(1, fixture.port.fullScans)

        // `markBdkNeedsRebuild()`, as the refresh does before asking.
        fixture.scans.markNeedsFullScan()
        fixture.record.requestRebuild()
        var answer: Boolean? = null
        val request = launch { answer = loop.rebuildNow() }
        runCurrent()

        assertEquals("the request does not wait for the 30 s interval", true, answer)
        assertEquals(1, fixture.reopens)
        assertEquals(2, fixture.port.fullScans)
        assertEquals(0, fixture.port.lightSyncs)
        assertEquals(3, reads)
        assertTrue(fixture.scans.hasBeenScanned)
        assertTrue("the rebuilt wallet's scan is stored", fixture.record.fullScanStored)

        // The timer carries on from there.
        advanceTimeBy(OnchainSyncLoop.LIGHT_SYNC_INTERVAL_MILLIS)
        runCurrent()
        assertEquals(1, fixture.port.lightSyncs)

        request.cancelAndJoin()
        runner.cancelAndJoin()
    }

    /**
     * A refresh whose rebuild fails keeps the loop and the wallet. As iOS's timer stays stopped,
     * nothing syncs on the timer then, and the scan is tried again when the app returns.
     */
    @Test
    fun `a failed rebuild keeps the loop, and scans again when the app returns`() = runTest {
        val fixture = Fixture(this)
        val returns = kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        val loop = fixture.loop(foregroundReturns = returns)
        val runner = launch { loop.run() }
        runCurrent()

        fixture.port.applies = false
        fixture.scans.markNeedsFullScan()
        var answer: Boolean? = null
        launch { answer = loop.rebuildNow() }
        runCurrent()

        assertEquals(false, answer)
        assertEquals(OnchainLoopEvent.FullScanFailed, fixture.events.last())
        assertFalse("the runner keeps going", runner.isCompleted)
        assertTrue("and the wallet stays open", fixture.wallet.isOpen)

        val fullScans = fixture.port.fullScans
        advanceTimeBy(OnchainSyncLoop.LIGHT_SYNC_INTERVAL_MILLIS * 3)
        runCurrent()
        assertEquals("no scan on the timer", fullScans, fixture.port.fullScans)
        assertEquals("and no light sync", 0, fixture.port.lightSyncs)

        fixture.port.applies = true
        returns.emit(Unit)
        runCurrent()
        assertEquals(OnchainLoopEvent.FullScanApplied, fixture.events.last())
        assertTrue(fixture.scans.hasBeenScanned)

        // Then light syncs again.
        advanceTimeBy(OnchainSyncLoop.LIGHT_SYNC_INTERVAL_MILLIS)
        runCurrent()
        assertEquals(1, fixture.port.lightSyncs)

        runner.cancelAndJoin()
    }

    /** iOS stops `BackgroundSync` at the pull, so no light sync is running when the rebuild wants the database. */
    @Test
    fun `light syncs pause from the pull until the rebuild has run`() = runTest {
        val fixture = Fixture(this)
        val loop = fixture.loop()
        val runner = launch { loop.run() }
        runCurrent()

        loop.pauseLightSyncs()
        advanceTimeBy(OnchainSyncLoop.LIGHT_SYNC_INTERVAL_MILLIS * 3)
        runCurrent()
        assertEquals(0, fixture.port.lightSyncs)

        launch { loop.rebuildNow() }
        runCurrent()
        advanceTimeBy(OnchainSyncLoop.LIGHT_SYNC_INTERVAL_MILLIS)
        runCurrent()
        assertEquals(1, fixture.port.lightSyncs)

        runner.cancelAndJoin()
    }

    @Test
    fun `rebuild now stores the request, so the next start rebuilds if this run doesn't`() = runTest {
        val fixture = Fixture(this, canOpen = false)
        val loop = fixture.loop()

        val request = launch { loop.rebuildNow() }
        runCurrent()

        assertTrue(fixture.record.rebuildRequested)
        request.cancelAndJoin()
    }

    /** A request left from before a run is answered without a second scan: that run's open rebuilt. */
    @Test
    fun `a rebuild request from before a run is answered at its start`() = runTest {
        val fixture = Fixture(this)
        val loop = fixture.loop()
        var answer: Boolean? = null
        launch { answer = loop.rebuildNow() }
        runCurrent()

        val runner = launch { loop.run() }
        runCurrent()

        assertEquals(false, answer)
        assertEquals(listOf(OnchainLoopEvent.FullScanApplied), fixture.events)
        assertEquals(1, fixture.port.fullScans)

        runner.cancelAndJoin()
    }

    @Test
    fun `a rebuild request still waiting when the loop stops is answered with no reading`() = runTest {
        val fixture = Fixture(this, canOpen = false)
        val loop = fixture.loop(balances = { true })
        var answer: Boolean? = null
        val request = launch { answer = loop.rebuildNow() }
        runCurrent()
        assertEquals(null, answer)

        launch { loop.run() }
        runCurrent()
        assertEquals(false, answer)
        request.cancelAndJoin()
    }

    // ---- The start, with a stored full scan (PR #99). ----

    @Test
    fun `a stored full scan is brought up to date by a light sync instead of scanned again`() = runTest {
        val fixture = Fixture(this)
        fixture.record.fullScanStored = true
        val balances = FakeBalanceRead()
        val runner = launch { fixture.loop(balances).run() }
        runCurrent()

        assertEquals(0, fixture.port.fullScans)
        assertEquals(1, fixture.port.lightSyncs)
        assertTrue(fixture.scans.hasBeenScanned)
        assertEquals(
            listOf(OnchainLoopEvent.BalancesRead, OnchainLoopEvent.LoadedWalletLightSynced, OnchainLoopEvent.BalancesRead),
            fixture.events,
        )

        // And the timer follows.
        advanceTimeBy(OnchainSyncLoop.LIGHT_SYNC_INTERVAL_MILLIS)
        runCurrent()
        assertEquals(2, fixture.port.lightSyncs)

        runner.cancelAndJoin()
    }

    /** The loaded data may be stale, so it is scanned in full. */
    @Test
    fun `a stored full scan whose light sync fails is scanned in full`() = runTest {
        val fixture = Fixture(this)
        fixture.record.fullScanStored = true
        val failingOnce = object : OnchainSyncPort<String, String, String, String> by fixture.port {
            var failed = false
            override fun sync(request: String, parameters: LightSyncParameters): String {
                if (!failed) {
                    failed = true
                    throw IllegalStateException("electrum unreachable")
                }
                return fixture.port.sync(request, parameters)
            }
        }
        val runner = launch {
            OnchainSyncLoop(
                wallet = fixture.wallet,
                sync = OnchainSync(failingOnce, fixture.scans, closures = null, record = fixture.record, reopenWallet = null),
                scans = fixture.scans,
                record = fixture.record,
                balances = null,
                foregroundReturns = null,
                syncNode = null,
                lightSyncScope = this@runTest,
                report = { fixture.events += it },
            ).run()
        }
        runCurrent()

        assertEquals(listOf(OnchainLoopEvent.FullScanApplied), fixture.events)
        assertEquals(1, fixture.port.fullScans)

        runner.cancelAndJoin()
    }

    @Test
    fun `a stored full scan waits for a running light sync and tries again`() = runTest {
        val fixture = Fixture(this)
        fixture.record.fullScanStored = true
        val held = fixture.scans.claimLightSync()!!
        val runner = launch { fixture.loop().run() }
        runCurrent()
        assertEquals(0, fixture.port.lightSyncs)
        assertEquals(0, fixture.port.fullScans)

        fixture.scans.endLightSync(held)
        advanceTimeBy(OnchainSyncLoop.LOADED_WALLET_RETRY_MILLIS)
        runCurrent()

        assertEquals(1, fixture.port.lightSyncs)
        assertEquals(0, fixture.port.fullScans)
        assertEquals(listOf(OnchainLoopEvent.LoadedWalletLightSynced), fixture.events)

        runner.cancelAndJoin()
    }

    /** Runs a start with a stored scan whose light syncs block in [onLightSync], until [isDone]. */
    private fun startWithSlowLightSyncs(
        onLightSync: (number: Int) -> Unit,
        isDone: (Fixture) -> Boolean,
        check: (Fixture) -> Unit,
    ) = runBlocking {
        val scheduled = TestScope()
        val fixture = Fixture(scheduled)
        fixture.record.fullScanStored = true
        val started = AtomicInteger()
        val slowSyncs = object : OnchainSyncPort<String, String, String, String> by fixture.port {
            override fun sync(request: String, parameters: LightSyncParameters): String {
                onLightSync(started.incrementAndGet())
                return "update"
            }
        }
        val syncScope = CoroutineScope(Dispatchers.IO)
        try {
            val runner = scheduled.launch {
                OnchainSyncLoop(
                    wallet = fixture.wallet,
                    sync = OnchainSync(slowSyncs, fixture.scans, closures = null, record = fixture.record, reopenWallet = null),
                    scans = fixture.scans,
                    record = fixture.record,
                    balances = null,
                    foregroundReturns = null,
                    syncNode = null,
                    lightSyncScope = syncScope,
                    report = { fixture.events += it },
                ).run()
            }
            withTimeout(10_000) {
                while (!isDone(fixture)) {
                    scheduled.testScheduler.advanceTimeBy(1_000)
                    scheduled.testScheduler.runCurrent()
                    kotlinx.coroutines.delay(1)
                }
            }
            check(fixture)
            runner.cancel()
            scheduled.testScheduler.runCurrent()
        } finally {
            syncScope.cancel()
        }
    }

    @Test
    fun `light syncs that hang at the start end in a full scan`() {
        val release = CountDownLatch(1)
        val hanging = CountDownLatch(2)
        try {
            startWithSlowLightSyncs(
                onLightSync = { hanging.countDown(); release.await() },
                isDone = { it.port.fullScans > 0 },
            ) { fixture ->
                assertEquals("no third light sync was blocked", 0L, hanging.count)
                assertEquals(OnchainLoopEvent.FullScanApplied, fixture.events.first())
                assertTrue(fixture.scans.hasBeenScanned)
            }
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `a light sync at the start that succeeds after its limit still counts`() {
        val releaseFirst = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        try {
            startWithSlowLightSyncs(
                onLightSync = { number ->
                    if (number == 1) {
                        releaseFirst.await()
                    } else {
                        releaseFirst.countDown()
                        releaseSecond.await()
                    }
                },
                isDone = { it.events.isNotEmpty() },
            ) { fixture ->
                assertEquals(OnchainLoopEvent.LoadedWalletLightSynced, fixture.events.first())
                assertTrue(fixture.scans.hasBeenScanned)
                assertEquals(0, fixture.port.fullScans)
            }
        } finally {
            releaseFirst.countDown()
            releaseSecond.countDown()
        }
    }

    /** Each fails once the next has taken over, so light syncs never count as stuck. */
    @Test
    fun `light syncs at the start that keep passing their limit end in a full scan`() {
        val releases = List(100) { CountDownLatch(1) }
        try {
            startWithSlowLightSyncs(
                onLightSync = { number ->
                    if (number > 1) releases[number - 2].countDown()
                    releases[number - 1].await()
                    throw IllegalStateException("electrum unreachable")
                },
                isDone = { it.port.fullScans > 0 },
            ) { fixture ->
                assertEquals(OnchainLoopEvent.FullScanApplied, fixture.events.first())
            }
        } finally {
            releases.forEach { it.countDown() }
        }
    }

    @Test
    fun `a full scan at the start is stored`() = runTest {
        val fixture = Fixture(this)
        val runner = launch { fixture.loop().run() }
        runCurrent()

        assertTrue(fixture.record.fullScanStored)

        runner.cancelAndJoin()
    }

    @Test
    fun `a start scans and then light-syncs on the iOS interval`() = runTest {
        val fixture = Fixture(this)
        val runner = launch { fixture.loop().run() }

        runCurrent()
        assertEquals(listOf(OnchainLoopEvent.FullScanApplied), fixture.events)
        assertEquals("no light sync before the first interval", 0, fixture.port.lightSyncs)

        // `BackgroundSync.swift:18` — first fire at +30s, then every 30s.
        advanceTimeBy(OnchainSyncLoop.LIGHT_SYNC_INTERVAL_MILLIS)
        runCurrent()
        assertEquals(1, fixture.port.lightSyncs)

        advanceTimeBy(OnchainSyncLoop.LIGHT_SYNC_INTERVAL_MILLIS * 3)
        runCurrent()
        assertEquals(4, fixture.port.lightSyncs)
        assertEquals(
            listOf(
                OnchainLoopEvent.FullScanApplied,
                OnchainLoopEvent.LightSyncApplied,
                OnchainLoopEvent.LightSyncApplied,
                OnchainLoopEvent.LightSyncApplied,
                OnchainLoopEvent.LightSyncApplied,
            ),
            fixture.events,
        )

        runner.cancelAndJoin()
    }

    @Test
    fun `a wallet that will not open ends the runner and scans nothing`() = runTest {
        val fixture = Fixture(this, canOpen = false)

        fixture.loop().run()

        assertEquals(listOf(OnchainLoopEvent.WalletUnavailable), fixture.events)
        assertEquals(0, fixture.port.fullScans)
        // iOS's `guard let cachedMnemonic else { return false }` is a teardown,
        // not an error, and the close still runs.
        assertEquals(listOf("open", "close"), fixture.wallet.calls)
    }

    @Test
    fun `a failed full scan starts no light-sync timer`() = runTest {
        val fixture = Fixture(this)
        fixture.port.applies = false

        fixture.loop().run()

        assertEquals(listOf(OnchainLoopEvent.FullScanFailed), fixture.events)
        assertEquals(1, fixture.port.fullScans)
        // The negative control: the loop returned rather than falling through to
        // `delay`, so no amount of virtual time produces a light sync.
        advanceTimeBy(OnchainSyncLoop.LIGHT_SYNC_INTERVAL_MILLIS * 10)
        runCurrent()
        assertEquals(0, fixture.port.lightSyncs)
        assertFalse(fixture.scans.hasBeenScanned)
    }

    @Test
    fun `a second run does not re-scan`() = runTest {
        val fixture = Fixture(this)

        val first = launch { fixture.loop().run() }
        runCurrent()
        assertEquals(1, fixture.port.fullScans)
        first.cancelAndJoin()

        // `ScanCoordinator.clear()` runs on the way out, so the *shared*
        // coordinator a second node start would be handed is a fresh one — which
        // is why this fixture rebuilds the loop against a coordinator that was
        // deliberately not cleared. iOS's `bdkWalletHasBeenScanned` is a property
        // of the process, and this is the branch that reads it.
        val scans = ScanCoordinator(this)
        scans.fullScan { true }
        assertTrue(scans.hasBeenScanned)

        val port = StubPort()
        val events = mutableListOf<OnchainLoopEvent>()
        val second = launch {
            OnchainSyncLoop(
                wallet = FakeWallet(),
                sync = OnchainSync(port, scans, closures = null, record = null, reopenWallet = null),
                scans = scans,
                record = null,
                balances = null,
                foregroundReturns = null,
                syncNode = null,
                lightSyncScope = this@runTest,
                report = { events += it },
            ).run()
        }
        runCurrent()

        assertEquals(listOf(OnchainLoopEvent.AlreadyScanned, OnchainLoopEvent.LightSyncApplied), events)
        assertEquals("no second full scan", 0, port.fullScans)
        assertEquals("a light sync at once, as iOS has since PR #99", 1, port.lightSyncs)

        // It still gets the timer — iOS's `guard !hasBeenScanned else { restart
        // the light sync timer; return }`.
        advanceTimeBy(OnchainSyncLoop.LIGHT_SYNC_INTERVAL_MILLIS)
        runCurrent()
        assertEquals(2, port.lightSyncs)

        second.cancelAndJoin()
    }

    @Test
    fun `a light sync that does not apply is reported and the timer continues`() = runTest {
        val fixture = Fixture(this)
        val runner = launch { fixture.loop().run() }
        runCurrent()

        // The connectivity case: the wallet scanned, then Electrum went away.
        fixture.port.applies = false
        advanceTimeBy(OnchainSyncLoop.LIGHT_SYNC_INTERVAL_MILLIS)
        runCurrent()
        assertEquals(OnchainLoopEvent.LightSyncSkipped, fixture.events.last())

        // And it recovers, rather than the loop having ended on the failure.
        fixture.port.applies = true
        advanceTimeBy(OnchainSyncLoop.LIGHT_SYNC_INTERVAL_MILLIS)
        runCurrent()
        assertEquals(OnchainLoopEvent.LightSyncApplied, fixture.events.last())

        runner.cancelAndJoin()
    }

    // ---- The balance read, which borrows this loop's clock. ----

    /**
     * A [WalletBalanceRead] that records when it ran and can report no node.
     *
     * `WalletBalanceReaderTest` owns what a read *does*. What matters here is
     * only when the loop calls it and what it reports.
     */
    private class FakeBalanceRead(var hasNode: Boolean = true) : WalletBalanceRead {
        var reads = 0
        override fun read(): Boolean {
            reads += 1
            return hasNode
        }
    }

    /**
     * The ordering the closure scan depends on.
     *
     * `OnchainSync` records a closure at the end of a sync that applied, using
     * the funding outpoint this read wrote on an earlier tick — and the read's
     * third cache write *clears* that outpoint once a closure is pending. Hoist
     * the read above `sync.lightSync()` and the clear lands in the same tick the
     * scan was about to use it, so the closing transaction is never recorded.
     *
     * The event sequence is what pins it: one `BalancesRead` before the wallet opens,
     * which can't clear the outpoint, and then one after each sync event.
     */
    @Test
    fun `the balance read runs before the wallet opens, and then after each sync`() = runTest {
        val fixture = Fixture(this)
        val balances = FakeBalanceRead()
        val runner = launch { fixture.loop(balances).run() }

        runCurrent()
        assertEquals(
            listOf(OnchainLoopEvent.BalancesRead, OnchainLoopEvent.FullScanApplied, OnchainLoopEvent.BalancesRead),
            fixture.events,
        )

        advanceTimeBy(OnchainSyncLoop.LIGHT_SYNC_INTERVAL_MILLIS * 2)
        runCurrent()
        assertEquals(
            listOf(
                OnchainLoopEvent.BalancesRead,
                OnchainLoopEvent.FullScanApplied,
                OnchainLoopEvent.BalancesRead,
                OnchainLoopEvent.LightSyncApplied,
                OnchainLoopEvent.BalancesRead,
                OnchainLoopEvent.LightSyncApplied,
                OnchainLoopEvent.BalancesRead,
            ),
            fixture.events,
        )
        assertEquals("one read per tick, plus the two at the start", 4, balances.reads)

        runner.cancelAndJoin()
    }

    /**
     * The read is a *node* read. BDK failing to reach Electrum says nothing about
     * whether a channel has opened or closed, so a skipped light sync still gets
     * one — otherwise a wallet with a flaky Electrum server would stop watching
     * its channel for as long as the server was down.
     */
    @Test
    fun `a light sync that did not apply still reads the balances`() = runTest {
        val fixture = Fixture(this)
        val balances = FakeBalanceRead()
        val runner = launch { fixture.loop(balances).run() }
        runCurrent()

        fixture.port.applies = false
        advanceTimeBy(OnchainSyncLoop.LIGHT_SYNC_INTERVAL_MILLIS)
        runCurrent()

        assertEquals(
            listOf(OnchainLoopEvent.LightSyncSkipped, OnchainLoopEvent.BalancesRead),
            fixture.events.takeLast(2),
        )

        runner.cancelAndJoin()
    }

    /** A stop between two ticks. Reported rather than silent, and the loop continues. */
    @Test
    fun `no node to read is reported and the timer keeps running`() = runTest {
        val fixture = Fixture(this)
        val balances = FakeBalanceRead(hasNode = false)
        val runner = launch { fixture.loop(balances).run() }
        runCurrent()
        assertEquals(OnchainLoopEvent.BalancesUnavailable, fixture.events.last())

        balances.hasNode = true
        advanceTimeBy(OnchainSyncLoop.LIGHT_SYNC_INTERVAL_MILLIS)
        runCurrent()
        assertEquals(OnchainLoopEvent.BalancesRead, fixture.events.last())

        runner.cancelAndJoin()
    }

    @Test
    fun `a failed full scan has already read the balances`() = runTest {
        val fixture = Fixture(this)
        val balances = FakeBalanceRead()
        fixture.port.applies = false

        fixture.loop(balances).run()

        assertEquals(listOf(OnchainLoopEvent.BalancesRead, OnchainLoopEvent.FullScanFailed), fixture.events)
        assertEquals(1, balances.reads)
    }

    /**
     * A second node inside one process skips the full scan and still reads.
     *
     * The outpoint to watch is a question about the channels *this* node reports,
     * and `ScanCoordinator.hasBeenScanned` says nothing about them.
     */
    @Test
    fun `an already-scanned wallet still reads the balances at the start`() = runTest {
        val scans = ScanCoordinator(this)
        scans.fullScan { true }
        assertTrue(scans.hasBeenScanned)

        val balances = FakeBalanceRead()
        val events = mutableListOf<OnchainLoopEvent>()
        val runner = launch {
            OnchainSyncLoop(
                wallet = FakeWallet(),
                sync = OnchainSync(StubPort(), scans, closures = null, record = null, reopenWallet = null),
                scans = scans,
                record = null,
                balances = balances,
                foregroundReturns = null,
                syncNode = null,
                lightSyncScope = this@runTest,
                report = { events += it },
            ).run()
        }
        runCurrent()

        assertEquals(
            listOf(
                OnchainLoopEvent.BalancesRead,
                OnchainLoopEvent.AlreadyScanned,
                OnchainLoopEvent.LightSyncApplied,
                OnchainLoopEvent.BalancesRead,
            ),
            events,
        )

        runner.cancelAndJoin()
    }

    @Test
    fun `cancellation closes the wallet`() = runTest {
        val fixture = Fixture(this)
        val runner = launch { fixture.loop().run() }
        runCurrent()
        assertTrue(fixture.wallet.isOpen)

        runner.cancelAndJoin()

        // ARC does this on iOS; here it is the `finally`, and it is the reason
        // the loop has one — a stop on Android arrives as a cancellation.
        assertEquals(listOf("open", "close"), fixture.wallet.calls)
        assertFalse(fixture.wallet.isOpen)
    }

    @Test
    fun `cancellation clears the scan state before closing the wallet`() = runTest {
        val fixture = Fixture(this)
        val order = mutableListOf<String>()

        // `hasBeenScanned` is true until `clear()`, so reading it from inside
        // `close()` says which of the two ran first.
        val wallet = object : OnchainWalletPort {
            override fun open(): Boolean = true
            override fun close() {
                order += if (fixture.scans.hasBeenScanned) "close-before-clear" else "close-after-clear"
            }
        }

        val runner = launch {
            OnchainSyncLoop(
                wallet = wallet,
                sync = OnchainSync(fixture.port, fixture.scans, closures = null, record = null, reopenWallet = null),
                scans = fixture.scans,
                record = null,
                balances = null,
                foregroundReturns = null,
                syncNode = null,
                lightSyncScope = this@runTest,
            ).run()
        }
        runCurrent()
        assertTrue(fixture.scans.hasBeenScanned)

        runner.cancelAndJoin()

        // The negative control. Written in the iOS listing's order — references
        // first, flags after — this reads `close-before-clear`, and a watchdog
        // still armed for the abandoned scan could mark the next node's.
        assertEquals(listOf("close-after-clear"), order)
    }

    // ---- A failed start, retried on each return to the foreground (iOS #95). ----

    @Test
    fun `a failed start keeps the wallet open and scans again when the app returns`() = runTest {
        val fixture = Fixture(this)
        val returns = kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        fixture.port.applies = false
        val runner = launch { fixture.loop(foregroundReturns = returns).run() }
        runCurrent()

        assertEquals(listOf(OnchainLoopEvent.FullScanFailed), fixture.events)
        assertFalse("the runner waits rather than ending", runner.isCompleted)
        assertTrue(fixture.wallet.isOpen)
        advanceTimeBy(OnchainSyncLoop.LIGHT_SYNC_INTERVAL_MILLIS * 3)
        runCurrent()
        assertEquals("no timer, and no retry, while the app stays away", 1, fixture.port.fullScans)
        assertEquals(0, fixture.port.lightSyncs)

        // Back in the foreground, and still failing: one more try, then it waits again.
        returns.emit(Unit)
        runCurrent()
        assertEquals(2, fixture.port.fullScans)

        // Back again, and this time it scans: the timer starts.
        fixture.port.applies = true
        returns.emit(Unit)
        runCurrent()
        assertEquals(OnchainLoopEvent.FullScanApplied, fixture.events.last())
        assertTrue(fixture.scans.hasBeenScanned)
        advanceTimeBy(OnchainSyncLoop.LIGHT_SYNC_INTERVAL_MILLIS)
        runCurrent()
        assertEquals(1, fixture.port.lightSyncs)

        runner.cancelAndJoin()
    }

    /** A pull to refresh while the start waits is run at once rather than left waiting. */
    @Test
    fun `a failed start runs a rebuild asked for while it waits`() = runTest {
        val fixture = Fixture(this)
        fixture.port.applies = false
        val loop = fixture.loop(balances = { true }, foregroundReturns = kotlinx.coroutines.flow.MutableSharedFlow())
        val runner = launch { loop.run() }
        runCurrent()

        fixture.port.applies = true
        var answer: Boolean? = null
        launch { answer = loop.rebuildNow() }
        runCurrent()

        assertEquals("answered with the reading after the scan", true, answer)
        assertEquals(1, fixture.reopens)
        assertTrue(fixture.scans.hasBeenScanned)
        assertEquals(
            "a reading before the failed start, and one that answers the rebuild",
            listOf(
                OnchainLoopEvent.BalancesRead,
                OnchainLoopEvent.FullScanFailed,
                OnchainLoopEvent.FullScanApplied,
                OnchainLoopEvent.BalancesRead,
            ),
            fixture.events,
        )

        runner.cancelAndJoin()
    }

    // ---- The node sync at the start, and a wallet that won't open (iOS #135). ----

    @Test
    fun `the node syncs before the wallet opens`() = runTest {
        val fixture = Fixture(this)
        var callsAtSync: List<String>? = null
        val runner = launch { fixture.loop(syncNode = { callsAtSync = fixture.wallet.calls.toList() }).run() }
        runCurrent()

        assertEquals(emptyList<String>(), callsAtSync)
        assertEquals(listOf("open"), fixture.wallet.calls)

        runner.cancelAndJoin()
    }

    @Test
    fun `a wallet that will not open is read once, and opened when the app returns`() = runTest {
        val fixture = Fixture(this, canOpen = false)
        val balances = FakeBalanceRead()
        val returns = kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        val runner = launch { fixture.loop(balances, returns).run() }
        runCurrent()

        assertEquals(listOf(OnchainLoopEvent.BalancesRead, OnchainLoopEvent.WalletUnavailable), fixture.events)
        assertFalse("the runner waits rather than ending", runner.isCompleted)

        returns.emit(Unit)
        runCurrent()
        assertEquals(listOf("open", "open"), fixture.wallet.calls)
        assertEquals(0, fixture.port.fullScans)

        fixture.wallet.allowToOpen()
        returns.emit(Unit)
        runCurrent()
        assertTrue(fixture.wallet.isOpen)
        assertTrue(fixture.scans.hasBeenScanned)
        assertEquals(2, balances.reads)

        runner.cancelAndJoin()
    }

    @Test
    fun `a pull to refresh is answered while the wallet will not open`() = runTest {
        val fixture = Fixture(this, canOpen = false)
        val loop = fixture.loop(FakeBalanceRead(), kotlinx.coroutines.flow.MutableSharedFlow())
        val runner = launch { loop.run() }
        runCurrent()

        var answer: Boolean? = null
        launch { answer = loop.rebuildNow() }
        runCurrent()
        assertEquals(false, answer)

        fixture.wallet.allowToOpen()
        launch { answer = loop.rebuildNow() }
        runCurrent()
        assertEquals(true, answer)

        runner.cancelAndJoin()
    }

    @Test
    fun `a stop does not wait for a hung node sync`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val syncScope = CoroutineScope(Dispatchers.IO)
        val loop = Fixture(TestScope()).loop(
            syncNode = {
                started.countDown()
                release.await()
            },
            lightSyncScope = syncScope,
        )
        try {
            runBlocking {
                val runner = launch(Dispatchers.IO) { loop.run() }
                started.await()
                withTimeout(5_000) { runner.cancelAndJoin() }
            }
        } finally {
            release.countDown()
            syncScope.cancel()
        }
    }

    @Test
    fun `a return during an attempt that fails tries again at once`() = runTest {
        val fixture = Fixture(this)
        val returns = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        fixture.port.applies = false
        fixture.port.onFullScan = { if (fixture.port.fullScans == 1) returns.tryEmit(Unit) }
        val runner = launch { fixture.loop(foregroundReturns = returns).run() }
        runCurrent()

        assertEquals(2, fixture.port.fullScans)

        runner.cancelAndJoin()
    }

    @Test
    fun `waiting for the scan retries a failed start, and answers with how that went`() = runTest {
        val fixture = Fixture(this)
        fixture.port.applies = false
        val loop = fixture.loop(foregroundReturns = kotlinx.coroutines.flow.MutableSharedFlow())
        val runner = launch { loop.run() }
        runCurrent()
        assertEquals(1, fixture.port.fullScans)

        var answer: Boolean? = null
        launch { answer = loop.awaitScan() }
        runCurrent()
        assertEquals(false, answer)
        assertEquals(2, fixture.port.fullScans)

        fixture.port.applies = true
        launch { answer = loop.awaitScan() }
        runCurrent()
        assertEquals(true, answer)

        launch { answer = loop.awaitScan() }
        runCurrent()
        assertEquals("a scanned wallet isn't scanned again", 3, fixture.port.fullScans)

        runner.cancelAndJoin()
    }

    @Test
    fun `the first reading does not wait for a scan that hangs`() = runTest {
        val fixture = Fixture(this)
        val balances = FakeBalanceRead()
        var readsBeforeScan = -1
        fixture.port.onFullScan = { readsBeforeScan = balances.reads }
        val runner = launch { fixture.loop(balances).run() }
        runCurrent()

        assertEquals(1, readsBeforeScan)

        runner.cancelAndJoin()
    }
}
