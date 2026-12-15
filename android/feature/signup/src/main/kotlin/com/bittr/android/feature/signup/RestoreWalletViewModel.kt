package com.bittr.android.feature.signup

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bittr.android.core.wallet.Mnemonic
import com.bittr.android.core.wallet.WalletExistsException
import com.bittr.android.core.wallet.WalletService
import com.bittr.android.core.wallet.WalletStorageException
import com.bittr.android.core.wallet.seed.PhraseEntry
import com.bittr.android.core.wallet.seed.SeedPhraseEntry
import com.bittr.android.core.wallet.seed.SeedWalletService
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Where the user is in the restore arc. One entry per iOS view controller. */
enum class RestoreWalletStep {
    /** `RestoreViewController` — the twelve fields. */
    Phrase,

    /** `Restore2ViewController` — choose a PIN for the restored wallet. */
    PinSet,

    /** `Restore3ViewController` — type it again, then Home. */
    PinConfirm,
}

data class RestoreWalletUiState(
    val step: RestoreWalletStep = RestoreWalletStep.Phrase,
    val busy: Boolean = false,
    val alert: SignupAlert? = null,
    // The phrase fields are rebuilt empty each time this goes up.
    val restarts: Int = 0,
)

/**
 * The restore arc — `RestoreViewController` → `Restore2` → `Restore3` → Home.
 *
 * Sibling of [CreateWalletViewModel], and it keeps the phrase out of navigation for
 * the same reason: Compose Navigation puts arguments in the saved-state `Bundle` and
 * the system writes that to disk on process death, so routing between the field
 * screen and the PIN screens would persist someone's seed in cleartext.
 *
 * The checked phrase is held until the PIN is confirmed, and [WalletService.storeWallet]
 * stores the two together. It is deliberately not in [RestoreWalletUiState]: UI state is
 * the thing a Compose tooling inspector will happily print.
 *
 * ### Three differences from the create arc, all of them deliberate
 *
 * **There is no consent step.** `Signup2`'s "if you lose your backup your bitcoin is
 * gone" is told to someone who is about to be given something to lose. A user
 * restoring already has it and has already been told.
 *
 * **There is no verify step.** Typing three words back proves you wrote down a phrase
 * you were just shown. Typing all twelve *is* the proof, and it has already happened.
 *
 * **There is no Ready screen.** iOS's `Restore3.nextButtonTapped` calls `hideSignup`
 * and Home appears — no `Signup7`. `restore_wallet.yaml` asserts `home.headerLabel`
 * straight after the PIN confirm, so adding a Ready step here would break the flow.
 */
