package com.bittr.android.navigation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bittr.android.AppForeground
import com.bittr.android.core.wallet.LightningStateOwner
import com.bittr.android.core.wallet.Mnemonic
import com.bittr.android.core.wallet.PinLockout
import com.bittr.android.core.wallet.WalletService
import com.bittr.android.core.wallet.WalletState
import com.bittr.android.core.wallet.WalletStorageException
import com.bittr.android.core.wallet.WrongSeedException
import com.bittr.android.core.wallet.seed.PhraseEntry
import com.bittr.android.core.wallet.seed.SeedPhraseEntry
import com.bittr.android.core.wallet.seed.SeedWalletService
import com.bittr.android.feature.signup.SignupStrings
import com.bittr.android.removal.RemovalOrigin
import com.bittr.android.removal.RemovalStrings
import com.bittr.android.removal.WalletRemovalCoordinator
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where the user is on the PIN gate. One entry per iOS screen. */
enum class UnlockStep {
    /** `PinViewController` in its `.core` embedding — the unlock pad. */
    Pin,

    /** `RestoreViewController` with `resettingPin` set — prove the phrase. */
    ResetPhrase,

    /** `Restore2ViewController` — choose the new PIN. */
    ResetPinSet,

    /** `Restore3ViewController` — type it again, then Home. */
    ResetPinConfirm,
}

/**
 * An alert the gate is showing.
 *
 * Modelled as a type rather than as a pair of strings because two of them have a
 * second button that *does* something, and "which button did they press" has to
 * survive the trip through the composable. The order of [dismissLabel] then
 * [confirmLabel] is the order iOS writes its `buttons:` array in, which is the order
 * `alert.button.0` / `alert.button.1` are numbered in — see `BittrAlertDialog`.
 */
sealed interface UnlockAlert {

    val title: String
    val message: String

    /** The right-hand button. On a one-button alert this is the only one, index 0. */
    val confirmLabel: String

    /** The left-hand, cancelling button at index 0, or null for a one-button alert. */
    val dismissLabel: String? get() = null

    /** `incorrectpin` — wrong entries 1, 2, and 4 through 9. */
    data class IncorrectPin(private val failures: Int) : UnlockAlert {
        override val title = UnlockStrings.INCORRECT_PIN
        override val message =
            UnlockStrings.INCORRECT_PIN_2 + "\n\n" + UnlockStrings.attemptsLeft(failures)
        override val confirmLabel = UnlockStrings.OKAY
    }

    /**
     * `pinwarning` — the third wrong entry, with a way to the recovery phrase.
     * Confirm is "Forgot PIN".
     */
    data class Warning(private val failures: Int) : UnlockAlert {
        override val title = UnlockStrings.PIN_WARNING
        override val message =
            UnlockStrings.PIN_WARNING_2 + "\n\n" + UnlockStrings.attemptsLeft(failures)
        override val dismissLabel = UnlockStrings.OKAY
        override val confirmLabel = UnlockStrings.FORGOT_PIN
    }

    /** `forgotpin2` — the [Cancel, Reset] confirmation behind the Forgot PIN button. */
    data object ConfirmReset : UnlockAlert {
        override val title = UnlockStrings.FORGOT_PIN
        override val message = UnlockStrings.FORGOT_PIN_2
        override val dismissLabel = UnlockStrings.CANCEL
        override val confirmLabel = UnlockStrings.RESET
    }

    // Not an object: a retry that fails again needs a new card.
    class WalletUnreadable(val offersRestore: Boolean = false) : UnlockAlert {
        override val title = UnlockStrings.WALLET_UNREADABLE
        override val message =
            if (offersRestore) UnlockStrings.WALLET_UNREADABLE_RESTORE else UnlockStrings.WALLET_UNREADABLE_2
        override val dismissLabel = if (offersRestore) UnlockStrings.RESTORE_WALLET else null
        override val confirmLabel = UnlockStrings.TRY_AGAIN
    }

    data object PinMissing : UnlockAlert {
        override val title = RemovalStrings.PIN_MISSING
        override val message = RemovalStrings.PIN_MISSING_2
        override val confirmLabel = UnlockStrings.OKAY
    }

