package com.bittr.android.removal

import com.bittr.android.core.wallet.PinLockout
import com.bittr.android.core.wallet.WalletRemovalBlockedException
import com.bittr.android.core.wallet.WalletService
import com.bittr.android.core.wallet.WalletState
import com.bittr.android.core.wallet.WalletStorageException
import com.bittr.android.core.wallet.ldk.lightning.ChannelView
import com.bittr.android.core.wallet.ldk.lightning.WalletNodeReading
import com.bittr.android.core.wallet.ldk.lightning.WipeSafety
import com.bittr.android.core.wallet.ldk.lightning.activeChannel
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where a removal was asked for. iOS tells these apart with two `CoreViewController` flags. */
enum class RemovalOrigin {
    /** Device details → Remove wallet (`device.row.restore`). Signed in, node running. */
    Settings,

    /** The forgot-PIN phrase screen's "Remove wallet from device" (`resettingPin`). Locked, no node yet. */
    ForgotPin,
}

/** What a button on a removal alert does next. Null on a [RemovalButton] means it only closes the alert. */
enum class RemovalStep {
    StartInBackground,
    ConfirmCloseChannel,
    CloseChannel,
    ForceClose,
    ConfirmRemove,
    Reset,
    ResumeRemoval,
    RemoveForPinReset,
    RemoveUnreadable,
    CancelResume,
    GiveUpRemoval,
}

/** @property destructive the step erases the wallet or closes its connections — drawn red (review S22). */
data class RemovalButton(val label: String, val step: RemovalStep? = null, val destructive: Boolean = false)

data class RemovalAlert(val title: String, val message: String, val buttons: List<RemovalButton>)

/** iOS's `fullViewCover` + `genericSpinner` ([busy]) and whatever alert the removal is showing. */
data class RemovalUiState(val busy: Boolean = false, val alert: RemovalAlert? = null)

/**
 * The node questions a removal asks — narrow on purpose, so the decision logic below can be
 * tested without a node and the production binding is a page of forwarding.
 *
 * The blocking calls are FFI into ldk-node; the coordinator runs them on its IO dispatcher.
 */
interface RemovalNode {

    /** False in a build with no `LdkEnvironment`: there is no channel state that could be lost. */
    val hasNode: Boolean

    /** iOS's `walletHasSynced` — a node is up and the first reading has been published. */
    fun isSynced(): Boolean

    /** `startWalletInBackground` — start the node without unlocking, then sync. True when a node is up. */
    suspend fun startAndSync(): Boolean

    /** One reading of channels and balances, or null when there is no node to ask. */
    fun read(): WalletNodeReading?

    fun isPeerConnected(): Boolean

    /** `connectToLightningPeer()`, retried as the payout push is. True once the peer is connected. */
    suspend fun connectPeer(): Boolean

    fun closeChannel(channel: ChannelView)

    fun forceCloseChannel(channel: ChannelView)

    /** `didCloseChannel()` — sync and republish the overview so the closed balance shows. Best effort. */
    fun didCloseChannel()
}

/** `CacheManager.walletRemovalInProgress` — a manual removal that was committed but not finished. */
interface RemovalFlagStore {
    var inProgress: Boolean
}

/**
 * Removing the wallet from the device — the port of `Core/ResetApp.swift`.
 *
 * ### The hard rule
 *
 * The wallet is never erased while a Lightning channel is open or while funds from a closed one
 * are still settling on-chain ([WipeSafety.channelsFullyClosedAndSwept]). The erase deletes the
 * channel monitors that sweep those funds, and a recovery phrase cannot rebuild them — for a
 * force-closed channel that is a permanent loss. Every uncertain case (no node, a failed read)
 * refuses. Only a cooperative close is ever started without the user asking; a force close is
 * the user's choice, also when bittr's node can't be reached. The erase itself checks once more on
 * the stopped node; a channel found there erases nothing and brings the node back.
 *
 * ### The three ways in
 *
 * - [removeWalletTapped] with [RemovalOrigin.Settings]: signed in. Confirms twice and checks again
 *   before erasing, or walks the user through closing their connection first.
 * - [removeWalletTapped] with [RemovalOrigin.ForgotPin]: locked out of the PIN and without the
 *   phrase. Confirms once, starts the node in the background, then decides.
 * - [lockedOut]: ten wrong PINs. Nothing is asked; an open channel is closed cooperatively and
 *   the user can only tap "Try again" until the funds have settled.
 *
 * A singleton, not a screen's `ViewModel`, because a removal outlives every screen it starts from:
 * erasing the wallet swaps the navigation graph to signup underneath it. [WalletRemovalHost]
 * draws its state over the whole app.
 */
