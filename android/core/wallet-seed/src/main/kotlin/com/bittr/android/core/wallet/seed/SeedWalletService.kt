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
 * A new or restored seed is only stored together with its PIN, by [storeWallet]. A seed
 * found without a PIN is kept, as [WalletState.PinMissing].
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
) : WalletService {

    private val _state = MutableStateFlow(storedState())
    override val state: StateFlow<WalletState> = _state.asStateFlow()

    // Reads the seed rather than asking contains, so a store that can't be read throws.
    override suspend fun ensureNoWalletExists() {
        if (store.read(KEY_SEED) != null) throw WalletExistsException()
    }

    override suspend fun newMnemonic(): Mnemonic {
        ensureNoWalletExists()
        return Bip39.generate(random)
    }

    override suspend fun storeWallet(mnemonic: Mnemonic, pin: String) {
        require(isValidPin(pin)) { "PIN must be $MIN_PIN_LENGTH–$MAX_PIN_LENGTH digits" }
        ensureNoWalletExists()
        // Derived before the seed is written, so nothing suspends between the two writes.
        val verifier = pinVerifier(pin)
        // A leftover count would have the next launch remove this wallet.
        store.removeIfPresent(KEY_PIN_ATTEMPTS)
        try {
            store.write(KEY_SEED, mnemonic.phrase.toByteArray(Charsets.UTF_8))
            store.write(KEY_PIN, verifier)
        } catch (e: Throwable) {
            runCatching { store.removeIfPresent(KEY_SEED) }
            throw e
        }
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
        val derived = derive(pin, salt)
        // Counted before the answer is used, so a count that can't be saved never gives a free guess.
        countAttempt()
        // Constant-time: a timing signal on a 4-digit secret is worth removing even
        // though an attacker at this point already has the unlocked device.
        if (!MessageDigest.isEqual(expected, derived)) return false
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

    override suspend fun restoreUnreadableWallet(mnemonic: Mnemonic, pin: String) {
        require(isValidPin(pin)) { "PIN must be $MIN_PIN_LENGTH–$MAX_PIN_LENGTH digits" }
        // The seed can be read again, so only the PIN needs resetting.
        if (runCatching { store.read(KEY_SEED) }.isSuccess) return resetPin(mnemonic, pin)
        val verifier = pinVerifier(pin)
        val phrase = mnemonic.phrase.toByteArray(Charsets.UTF_8)
        try {
            store.write(KEY_SEED, phrase)
        } catch (e: WalletStorageException) {
            // A lost Keystore key can't seal anything new while values sealed with it are still stored.
            store.removeIfPresent(KEY_PIN_ATTEMPTS)
            store.removeIfPresent(KEY_PIN)
            runCatching { store.removeIfPresent(RETIRED_KEY_PENDING_CREATION) }
            store.removeIfPresent(KEY_SEED)
            store.write(KEY_SEED, phrase)
        }
        store.write(KEY_PIN, verifier)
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
        store.removeIfPresent(KEY_SEED)
        // Left by earlier builds.
        runCatching { store.removeIfPresent(RETIRED_KEY_PENDING_CREATION) }
        _state.value = storedState()
    }

    private suspend fun storePin(pin: String) {
        store.write(KEY_PIN, pinVerifier(pin))
    }

    private suspend fun pinVerifier(pin: String): ByteArray {
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        return salt + derive(pin, salt)
    }

    // Throws instead of saving over a count it couldn't read; a damaged one counts as 0, as on iOS.
    private fun countAttempt() {
        val read = try {
            store.read(KEY_PIN_ATTEMPTS)
        } catch (e: WalletStorageException) {
            if (!e.damaged) throw e
            null
        }
        val stored = read?.toString(Charsets.UTF_8)?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        store.write(KEY_PIN_ATTEMPTS, (stored + 1).toString().toByteArray(Charsets.UTF_8))
    }

    // Zeroed when it can't be removed, so the attempt a correct PIN counted never stays.
    private fun resetFailedAttempts() {
        runCatching { store.removeIfPresent(KEY_PIN_ATTEMPTS) }
            .onFailure { runCatching { store.write(KEY_PIN_ATTEMPTS, "0".toByteArray(Charsets.UTF_8)) } }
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

    private fun storedState(): WalletState = when {
        !store.contains(KEY_SEED) -> WalletState.Uninitialized
        store.contains(KEY_PIN) -> WalletState.Locked
        // A locked-out wallet is removed on launch, so there is no PIN to set.
        PinLockout.isLockedOut(failedAttemptsSnapshot()) -> WalletState.Locked
        else -> WalletState.PinMissing
    }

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
        const val RETIRED_KEY_PENDING_CREATION = "wallet.pendingcreation"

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
