package com.bittr.android.feature.signup

import com.bittr.android.core.wallet.Mnemonic
import com.bittr.android.core.wallet.SecureStore
import com.bittr.android.core.wallet.WalletState
import com.bittr.android.core.wallet.WalletStorageException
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

private class RestoreFakeStore(private val failWritesFor: Set<String> = emptySet()) : SecureStore {
    private val values = mutableMapOf<String, ByteArray>()
    var failReads = false
    override fun read(key: String): ByteArray? {
        if (failReads) throw WalletStorageException("Injected read failure for $key")
        return values[key]
    }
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
 * The restore arc as the screen drives it.
 *
 * `SeedPhraseEntryTest` proves the rejection rules; this proves the screen is wired to
 * them — that a rejected phrase keeps the user on the fields **and never reaches
 * secure storage**. Those are two different failures, and testing the rules alone
 * catches only one of them: a screen that showed the alert and stored the seed anyway
 * would pass every test in `SeedPhraseEntryTest`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RestoreWalletViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() = Dispatchers.resetMain()

    /** The phrase `shared/flows/onboarding/restore_wallet.yaml` types in. */
    private val flowPhrase = listOf(
        "attack", "urge", "across", "cupboard", "year", "armor",
        "list", "vital", "outer", "leader", "anxiety", "endorse",
    )

    private fun viewModel(store: SecureStore = RestoreFakeStore()) =
        RestoreWalletViewModel(SeedWalletService(store, derivation = Dispatchers.Unconfined)) to store

    @Test
    fun `a phrase waiting for its PIN is dropped after two minutes away`() = runTest(dispatcher) {
        val (vm, store) = viewModel()
        vm.noteTimeAway(0)
        vm.submitPhrase(flowPhrase)
        advanceUntilIdle()
        vm.submitFirstPin("1234")
        assertEquals(RestoreWalletStep.PinConfirm, vm.uiState.value.step)

        vm.noteTimeAway(1)

        assertEquals(RestoreWalletStep.Phrase, vm.uiState.value.step)
        assertEquals(1, vm.uiState.value.restarts)
        var done = false
        vm.submitConfirmationPin("1234") { done = true }
        advanceUntilIdle()
        assertFalse(done)
        assertFalse(store.contains(SeedWalletService.KEY_SEED))
    }

    @Test
    fun `Next, Back and Confirm on the page leaving after two minutes away stay on the phrase`() = runTest(dispatcher) {
        val (vm, store) = viewModel()
        vm.noteTimeAway(0)
        vm.submitPhrase(flowPhrase)
        advanceUntilIdle()
        vm.submitFirstPin("1234")
        vm.noteTimeAway(1)

        vm.submitFirstPin("1234")
        assertEquals(RestoreWalletStep.Phrase, vm.uiState.value.step)
        vm.backToPinSet()
        assertEquals(RestoreWalletStep.Phrase, vm.uiState.value.step)
        var done = false
        vm.submitConfirmationPin("1234") { done = true }
        advanceUntilIdle()
        assertEquals(RestoreWalletStep.Phrase, vm.uiState.value.step)
        assertNull(vm.uiState.value.alert)
        assertFalse(done)
        assertFalse(store.contains(SeedWalletService.KEY_SEED))
    }

    @Test
    fun `a phrase still being checked when two minutes away end is dropped once the check ends`() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        vm.noteTimeAway(0)
        vm.submitPhrase(flowPhrase)
        assertTrue(vm.uiState.value.busy)

        vm.noteTimeAway(1)
        advanceUntilIdle()

