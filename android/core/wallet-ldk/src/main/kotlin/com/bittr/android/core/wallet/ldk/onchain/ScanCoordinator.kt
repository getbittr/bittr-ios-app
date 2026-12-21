package com.bittr.android.core.wallet.ldk.onchain

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * One BDK full scan at a time, and every caller told how it went.
 *
 * Port of `BdkScanState` + `didSyncBdkWallet` + `lightSyncBdkWallet`
 * (`BDKManager.swift:17–95`, `:196–330`). The iOS shape is a lock, three flags
 * (`isScanning` / `hasBeenScanned` / `timedOut`), an array of waiter closures,
 * and a 180-second watchdog.
 *
 * Four call sites branch on those flags to decide whether the user may even open
 * the send screen (`SendViewController.swift:144`, `:317`,
 * `SendableAmount.swift:102`, `SwapViewController.swift:122`), and a fifth
 * raises an alert off `timedOut` (`AlertManager.swift:77`). They are UI state,
 * not diagnostics, which is why the defect below matters.
 *
 * ## The watchdog is rewritten, not ported, and this is the reason
 *
 * iOS schedules the watchdog with `asyncAfter(deadline: .now() + 180)` and never
 * cancels it (`BDKManager.swift:215–219`). `DispatchQueue.asyncAfter` has no
 * cancellation, so **the timer always fires at +180s, including long after its
 * own scan finished.** `markBdkScanTimedOut()` then does this:
 *
 * ```swift
 * guard _isScanning else { return }
 * _timedOut = true
 * ```
 *
 * The guard checks *whether a scan is running*, not *whether it is the scan this
 * timer belongs to*. So a scan that completes in two seconds leaves a live timer
 * that, three minutes later, flags whatever healthy scan happens to be running
 * at that moment as timed out — and `AlertManager` shows the user a scan-failed
 * alert for a scan that is fine. The overlap is uncommon, but on Android process
 * death is routine and Doze stretches a scan across the window where the
 * previous timer is still armed.
 *
 * A literal port would therefore import a latent iOS bug into the one place it
 * reliably fires. So the timeout here is scoped to the scan it belongs to, via
 * [generation]: a watchdog can only ever mark out the scan it was started for.
 * This is a defect fix, not a design deviation.
 *
 * ## A hung scan is given up on
 *
 * Electrum calls have no timeout, so a scan can hang for good. At [timeoutMillis] after its
 * start the watchdog gives up on it, as iOS's does since `a1d069a5`: everyone waiting is told
 * `false`, the next caller starts a fresh scan with a new Electrum client ([onAbandoned]), and
 * the old one can neither apply its update nor count as scanned when it returns.
 *
 * ## One light sync at a time, and a hung one gives way
 *
 * `BdkScanState.claimLightSync()` (PR #99). A light sync holds a claim while it
 * runs, and a second one skips rather than updating the wallet beside it. A claim
 * held longer than [LIGHT_SYNC_CLAIM_LIMIT_MILLIS] counts as hung: the next light
 * sync takes it over and reconnects to Electrum, since the hung one's connection
 * may be stuck. A second one that hangs while the first is still blocked is stuck
 * ([lightSyncIsStuck]) until a full scan succeeds or a rebuild releases it (iOS #139).
 *
 * Proved by `ScanCoordinatorTest`, including the cross-talk case as a negative
 * control: a timer from a finished scan must not mark a live one.
 */
class ScanCoordinator(
    /**
     * The scope the scan runs in. Must outlive any individual caller, for the
     * same reason `NodeStartGate` takes one: a `lifecycleScope` cancelled by a
     * rotation would otherwise cancel the scan out from under every caller
     * attached to it.
     */
    private val scope: CoroutineScope,
    /** iOS's 180 seconds (`BDKManager.swift:216`). Injected so tests need no wait. */
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    /** A monotonic clock in milliseconds, for the light-sync claim. Injected so tests need no wait. */
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
) {

    private val lock = Any()

    private class Scan(val generation: Long) {
        val outcome = CompletableDeferred<Boolean>()
    }

    private var inFlight: Scan? = null

    // Must not block or throw.
    @Volatile
    var onAbandoned: () -> Unit = {}

    /**
     * Which scan is current. Incremented per claimed scan so a watchdog can tell
     * "my scan" from "a scan" — the distinction iOS's guard is missing.
     */
    private var generation: Long = 0

    private var scanned = false
    private var timedOutGeneration: Long = -1
    private var lightSync: LightSyncClaim? = null
    private var lightSyncClaims: Long = 0

    /** Light syncs taken over as hung that have not returned: each still blocks a thread in Electrum. */
    private var abandonedLightSyncs = 0

    /** `bdkWalletIsScanning`. A full scan is running right now. */
    val isScanning: Boolean get() = synchronized(lock) { inFlight != null }

    /**
     * `bdkWalletHasBeenScanned`. A full scan has finished since launch, or a stored
     * one was brought up to date by a light sync ([markPreviouslyScanned]).
     */
    val hasBeenScanned: Boolean get() = synchronized(lock) { scanned }

    /**
     * `bdkFullScanTimedOut`. The last scan was given up on by its watchdog. False again
     * once the next one starts.
     */
    val timedOut: Boolean
        get() = synchronized(lock) { timedOutGeneration == generation }

    /**
     * Run a full scan, or attach to the one already running, and report whether
     * the wallet got scanned.
     *
     * @param scan the adapter's `startFullScan` → `fullScan` → `applyUpdate` →
     *   `persist` sequence. `true` if the update was applied. It is handed the scan's
     *   generation, so it can tell with [isCurrent] whether a teardown or the
     *   watchdog has ended it while it ran.
     */
    suspend fun fullScan(scan: suspend (generation: Long) -> Boolean): Boolean {
        var claimed: Scan? = null
        val current = synchronized(lock) {
            inFlight ?: Scan(++generation).also {
                inFlight = it
                claimed = it
            }
        }
        claimed?.let { run(it, scan) }
        return current.outcome.await()
    }

    private fun run(current: Scan, scan: suspend (Long) -> Boolean) {
        val watchdog = scope.launch {
            delay(timeoutMillis)
            abandon(current)
        }
        scope.async { end(current, scan(current.generation)) }.invokeOnCompletion { failure ->
            watchdog.cancel()
            if (failure != null) {
                synchronized(lock) { if (inFlight === current) inFlight = null }
                current.outcome.completeExceptionally(failure)
            }
        }
    }

    private fun end(current: Scan, scanned: Boolean) {
        // A scan that was given up on or cleared doesn't speak for the current one.
        val counts = synchronized(lock) {
            (inFlight === current).also { isCurrent ->
                if (isCurrent) inFlight = null
                if (isCurrent && scanned) {
                    this.scanned = true
                    // The connection works again, so light syncs stuck behind hung ones can start over.
                    releaseStuckLightSync()
                }
            }
        }
        current.outcome.complete(counts && scanned)
    }

    private fun abandon(current: Scan) {
        synchronized(lock) {
            if (inFlight !== current) return
            inFlight = null
            timedOutGeneration = current.generation
            // Under the lock, so the next scan can't pick up the hung client.
            onAbandoned()
        }
        current.outcome.complete(false)
    }

    /**
     * Whether a light sync may run.
     *
     * Port of `lightSyncBdkWallet`'s first guard (`BDKManager.swift:285–288`):
     * *"Stand down while a full scan is running."* Both paths call
     * `applyUpdate` and `persist` against the same wallet and connection, and
     * BDK's `Wallet` is not safe to update from two places at once.
     */
    fun mayLightSync(): Boolean = !isScanning

    /**
     * Whether [generation] is still the current scan's — false once it has ended, the watchdog
     * has given up on it, or a teardown has run [clear]. A scan that outlives its wallet must not act on the next one.
     */
    fun isCurrent(generation: Long): Boolean = synchronized(lock) { inFlight?.generation == generation }

    /**
     * `claimLightSync()`: claim the right to run a light sync, taking over from one that
     * has hung. Null while another light sync holds a claim younger than
     * [LIGHT_SYNC_CLAIM_LIMIT_MILLIS], and while one taken over earlier has not returned:
     * Electrum calls have no timeout, so each takeover would block one more thread for good.
     */
    fun claimLightSync(): LightSyncClaim? = synchronized(lock) {
        val current = lightSync
        if (current != null && nowMillis() - current.startedAtMillis < LIGHT_SYNC_CLAIM_LIMIT_MILLIS) {
            return null
        }
        if (current != null) {
            if (abandonedLightSyncs > 0) return null
            abandonedLightSyncs += 1
        }
        lightSyncClaims += 1
        LightSyncClaim(
            id = lightSyncClaims,
            startedAtMillis = nowMillis(),
            replacesHungSync = current != null,
        ).also { lightSync = it }
    }

    /** A hung light sync holds the claim, and can't be taken over while an earlier taken-over one is still blocked. */
    val lightSyncIsStuck: Boolean
        get() = synchronized(lock) {
            val current = lightSync ?: return false
            abandonedLightSyncs > 0 && nowMillis() - current.startedAtMillis >= LIGHT_SYNC_CLAIM_LIMIT_MILLIS
        }

    /** Lets light syncs start again, and counts the stuck one's thread as still blocked. */
    fun releaseStuckLightSync() {
        synchronized(lock) {
            if (!lightSyncIsStuck) return
            lightSync = null
            abandonedLightSyncs += 1
        }
    }

    /** `endLightSync(_:)`: release the claim, unless a newer light sync has taken it over. */
    fun endLightSync(claim: LightSyncClaim) {
        synchronized(lock) {
            if (lightSync?.id == claim.id) {
                lightSync = null
            } else if (abandonedLightSyncs > 0) {
                // A taken-over light sync has returned at last.
                abandonedLightSyncs -= 1
            }
        }
    }

    /** `markPreviouslyScanned()`: a stored full scan was brought up to date by a light sync. */
    fun markPreviouslyScanned() {
        synchronized(lock) { scanned = true }
    }

    /** `markNeedsFullScan()`: the user pulled to refresh, or the wallet was built from scratch. */
    fun markNeedsFullScan() {
        synchronized(lock) { scanned = false }
    }

    /**
     * `clearBdkScanState()`. Forgets all of it — called on wallet teardown.
     *
     * The light-sync claim is kept, as on iOS: a light sync still running holds it until
     * it ends, or until it counts as hung.
     */
    fun clear() {
        val cleared = synchronized(lock) {
            val running = inFlight
            inFlight = null
            scanned = false
            timedOutGeneration = -1
            // Bump so any watchdog still armed for the cleared scan cannot mark
            // the next one.
            generation += 1
            running
        }
        cleared?.outcome?.complete(false)
    }

    companion object {
        /** `BDKManager.swift:216`. */
        const val DEFAULT_TIMEOUT_MILLIS: Long = 180_000L

        /** `BdkScanState.lightSyncClaimLimit`: how long a light sync may hold its claim before it counts as hung. */
        const val LIGHT_SYNC_CLAIM_LIMIT_MILLIS: Long = 120_000L
    }
}

/**
 * iOS's `LightSyncClaim`: the right to run one light sync.
 *
 * @param replacesHungSync the previous light sync held the claim for too long, so its
 *   Electrum connection may be stuck.
 */
class LightSyncClaim(
    val id: Long,
    val startedAtMillis: Long,
    val replacesHungSync: Boolean,
)