@HiltViewModel
class RestoreWalletViewModel @Inject constructor(
    private val wallet: WalletService,
) : ViewModel() {

    private val _uiState = MutableStateFlow(RestoreWalletUiState())
    val uiState: StateFlow<RestoreWalletUiState> = _uiState.asStateFlow()

    private var mnemonic: Mnemonic? = null
    // Kept here for Try again, rather than in the alert, which is UI state.
    private var unreadWords: List<String>? = null
    private var firstPin: String? = null
    private var leaving = false
    private var timeAwaySeen: Int? = null
    private var discardOwed = false

    init {
        viewModelScope.launch {
            _uiState.collect {
                if (!it.busy && discardOwed) {
                    discardOwed = false
                    discardPhrase()
                }
            }
        }
    }

    /**
     * Check the twelve typed words and, if they are a phrase, keep them for [submitConfirmationPin].
     *
     * **Both invalid cases carry the same copy, on purpose.** iOS runs one gate here
     * (`BitcoinManager.isValidMnemonic`) and shows one alert, and a mistyped word and
     * a failed checksum both land on it. [SeedPhraseEntry] tells them apart so the
     * tests can, but splitting the message the user reads is a copy change and copy
     * belongs to the Designer — see the note on [SeedPhraseEntry].
     */
    fun submitPhrase(words: List<String>) {
        if (_uiState.value.busy || leaving) return

        val entered = when (val entry = SeedPhraseEntry.check(words)) {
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
            try {
                wallet.ensureNoWalletExists()
                mnemonic = entered
                _uiState.value = _uiState.value.copy(
                    busy = false,
                    step = RestoreWalletStep.PinSet,
                )
            } catch (e: WalletExistsException) {
                _uiState.value = _uiState.value.copy(
                    busy = false,
                    alert = SignupAlert(SignupStrings.OOPS, SignupStrings.WALLET_EXISTS),
                )
            } catch (e: WalletStorageException) {
                unreadWords = words
                _uiState.value = _uiState.value.copy(
                    busy = false,
                    alert = SignupAlert(
                        SignupStrings.WALLET_UNREADABLE,
                        SignupStrings.WALLET_UNREADABLE_2,
                        retry = ::retryPhrase,
                    ),
                )
            }
        }
    }

    private fun retryPhrase() {
        val words = unreadWords ?: return
        unreadWords = null
        submitPhrase(words)
    }

    fun submitFirstPin(pin: String) {
        if (_uiState.value.busy) return
        if (!SeedWalletService.isValidPin(pin)) {
            showAlert(SignupStrings.INCORRECT_PIN, SignupStrings.PIN_SHOULD_BE_4_TO_8)
            return
        }
        firstPin = pin
        _uiState.value = _uiState.value.copy(step = RestoreWalletStep.PinConfirm)
    }

    fun backToPinSet() {
        if (_uiState.value.busy) return
        firstPin = null
        _uiState.value = _uiState.value.copy(step = RestoreWalletStep.PinSet)
    }

    /**
     * Confirm the PIN, completing the restore.
     *
     * [onDone] rather than a `Done` step: the caller navigates to Home, matching
     * `Restore3.nextButtonTapped` calling `hideSignup`. It runs only after
     * [WalletService.storeWallet] has actually succeeded — before that nothing is stored,
     * and landing on Home for a wallet the app does not have would put the user one
     * relaunch away from the recovery phrase again.
     *
     * **The wallet is unlocked with the PIN just confirmed**, and the node is started
     * behind Home rather than before it — what `UnlockViewModel` does on a correct
     * PIN, and what `RestoreViewController.swift:306` does with `startWallet()`. iOS finishes Restore3 signed in, and
     * [WalletService.storeWallet] alone leaves the wallet `Locked`: correct for the next
     * launch, wrong for this one, because the navigation graph follows the wallet's
     * state and a `Locked` wallet sends it to the PIN pad instead of Home. That is
     * where the first emulator run of `restore_wallet.yaml` ended.
     */
    fun submitConfirmationPin(pin: String, onDone: () -> Unit) {
        if (_uiState.value.busy) return
        val expected = firstPin
        if (expected == null) {
            backToPinSet()
            return
        }
        if (pin != expected) {
            showAlert(SignupStrings.INCORRECT_PIN, SignupStrings.REPEAT_NUMBER)
            return
        }
        val entered = mnemonic
        if (entered == null) {
            firstPin = null
            _uiState.value = RestoreWalletUiState(alert = SignupAlert(SignupStrings.ERROR, SignupStrings.MNEMONIC_SAVE_FAIL))
            return
        }
        _uiState.value = _uiState.value.copy(busy = true)
        viewModelScope.launch {
            try {
                wallet.storeWallet(entered, pin)
            } catch (e: WalletStorageException) {
                _uiState.value = _uiState.value.copy(
                    busy = false,
                    alert = SignupAlert(
                        SignupStrings.ERROR,
                        if (e is WalletExistsException) SignupStrings.WALLET_EXISTS else SignupStrings.MNEMONIC_SAVE_FAIL,
                    ),
                )
                return@launch
            }
            mnemonic = null
            // If this fails the wallet stays Locked, and the PIN pad opens it.
            runCatching { wallet.unlock(pin) }
            // Restore3 stays on as the arc leaves, as `hideSignup` slides it away to Home.
            // Resetting the step here would move the pages back to the phrase while the arc is still
            // on screen, sliding them across under the slide up to Home. Still busy, so a
            // second Confirm during the slide does nothing.
            firstPin = null
            onDone()
            // Cancelled when this ViewModel is cleared; the start itself runs in
            // `WalletNodeHost`'s own scope and only the waiting stops.
            launch { wallet.start() }
        }
    }

    // The step stays as it is, so the page slides away unchanged.
    fun leave(onLeft: () -> Unit) {
        if (_uiState.value.busy || leaving) return
        leaving = true
        mnemonic = null
        unreadWords = null
        firstPin = null
        onLeft()
    }

    // Kept here rather than in the screen, which is rebuilt with the activity and would miss a change.
    fun noteTimeAway(expiries: Int) {
        val seen = timeAwaySeen
        timeAwaySeen = expiries
        if (seen != null && seen != expiries) discardPhrase()
    }

    // After two minutes away the entered phrase is dropped and the arc starts over, as on iOS.
    private fun discardPhrase() {
        if (leaving) return
        // A check still running would otherwise finish as if no time had passed.
        if (_uiState.value.busy) {
            discardOwed = true
            return
        }
        mnemonic = null
        unreadWords = null
        firstPin = null
        _uiState.value = RestoreWalletUiState(restarts = _uiState.value.restarts + 1)
    }

    fun dismissAlert() {
        val retry = _uiState.value.alert?.retry
        _uiState.value = _uiState.value.copy(alert = null)
        retry?.invoke()
    }

    private fun showAlert(title: String, message: String) {
        _uiState.value = _uiState.value.copy(alert = SignupAlert(title, message))
    }
}