    /** Anything that is just something to read: a wrong phrase, a failed write. */
    data class Message(override val title: String, override val message: String) : UnlockAlert {
        override val confirmLabel = UnlockStrings.OKAY
    }
}

data class UnlockUiState(
    val step: UnlockStep = UnlockStep.Pin,
    val alert: UnlockAlert? = null,
    val busy: Boolean = false,
    /** Confirms that were refused — the pad empties each time this goes up. */
    val rejections: Int = 0,
    // The phrase fields are rebuilt empty each time this goes up.
    val restarts: Int = 0,
)

/**
 * The PIN gate — `PinViewController` in its `.core` embedding, plus the two paths out
 * of it that are not "the PIN was right".
 *
 * ### What a confirm can lead to, in iOS's order
 *
 * `confirmPinButtonTapped` checks the stored failure count *before* it checks the PIN,
 * and [submitPin] keeps that order, because the two are not interchangeable:
 *
 *  - A count already at [PinLockout.WIPE_AT] wipes without verifying. That is what
 *    resumes a wipe that was interrupted by the process dying, and it is why the
 *    counter is in secure storage rather than in this class.
 *  - Otherwise the PIN is checked, and a **correct tenth entry still unlocks** — the
 *    guard is above the wrong-PIN branch, not above the whole method. Someone who has
 *    got it wrong nine times and then remembers is not who the lockout is for.
 *  - A PIN that cannot be read is tried again, and one that is gone leads to the
 *    recovery phrase. Neither counts as a wrong entry.
 *  - A wrong entry increments first and decides afterwards, so the tenth wrong entry
 *    wipes rather than showing "you have 0 attempts left".
 *
 * ### The reset path is non-destructive, and that is the point
 *
 * Every route into [UnlockStep.ResetPhrase] — the Forgot PIN button, the warning's
 * second button and a missing PIN — leads to typing the recovery phrase, not to
 * erasing anything. The phrase is checked against the one already on the device
 * ([WalletService.holdsSeed]); a match buys a new PIN on the *same* wallet, with the
 * funds still in it. That is the outcome the warning copy is steering people towards,
 * and it is why the warning fires at three rather than at nine.
 *
 * The phrase is held for exactly as long as the two PIN steps take and never enters
 * [UnlockUiState] — same rule as `RestoreWalletViewModel`, for the same reason.
 */
