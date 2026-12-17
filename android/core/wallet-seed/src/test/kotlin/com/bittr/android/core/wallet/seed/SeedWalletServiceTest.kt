package com.bittr.android.core.wallet.seed

import com.bittr.android.core.wallet.Mnemonic
import com.bittr.android.core.wallet.SecureStore
import com.bittr.android.core.wallet.WalletExistsException
import com.bittr.android.core.wallet.WalletState
import com.bittr.android.core.wallet.WalletStorageException
import com.bittr.android.core.wallet.WrongSeedException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * In-memory [SecureStore]. Everything Android-specific about the real one is the
 * encryption; the behaviour the service depends on is this map.
 *
 * @param failWritesFor keys whose writes blow up, for the abort-loudly path.
 * @param failReadsFor keys whose reads blow up, as an undecryptable blob does.
 */
private class FakeStore(
    var failWritesFor: Set<String> = emptySet(),
    var failRemovesFor: Set<String> = emptySet(),
    var failReadsFor: Set<String> = emptySet(),
    var damaged: Set<String> = emptySet(),
) : SecureStore {
    val values = mutableMapOf<String, ByteArray>()

    override fun read(key: String): ByteArray? {
        if (key in failReadsFor) throw WalletStorageException("Injected failure for $key")
        if (key in damaged) throw WalletStorageException("Injected damage to $key", damaged = true)
        return values[key]
    }

    override fun write(key: String, value: ByteArray) {
        if (key in failWritesFor) throw WalletStorageException("Injected failure for $key")
        values[key] = value
    }

    override fun contains(key: String): Boolean = key in values

    override fun remove(key: String) {
        if (key in failRemovesFor) throw WalletStorageException("Injected failure for $key")
        values.remove(key)
    }
}

/** Holds the PIN derivation instead of running it, so a test can interrupt it. */
private class HeldDispatcher : CoroutineDispatcher() {
    val held = mutableListOf<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        held += block
    }
}

/** `assertThrows` cannot call a suspend function; this can. */
private inline fun <reified T : Throwable> assertFails(block: () -> Unit): T {
    val thrown = runCatching(block).exceptionOrNull()
        ?: throw AssertionError("Expected ${T::class.simpleName}, nothing was thrown")
    if (thrown !is T) throw AssertionError("Expected ${T::class.simpleName}, got $thrown", thrown)
    return thrown
}

class SeedWalletServiceTest {

    @Test
    fun `a fresh install is uninitialized`() {
        val service = SeedWalletService(FakeStore())

        assertEquals(WalletState.Uninitialized, service.state.value)
    }

