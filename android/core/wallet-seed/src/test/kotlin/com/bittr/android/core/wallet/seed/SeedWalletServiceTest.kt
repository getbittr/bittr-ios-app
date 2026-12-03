package com.bittr.android.core.wallet.seed

import com.bittr.android.core.wallet.Mnemonic
import com.bittr.android.core.wallet.SecureStore
import com.bittr.android.core.wallet.WalletExistsException
import com.bittr.android.core.wallet.WalletState
import com.bittr.android.core.wallet.WalletStorageException
import com.bittr.android.core.wallet.WrongSeedException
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
 */
private class FakeStore(
    var failWritesFor: Set<String> = emptySet(),
    var failRemovesFor: Set<String> = emptySet(),
    var failReadsFor: Set<String> = emptySet(),
) : SecureStore {
    val values = mutableMapOf<String, ByteArray>()

    override fun read(key: String): ByteArray? {
        if (key in failReadsFor) throw WalletStorageException("Injected failure for $key")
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
        val service = SeedWalletService(FakeStore(), hasLightningState = { false })

        assertEquals(WalletState.Uninitialized, service.state.value)
    }

    @Test
    fun `creating a wallet persists the phrase before returning it`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store, hasLightningState = { false })

        val mnemonic = service.createWallet()

        assertEquals(12, mnemonic.words.size)
        assertEquals(
            mnemonic.phrase,
            String(store.values.getValue(SeedWalletService.KEY_SEED), Charsets.UTF_8),
        )
    }

    /**
     * The iOS `Signup1` contract: if the seed cannot be stored, the arc stops. A user
     * who is walked through backing up a phrase that was never written to the device
     * has a wallet that vanishes on the next launch.
     */
    @Test
    fun `a storage failure aborts creation instead of returning an unsaved phrase`() = runTest {
        val store = FakeStore(failWritesFor = setOf(SeedWalletService.KEY_SEED))
        val service = SeedWalletService(store, hasLightningState = { false })

        assertFails<WalletStorageException> { service.createWallet() }

        assertEquals(emptySet<String>(), store.values.keys)
        assertEquals(WalletState.Uninitialized, service.state.value)
    }

    @Test
    fun `a second creation that fails leaves no wallet behind`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store, hasLightningState = { false })
        service.createWallet()
        store.failWritesFor = setOf(SeedWalletService.KEY_SEED)

        assertFails<WalletStorageException> { service.createWallet() }

        assertEquals(emptySet<String>(), store.values.keys)
    }

    @Test
    fun `an unfinished creation is replaced by a new one`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store, hasLightningState = { false })
        service.createWallet()

        val second = service.createWallet()

        assertEquals(second.phrase, String(store.values.getValue(SeedWalletService.KEY_SEED), Charsets.UTF_8))
    }

    @Test
    fun `an unfinished creation with Lightning state is not replaced`() = runTest {
        val store = FakeStore()
        var lightningState = false
        val service = SeedWalletService(store, hasLightningState = { lightningState })
        val first = service.createWallet()
        lightningState = true

        assertFails<WalletStorageException> { service.createWallet() }

        assertEquals(first.phrase, String(store.values.getValue(SeedWalletService.KEY_SEED), Charsets.UTF_8))
    }

    @Test
    fun `a stored PIN protects its seed while setup still looks unfinished`() = runTest {
        val store = FakeStore(failRemovesFor = setOf(SeedWalletService.KEY_PENDING_CREATION))
        val service = SeedWalletService(store, hasLightningState = { false })
        val mnemonic = service.createWallet()
        assertFails<WalletStorageException> { service.setPin("1234") }
        assertEquals(WalletState.Uninitialized, service.state.value)

        assertFails<WalletStorageException> { service.createWallet() }
        service.discardUnfinishedRestore()

        assertEquals(mnemonic.phrase, String(store.values.getValue(SeedWalletService.KEY_SEED), Charsets.UTF_8))
        assertTrue(store.contains(SeedWalletService.KEY_PIN))
    }

    @Test
    fun `a PIN left without its seed does not lock a new wallet`() = runTest {
        val store = FakeStore()
        SeedWalletService(store, hasLightningState = { false }).run {
            createWallet()
            setPin("1234")
        }
        store.values.remove(SeedWalletService.KEY_SEED)

        val pin = store.values.getValue(SeedWalletService.KEY_PIN)
        SeedWalletService(store, hasLightningState = { false }).createWallet()
        assertFalse(store.contains(SeedWalletService.KEY_PIN))

        store.values.remove(SeedWalletService.KEY_SEED)
        store.values[SeedWalletService.KEY_PIN] = pin
        SeedWalletService(store, hasLightningState = { false }).restoreWallet(SOME_OTHER_PHRASE)
        assertFalse(store.contains(SeedWalletService.KEY_PIN))
        assertEquals(WalletState.Uninitialized, SeedWalletService(store, hasLightningState = { false }).state.value)
    }

    @Test
    fun `nothing is created or restored while a PIN left without its seed cannot be removed`() = runTest {
        val store = FakeStore(failRemovesFor = setOf(SeedWalletService.KEY_PIN))
        store.values[SeedWalletService.KEY_PIN] = byteArrayOf(1)
        val service = SeedWalletService(store, hasLightningState = { false })

        assertFails<WalletStorageException> { service.createWallet() }
        assertFails<WalletStorageException> { service.restoreWallet(SOME_OTHER_PHRASE) }

        assertEquals(setOf(SeedWalletService.KEY_PIN), store.values.keys)
    }

    @Test
    fun `nothing is created while the stored wallet cannot be read`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store, hasLightningState = { false })
        val first = service.createWallet()
        store.failReadsFor = setOf(SeedWalletService.KEY_SEED)

        assertFails<WalletStorageException> { service.createWallet() }

        assertEquals(first.phrase, String(store.values.getValue(SeedWalletService.KEY_SEED), Charsets.UTF_8))
    }

    @Test
    fun `a restore left before its PIN is discarded`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store, hasLightningState = { false })
        service.restoreWallet(SOME_OTHER_PHRASE)

        service.discardUnfinishedRestore()

        assertEquals(emptySet<String>(), store.values.keys)
    }

    @Test
    fun `a restore killed before its PIN goes back to signup and can be replaced`() = runTest {
        val store = FakeStore()
        SeedWalletService(store, hasLightningState = { false }).restoreWallet(SOME_OTHER_PHRASE)

        val relaunched = SeedWalletService(store, hasLightningState = { false })

        assertEquals(WalletState.Uninitialized, relaunched.state.value)
        val created = relaunched.createWallet()
        assertTrue(relaunched.holdsSeed(created))
    }

    @Test
    fun `a restore that cannot be saved leaves nothing behind`() = runTest {
        val store = FakeStore(failWritesFor = setOf(SeedWalletService.KEY_SEED))
        val service = SeedWalletService(store, hasLightningState = { false })

        assertFails<WalletStorageException> { service.restoreWallet(SOME_OTHER_PHRASE) }

        assertEquals(emptySet<String>(), store.values.keys)
    }

    @Test
    fun `a finished wallet is not replaced by a restore`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store, hasLightningState = { false })
        val mnemonic = service.createWallet()
        service.setPin("1234")

        assertFails<WalletExistsException> { service.restoreWallet(SOME_OTHER_PHRASE) }
        assertFails<WalletExistsException> { service.restoreWallet(mnemonic) }

        assertTrue(service.holdsSeed(mnemonic))
        assertTrue(service.unlock("1234"))
    }

    @Test
    fun `a restored seed with Lightning state accepts only its own phrase again`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store, hasLightningState = { true })
        service.restoreWallet(SOME_OTHER_PHRASE)
        store.failWritesFor = setOf(SeedWalletService.KEY_SEED, SeedWalletService.KEY_PENDING_CREATION)

        service.restoreWallet(SOME_OTHER_PHRASE)
        assertFails<WalletExistsException> { service.restoreWallet(Bip39.generate()) }
        assertFails<WalletExistsException> { service.createWallet() }

        assertTrue(service.holdsSeed(SOME_OTHER_PHRASE))
        service.setPin("1234")
        assertTrue(service.unlock("1234"))
    }

    @Test
    fun `leaving the restore flow keeps every other seed`() = runTest {
        val finished = FakeStore()
        SeedWalletService(finished, hasLightningState = { false }).run {
            restoreWallet(SOME_OTHER_PHRASE)
            setPin("1234")
            discardUnfinishedRestore()
        }
        assertTrue(finished.contains(SeedWalletService.KEY_SEED))

        finished.values.remove(SeedWalletService.KEY_PIN)
        SeedWalletService(finished, hasLightningState = { false }).discardUnfinishedRestore()
        assertTrue(finished.contains(SeedWalletService.KEY_SEED))

        val withLightning = FakeStore()
        SeedWalletService(withLightning, hasLightningState = { true }).run {
            restoreWallet(SOME_OTHER_PHRASE)
            discardUnfinishedRestore()
        }
        assertTrue(withLightning.contains(SeedWalletService.KEY_SEED))

        val unreadable = FakeStore()
        SeedWalletService(unreadable, hasLightningState = { false }).run {
            restoreWallet(SOME_OTHER_PHRASE)
            unreadable.failReadsFor = setOf(SeedWalletService.KEY_SEED)
            discardUnfinishedRestore()
        }
        assertTrue(unreadable.contains(SeedWalletService.KEY_SEED))
    }

    @Test
    fun `a creation abandoned before its PIN goes back to signup`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store, hasLightningState = { false })

        service.createWallet()

        assertEquals(WalletState.Uninitialized, service.state.value)
        assertEquals(WalletState.Uninitialized, SeedWalletService(store, hasLightningState = { false }).state.value)
    }

    @Test
    fun `an unfinished creation with Lightning state is kept`() = runTest {
        val store = FakeStore()
        SeedWalletService(store, hasLightningState = { false }).createWallet()

        val relaunched = SeedWalletService(store, hasLightningState = { true })

        assertEquals(WalletState.PinMissing, relaunched.state.value)
    }

    @Test
    fun `a finished wallet that lost its PIN is kept`() = runTest {
        val store = FakeStore()
        val mnemonic = SeedWalletService(store, hasLightningState = { false }).run { createWallet().also { setPin("1234") } }
        store.values.remove(SeedWalletService.KEY_PIN)

        val relaunched = SeedWalletService(store, hasLightningState = { false })
        assertEquals(WalletState.PinMissing, relaunched.state.value)

        relaunched.resetPin(mnemonic, "5678")
        assertEquals(WalletState.Ready, relaunched.state.value)
        assertEquals(WalletState.Locked, SeedWalletService(store, hasLightningState = { false }).state.value)
    }

    @Test
    fun `another wallet's creation fingerprint does not discard this one`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store, hasLightningState = { false })
        service.createWallet()
        store.values[SeedWalletService.KEY_SEED] = SOME_OTHER_PHRASE.phrase.toByteArray()

        assertEquals(WalletState.PinMissing, SeedWalletService(store, hasLightningState = { false }).state.value)
    }

    @Test
    fun `a locked-out wallet that lost its PIN still takes the lockout path`() = runTest {
        val store = FakeStore()
        SeedWalletService(store, hasLightningState = { false }).apply {
            createWallet()
            setPin("1234")
            repeat(10) { unlock("0000") }
        }
        store.values.remove(SeedWalletService.KEY_PIN)

        assertEquals(WalletState.Locked, SeedWalletService(store, hasLightningState = { false }).state.value)
    }

    @Test
    fun `a seed that cannot be read is kept`() = runTest {
        val store = FakeStore()
        SeedWalletService(store, hasLightningState = { false }).createWallet()
        store.failReadsFor = setOf(SeedWalletService.KEY_SEED)

        assertEquals(WalletState.PinMissing, SeedWalletService(store, hasLightningState = { false }).state.value)
    }

    @Test
    fun `launch clears a fingerprint left beside a PIN`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store, hasLightningState = { false })
        service.createWallet()
        val fingerprint = store.values.getValue(SeedWalletService.KEY_PENDING_CREATION)
        service.setPin("1234")
        store.values[SeedWalletService.KEY_PENDING_CREATION] = fingerprint

        assertEquals(WalletState.Locked, SeedWalletService(store, hasLightningState = { false }).state.value)
        assertFalse(store.contains(SeedWalletService.KEY_PENDING_CREATION))
    }

    @Test
    fun `removing an unfinished creation leaves nothing behind`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store, hasLightningState = { false })
        service.createWallet()

        service.removeWallet()

        assertTrue(store.values.isEmpty())
    }

    @Test
    fun `storing the PIN fails while the creation fingerprint cannot be removed`() = runTest {
        val store = FakeStore(failRemovesFor = setOf(SeedWalletService.KEY_PENDING_CREATION))
        val service = SeedWalletService(store, hasLightningState = { false })
        service.createWallet()

        assertFails<WalletStorageException> { service.setPin("1234") }
        assertEquals(WalletState.Uninitialized, service.state.value)

        store.failRemovesFor = emptySet()
        service.setPin("1234")
        assertFalse(store.contains(SeedWalletService.KEY_PENDING_CREATION))
        assertEquals(WalletState.Locked, service.state.value)
    }

    @Test
    fun `setting the PIN completes setup and locks the wallet`() = runTest {
        val service = SeedWalletService(FakeStore(), hasLightningState = { false })

        service.createWallet()
        service.setPin("1234")

        assertEquals(WalletState.Locked, service.state.value)
    }

    @Test
    fun `the correct PIN unlocks`() = runTest {
        val service = SeedWalletService(FakeStore(), hasLightningState = { false })
        service.createWallet()
        service.setPin("482913")

        assertTrue(service.unlock("482913"))
        assertEquals(WalletState.Ready, service.state.value)
    }

    @Test
    fun `a wrong PIN does not unlock and does not change state`() = runTest {
        val service = SeedWalletService(FakeStore(), hasLightningState = { false })
        service.createWallet()
        service.setPin("1234")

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
        val created = SeedWalletService(store, hasLightningState = { false }).let { service ->
            val mnemonic = service.createWallet()
            service.setPin("9182")
            mnemonic
        }

        val afterRelaunch = SeedWalletService(store, hasLightningState = { false })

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
        SeedWalletService(store, hasLightningState = { false }).apply {
            createWallet()
            setPin("135790")
        }

        val verifier = store.values.getValue(SeedWalletService.KEY_PIN)

        assertFalse(String(verifier, Charsets.ISO_8859_1).contains("135790"))
        assertEquals(16 + 32, verifier.size)
    }

    /** Same PIN, different salt — two installs must not share a verifier. */
    @Test
    fun `verifiers are salted`() = runTest {
        val first = FakeStore()
        SeedWalletService(first, hasLightningState = { false }).apply { createWallet(); setPin("1111") }
        val second = FakeStore()
        SeedWalletService(second, hasLightningState = { false }).apply { createWallet(); setPin("1111") }

        assertNotEquals(
            first.values.getValue(SeedWalletService.KEY_PIN).toList(),
            second.values.getValue(SeedWalletService.KEY_PIN).toList(),
        )
    }

    @Test
    fun `PIN length follows the iOS four-to-eight rule`() = runTest {
        val service = SeedWalletService(FakeStore(), hasLightningState = { false })
        service.createWallet()

        assertFails<IllegalArgumentException> { service.setPin("123") }
        assertFails<IllegalArgumentException> { service.setPin("123456789") }
        assertFails<IllegalArgumentException> { service.setPin("12a4") }

        service.setPin("1234")
        assertEquals(WalletState.Locked, service.state.value)
    }

    @Test
    fun `a restore killed before its PIN is not locked out by an earlier wallet's failures`() = runTest {
        val store = FakeStore()
        store.values[SeedWalletService.KEY_PIN_ATTEMPTS] = "10".toByteArray()
        SeedWalletService(store, hasLightningState = { true }).restoreWallet(SOME_OTHER_PHRASE)

        val relaunched = SeedWalletService(store, hasLightningState = { true })

        assertEquals(WalletState.PinMissing, relaunched.state.value)
        assertEquals(0, relaunched.failedUnlockAttempts())
    }

    @Test
    fun `a PIN cannot be set before a wallet exists`() = runTest {
        val service = SeedWalletService(FakeStore(), hasLightningState = { false })

        assertFails<WalletStorageException> { service.setPin("1234") }
    }

    @Test
    fun `a finished wallet is not replaced by a new one`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store, hasLightningState = { false })
        service.createWallet()
        service.setPin("1234")

        assertFails<WalletStorageException> { service.createWallet() }

        assertTrue(service.unlock("1234"))
    }

    // ---------------------------------------------------------------------------
    // The lockout counter — BIT-97. `PinLockout` owns what the numbers mean; these
    // cover the half that has to survive the process dying.
    // ---------------------------------------------------------------------------

    @Test
    fun `wrong PINs count up and a correct one clears the count`() = runTest {
        val service = SeedWalletService(FakeStore(), hasLightningState = { false })
        service.createWallet()
        service.setPin("1234")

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
        SeedWalletService(store, hasLightningState = { false }).let { service ->
            service.createWallet()
            service.setPin("1234")
            repeat(9) { service.unlock("0000") }
        }

        assertEquals(9, SeedWalletService(store, hasLightningState = { false }).failedUnlockAttempts())
    }

    @Test
    fun `a fresh wallet does not inherit the previous one's failures`() = runTest {
        // A device wiped for ten wrong PINs and then set up again must not come back
        // already locked out.
        val store = FakeStore()
        val service = SeedWalletService(store, hasLightningState = { false })
        service.createWallet()
        service.setPin("1234")
        repeat(4) { service.unlock("0000") }
        val attempts = store.values.getValue(SeedWalletService.KEY_PIN_ATTEMPTS)
        service.removeWallet()
        store.values[SeedWalletService.KEY_PIN_ATTEMPTS] = attempts

        service.createWallet()
        service.setPin("5678")

        assertEquals(0, service.failedUnlockAttempts())
    }

    @Test
    fun `unlocking a device with no wallet does not accumulate a lockout`() = runTest {
        val service = SeedWalletService(FakeStore(), hasLightningState = { false })

        assertFalse(service.unlock("1234"))

        assertEquals(0, service.failedUnlockAttempts())
        assertEquals(WalletState.Uninitialized, service.state.value)
    }

    @Test
    fun `a PIN record of the wrong size counts as missing`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store, hasLightningState = { false })
        service.createWallet()
        service.setPin("1234")
        store.write(SeedWalletService.KEY_PIN, ByteArray(3))

        assertFalse(service.unlock("1234"))
        assertEquals(0, service.failedUnlockAttempts())
        assertEquals(WalletState.PinMissing, service.state.value)
    }

    @Test
    fun `a PIN that cannot be read is not a wrong PIN`() = runTest {
        val store = FakeStore()
        SeedWalletService(store, hasLightningState = { false }).apply { createWallet(); setPin("1234") }
        val service = SeedWalletService(store, hasLightningState = { false })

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
        val service = SeedWalletService(store, hasLightningState = { false })
        val mnemonic = service.createWallet()
        service.setPin("1234")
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
        val service = SeedWalletService(store, hasLightningState = { false })
        service.createWallet()
        service.setPin("1234")
        store.values[SeedWalletService.KEY_PIN_ATTEMPTS] = "not a number".toByteArray()

        assertEquals(0, service.failedUnlockAttempts())
    }

    // ---------------------------------------------------------------------------
    // The wipe.
    // ---------------------------------------------------------------------------

    @Test
    fun `removing the wallet erases the seed, the PIN and the counter`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store, hasLightningState = { false })
        service.createWallet()
        service.setPin("1234")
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
        SeedWalletService(store, hasLightningState = { false }).removeWalletAfterSetup()

        assertEquals(WalletState.Uninitialized, SeedWalletService(store, hasLightningState = { false }).state.value)
    }

    // ---------------------------------------------------------------------------
    // The non-destructive forgot-PIN path.
    // ---------------------------------------------------------------------------

    @Test
    fun `holdsSeed recognises this wallet's phrase and no other`() = runTest {
        val service = SeedWalletService(FakeStore(), hasLightningState = { false })
        val mnemonic = service.createWallet()
        service.setPin("1234")

        assertTrue(service.holdsSeed(mnemonic))
        assertFalse(service.holdsSeed(SOME_OTHER_PHRASE))
    }

    @Test
    fun `holdsSeed says no on a device with no wallet`() = runTest {
        assertFalse(SeedWalletService(FakeStore(), hasLightningState = { false }).holdsSeed(SOME_OTHER_PHRASE))
    }

    /**
     * The point of the whole path: the user gets back in and the wallet — and
     * anything in it — is still there.
     */
    @Test
    fun `resetting the PIN keeps the same seed and unlocks`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store, hasLightningState = { false })
        val mnemonic = service.createWallet()
        service.setPin("1234")
        val seedBefore = store.values.getValue(SeedWalletService.KEY_SEED).copyOf()

        service.resetPin(mnemonic, "5678")

        assertEquals(WalletState.Ready, service.state.value)
        assertArrayEquals(seedBefore, store.values.getValue(SeedWalletService.KEY_SEED))
        assertTrue(SeedWalletService(store, hasLightningState = { false }).unlock("5678"))
        assertFalse(SeedWalletService(store, hasLightningState = { false }).unlock("1234"))
    }

    @Test
    fun `resetting the PIN clears the failures that led to it`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store, hasLightningState = { false })
        val mnemonic = service.createWallet()
        service.setPin("1234")
        repeat(9) { service.unlock("0000") }

        service.resetPin(mnemonic, "5678")

        // Nine failures and a user who has just proved they own the wallet: leaving
        // the count would wipe them on their next typo.
        assertEquals(0, service.failedUnlockAttempts())
    }

    @Test
    fun `the wrong phrase cannot reset the PIN`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store, hasLightningState = { false })
        service.createWallet()
        service.setPin("1234")

        assertFails<WrongSeedException> { service.resetPin(SOME_OTHER_PHRASE, "5678") }

        assertEquals(WalletState.Locked, service.state.value)
        assertTrue(SeedWalletService(store, hasLightningState = { false }).unlock("1234"))
    }

    @Test
    fun `a PIN cannot be reset on a device with no wallet`() = runTest {
        val service = SeedWalletService(FakeStore(), hasLightningState = { false })

        assertFails<WrongSeedException> { service.resetPin(SOME_OTHER_PHRASE, "5678") }
    }

    @Test
    fun `a reset PIN still follows the four-to-eight rule`() = runTest {
        val service = SeedWalletService(FakeStore(), hasLightningState = { false })
        val mnemonic = service.createWallet()
        service.setPin("1234")

        assertFails<IllegalArgumentException> { service.resetPin(mnemonic, "123") }
        assertFails<IllegalArgumentException> { service.resetPin(mnemonic, "123456789") }
    }

    private suspend fun SeedWalletService.removeWalletAfterSetup() {
        createWallet()
        setPin("1234")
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
        val service = SeedWalletService(store, hasLightningState = { false })
        service.createWallet()
        service.setPin("1234")
        assertTrue(service.unlock("1234"))
        assertEquals(WalletState.Ready, service.state.value)

        service.lock()

        assertEquals(WalletState.Locked, service.state.value)
        assertTrue("the PIN still opens it", service.unlock("1234"))
    }

    @Test
    fun `lock does nothing to a wallet that is not ready`() = runTest {
        val store = FakeStore()
        val service = SeedWalletService(store, hasLightningState = { false })
        assertEquals(WalletState.Uninitialized, service.state.value)
        service.lock()
        assertEquals(WalletState.Uninitialized, service.state.value)

        service.createWallet()
        service.setPin("1234")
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