class WalletRemovalCoordinator(
    private val scope: CoroutineScope,
    private val wallet: WalletService,
    private val node: RemovalNode,
    private val flag: RemovalFlagStore,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /**
     * Why a removal stopped. Wired to logcat in [RemovalModule]: the screen says only "something went
     * wrong", and the reason (the node would not start, the node could not be read) is the whole
     * difference between a wallet that is safe and a bug. Defaulted, so this class stays plain Kotlin
     * — an `android.util.Log` call here is not mocked in its own unit tests and swallows the alert.
     */
    private val log: (String) -> Unit = {},
) {

    private val _uiState = MutableStateFlow(RemovalUiState())
    val uiState: StateFlow<RemovalUiState> = _uiState.asStateFlow()

    private val _handOff = MutableStateFlow(false)

    /** True once the wallet is gone and the app has to leave for signup. See [consumeHandOff]. */
    val handOff: StateFlow<Boolean> = _handOff.asStateFlow()

    private val _walletIsBeingRemoved = MutableStateFlow(false)

    // iOS `walletIsBeingRemoved`: from the erase's start until it ends, so no payout reaches the stopping node.
    val walletIsBeingRemoved: StateFlow<Boolean> = _walletIsBeingRemoved.asStateFlow()

    private val _removalIsUnderWay = MutableStateFlow(false)

    // iOS's push guard: a committed removal, a PIN reset or a lockout removal, as well as the erase itself.
    val removalIsUnderWay: StateFlow<Boolean> = _removalIsUnderWay.asStateFlow()

    // `CacheManager.walletRemovalInProgress`, kept in [flag].
    private var removalCommitted: Boolean
        get() = flag.inProgress
        set(value) {
            flag.inProgress = value
            publishRemoval()
        }

    /** iOS's `resettingPin`. */
    private var resettingPin = false
        set(value) {
            field = value
            publishRemoval()
        }

    /** iOS's `removingWalletForIncorrectPin`. */
    private var lockout = false
        set(value) {
            field = value
            publishRemoval()
        }

    /**
     * A 10-wrong-PIN removal is under way. iOS shows no "closed lightning connection" card then
     * (the user is locked out, and the close is the removal's own doing).
     */
    val isLockoutRemoval: Boolean get() = lockout

    /** iOS's `isRemovalInFlight` — one automatic channel close at a time. */
    private var closeInFlight = false

    private var carriedOnAfterBlock = false

    // A Settings removal's alert, up at the lock or raised after it, comes back after the unlock.
    private var alertsWaitForPin = false
    private var heldAlert: RemovalAlert? = null

    private var launchCheck: Job? = null

    init {
        publishRemoval()
        scope.launch {
            var wasReady = wallet.state.value == WalletState.Ready
            wallet.state.collect { state ->
                val ready = state == WalletState.Ready
                // iOS `lockForReauthentication`: a removal alert left up must not be tapped past the PIN pad.
                if (wasReady && !ready && !lockout && !resettingPin) {
                    alertsWaitForPin = true
                    heldAlert = _uiState.value.alert
                    _uiState.value = _uiState.value.copy(alert = null)
                }
                if (ready && alertsWaitForPin) {
                    alertsWaitForPin = false
                    heldAlert?.let { _uiState.value = _uiState.value.copy(alert = it) }
                    heldAlert = null
                }
                if (ready && !wasReady) pinResetLeft()
                wasReady = ready
            }
        }
    }

    /**
     * `CoreViewController.checkWalletRemoval` — once per process, at launch.
     *
     * A lockout that was already earned resumes without a PIN (so force-quitting on the tenth
     * wrong entry buys nothing), and a manual removal left half-done offers to finish.
     */
    fun checkOnLaunch() {
        if (launchCheck != null) return
        launchCheck = scope.launch {
            if (wallet.state.value == WalletState.Uninitialized) {
                removalCommitted = false
                return@launch
            }
            if (PinLockout.isLockedOut(wallet.failedUnlockAttempts())) {
                lockedOut()
            } else if (removalCommitted) {
                offerToResumeRemoval()
            } else {
                explainMissingPin()
            }
        }
    }

    // The process can outlive the app's screen, so a missing PIN is explained again when it reopens.
    fun appOpened() {
        scope.launch {
            launchCheck?.join()
            if (_uiState.value != RemovalUiState() || wallet.state.value != WalletState.PinMissing) return@launch
            if (removalCommitted) offerToResumeRemoval() else explainMissingPin()
        }
    }

    private fun offerToResumeRemoval() = show(
        RemovalStrings.REMOVE_WALLET,
        RemovalStrings.REMOVAL_IN_PROGRESS,
        RemovalButton(RemovalStrings.CANCEL, RemovalStep.CancelResume),
        RemovalButton(RemovalStrings.REMOVE_WALLET, RemovalStep.ResumeRemoval, destructive = true),
    )

    private fun explainMissingPin() {
        if (wallet.state.value != WalletState.PinMissing) return
        show(RemovalStrings.PIN_MISSING, RemovalStrings.PIN_MISSING_2, RemovalButton(RemovalStrings.OKAY))
    }

    /** `PinViewController.removeWallet` — the tenth wrong PIN. */
    fun lockedOut() {
        if (lockout) return
        lockout = true
        forgetHeldAlert()
        // iOS shows `pinlock` first and works behind it; the flows wait for this Okay.
        show(RemovalStrings.RESTORE_WALLET, RemovalStrings.PIN_LOCK, RemovalButton(RemovalStrings.OKAY))
        startInBackground()
    }

    // iOS `RestoreViewController.backButtonTapped`: a removal that stopped short no longer holds pushes back.
    fun pinResetLeft() {
        if (!_uiState.value.busy) resettingPin = false
    }

    /** `restoreWalletTapped()` from Device details or the forgot-PIN screen. */
    fun removeWalletTapped(origin: RemovalOrigin, walletIsUnreadable: Boolean = false) {
        when (origin) {
            RemovalOrigin.ForgotPin -> {
                forgetHeldAlert()
                if (walletIsUnreadable) {
                    scope.launch { offerUnreadableRemoval() }
                    return
                }
                // Always asked here, node or not: this is the only confirmation this path gets.
                show(
                    RemovalStrings.REMOVE_WALLET,
                    RemovalStrings.REMOVE_WALLET_1,
                    RemovalButton(RemovalStrings.CANCEL),
                    RemovalButton(RemovalStrings.REMOVE_WALLET, RemovalStep.RemoveForPinReset, destructive = true),
                )
            }

            RemovalOrigin.Settings -> {
                resettingPin = false
                if (!node.isSynced()) {
                    show(RemovalStrings.SYNCING_WALLET, RemovalStrings.SYNCING_WALLET_2, RemovalButton(RemovalStrings.OKAY))
                } else {
                    setBusy(true)
                    scope.launch { evaluate() }
                }
            }
        }
    }

    // No node can start without the seed, so its channels can't be closed or checked first.
    private suspend fun offerUnreadableRemoval() {
        val unreadable = withContext(io) { seedIsUnreadable() }
        val hasLightningState = unreadable && withContext(io) { wallet.hasLightningState() }
        show(
            RemovalStrings.REMOVE_WALLET,
            if (hasLightningState) RemovalStrings.REMOVE_UNREADABLE_WALLET else RemovalStrings.REMOVE_WALLET_1,
            RemovalButton(RemovalStrings.CANCEL),
            RemovalButton(
                RemovalStrings.REMOVE_WALLET,
                if (unreadable) RemovalStep.RemoveUnreadable else RemovalStep.RemoveForPinReset,
                destructive = true,
            ),
        )
    }

    private suspend fun seedIsUnreadable(): Boolean = try {
        wallet.hasSeed()
        false
    } catch (_: WalletStorageException) {
        true
    }

    /**
     * [button] on [alert]. Ignored when [alert] is no longer the one up: a card runs its button
     * once it has slid away, and the removal can have put up the next alert meanwhile — the
     * lockout's Okay, tapped as the close lands with "still closing", cleared that alert and left
     * the lockout with no way on. The newer alert's own button is that way.
     */
    fun press(alert: RemovalAlert, button: RemovalButton) {
        if (_uiState.value.alert !== alert) return
        _uiState.value = _uiState.value.copy(alert = null)
        when (button.step) {
            null -> Unit
            RemovalStep.StartInBackground -> startInBackground()
            RemovalStep.ConfirmCloseChannel -> show(
                RemovalStrings.CLOSE_CHANNEL,
                RemovalStrings.CLOSE_CHANNEL_2,
                RemovalButton(RemovalStrings.CANCEL),
                RemovalButton(RemovalStrings.CLOSE_CHANNEL, RemovalStep.CloseChannel, destructive = true),
            )
            RemovalStep.CloseChannel -> scope.launch { closeChannelConfirmed() }
            RemovalStep.ForceClose -> scope.launch { forceCloseChannel() }
            RemovalStep.ConfirmRemove -> show(
                RemovalStrings.REMOVE_WALLET,
                RemovalStrings.RESTORE_WALLET_3,
                RemovalButton(RemovalStrings.CANCEL),
                RemovalButton(RemovalStrings.REMOVE, RemovalStep.Reset, destructive = true),
            )
            RemovalStep.Reset -> {
                // Checked again: a payout can open a channel while the user reads the two alerts.
                setBusy(true)
                scope.launch { evaluate(confirmed = true) }
            }
            RemovalStep.ResumeRemoval, RemovalStep.RemoveForPinReset -> {
                resettingPin = true
                startInBackground()
            }
            RemovalStep.RemoveUnreadable -> {
                resettingPin = true
                scope.launch { performWalletReset(walletIsUnreadable = true) }
            }
            RemovalStep.CancelResume -> {
                removalCommitted = false
                explainMissingPin()
            }
            // The removal stopped short with the wallet intact.
            RemovalStep.GiveUpRemoval -> removalCommitted = false
        }
    }

    /** The app has left for signup. */
    fun consumeHandOff() {
        _handOff.value = false
    }

    private fun startInBackground() {
        setBusy(true)
        scope.launch {
            val running = !node.hasNode || withContext(io) { node.startAndSync() }
            if (!running) {
                cannotVerify("the node would not start")
                return@launch
            }
            evaluate()
        }
    }

    /**
     * The body of `restoreWalletTapped()` once the wallet has synced.
     *
     * [confirmed] is the second confirmation's Remove: erase if it is still safe, and otherwise
     * fall through to the same close or still-closing alert a fresh tap would get.
     */
    private suspend fun evaluate(confirmed: Boolean = false) {
        val reading = if (node.hasNode) withContext(io) { node.read() } else null
        if (node.hasNode && reading == null) {
            cannotVerify("the node could not be read")
            return
        }
        val safe = !node.hasNode ||
            WipeSafety.channelsFullyClosedAndSwept(reading?.channels, reading?.balances)

        if (safe) {
            closeInFlight = false
            if (confirmed || resettingPin || lockout) {
                performWalletReset()
            } else {
                setBusy(false)
                show(
                    RemovalStrings.REMOVE_WALLET,
                    RemovalStrings.RESTORE_WALLET_2,
                    RemovalButton(RemovalStrings.CANCEL),
                    RemovalButton(RemovalStrings.REMOVE, RemovalStep.ConfirmRemove, destructive = true),
                )
            }
            return
        }

        // Any channel, ready or still opening: only one that is gone can be settling.
        if (reading?.channels?.isNotEmpty() == true) {
            if (lockout) {
                if (closeInFlight) return
                closeInFlight = true
                closeChannelConfirmed()
            } else {
                setBusy(false)
                show(
                    RemovalStrings.REMOVE_WALLET,
                    RemovalStrings.RESTORE_WALLET_4,
                    RemovalButton(RemovalStrings.CANCEL),
                    RemovalButton(RemovalStrings.CLOSE_CHANNEL, RemovalStep.ConfirmCloseChannel, destructive = true),
                )
            }
        } else {
            // Closed, but the funds have not landed on-chain yet.
            closeInFlight = false
            setBusy(false)
            if (lockout) {
                show(
                    RemovalStrings.REMOVE_WALLET,
                    RemovalStrings.STILL_CLOSING,
                    RemovalButton(RemovalStrings.TRY_AGAIN, RemovalStep.StartInBackground),
                )
            } else {
                removalCommitted = true
                show(RemovalStrings.REMOVE_WALLET, RemovalStrings.STILL_CLOSING, RemovalButton(RemovalStrings.OKAY))
            }
        }
    }

    private suspend fun closeChannelConfirmed() {
        setBusy(true)
        // The user confirmed the close, so the manual removal is committed.
        if (!lockout) removalCommitted = true

        val connected = withContext(io) { node.isPeerConnected() || node.connectPeer() }
        if (!connected) {
            closeFailed()
            return
        }

        val channels = withContext(io) { node.read() }?.channels
        val channel = channels?.activeChannel()
        if (channel == null) {
            if (channels.isNullOrEmpty()) {
                // Nothing left to close: re-check whether the funds have settled.
                evaluate()
            } else {
                // Still opening, and it cannot be closed until it is ready.
                closeInFlight = false
                setBusy(false)
                show(
                    RemovalStrings.RESTORE_WALLET,
                    RemovalStrings.CLOSE_RETRY_LATER,
                    if (lockout) {
                        RemovalButton(RemovalStrings.TRY_AGAIN, RemovalStep.StartInBackground)
                    } else {
                        RemovalButton(RemovalStrings.OKAY)
                    },
                )
            }
            return
        }

        val closed = withContext(io) { runCatching { node.closeChannel(channel) } }
        if (closed.isFailure) {
            closeFailed()
            return
        }

        scope.launch(io) { runCatching { node.didCloseChannel() } }
        // Released here: a terminal alert is going up and only a fresh attempt moves on.
        closeInFlight = false
        setBusy(false)
        show(
            RemovalStrings.RESTORE_WALLET,
            RemovalStrings.STILL_CLOSING,
            if (lockout) {
                RemovalButton(RemovalStrings.TRY_AGAIN, RemovalStep.StartInBackground)
            } else {
                RemovalButton(RemovalStrings.OKAY)
            },
        )
    }

    /**
     * The cooperative close could not happen — no connection to the bittr node, or the close
     * call failed. Locked out, the user can only retry. Signed in, they are offered a force close.
     */
    private fun closeFailed() {
        setBusy(false)
        if (lockout) {
            closeInFlight = false
            show(
                RemovalStrings.RESTORE_WALLET,
                RemovalStrings.CLOSE_RETRY_LATER,
                RemovalButton(RemovalStrings.TRY_AGAIN, RemovalStep.StartInBackground),
            )
        } else {
            show(
                RemovalStrings.CLOSE_CHANNEL_6,
                RemovalStrings.CLOSE_CHANNEL_7,
                RemovalButton(RemovalStrings.CANCEL, RemovalStep.GiveUpRemoval),
                RemovalButton(RemovalStrings.FORCE_CLOSE, RemovalStep.ForceClose, destructive = true),
            )
        }
    }

    /** `forceCloseChannel()` — manual only, never on the lockout path. Never erases. */
    private suspend fun forceCloseChannel() {
        setBusy(true)
        removalCommitted = true
        val channel = withContext(io) { node.read() }?.channels?.activeChannel()
        if (channel == null) {
            evaluate()
            return
        }
        val closed = withContext(io) { runCatching { node.forceCloseChannel(channel) } }
        setBusy(false)
        if (closed.isFailure) {
            show(RemovalStrings.CLOSE_CHANNEL, RemovalStrings.FORCE_CLOSE_3, RemovalButton(RemovalStrings.OKAY, RemovalStep.GiveUpRemoval))
            return
        }
        scope.launch(io) { runCatching { node.didCloseChannel() } }
        show(RemovalStrings.FORCE_CLOSE, RemovalStrings.FORCE_CLOSE_4, RemovalButton(RemovalStrings.OKAY))
    }

    /**
     * `performWalletReset()`. [WalletService.removeWallet] takes the node down before erasing,
     * and on failure the removal state is put back so the user is not stranded outside both flows.
     * Blocked by a channel on the stopped node, the node comes back, and a lockout or Forgot PIN
     * removal carries on behind the spinner once it has synced.
     */
    private fun publishRemoval() {
        _removalIsUnderWay.value = _walletIsBeingRemoved.value || flag.inProgress || resettingPin || lockout
    }

    private suspend fun performWalletReset(walletIsUnreadable: Boolean = false) {
        _walletIsBeingRemoved.value = true
        publishRemoval()
        try {
            eraseWallet(walletIsUnreadable)
        } finally {
            _walletIsBeingRemoved.value = false
            publishRemoval()
        }
    }

    private suspend fun eraseWallet(walletIsUnreadable: Boolean) {
        setBusy(true)
        val wasResettingPin = resettingPin
        val wasLockout = lockout
        resettingPin = false
        lockout = false
        try {
            withContext(io) { if (walletIsUnreadable) wallet.removeUnreadableWallet() else wallet.removeWallet() }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (blocked: WalletRemovalBlockedException) {
            log("blocked: a channel or its funds appeared on the stopped node")
            resettingPin = wasResettingPin
            lockout = wasLockout
            // Carry on once; blocked again right after, the user decides.
            if ((wasResettingPin || wasLockout) && !carriedOnAfterBlock) {
                carriedOnAfterBlock = true
                startInBackground()
            } else {
                setBusy(false)
                show(
                    RemovalStrings.REMOVE_WALLET,
                    RemovalStrings.REMOVAL_FAILED,
                    if (wasLockout) {
                        RemovalButton(RemovalStrings.TRY_AGAIN, RemovalStep.StartInBackground)
                    } else {
                        RemovalButton(RemovalStrings.OKAY)
                    },
                )
                scope.launch {
                    val restarted = withContext(io) { runCatching { node.startAndSync() }.getOrDefault(false) }
                    if (!restarted) log("the node did not come back after a blocked removal")
                }
            }
            return
        } catch (failure: Exception) {
            log("the erase itself failed: ${failure.javaClass.simpleName}: ${failure.message}")
            resettingPin = wasResettingPin
            lockout = wasLockout
            setBusy(false)
            show(
                RemovalStrings.REMOVE_WALLET,
                RemovalStrings.REMOVAL_FAILED,
                // Locked out there is nothing else to do, so the retry is offered here.
                if (wasLockout) {
                    RemovalButton(RemovalStrings.TRY_AGAIN, RemovalStep.StartInBackground)
                } else {
                    RemovalButton(RemovalStrings.OKAY)
                },
            )
            return
        }
        removalCommitted = false
        setBusy(false)
        _handOff.value = true
    }

    /** No node came up, or it could not be read: nothing is erased. */
    private fun cannotVerify(why: String) {
        log("stopped before erasing: $why")
        closeInFlight = false
        setBusy(false)
        show(
            RemovalStrings.REMOVE_WALLET,
            RemovalStrings.REMOVAL_FAILED,
            if (lockout) {
                RemovalButton(RemovalStrings.TRY_AGAIN, RemovalStep.StartInBackground)
            } else {
                RemovalButton(RemovalStrings.OKAY)
            },
        )
    }

    private fun setBusy(busy: Boolean) {
        _uiState.value = _uiState.value.copy(busy = busy)
    }

    // A removal from the PIN pad replaces the Settings one.
    private fun forgetHeldAlert() {
        alertsWaitForPin = false
        heldAlert = null
    }

    private fun show(title: String, message: String, vararg buttons: RemovalButton) {
        carriedOnAfterBlock = false
        val alert = RemovalAlert(title, message, buttons.toList())
        if (alertsWaitForPin && !lockout && !resettingPin) {
            heldAlert = alert
            return
        }
        _uiState.value = _uiState.value.copy(alert = alert)
    }
}