    @Test
    fun `a new mnemonic is not stored`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store)

        val mnemonic = service.newMnemonic()

        assertEquals(12, mnemonic.words.size)
        assertTrue(store.values.isEmpty())
        assertEquals(WalletState.Uninitialized, service.state.value)
        assertEquals(WalletState.Uninitialized, SeedWalletService(store).state.value)
    }

    @Test
    fun `storing a wallet stores its seed and PIN and locks it`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store)
        val mnemonic = service.newMnemonic()

        service.storeWallet(mnemonic, "1234")

        assertEquals(
            mnemonic.phrase,
            String(store.values.getValue(SeedWalletService.KEY_SEED), Charsets.UTF_8),
        )
        assertTrue(store.contains(SeedWalletService.KEY_PIN))
        assertEquals(WalletState.Locked, service.state.value)
        assertTrue(service.unlock("1234"))
    }

    @Test
    fun `a restored phrase is stored as given`() = runTest {
        val service = SeedWalletService(FakeStore())

        service.storeWallet(SOME_OTHER_PHRASE, "1234")

        assertTrue(service.holdsSeed(SOME_OTHER_PHRASE))
    }

    @Test
    fun `a seed that cannot be stored leaves nothing behind`() = runTest {
        val store = FakeStore(failWritesFor = setOf(SeedWalletService.KEY_SEED))
        val service = SeedWalletService(store)

        assertFails<WalletStorageException> { service.storeWallet(SOME_OTHER_PHRASE, "1234") }

        assertEquals(emptySet<String>(), store.values.keys)
        assertEquals(WalletState.Uninitialized, service.state.value)
    }

    @Test
    fun `a PIN that cannot be stored removes the seed again`() = runTest {
        val store = FakeStore(failWritesFor = setOf(SeedWalletService.KEY_PIN))
        val service = SeedWalletService(store)

        assertFails<WalletStorageException> { service.storeWallet(SOME_OTHER_PHRASE, "1234") }

        assertEquals(emptySet<String>(), store.values.keys)
        assertEquals(WalletState.Uninitialized, service.state.value)
        assertEquals(WalletState.Uninitialized, SeedWalletService(store).state.value)
    }

    @Test
    fun `a seed that cannot be removed again is left without its PIN`() = runTest {
        val store = FakeStore(
            failWritesFor = setOf(SeedWalletService.KEY_PIN),
            failRemovesFor = setOf(SeedWalletService.KEY_SEED),
        )
        val service = SeedWalletService(store)

        val thrown = assertFails<WalletStorageException> { service.storeWallet(SOME_OTHER_PHRASE, "1234") }

        assertTrue(thrown.message!!.contains(SeedWalletService.KEY_PIN))
        assertEquals(setOf(SeedWalletService.KEY_SEED), store.values.keys)
        assertEquals(WalletState.PinMissing, SeedWalletService(store).state.value)
    }

    @Test
    fun `PIN length follows the iOS four-to-eight rule`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store)

        assertFails<IllegalArgumentException> { service.storeWallet(SOME_OTHER_PHRASE, "123") }
        assertFails<IllegalArgumentException> { service.storeWallet(SOME_OTHER_PHRASE, "123456789") }
        assertFails<IllegalArgumentException> { service.storeWallet(SOME_OTHER_PHRASE, "12a4") }
        assertTrue(store.values.isEmpty())
        assertEquals(WalletState.Uninitialized, service.state.value)

        service.storeWallet(SOME_OTHER_PHRASE, "1234")
        assertEquals(WalletState.Locked, service.state.value)
    }

    @Test
    fun `a stored wallet is not replaced`() = runTest {
        val service = SeedWalletService(FakeStore())
        val mnemonic = service.storeNewWallet()

        assertFails<WalletExistsException> { service.ensureNoWalletExists() }
        assertFails<WalletExistsException> { service.newMnemonic() }
        assertFails<WalletExistsException> { service.storeWallet(SOME_OTHER_PHRASE, "5678") }
        assertFails<WalletExistsException> { service.storeWallet(mnemonic, "5678") }

        assertTrue(service.holdsSeed(mnemonic))
        assertTrue(service.unlock("1234"))
    }

    @Test
    fun `a seed without its PIN is not replaced`() = runTest {
        val store = FakeStore()
        store.values[SeedWalletService.KEY_SEED] = SOME_OTHER_PHRASE.phrase.toByteArray()
        val service = SeedWalletService(store)

        assertFails<WalletExistsException> { service.ensureNoWalletExists() }
        assertFails<WalletExistsException> { service.newMnemonic() }
        assertFails<WalletExistsException> { service.storeWallet(Bip39.generate(), "1234") }

        assertTrue(service.holdsSeed(SOME_OTHER_PHRASE))
        assertFalse(store.contains(SeedWalletService.KEY_PIN))
    }

    @Test
    fun `an unreadable seed is a storage failure, not an existing wallet`() = runTest {
        val store = FakeStore(failReadsFor = setOf(SeedWalletService.KEY_SEED))
        val service = SeedWalletService(store)

        val thrown = assertFails<WalletStorageException> { service.ensureNoWalletExists() }

        assertFalse(thrown is WalletExistsException)
    }

    @Test
    fun `nothing is stored while the stored seed cannot be read`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store)
        val first = service.storeNewWallet()
        store.failReadsFor = setOf(SeedWalletService.KEY_SEED)

        assertFails<WalletStorageException> { service.newMnemonic() }
        assertFails<WalletStorageException> { service.storeWallet(SOME_OTHER_PHRASE, "5678") }

        assertEquals(first.phrase, String(store.values.getValue(SeedWalletService.KEY_SEED), Charsets.UTF_8))
    }

    @Test
    fun `a PIN left without its seed is replaced by the new wallet's`() = runTest {
        val store = FakeStore()
        SeedWalletService(store).storeNewWallet("1234")
        store.values.remove(SeedWalletService.KEY_SEED)
        val service = SeedWalletService(store)
        assertEquals(WalletState.Uninitialized, service.state.value)

        service.storeWallet(SOME_OTHER_PHRASE, "5678")

        assertFalse(service.unlock("1234"))
        assertTrue(service.unlock("5678"))
    }

    @Test
    fun `a seed found without a PIN launches as PIN missing`() = runTest {
        val store = FakeStore()
        store.values[SeedWalletService.KEY_SEED] = SOME_OTHER_PHRASE.phrase.toByteArray()

        assertEquals(WalletState.PinMissing, SeedWalletService(store).state.value)
    }

    @Test
    fun `a finished wallet that lost its PIN is kept`() = runTest {
        val store = FakeStore()
        val mnemonic = SeedWalletService(store).storeNewWallet()
        store.values.remove(SeedWalletService.KEY_PIN)

        val relaunched = SeedWalletService(store)
        assertEquals(WalletState.PinMissing, relaunched.state.value)

        relaunched.resetPin(mnemonic, "5678")
        assertEquals(WalletState.Ready, relaunched.state.value)
        assertEquals(WalletState.Locked, SeedWalletService(store).state.value)
    }

    @Test
    fun `a locked-out wallet that lost its PIN still takes the lockout path`() = runTest {
        val store = FakeStore()
        SeedWalletService(store).apply {
            storeNewWallet()
            repeat(10) { unlock("0000") }
        }
        store.values.remove(SeedWalletService.KEY_PIN)

        assertEquals(WalletState.Locked, SeedWalletService(store).state.value)
    }

    @Test
    fun `a seed that cannot be read is not replaced`() = runTest {
        val store = FakeStore()
        store.values[SeedWalletService.KEY_SEED] = SOME_OTHER_PHRASE.phrase.toByteArray()
        store.failReadsFor = setOf(SeedWalletService.KEY_SEED)
        val service = SeedWalletService(store)

        val thrown = assertFails<WalletStorageException> { service.newMnemonic() }
        assertFails<WalletStorageException> { service.storeWallet(SOME_OTHER_PHRASE, "1234") }

        assertFalse(thrown is WalletExistsException)
        assertEquals(WalletState.PinMissing, service.state.value)
        assertFalse(store.contains(SeedWalletService.KEY_PIN))
    }

    @Test
    fun `the correct PIN unlocks`() = runTest {
        val service = SeedWalletService(FakeStore())
        service.storeNewWallet("482913")

        assertTrue(service.unlock("482913"))
        assertEquals(WalletState.Ready, service.state.value)
    }

    @Test
    fun `a wrong PIN does not unlock and does not change state`() = runTest {
        val service = SeedWalletService(FakeStore())
        service.storeNewWallet()

        assertFalse(service.unlock("1235"))
        assertFalse(service.unlock(""))
        assertFalse(service.unlock("12345"))
        assertEquals(WalletState.Locked, service.state.value)
    }

    /**
     * The Definition of Done, expressed as a test: create, set a PIN, force-quit (a
     * brand-new service over the same storage), and land on the PIN screen rather
     * than back in signup — with the same phrase still on the device.
     */
    @Test
    fun `the wallet survives a force-quit and comes back locked`() = runTest {
        val store = FakeStore()
        val created = SeedWalletService(store).storeNewWallet("9182")

        val afterRelaunch = SeedWalletService(store)

        assertEquals(WalletState.Locked, afterRelaunch.state.value)
        assertTrue(afterRelaunch.unlock("9182"))
        assertEquals(
            created.phrase,
            String(store.values.getValue(SeedWalletService.KEY_SEED), Charsets.UTF_8),
        )
    }

    @Test
    fun `the PIN itself is never stored`() = runTest {
        val store = FakeStore()
        SeedWalletService(store).storeNewWallet("135790")

        val verifier = store.values.getValue(SeedWalletService.KEY_PIN)

        assertFalse(String(verifier, Charsets.ISO_8859_1).contains("135790"))
        assertEquals(16 + 32, verifier.size)
    }

    /** Same PIN, different salt — two installs must not share a verifier. */
    @Test
    fun `verifiers are salted`() = runTest {
        val first = FakeStore()
        SeedWalletService(first).storeNewWallet("1111")
        val second = FakeStore()
        SeedWalletService(second).storeNewWallet("1111")

        assertNotEquals(
            first.values.getValue(SeedWalletService.KEY_PIN).toList(),
            second.values.getValue(SeedWalletService.KEY_PIN).toList(),
        )
    }

    // ---------------------------------------------------------------------------
    // The lockout counter — BIT-97. `PinLockout` owns what the numbers mean; these
    // cover the half that has to survive the process dying.
    // ---------------------------------------------------------------------------

    @Test
    fun `wrong PINs count up and a correct one clears the count`() = runTest {
        val service = SeedWalletService(FakeStore())
        service.storeNewWallet()

        assertEquals(0, service.failedUnlockAttempts())
        service.unlock("1111")
        service.unlock("1111")
        assertEquals(2, service.failedUnlockAttempts())

        assertTrue(service.unlock("1234"))
        assertEquals(0, service.failedUnlockAttempts())
    }

    /**
     * The counter is the whole defence against a 4-digit PIN, so force-quitting must
     * not buy another ten guesses. A count held in the service object would.
     */
    @Test
    fun `the failure count survives a force-quit`() = runTest {
        val store = FakeStore()
        SeedWalletService(store).let { service ->
            service.storeNewWallet()
            repeat(9) { service.unlock("0000") }
        }

        assertEquals(9, SeedWalletService(store).failedUnlockAttempts())
    }

    @Test
    fun `a fresh wallet does not inherit the previous one's failures`() = runTest {
        // A device wiped for ten wrong PINs and then set up again must not come back
        // already locked out.
        val store = FakeStore()
        val service = SeedWalletService(store)
        service.storeNewWallet()
        repeat(4) { service.unlock("0000") }
        val attempts = store.values.getValue(SeedWalletService.KEY_PIN_ATTEMPTS)
        service.removeWallet()
        store.values[SeedWalletService.KEY_PIN_ATTEMPTS] = attempts

        service.storeNewWallet("5678")

        assertEquals(0, service.failedUnlockAttempts())
    }

    @Test
    fun `unlocking a device with no wallet does not accumulate a lockout`() = runTest {
        val service = SeedWalletService(FakeStore())

        assertFalse(service.unlock("1234"))

        assertEquals(0, service.failedUnlockAttempts())
        assertEquals(WalletState.Uninitialized, service.state.value)
    }

    @Test
    fun `a PIN record of the wrong size counts as missing`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store)
        service.storeNewWallet()
        store.write(SeedWalletService.KEY_PIN, ByteArray(3))

        assertFalse(service.unlock("1234"))
        assertEquals(0, service.failedUnlockAttempts())
        assertEquals(WalletState.PinMissing, service.state.value)
    }

    @Test
    fun `a PIN that cannot be read is not a wrong PIN`() = runTest {
        val store = FakeStore()
        SeedWalletService(store).storeNewWallet()
        val service = SeedWalletService(store)

        store.failReadsFor = setOf(SeedWalletService.KEY_PIN)
        assertFails<WalletStorageException> { service.unlock("1234") }
        assertEquals(0, service.failedUnlockAttempts())
        assertEquals(WalletState.Locked, service.state.value)

        store.failReadsFor = emptySet()
        assertTrue(service.unlock("1234"))
    }

    @Test
    fun `a PIN that is gone when one is entered is missing, not wrong`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store)
        val mnemonic = service.storeNewWallet()
        store.remove(SeedWalletService.KEY_PIN)

        assertFalse(service.unlock("1234"))
        assertEquals(0, service.failedUnlockAttempts())
        assertEquals(WalletState.PinMissing, service.state.value)

        service.resetPin(mnemonic, "5678")
        assertEquals(WalletState.Ready, service.state.value)
    }

    @Test
    fun `an unreadable counter fails open rather than wiping the wallet`() = runTest {
        // iOS reads the Keychain counter through `try?` for this reason: a transient
        // storage error that read as "lots of failures" would erase a wallet that was
        // never attacked.
        val store = FakeStore()
        val service = SeedWalletService(store)
        service.storeNewWallet()
        store.values[SeedWalletService.KEY_PIN_ATTEMPTS] = "not a number".toByteArray()

        assertEquals(0, service.failedUnlockAttempts())
    }

    @Test
    fun `a correct PIN whose count can't be removed leaves no count`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store)
        service.storeNewWallet()
        repeat(9) { service.unlock("0000") }
        store.failRemovesFor = setOf(SeedWalletService.KEY_PIN_ATTEMPTS)

        assertTrue(service.unlock("1234"))

        assertEquals(0, service.failedUnlockAttempts())
    }

    @Test
    fun `a count that can't be saved stops the PIN from being checked`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store)
        service.storeNewWallet()
        repeat(2) { service.unlock("0000") }
        store.failWritesFor = setOf(SeedWalletService.KEY_PIN_ATTEMPTS)

        assertFails<WalletStorageException> { service.unlock("1234") }

        assertEquals(WalletState.Locked, service.state.value)
        assertEquals(2, service.failedUnlockAttempts())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `an unlock cut short during the PIN check is not counted`() = runTest {
        val store = FakeStore()
        SeedWalletService(store).run {
            storeNewWallet()
            repeat(9) { unlock("0000") }
        }
        val derivation = HeldDispatcher()
        val service = SeedWalletService(store, derivation = derivation)

        val unlocking = launch { service.unlock("1234") }
        runCurrent()
        unlocking.cancel()
        derivation.held.single().run()
        unlocking.join()

        assertEquals(9, service.failedUnlockAttempts())
        assertEquals(WalletState.Locked, service.state.value)
    }

    @Test
    fun `a damaged count is replaced, so the right PIN still unlocks`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store)
        service.storeNewWallet()
        repeat(3) { service.unlock("0000") }
        store.damaged = setOf(SeedWalletService.KEY_PIN_ATTEMPTS)

        assertFalse(service.unlock("0000"))
        store.damaged = emptySet()
        assertEquals(1, service.failedUnlockAttempts())

        store.damaged = setOf(SeedWalletService.KEY_PIN_ATTEMPTS)
        assertTrue(service.unlock("1234"))
        assertEquals(WalletState.Ready, service.state.value)
    }

    @Test
    fun `a count that can't be read is not saved over`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store)
        service.storeNewWallet()
        repeat(8) { service.unlock("0000") }
        store.failReadsFor = setOf(SeedWalletService.KEY_PIN_ATTEMPTS)

        assertFails<WalletStorageException> { service.unlock("0000") }

        store.failReadsFor = emptySet()
        assertEquals(8, service.failedUnlockAttempts())
        assertEquals(WalletState.Locked, service.state.value)
    }

    // ---------------------------------------------------------------------------
    // The wipe.
    // ---------------------------------------------------------------------------

    @Test
    fun `removing the wallet erases the seed, the PIN and the counter`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store)
        service.storeNewWallet()
        repeat(10) { service.unlock("0000") }

        service.removeWallet()

        assertFalse(store.contains(SeedWalletService.KEY_SEED))
        assertFalse(store.contains(SeedWalletService.KEY_PIN))
        assertFalse(store.contains(SeedWalletService.KEY_PIN_ATTEMPTS))
        assertEquals(WalletState.Uninitialized, service.state.value)
    }

    /** And it stays gone across a relaunch — the app comes back at signup. */
    @Test
    fun `a removed wallet does not come back`() = runTest {
        val store = FakeStore()
        SeedWalletService(store).removeWalletAfterSetup()

        assertEquals(WalletState.Uninitialized, SeedWalletService(store).state.value)
    }

    @Test
    fun `removing the wallet erases a leftover pending-creation key`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store)
        service.storeNewWallet()
        store.values[SeedWalletService.RETIRED_KEY_PENDING_CREATION] = byteArrayOf(1)

        service.removeWallet()

        assertTrue(store.values.isEmpty())
    }

    @Test
    fun `a pending-creation key that cannot be removed does not stop the wipe`() = runTest {
        val store = FakeStore(failRemovesFor = setOf(SeedWalletService.RETIRED_KEY_PENDING_CREATION))
        val service = SeedWalletService(store)
        service.storeNewWallet()
        store.values[SeedWalletService.RETIRED_KEY_PENDING_CREATION] = byteArrayOf(1)

        service.removeWallet()

        assertFalse(store.contains(SeedWalletService.KEY_SEED))
        assertFalse(store.contains(SeedWalletService.KEY_PIN))
        assertEquals(WalletState.Uninitialized, service.state.value)
    }

    // ---------------------------------------------------------------------------
    // The non-destructive forgot-PIN path.
    // ---------------------------------------------------------------------------

    @Test
    fun `holdsSeed recognises this wallet's phrase and no other`() = runTest {
        val service = SeedWalletService(FakeStore())
        val mnemonic = service.storeNewWallet()

        assertTrue(service.holdsSeed(mnemonic))
        assertFalse(service.holdsSeed(SOME_OTHER_PHRASE))
    }

    @Test
    fun `holdsSeed says no on a device with no wallet`() = runTest {
        assertFalse(SeedWalletService(FakeStore()).holdsSeed(SOME_OTHER_PHRASE))
    }

    /**
     * The point of the whole path: the user gets back in and the wallet — and
     * anything in it — is still there.
     */
    @Test
    fun `resetting the PIN keeps the same seed and unlocks`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store)
        val mnemonic = service.storeNewWallet()
        val seedBefore = store.values.getValue(SeedWalletService.KEY_SEED).copyOf()

        service.resetPin(mnemonic, "5678")

        assertEquals(WalletState.Ready, service.state.value)
        assertArrayEquals(seedBefore, store.values.getValue(SeedWalletService.KEY_SEED))
        assertTrue(SeedWalletService(store).unlock("5678"))
        assertFalse(SeedWalletService(store).unlock("1234"))
    }

    @Test
    fun `resetting the PIN clears the failures that led to it`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store)
        val mnemonic = service.storeNewWallet()
        repeat(9) { service.unlock("0000") }

        service.resetPin(mnemonic, "5678")

        // Nine failures and a user who has just proved they own the wallet: leaving
        // the count would wipe them on their next typo.
        assertEquals(0, service.failedUnlockAttempts())
    }

    @Test
    fun `the wrong phrase cannot reset the PIN`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store)
        service.storeNewWallet()

        assertFails<WrongSeedException> { service.resetPin(SOME_OTHER_PHRASE, "5678") }

        assertEquals(WalletState.Locked, service.state.value)
        assertTrue(SeedWalletService(store).unlock("1234"))
    }

    @Test
    fun `a PIN cannot be reset on a device with no wallet`() = runTest {
        val service = SeedWalletService(FakeStore())

        assertFails<WrongSeedException> { service.resetPin(SOME_OTHER_PHRASE, "5678") }
    }

    @Test
    fun `a reset PIN still follows the four-to-eight rule`() = runTest {
        val service = SeedWalletService(FakeStore())
        val mnemonic = service.storeNewWallet()

        assertFails<IllegalArgumentException> { service.resetPin(mnemonic, "123") }
        assertFails<IllegalArgumentException> { service.resetPin(mnemonic, "123456789") }
    }

    private suspend fun SeedWalletService.storeNewWallet(pin: String = "1234"): Mnemonic =
        newMnemonic().also { storeWallet(it, pin) }

    private suspend fun SeedWalletService.removeWalletAfterSetup() {
        storeNewWallet()
        removeWallet()
    }

    /**
     * The screen lock (BIT-93 + Ruben, 2026-09-22): a Ready wallet goes back to Locked, key
     * material untouched, and the same PIN opens it again. The wallet is only locked from
     * Ready — locking a wallet that is still being set up would strand the user on a PIN
     * screen for a PIN that does not exist yet.
     */
    @Test
    fun `lock puts a ready wallet back behind its PIN`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store)
        service.storeNewWallet()
        assertTrue(service.unlock("1234"))
        assertEquals(WalletState.Ready, service.state.value)

        service.lock()

        assertEquals(WalletState.Locked, service.state.value)
        assertTrue("the PIN still opens it", service.unlock("1234"))
    }

    @Test
    fun `lock does nothing to a wallet that is not ready`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store)
        assertEquals(WalletState.Uninitialized, service.state.value)
        service.lock()
        assertEquals(WalletState.Uninitialized, service.state.value)

        service.storeNewWallet()
        assertEquals(WalletState.Locked, service.state.value)
        service.lock()
        assertEquals(WalletState.Locked, service.state.value)
    }
}

/**
 * A valid BIP-39 phrase that is not the one under test — the specification's
 * all-zero-entropy vector. Worth nothing to anybody, which is why it is safe to write
 * down here.
 */
private val SOME_OTHER_PHRASE = Mnemonic(
    listOf(
        "abandon", "abandon", "abandon", "abandon", "abandon", "abandon",
        "abandon", "abandon", "abandon", "abandon", "abandon", "about",
    ),
)