@HiltViewModel
class UnlockViewModel @Inject constructor(
    private val wallet: WalletService,
    private val removal: WalletRemovalCoordinator,
    appForeground: AppForeground,
) : ViewModel() {

    var pinIsMissing: Boolean = wallet.state.value == WalletState.PinMissing
        private set

    private val _uiState = MutableStateFlow(
        UnlockUiState(step = if (pinIsMissing) UnlockStep.ResetPhrase else UnlockStep.Pin),
    )
    val uiState: StateFlow<UnlockUiState> = _uiState.asStateFlow()

    private var provenSeed: Mnemonic? = null
    private var firstPin: String? = null
    // What Try again on [UnlockAlert.WalletUnreadable] runs.
    private var retryUnread: ((onUnlocked: () -> Unit) -> Unit)? = null
    private var discardOwed = false
    // Wallet reads that failed in a row.
    private var walletReadFailures = 0
    private var walletIsUnreadable = false
    private var provenAgainstLightningState = false

    init {
        viewModelScope.launch {
            appForeground.timeAwayExpiries.drop(1).collect { discardUnfinishedUnlock() }
        }
        viewModelScope.launch {
            _uiState.collect {
                if (!it.busy && discardOwed) {
                    discardOwed = false
                    discardUnfinishedUnlock()
                }
            }
        }
    }

    // iOS's `clearUnlockAfterTimeAway`: a proven phrase, or a PIN typed for Try again, doesn't outlast two minutes away.
    private fun discardUnfinishedUnlock() {
        val state = _uiState.value
        if (removal.uiState.value.busy || removal.isLockoutRemoval) return
        // A check still running would otherwise finish as if no time had passed.
        if (state.busy) {
            discardOwed = true
            return
        }
        retryUnread = null
        if (state.step == UnlockStep.Pin) {
            _uiState.value = state.copy(
                alert = state.alert.takeIf { it == UnlockAlert.PinMissing },
                rejections = state.rejections + 1,
            )
        } else {
            provenSeed = null
            provenAgainstLightningState = false
            firstPin = null
            _uiState.value = UnlockUiState(step = UnlockStep.ResetPhrase, restarts = state.restarts + 1)
        }
    }

    /**
     * `CoreViewController.checkWalletRemoval` — run when the gate appears.
     *
     * A wipe that was already earned has to complete even if the app was killed
     * between the tenth wrong PIN and the erase. Without this, force-quitting at
     * exactly that moment is a way to keep a wallet that is already forfeit, and the
     * user is left with a counter that locks them out on the next attempt anyway.
     * [WalletRemovalCoordinator.checkOnLaunch] runs it once per process.
     */
    fun checkLockout() {
        removal.checkOnLaunch()
    }

    /**
     * "Remove wallet from device" under the phrase fields — `removeWalletButtonTapped`, for
     * someone who has lost their PIN *and* their phrase. Channel-safe: see
     * [WalletRemovalCoordinator].
     */
    fun removeWalletTapped() {
        if (_uiState.value.busy) return
        removal.removeWalletTapped(RemovalOrigin.ForgotPin, walletIsUnreadable)
    }

    /**
     * @param onUnlocked runs as soon as the PIN was right. The node comes up *behind*
     *   Home, not in front of it: iOS's `PinViewController` lowers the PIN view and
     *   calls `startWallet()` in the same breath, and Home shows its cached figures
     *   with the sync spinner until the reading lands. Awaiting the start here kept
     *   the pad on screen for the seconds a node start takes (Ruben, 2026-09-17).
     */
    fun submitPin(pin: String, onUnlocked: () -> Unit) {
        if (_uiState.value.busy) return
        _uiState.value = _uiState.value.copy(busy = true)
        viewModelScope.launch {
            if (PinLockout.isLockedOut(wallet.failedUnlockAttempts())) {
                lockedOut()
                return@launch
            }

            val accepted = try {
                wallet.unlock(pin)
            } catch (e: WalletStorageException) {
                // A PIN that can't be read is not a wrong PIN.
                retryUnread = { submitPin(pin, it) }
                _uiState.value = _uiState.value.copy(busy = false, alert = walletUnreadable())
                return@launch
            }
            walletReadFailures = 0

            if (accepted) {
                // Still busy: the accepted PIN stays on the pad while it slides away to Home, so
                // Confirm stays live, and a second tap would unlock again behind the slide — a
                // second Home on the back stack and a second node start. The pad's ViewModel is
                // cleared with its screen; a later lock builds a new one.
                onUnlocked()
                startWalletBehindHome()
                return@launch
            }

            if (wallet.state.value == WalletState.PinMissing) {
                pinIsMissing = true
                _uiState.value = _uiState.value.copy(
                    busy = false,
                    alert = UnlockAlert.PinMissing,
                    rejections = _uiState.value.rejections + 1,
                )
                return@launch
            }

            val failures = wallet.failedUnlockAttempts()
            val alert = when {
                PinLockout.isLockedOut(failures) -> {
                    lockedOut()
                    return@launch
                }
                PinLockout.isWarning(failures) -> UnlockAlert.Warning(failures)
                else -> UnlockAlert.IncorrectPin(failures)
            }
            _uiState.value = _uiState.value.copy(
                busy = false,
                alert = alert,
                rejections = _uiState.value.rejections + 1,
            )
        }
    }

    private fun walletUnreadable(): UnlockAlert.WalletUnreadable {
        walletReadFailures += 1
        val offersRestore = walletReadFailures >= 3 && _uiState.value.step == UnlockStep.Pin
        return UnlockAlert.WalletUnreadable(offersRestore)
    }

    fun retry(onUnlocked: () -> Unit) {
        val retry = retryUnread ?: return
        retryUnread = null
        dismissAlert()
        retry(onUnlocked)
    }

    /**
     * `CoreViewController.startWallet()`, launched rather than awaited.
     *
     * Safe to leave running past this ViewModel: navigating to Home clears it, which
     * cancels this coroutine, and `WalletNodeHost.start` runs the whole start —
     * runners included — in its own process-lifetime scope, so a cancelled caller
     * only stops waiting. (Its class comment is the argument.) In a build with no
     * node the call is the seed service's no-op.
     */
    private fun startWalletBehindHome() {
        viewModelScope.launch { wallet.start() }
    }

    /** The "Forgot PIN" button under the pad — `restoreButtonTapped`, `.core`. */
    fun forgotPin() {
        _uiState.value = _uiState.value.copy(alert = UnlockAlert.ConfirmReset)
    }

    /**
     * `startPinReset` — open the phrase fields.
     *
     * Reached three ways: the Forgot PIN button asks [UnlockAlert.ConfirmReset] first,
     * [UnlockAlert.PinMissing] has no other way on, and the warning's second button
     * does not ask. That last asymmetry is iOS's and `pin_warning.yaml` asserts it — someone
     * who has just been told they are three wrong entries from losing their wallet
     * should not have to get past another confirmation to save it.
     */
    fun startPinReset() {
        _uiState.value = UnlockUiState(step = UnlockStep.ResetPhrase, restarts = _uiState.value.restarts)
    }

    // The unreadable alert's Restore wallet: a phrase that owns the device's Lightning data replaces the seed.
    fun restoreUnreadableWallet() {
        retryUnread = null
        walletIsUnreadable = true
        startPinReset()
    }

    /** Back out of the reset without having changed anything. */
    fun cancelPinReset() {
        if (_uiState.value.busy) return
        removal.pinResetLeft()
        walletIsUnreadable = false
        provenSeed = null
        provenAgainstLightningState = false
        firstPin = null
        _uiState.value = UnlockUiState(step = UnlockStep.Pin, restarts = _uiState.value.restarts)
    }

    /**
     * Check the twelve typed words against the phrase on the device.
     *
     * A blank field gets the restore arc's copy and a phrase that isn't valid `invalidphrase2`, as on iOS.
     * A valid phrase that is not *this wallet's* gets `forgotpin3`.
     */
    fun submitResetPhrase(words: List<String>) {
        if (_uiState.value.busy) return

        val mnemonic = when (val entry = SeedPhraseEntry.check(words)) {
            is PhraseEntry.Accepted -> entry.mnemonic
            PhraseEntry.Incomplete -> {
                showAlert(SignupStrings.OOPS, SignupStrings.INCOMPLETE_PHRASE_2)
                return
            }
            PhraseEntry.NotInWordlist, PhraseEntry.ChecksumFailed -> {
                showAlert(SignupStrings.OOPS, SignupStrings.INVALID_PHRASE_2)
                return
            }
        }

        _uiState.value = _uiState.value.copy(busy = true)
        viewModelScope.launch {
            val error = try {
                phraseError(mnemonic)
            } catch (e: WalletStorageException) {
                if (walletIsUnreadable) {
                    checkAgainstLightningState(mnemonic)
                    return@launch
                }
                retryUnread = { submitResetPhrase(words) }
                _uiState.value = _uiState.value.copy(busy = false, alert = walletUnreadable())
                return@launch
            }
            walletReadFailures = 0
            if (error != null) {
                _uiState.value = _uiState.value.copy(
                    busy = false,
                    alert = UnlockAlert.Message(SignupStrings.OOPS, error),
                )
                return@launch
            }
            provenSeed = mnemonic
            provenAgainstLightningState = false
            _uiState.value = _uiState.value.copy(busy = false, step = UnlockStep.ResetPinSet)
        }
    }

    private suspend fun checkAgainstLightningState(mnemonic: Mnemonic) {
        val error = when (withContext(Dispatchers.IO) { wallet.lightningStateOwner(mnemonic) }) {
            LightningStateOwner.ThisWallet -> null
            LightningStateOwner.AnotherWallet -> UnlockStrings.UNREADABLE_PHRASE_MISMATCH
            LightningStateOwner.Unverifiable -> UnlockStrings.UNREADABLE_PHRASE_UNCHECKED
            LightningStateOwner.Unknown -> UnlockStrings.UNREADABLE_PHRASE_UNKNOWN
        }
        if (error != null) {
            _uiState.value = _uiState.value.copy(busy = false, alert = UnlockAlert.Message(SignupStrings.OOPS, error))
            return
        }
        provenSeed = mnemonic
        provenAgainstLightningState = true
        _uiState.value = _uiState.value.copy(busy = false, step = UnlockStep.ResetPinSet)
    }

    private suspend fun phraseError(mnemonic: Mnemonic): String? = when {
        wallet.holdsSeed(mnemonic) -> null
        wallet.hasSeed() -> UnlockStrings.FORGOT_PIN_3
        else -> UnlockStrings.NO_WALLET_ON_DEVICE
    }

    // Without a proven phrase, a tap on the page sliding away after a discard doesn't move between the PIN pages.
    fun submitFirstPin(pin: String) {
        if (_uiState.value.busy || provenSeed == null) return
        if (!SeedWalletService.isValidPin(pin)) {
            showAlert(SignupStrings.INCORRECT_PIN, SignupStrings.PIN_SHOULD_BE_4_TO_8)
            return
        }
        firstPin = pin
        _uiState.value = _uiState.value.copy(step = UnlockStep.ResetPinConfirm)
    }

    fun backToPinSet() {
        if (_uiState.value.busy || provenSeed == null) return
        firstPin = null
        _uiState.value = _uiState.value.copy(step = UnlockStep.ResetPinSet)
    }

    /**
     * Confirm the new PIN, completing the reset.
     *
     * [onDone] runs only after [WalletService.resetPin] has succeeded, so the caller
     * never navigates to Home for a wallet that is still locked behind the old PIN.
     */
    fun submitConfirmationPin(pin: String, onDone: () -> Unit) {
        if (_uiState.value.busy) return
        val expected = firstPin
        val mnemonic = provenSeed
        if (mnemonic == null) {
            // Never reset a PIN against a phrase nobody proved.
            firstPin = null
            _uiState.value = UnlockUiState(step = UnlockStep.ResetPhrase, restarts = _uiState.value.restarts + 1)
            return
        }
        if (expected == null) {
            backToPinSet()
            return
        }
        if (pin != expected) {
            showAlert(SignupStrings.INCORRECT_PIN, SignupStrings.REPEAT_NUMBER)
            return
        }
        _uiState.value = _uiState.value.copy(busy = true)
        viewModelScope.launch {
            try {
                if (provenAgainstLightningState) {
                    wallet.restoreUnreadableWallet(mnemonic, pin)
                } else {
                    wallet.resetPin(mnemonic, pin)
                }
                provenSeed = null
                provenAgainstLightningState = false
                walletIsUnreadable = false
                firstPin = null
                // Restore3 stays on as the gate leaves: iOS's `hideSignup` slides it away to Home,
                // as the unlock pad goes. Stepping back to the pad here would run the gate's own
                // slide down to it against the slide up to Home, which then sits there already. Still
                // busy, so a second Confirm during the slide does nothing.
                onDone()
                startWalletBehindHome()
            } catch (e: WrongSeedException) {
                // Belt and braces: holdsSeed already said yes. Reaching here means the
                // stored seed changed under us, so start the proof again.
                provenSeed = null
                provenAgainstLightningState = false
                firstPin = null
                _uiState.value = UnlockUiState(
                    step = UnlockStep.ResetPhrase,
                    restarts = _uiState.value.restarts,
                    alert = UnlockAlert.Message(
                        SignupStrings.OOPS,
                        runCatching { phraseError(mnemonic) }.getOrElse { UnlockStrings.WALLET_UNREADABLE_2 }
                            ?: UnlockStrings.FORGOT_PIN_3,
                    ),
                )
            } catch (e: WalletStorageException) {
                _uiState.value = _uiState.value.copy(
                    busy = false,
                    alert = UnlockAlert.Message(
                        SignupStrings.ERROR,
                        SignupStrings.MNEMONIC_SAVE_FAIL,
                    ),
                )
            }
        }
    }

    fun dismissAlert() {
        _uiState.value = _uiState.value.copy(alert = null)
    }

    /**
     * `removeWallet` — the tenth wrong PIN. The coordinator shows `pinlock`, closes any
     * open channel cooperatively, and erases only once the funds have settled; the app
     * leaves for signup when it does.
     */
    private fun lockedOut() {
        _uiState.value = _uiState.value.copy(busy = false, rejections = _uiState.value.rejections + 1)
        removal.lockedOut()
    }

    private fun showAlert(title: String, message: String) {
        _uiState.value = _uiState.value.copy(alert = UnlockAlert.Message(title, message))
    }
}