        assertEquals(RestoreWalletStep.Phrase, vm.uiState.value.step)
        assertEquals(1, vm.uiState.value.restarts)
    }

    // --- Rejection path 1: a word that is not BIP-39 -------------------------

    @Test
    fun `a misspelled word is rejected and nothing is stored`() = runTest(dispatcher) {
        val (vm, store) = viewModel()

        vm.submitPhrase(listOf("attck") + flowPhrase.drop(1))
        advanceUntilIdle()

        assertEquals(RestoreWalletStep.Phrase, vm.uiState.value.step)
        assertEquals(SignupAlert(SignupStrings.OOPS, SignupStrings.INVALID_PHRASE_2).words(), vm.uiState.value.alert.words())
        assertFalse(
            "A rejected phrase must never reach the Keystore",
            store.contains(SeedWalletService.KEY_SEED),
        )
    }

    // --- Rejection path 2: twelve real words, wrong phrase -------------------

    @Test
    fun `real words that do not checksum are rejected and nothing is stored`() =
        runTest(dispatcher) {
            val (vm, store) = viewModel()

            vm.submitPhrase(List(12) { "abandon" })
            advanceUntilIdle()

            assertEquals(RestoreWalletStep.Phrase, vm.uiState.value.step)
            assertEquals(SignupAlert(SignupStrings.OOPS, SignupStrings.INVALID_PHRASE_2).words(), vm.uiState.value.alert.words())
            assertFalse(store.contains(SeedWalletService.KEY_SEED))
        }

    @Test
    fun `the right words in the wrong order are rejected`() = runTest(dispatcher) {
        val (vm, store) = viewModel()

        vm.submitPhrase(flowPhrase.toMutableList().apply { add(0, removeAt(1)) })
        advanceUntilIdle()

        assertEquals(RestoreWalletStep.Phrase, vm.uiState.value.step)
        assertEquals(SignupAlert(SignupStrings.OOPS, SignupStrings.INVALID_PHRASE_2).words(), vm.uiState.value.alert.words())
        assertFalse(store.contains(SeedWalletService.KEY_SEED))
    }

    /**
     * Both invalid cases read the same to the user, matching iOS's single
     * `invalidphrase2` alert. If a later change splits them, this is the test that
     * says so out loud rather than letting the copy drift silently.
     */
    @Test
    fun `a bad word and a bad checksum show the same alert`() = runTest(dispatcher) {
        val (badWord, _) = viewModel()
        badWord.submitPhrase(listOf("attck") + flowPhrase.drop(1))
        advanceUntilIdle()

        val (badChecksum, _) = viewModel()
        badChecksum.submitPhrase(List(12) { "abandon" })
        advanceUntilIdle()

        assertEquals(badWord.uiState.value.alert.words(), badChecksum.uiState.value.alert.words())
    }

    @Test
    fun `an empty field is incomplete, not invalid`() = runTest(dispatcher) {
        val (vm, _) = viewModel()

        vm.submitPhrase(flowPhrase.toMutableList().apply { this[5] = "" })
        advanceUntilIdle()

        assertEquals(SignupAlert(SignupStrings.OOPS, SignupStrings.INCOMPLETE_PHRASE_2).words(), vm.uiState.value.alert.words())
        assertEquals(RestoreWalletStep.Phrase, vm.uiState.value.step)
    }

    // --- The happy path the Maestro flow drives ------------------------------

    @Test
    fun `a valid phrase advances to the PIN and stores nothing`() = runTest(dispatcher) {
        val (vm, store) = viewModel()

        vm.submitPhrase(flowPhrase)
        advanceUntilIdle()

        assertNull(vm.uiState.value.alert)
        assertEquals(RestoreWalletStep.PinSet, vm.uiState.value.step)
        assertFalse(store.contains(SeedWalletService.KEY_SEED))
    }

    @Test
    fun `the arc stores the phrase with its PIN and ends on Home`() = runTest(dispatcher) {
        val store = RestoreFakeStore()
        val wallet = SeedWalletService(store, derivation = Dispatchers.Unconfined)
        val vm = RestoreWalletViewModel(wallet)
        var finished = false

        vm.submitPhrase(flowPhrase)
        advanceUntilIdle()

        assertEquals(WalletState.Uninitialized, wallet.state.value)

        vm.submitFirstPin("1234")
        assertEquals(RestoreWalletStep.PinConfirm, vm.uiState.value.step)

        vm.submitConfirmationPin("1234") { finished = true }
        advanceUntilIdle()

        assertTrue("Restore3 must hand off to Home", finished)
        // Signed in, as on iOS — a Locked wallet would send navigation to the PIN pad.
        assertEquals(WalletState.Ready, wallet.state.value)
        assertTrue(wallet.holdsSeed(Mnemonic(flowPhrase)))
        wallet.lock()
        assertTrue(wallet.unlock("1234"))
    }

    @Test
    fun `a second confirmation after the first does nothing`() = runTest(dispatcher) {
        val (vm, _) = viewModel()
        var finished = 0
        vm.submitPhrase(flowPhrase)
        advanceUntilIdle()
        vm.submitFirstPin("1234")

        vm.submitConfirmationPin("1234") { finished++ }
        vm.submitConfirmationPin("1234") { finished++ }
        advanceUntilIdle()
        vm.submitConfirmationPin("1234") { finished++ }
        advanceUntilIdle()

        assertEquals(1, finished)
        assertNull(vm.uiState.value.alert)
    }

    @Test
    fun `Back and Next do nothing while the PIN is being saved`() = runTest(dispatcher) {
        val (vm, _) = viewModel(RestoreFakeStore(failWritesFor = setOf(SeedWalletService.KEY_PIN)))
        vm.submitPhrase(flowPhrase)
        advanceUntilIdle()
        vm.submitFirstPin("1234")

        vm.submitConfirmationPin("1234") {}
        vm.backToPinSet()
        assertEquals(RestoreWalletStep.PinConfirm, vm.uiState.value.step)
        vm.submitFirstPin("5678")
        advanceUntilIdle()
        vm.dismissAlert()

        // Still the first PIN: 5678 would make this a mismatch.
        vm.submitConfirmationPin("1234") {}
        advanceUntilIdle()
        assertEquals(SignupStrings.MNEMONIC_SAVE_FAIL, vm.uiState.value.alert?.message)
    }

    @Test
    fun `a mismatched confirmation stays on the pad and does not finish`() =
        runTest(dispatcher) {
            val (vm, _) = viewModel()
            var finished = false

            vm.submitPhrase(flowPhrase)
            advanceUntilIdle()
            vm.submitFirstPin("1234")

            vm.submitConfirmationPin("1235") { finished = true }
            advanceUntilIdle()

            assertFalse(finished)
            assertEquals(RestoreWalletStep.PinConfirm, vm.uiState.value.step)
            assertEquals(SignupStrings.INCORRECT_PIN, vm.uiState.value.alert?.title)
        }

    @Test
    fun `a short PIN is refused with the 4-to-8 message`() = runTest(dispatcher) {
        val (vm, _) = viewModel()

        vm.submitPhrase(flowPhrase)
        advanceUntilIdle()
        vm.submitFirstPin("12")

        assertEquals(RestoreWalletStep.PinSet, vm.uiState.value.step)
        assertEquals(SignupStrings.PIN_SHOULD_BE_4_TO_8, vm.uiState.value.alert?.message)
    }

    // --- Storage failure: iOS's abort-loudly path ----------------------------

    @Test
    fun `a wallet already on the device is named, not a retry`() = runTest(dispatcher) {
        val store = RestoreFakeStore()
        store.write(SeedWalletService.KEY_SEED, ByteArray(1))
        val (vm, _) = viewModel(store)

        vm.submitPhrase(flowPhrase)
        advanceUntilIdle()

        assertEquals(RestoreWalletStep.Phrase, vm.uiState.value.step)
        assertEquals(SignupAlert(SignupStrings.OOPS, SignupStrings.WALLET_EXISTS).words(), vm.uiState.value.alert.words())
    }

    @Test
    fun `an unreadable store keeps the user on the fields, and dismissing the alert tries again`() = runTest(dispatcher) {
        val store = RestoreFakeStore().apply { failReads = true }
        val (vm, _) = viewModel(store)

        vm.submitPhrase(flowPhrase)
        advanceUntilIdle()

        assertEquals(RestoreWalletStep.Phrase, vm.uiState.value.step)
        assertEquals(SignupStrings.WALLET_UNREADABLE, vm.uiState.value.alert?.title)
        assertEquals(SignupStrings.WALLET_UNREADABLE_2, vm.uiState.value.alert?.message)
        assertFalse("busy must clear so the user can retry", vm.uiState.value.busy)

        store.failReads = false
        vm.dismissAlert()
        advanceUntilIdle()

        assertNull(vm.uiState.value.alert)
        assertEquals(RestoreWalletStep.PinSet, vm.uiState.value.step)
        assertFalse(store.contains(SeedWalletService.KEY_SEED))
    }

    @Test
    fun `a wallet that cannot be stored keeps the user on the confirm page and stores nothing`() = runTest(dispatcher) {
        val (vm, store) = viewModel(RestoreFakeStore(failWritesFor = setOf(SeedWalletService.KEY_PIN)))
        var finished = false
        vm.submitPhrase(flowPhrase)
        advanceUntilIdle()
        vm.submitFirstPin("1234")

        vm.submitConfirmationPin("1234") { finished = true }
        advanceUntilIdle()

        assertEquals(RestoreWalletStep.PinConfirm, vm.uiState.value.step)
        assertEquals(SignupAlert(SignupStrings.ERROR, SignupStrings.MNEMONIC_SAVE_FAIL).words(), vm.uiState.value.alert.words())
        assertFalse(vm.uiState.value.busy)
        assertFalse(finished)
        assertFalse(store.contains(SeedWalletService.KEY_SEED))
        assertFalse(store.contains(SeedWalletService.KEY_PIN))
    }

    @Test
    fun `a PIN without a phrase stays on the phrase`() = runTest(dispatcher) {
        val (vm, store) = viewModel()
        var finished = false
        vm.submitFirstPin("1234")

        vm.submitConfirmationPin("1234") { finished = true }
        advanceUntilIdle()

        assertFalse(finished)
        assertEquals(RestoreWalletStep.Phrase, vm.uiState.value.step)
        assertNull(vm.uiState.value.alert)
        assertFalse(store.contains(SeedWalletService.KEY_SEED))
    }

    @Test
    fun `leaving before the PIN is set drops the phrase`() = runTest(dispatcher) {
        val (vm, store) = viewModel()
        vm.submitPhrase(flowPhrase)
        advanceUntilIdle()
        var left = 0

        vm.leave { left++ }
        vm.leave { left++ }
        vm.submitPhrase(flowPhrase)
        advanceUntilIdle()
        vm.submitFirstPin("1234")
        vm.submitConfirmationPin("1234") {}
        advanceUntilIdle()

        assertEquals(1, left)
        assertEquals(RestoreWalletStep.PinSet, vm.uiState.value.step)
        assertFalse(store.contains(SeedWalletService.KEY_SEED))
    }

    @Test
    fun `the restore can't be left while the phrase is being checked`() = runTest(dispatcher) {
        val (vm, store) = viewModel()
        var left = false

        vm.submitPhrase(flowPhrase)
        vm.leave { left = true }
        advanceUntilIdle()

        assertFalse(left)
        assertFalse(store.contains(SeedWalletService.KEY_SEED))
        assertEquals(RestoreWalletStep.PinSet, vm.uiState.value.step)
    }

    @Test
    fun `dismissing an alert clears it`() = runTest(dispatcher) {
        val (vm, _) = viewModel()

        vm.submitPhrase(List(12) { "abandon" })
        advanceUntilIdle()
        assertNotNull(vm.uiState.value.alert)

        vm.dismissAlert()
        assertNull(vm.uiState.value.alert)
    }

    /**
     * `RestoreViewController.swift:306` calls `startWallet()` and hides signup; Home
     * appears with the node still coming up. The hand-off must not wait for it.
     */
    @Test
    fun `the hand-off to Home happens before the node start finishes`() = runTest(dispatcher) {
        val nodeUp = CompletableDeferred<Unit>()
        val seed = SeedWalletService(RestoreFakeStore(), derivation = Dispatchers.Unconfined)
        val wallet = SlowStartWallet(seed, nodeUp)
        val vm = RestoreWalletViewModel(wallet)
        var finished = false

        vm.submitPhrase(flowPhrase)
        advanceUntilIdle()
        vm.submitFirstPin("1234")
        vm.submitConfirmationPin("1234") { finished = true }
        advanceUntilIdle()

        assertTrue("Restore3 must hand off to Home", finished)
        assertTrue("the node start must still be requested", wallet.startRequested)
        assertFalse("the hand-off must not wait for the node", nodeUp.isCompleted)
        nodeUp.complete(Unit)
    }
}
