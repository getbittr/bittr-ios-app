package com.bittr.android.core.wallet.seed

import com.bittr.android.core.wallet.Mnemonic
import com.bittr.android.core.wallet.PinLockout
import com.bittr.android.core.wallet.SecureStore
import com.bittr.android.core.wallet.WalletExistsException
import com.bittr.android.core.wallet.WalletService
import com.bittr.android.core.wallet.WalletState
import com.bittr.android.core.wallet.WalletStorageException
import com.bittr.android.core.wallet.WrongSeedException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * A [WalletService] with a real seed and no funds.
 *
 * It generates a BIP-39 phrase from `SecureRandom`, hands it to [store] to persist,
 * and gates it behind a PIN. It does not open a node, sync a chain or hold a
 * balance — [start] and [stop] are no-ops until BIT-6 lands `:core:wallet-ldk`. That
 * split is the point of BIT-93: the seed is the part the user has to write down and
 * the part that has to survive a force-quit, and it is separable from the funds.
 *
 * ### Where the protection actually is
 *
 * The PIN does **not** encrypt the seed. [store] does, with a key the platform
 * holds — on Android a non-auth-bound Keystore AES/GCM key, which is the faithful
 * port of the mnemonic's iOS Keychain class `afterFirstUnlockThisDeviceOnly`
 * (BIT-8's decision, verified by BIT-18). The PIN is the app-level gate iOS also
 * runs, and what is stored for it is a PBKDF2 verifier, never the PIN.
 *
 * Deriving the storage key from a 4-digit PIN would be worse, not better: 10,000
 * candidates is not a key, and it would make the seed unrecoverable if the user
 * changed their PIN. Keeping the two separate is deliberate.
 *
 * ### Setup is atomic from the user's point of view
 *
 * [state] stays [WalletState.Uninitialized] until [setPin] succeeds. A creation or restore
 * abandoned before that is recognised at launch by its fingerprint ([KEY_PENDING_CREATION])
 * and goes back to signup. Any other seed without a PIN is kept, as [WalletState.PinMissing].
 *
 * @param derivation where the PBKDF2 verifier is computed. Never the caller's
 *   dispatcher: every caller is a view model on the main thread, and 120k rounds is a
 *   quarter of a second on good hardware and many seconds on a loaded device — long
 *   enough to trip Android's five-second input ANR on the PIN pad's Confirm tap.
 */
class SeedWalletService(
    private val store: SecureStore,
    private val random: SecureRandom = SecureRandom(),
    private val derivation: CoroutineDispatcher = Dispatchers.Default,
    private val hasLightningState: () -> Boolean,
) : WalletService {

    private val _state = MutableStateFlow(storedState())
    override val state: StateFlow<WalletState> = _state.asStateFlow()

    override suspend fun ensureNoWalletExists(restoring: Mnemonic?) {
        when (storedWallet()) {
            StoredWallet.None, StoredWallet.AwaitingPin -> Unit
            StoredWallet.Complete -> throw WalletExistsException()
            StoredWallet.PinMissing -> if (restoring == null || !holdsSeed(restoring)) throw WalletExistsException()
        }
    }

    override suspend fun createWallet(): Mnemonic {
        ensureNoWalletExists()
        val mnemonic = Bip39.generate(random)
        // Persist before returning. The screen may not show the user a phrase that
        // is not on the device — see WalletService.createWallet.
        storeSeedAwaitingPin(mnemonic)
        return mnemonic
    }

    override suspend fun restoreWallet(mnemonic: Mnemonic) {
        ensureNoWalletExists(mnemonic)
        // The same phrase again, with Lightning state: a failed rewrite could cost the seed.
        if (storedWallet() == StoredWallet.PinMissing) return
        storeSeedAwaitingPin(mnemonic)
    }

    private fun storeSeedAwaitingPin(mnemonic: Mnemonic) {
        val seed = mnemonic.phrase.toByteArray(Charsets.UTF_8)
        try {
            // A PIN left without its seed would lock this one.
            store.removeIfPresent(KEY_PIN)
            // A leftover count would have the next launch remove this wallet.
            store.removeIfPresent(KEY_PIN_ATTEMPTS)
            store.write(KEY_PENDING_CREATION, fingerprint(seed))
            store.write(KEY_SEED, seed)
        } catch (e: WalletStorageException) {
            // Both halves go, so the next launch finds no wallet.
            runCatching { store.removeIfPresent(KEY_PENDING_CREATION) }
            runCatching { store.removeIfPresent(KEY_SEED) }
            throw e
        }
        _state.value = WalletState.Uninitialized
    }

    override suspend fun discardUnfinishedRestore() {
        if (_state.value != WalletState.Uninitialized) return
        // Nothing is removed while the store can't be read.
        runCatching {
            if (storedWallet() == StoredWallet.AwaitingPin) {
                store.remove(KEY_SEED)
                store.remove(KEY_PENDING_CREATION)
            }
        }
    }

    override suspend fun setPin(pin: String) {
        require(isValidPin(pin)) { "PIN must be $MIN_PIN_LENGTH–$MAX_PIN_LENGTH digits" }
        if (!store.contains(KEY_SEED)) {
            throw WalletStorageException("Cannot set a PIN before a wallet exists")
        }
        storePin(pin)
        // A wallet that has just finished setup starts with a clean slate. Without
        // this, a device that had been wiped for ten wrong PINs and then set up again
        // would come back already locked out.
        resetFailedAttempts()
        _state.value = WalletState.Locked
    }

    override suspend fun unlock(pin: String): Boolean {
        val stored = store.read(KEY_PIN)
        if (stored == null || stored.size != SALT_BYTES + KEY_BYTES) {
            // No verifier to check against. Deliberately not counted as a failed
            // attempt: there is no PIN to get wrong, and counting would let a
            // fresh install accumulate a lockout it can never clear.
            _state.compareAndSet(WalletState.Locked, WalletState.PinMissing)
            return false
        }
        val salt = stored.copyOfRange(0, SALT_BYTES)
        val expected = stored.copyOfRange(SALT_BYTES, stored.size)
        // Constant-time: a timing signal on a 4-digit secret is worth removing even
        // though an attacker at this point already has the unlocked device.
        if (!MessageDigest.isEqual(expected, derive(pin, salt))) {
            recordFailedAttempt()
            return false
        }
        resetFailedAttempts()
        _state.value = WalletState.Ready
        return true
    }

    override suspend fun failedUnlockAttempts(): Int = failedAttemptsSnapshot()

    override suspend fun holdsSeed(mnemonic: Mnemonic): Boolean {
        val stored = store.read(KEY_SEED) ?: return false
        // Constant-time for the same reason unlock is, and because this comparison is
        // the only thing standing between a stranger holding the device and a PIN they
        // choose themselves.
        return MessageDigest.isEqual(stored, mnemonic.phrase.toByteArray(Charsets.UTF_8))
    }

    override suspend fun hasSeed(): Boolean = store.read(KEY_SEED) != null

    override suspend fun resetPin(mnemonic: Mnemonic, pin: String) {
        require(isValidPin(pin)) { "PIN must be $MIN_PIN_LENGTH–$MAX_PIN_LENGTH digits" }
        if (!holdsSeed(mnemonic)) {
            throw WrongSeedException("The recovery phrase offered is not this wallet's")
        }
        // The seed is untouched — that is the entire point of this path. Only the
        // verifier is replaced.
        storePin(pin)
        // The user proved ownership by a stronger means than the PIN, so the lockout
        // they were walking into is cleared. Leaving it would let someone who had just
        // recovered their wallet get wiped by their next typo.
        resetFailedAttempts()
        _state.value = WalletState.Ready
    }

    override fun lock() {
        if (_state.value == WalletState.Ready) _state.value = WalletState.Locked
    }

    override suspend fun removeWallet() {
        // Counter and verifier first, seed last: a failure part-way through has to
        // leave a wallet that its PIN or its recovery phrase still opens.
        // See WalletService.removeWallet.
        store.removeIfPresent(KEY_PIN_ATTEMPTS)
        store.removeIfPresent(KEY_PIN)
        store.removeIfPresent(KEY_PENDING_CREATION)
        store.removeIfPresent(KEY_SEED)
        _state.value = storedState()
    }

    private suspend fun storePin(pin: String) {
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        store.write(KEY_PIN, salt + derive(pin, salt))
        // A leftover fingerprint would let launch take this wallet for an abandoned creation.
        store.removeIfPresent(KEY_PENDING_CREATION)
    }

    private fun recordFailedAttempt() {
        val next = failedAttemptsSnapshot() + 1
        // Best effort, like iOS's `try?`: a counter that could not be written must not
        // turn a wrong PIN into a crash on the one screen the user has to get past.
        runCatching {
            store.write(KEY_PIN_ATTEMPTS, next.toString().toByteArray(Charsets.UTF_8))
        }
    }

    private fun resetFailedAttempts() {
        runCatching { store.removeIfPresent(KEY_PIN_ATTEMPTS) }
    }

    /**
     * The stored failure count, or 0 for anything that cannot be read as one.
     *
     * Fails open on a missing key, an unreadable blob and a negative number alike —
     * see `WalletService.failedUnlockAttempts` for why that direction is the safe one.
     */
    private fun failedAttemptsSnapshot(): Int =
        runCatching { store.read(KEY_PIN_ATTEMPTS) }.getOrNull()
            ?.toString(Charsets.UTF_8)
            ?.toIntOrNull()
            ?.coerceAtLeast(0)
            ?: 0

    /** No node yet — BIT-6. Present so the seam does not change shape when it lands. */
    override suspend fun start() = Unit

    override suspend fun stop() = Unit

    private fun storedState(): WalletState {
        if (!store.contains(KEY_SEED)) return WalletState.Uninitialized
        if (store.contains(KEY_PIN)) {
            runCatching { store.removeIfPresent(KEY_PENDING_CREATION) }
            return WalletState.Locked
        }
        return when {
            isPendingCreation() && !hasLightningState() -> WalletState.Uninitialized
            // A locked-out wallet is removed on launch, so there is no PIN to set.
            PinLockout.isLockedOut(failedAttemptsSnapshot()) -> WalletState.Locked
            else -> WalletState.PinMissing
        }
    }

    private enum class StoredWallet { None, Complete, AwaitingPin, PinMissing }

    // Throws when the store can't be read, unlike [storedState].
    private fun storedWallet(): StoredWallet {
        val seed = store.read(KEY_SEED) ?: return StoredWallet.None
        if (store.contains(KEY_PIN)) return StoredWallet.Complete
        val pending = store.read(KEY_PENDING_CREATION)
        val isPending = pending != null && MessageDigest.isEqual(pending, fingerprint(seed))
        return if (isPending && !hasLightningState()) StoredWallet.AwaitingPin else StoredWallet.PinMissing
    }

    // A failed read counts as no, so the seed is kept.
    private fun isPendingCreation(): Boolean = runCatching {
        val pending = store.read(KEY_PENDING_CREATION)
        val seed = store.read(KEY_SEED)
        pending != null && seed != null && MessageDigest.isEqual(pending, fingerprint(seed))
    }.getOrDefault(false)

    private fun fingerprint(seed: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(seed)

    /** The PBKDF2 verifier, computed on [derivation] — see the class's `@param`. */
    private suspend fun derive(pin: String, salt: ByteArray): ByteArray = withContext(derivation) {
        val spec = PBEKeySpec(pin.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_BYTES * 8)
        try {
            SecretKeyFactory.getInstance(PBKDF2_ALGORITHM).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun SecureStore.removeIfPresent(key: String) {
        if (contains(key)) remove(key)
    }

    companion object {
        const val KEY_SEED = "wallet.seed"
        const val KEY_PIN = "wallet.pin"

        // Holds a fingerprint of a new or restored seed until its PIN is stored.
        const val KEY_PENDING_CREATION = "wallet.pendingcreation"

        /**
         * The failed-unlock counter, in secure storage rather than in preferences.
         *
         * Same reasoning as iOS's move off `UserDefaults`
         * (`CacheManager.failedAttemptsAccount`): a counter in a plist is a counter an
         * attacker with the file system resets in seconds, buying another ten guesses
         * per pass. Keystore does not make that impossible — nothing on a device the
         * attacker holds does — but it turns a text edit into a restore-from-backup
         * cycle, which is the difference that matters against a 4-digit PIN.
         */
        const val KEY_PIN_ATTEMPTS = "wallet.pin.attempts"

        /** iOS `pinshouldbe4to8`, and `Signup5ViewController`'s `count > 3`. */
        const val MIN_PIN_LENGTH = 4
        const val MAX_PIN_LENGTH = 8

        private const val PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256"

        /**
         * Chosen for the device, not for the threat model on paper: the PIN space is
         * 10^4–10^8, so the verifier's only job is to make offline guessing cost
         * something if the blob ever leaks. 120k iterations is roughly a quarter of a
         * second on the slowest minSdk-26 hardware, which is invisible behind a PIN
         * pad and turns a full 4-digit sweep into minutes rather than milliseconds.
         */
        private const val PBKDF2_ITERATIONS = 120_000
        private const val SALT_BYTES = 16
        private const val KEY_BYTES = 32

        fun isValidPin(pin: String): Boolean =
            pin.length in MIN_PIN_LENGTH..MAX_PIN_LENGTH && pin.all { it.isDigit() }
    }
}
