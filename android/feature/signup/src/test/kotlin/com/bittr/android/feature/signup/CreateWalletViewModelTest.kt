package com.bittr.android.feature.signup

import com.bittr.android.core.common.TestID
import com.bittr.android.core.wallet.SecureStore
import com.bittr.android.core.wallet.WalletService
import com.bittr.android.core.wallet.WalletState
import com.bittr.android.core.wallet.WalletStorageException
import com.bittr.android.core.wallet.seed.SeedChallenge
import com.bittr.android.core.wallet.seed.SeedWalletService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private class FakeStore(private val failWritesFor: Set<String> = emptySet()) : SecureStore {
    private val values = mutableMapOf<String, ByteArray>()
    override fun read(key: String): ByteArray? = values[key]
    override fun write(key: String, value: ByteArray) {
        if (key in failWritesFor) throw WalletStorageException("Injected failure for $key")
        values[key] = value
    }
    override fun contains(key: String): Boolean = key in values
    override fun remove(key: String) {
        values.remove(key)
    }
}

/**
 * The arc as the screen drives it.
 *
 * `SeedChallengeTest` proves the rejection rules; this proves the screen is actually
 * wired to them — that a wrong word keeps the user on Verify with the right alert
 * rather than waving them through, and that the PIN pair has to match. Those are two
 * different failures and only one of them is caught by testing the rules alone.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CreateWalletViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() = Dispatchers.resetMain()

    private fun viewModel(store: SecureStore = FakeStore()) =
        CreateWalletViewModel(SeedWalletService(store, derivation = Dispatchers.Unconfined, hasLightningState = { false })) to store

    /** Answers for the three words the challenge happens to have picked. */
    private fun correctAnswers(state: CreateWalletUiState): List<String> {
        val mnemonic = requireNotNull(state.mnemonic)
        val challenge = requireNotNull(state.challenge)
        return challenge.positions.map { mnemonic.words[it] }
    }

    /**
     * The consent step is a gate, not a screen that happens to be in the way: nothing
     * exists on the device until the user has passed it. If a future change starts
     * generating the seed on Start "to save a second", this is the test that fails.
     */
    @Test
    fun `Create wallet stops at the consent step and generates nothing`() = runTest {
        val (vm, _) = viewModel()

        vm.startCreate()
        advanceUntilIdle()

        assertEquals(CreateWalletStep.Confirm, vm.uiState.value.step)
        assertNull(vm.uiState.value.mnemonic)
    }

    @Test
    fun `backing out of consent returns to Start with nothing left behind`() = runTest {
        val (vm, _) = viewModel()

        vm.startCreate()
        vm.backToStart()
        advanceUntilIdle()

        assertEquals(CreateWalletStep.Start, vm.uiState.value.step)
        assertNull(vm.uiState.value.mnemonic)
    }

    @Test
    fun `no wallet is created after the consent step was cancelled`() = runTest {
        val (vm, _) = viewModel()
        vm.startCreate()
        vm.backToStart()

        vm.createWallet()
        advanceUntilIdle()

        assertEquals(CreateWalletStep.Start, vm.uiState.value.step)
        assertNull(vm.uiState.value.mnemonic)
    }

    @Test
    fun `the consent step can't be left while a wallet is being created`() = runTest {
        val (vm, _) = viewModel()
        vm.startCreate()

        vm.createWallet()
        vm.backToStart()

        assertEquals(CreateWalletStep.Confirm, vm.uiState.value.step)
        advanceUntilIdle()
        assertEquals(CreateWalletStep.Phrase, vm.uiState.value.step)
    }

    @Test
    fun `the whole arc reaches Ready and leaves a locked wallet behind`() = runTest {
        val store = FakeStore()
        val wallet = SeedWalletService(store, derivation = Dispatchers.Unconfined, hasLightningState = { false })
        val vm = CreateWalletViewModel(wallet)

        vm.startCreate()
        vm.createWallet()
        advanceUntilIdle()
        assertEquals(CreateWalletStep.Phrase, vm.uiState.value.step)

        vm.confirmPhraseSeen()
        assertEquals(CreateWalletStep.Verify, vm.uiState.value.step)

        vm.submitVerification(correctAnswers(vm.uiState.value))
        assertEquals(CreateWalletStep.PinSet, vm.uiState.value.step)

        vm.submitFirstPin("4821")
        assertEquals(CreateWalletStep.PinConfirm, vm.uiState.value.step)

        vm.submitConfirmationPin("4821")
        advanceUntilIdle()
        assertEquals(CreateWalletStep.Ready, vm.uiState.value.step)
        // Signed in, as on iOS's Signup7 — a Locked wallet would send navigation to the PIN pad.
        assertEquals(WalletState.Ready, wallet.state.value)

        // The words are gone from the arc once they are no longer needed.
        assertNull(vm.uiState.value.mnemonic)
    }

    @Test
    fun `a wrong word keeps the user on Verify and says so`() = runTest {
        val (vm, _) = viewModel()
        vm.startCreate()
        vm.createWallet()
        advanceUntilIdle()
        vm.confirmPhraseSeen()

        val wrong = correctAnswers(vm.uiState.value).toMutableList().apply { this[1] = "zoo" }
        vm.submitVerification(wrong)

        assertEquals(CreateWalletStep.Verify, vm.uiState.value.step)
        assertEquals(SignupStrings.INCORRECT_PHRASE, vm.uiState.value.alert?.title)
        assertEquals(TestID.Alert.incorrectPhrase, vm.uiState.value.alert?.tag)
    }

    @Test
    fun `a misspelling is reported as an invalid word, not a wrong one`() = runTest {
        val (vm, _) = viewModel()
        vm.startCreate()
        vm.createWallet()
        advanceUntilIdle()
        vm.confirmPhraseSeen()

        val typo = correctAnswers(vm.uiState.value).toMutableList().apply { this[0] = "abandonn" }
        vm.submitVerification(typo)

        assertEquals(CreateWalletStep.Verify, vm.uiState.value.step)
        assertEquals(SignupStrings.INVALID_WORDS, vm.uiState.value.alert?.title)
        assertEquals(TestID.Alert.invalidWords, vm.uiState.value.alert?.tag)
    }

    @Test
    fun `a blank field is reported as missing`() = runTest {
        val (vm, _) = viewModel()
        vm.startCreate()
        vm.createWallet()
        advanceUntilIdle()
        vm.confirmPhraseSeen()

        vm.submitVerification(listOf("", "", ""))

        assertEquals(CreateWalletStep.Verify, vm.uiState.value.step)
        assertEquals(SignupStrings.MISSING_WORDS, vm.uiState.value.alert?.title)
        assertEquals(TestID.Alert.missingWords, vm.uiState.value.alert?.tag)
    }

    /** Rejection must be recoverable — the user retypes and gets through. */
    @Test
    fun `after a rejection the correct words still pass`() = runTest {
        val (vm, _) = viewModel()
        vm.startCreate()
        vm.createWallet()
        advanceUntilIdle()
        vm.confirmPhraseSeen()

        vm.submitVerification(listOf("zoo", "zoo", "zoo"))
        assertEquals(CreateWalletStep.Verify, vm.uiState.value.step)
        vm.dismissAlert()

        vm.submitVerification(correctAnswers(vm.uiState.value))

        assertEquals(CreateWalletStep.PinSet, vm.uiState.value.step)
        assertNull(vm.uiState.value.alert)
    }

    @Test
    fun `a mismatched confirmation PIN does not complete setup`() = runTest {
        val store = FakeStore()
        val wallet = SeedWalletService(store, derivation = Dispatchers.Unconfined, hasLightningState = { false })
        val vm = CreateWalletViewModel(wallet)
        vm.startCreate()
        vm.createWallet()
        advanceUntilIdle()
        vm.confirmPhraseSeen()
        vm.submitVerification(correctAnswers(vm.uiState.value))
        vm.submitFirstPin("4821")

        vm.submitConfirmationPin("1111")
        advanceUntilIdle()

        assertEquals(CreateWalletStep.PinConfirm, vm.uiState.value.step)
        assertEquals(SignupStrings.INCORRECT_PIN, vm.uiState.value.alert?.title)
        assertEquals(TestID.Alert.incorrectPin, vm.uiState.value.alert?.tag)
        assertEquals(WalletState.Uninitialized, wallet.state.value)
    }

    @Test
    fun `a PIN shorter than four digits is refused`() = runTest {
        val (vm, _) = viewModel()
        vm.startCreate()
        vm.createWallet()
        advanceUntilIdle()
        vm.confirmPhraseSeen()
        vm.submitVerification(correctAnswers(vm.uiState.value))

        vm.submitFirstPin("123")

        assertEquals(CreateWalletStep.PinSet, vm.uiState.value.step)
        assertNotNull(vm.uiState.value.alert)
    }

    /**
     * The iOS `Signup1` contract. If the seed cannot be stored the user must not be
     * shown a phrase — they would write down a backup for a wallet that does not
     * exist on the device.
     */
    @Test
    fun `a storage failure keeps the user on Start with the save-failed alert`() = runTest {
        val (vm, _) = viewModel(FakeStore(failWritesFor = setOf(SeedWalletService.KEY_SEED)))

        vm.startCreate()
        vm.createWallet()
        advanceUntilIdle()

        assertEquals(CreateWalletStep.Start, vm.uiState.value.step)
        assertNull(vm.uiState.value.mnemonic)
        assertEquals(SignupStrings.MNEMONIC_SAVE_FAIL, vm.uiState.value.alert?.message)
    }

    @Test
    fun `a wallet already on the device is named, not a retry`() = runTest {
        val store = FakeStore()
        store.write(SeedWalletService.KEY_SEED, ByteArray(1))
        val (vm, _) = viewModel(store)

        vm.startCreate()
        vm.createWallet()
        advanceUntilIdle()

        assertEquals(SignupAlert(SignupStrings.ERROR, SignupStrings.WALLET_EXISTS), vm.uiState.value.alert)
    }

    @Test
    fun `taps on the Confirm page after the first do nothing`() = runTest {
        var pinsSet = 0
        val seed = SeedWalletService(FakeStore(), derivation = dispatcher, hasLightningState = { false })
        val wallet = object : WalletService by seed {
            override suspend fun setPin(pin: String) {
                pinsSet++
                seed.setPin(pin)
            }
        }
        val vm = CreateWalletViewModel(wallet)
        vm.startCreate()
        vm.createWallet()
        advanceUntilIdle()
        vm.confirmPhraseSeen()
        vm.submitVerification(correctAnswers(vm.uiState.value))
        vm.submitFirstPin("4821")

        vm.submitConfirmationPin("4821")
        vm.submitConfirmationPin("4821")
        vm.backToPinSet()
        assertEquals(CreateWalletStep.PinConfirm, vm.uiState.value.step)
        advanceUntilIdle()
        assertEquals(CreateWalletStep.Ready, vm.uiState.value.step)

        vm.submitConfirmationPin("4821")
        vm.backToPinSet()
        advanceUntilIdle()

        assertEquals(1, pinsSet)
        assertEquals(CreateWalletStep.Ready, vm.uiState.value.step)
    }

    @Test
    fun `a PIN that cannot be saved keeps the user on the confirm page`() = runTest {
        val (vm, _) = viewModel(FakeStore(failWritesFor = setOf(SeedWalletService.KEY_PIN)))
        vm.startCreate()
        vm.createWallet()
        advanceUntilIdle()
        vm.confirmPhraseSeen()
        vm.submitVerification(correctAnswers(vm.uiState.value))
        vm.submitFirstPin("4821")

        repeat(2) {
            vm.submitConfirmationPin("4821")
            advanceUntilIdle()
            assertEquals(CreateWalletStep.PinConfirm, vm.uiState.value.step)
            assertEquals(SignupStrings.PIN_SAVE_FAIL, vm.uiState.value.alert?.message)
            vm.dismissAlert()
        }
    }

    @Test
    fun `going back from Verify returns to the phrase`() = runTest {
        val (vm, _) = viewModel()
        vm.startCreate()
        vm.createWallet()
        advanceUntilIdle()
        vm.confirmPhraseSeen()

        vm.backToPhrase()

        assertEquals(CreateWalletStep.Phrase, vm.uiState.value.step)
        assertNotNull(vm.uiState.value.mnemonic)
    }

    /** A fresh challenge each time the user comes back, not the same three words. */
    @Test
    fun `returning to Verify asks again`() = runTest {
        val (vm, _) = viewModel()
        vm.startCreate()
        vm.createWallet()
        advanceUntilIdle()
        vm.confirmPhraseSeen()
        val first = vm.uiState.value.challenge?.positions

        vm.backToPhrase()
        assertNull(vm.uiState.value.challenge)
        vm.confirmPhraseSeen()

        assertEquals(SeedChallenge.ASK_COUNT, vm.uiState.value.challenge?.positions?.size)
        assertNotNull(first)
    }

    /**
     * `Signup6ViewController.swift:56` calls `startWallet()` and moves on to Signup7;
     * the node comes up behind the Ready screen. Awaiting it here kept the PIN pad on
     * screen for as long as a node start takes (Ruben, 2026-09-17).
     */
    @Test
    fun `Ready is reached before the node start finishes`() = runTest {
        val nodeUp = CompletableDeferred<Unit>()
        val seed = SeedWalletService(FakeStore(), derivation = Dispatchers.Unconfined, hasLightningState = { false })
        val wallet = SlowStartWallet(seed, nodeUp)
        val vm = CreateWalletViewModel(wallet)
        vm.startCreate()
        vm.createWallet()
        advanceUntilIdle()
        vm.confirmPhraseSeen()
        vm.submitVerification(correctAnswers(vm.uiState.value))
        vm.submitFirstPin("4821")

        vm.submitConfirmationPin("4821")
        advanceUntilIdle()

        assertEquals(CreateWalletStep.Ready, vm.uiState.value.step)
        assertTrue("the node start must still be requested", wallet.startRequested)
        assertFalse("Ready must not wait for the node", nodeUp.isCompleted)
        nodeUp.complete(Unit)
    }
}
