package com.bittr.android.feature.signup

/**
 * The create-wallet arc's copy, ported verbatim from `ios/bittr/Language.swift`.
 *
 * **Kotlin constants rather than `strings.xml`, deliberately and temporarily.** iOS
 * keeps all 14 languages in one Swift dictionary keyed by the ids below; the port's
 * localisation story is a shared extraction into `shared/strings/` (today that
 * directory holds only a README). Putting English in `strings.xml` now would create
 * a second source of truth that the extraction would immediately have to reconcile.
 * The ids are kept as the property names so the eventual mapping is mechanical.
 *
 * Do not paraphrase these. They are the strings a bittr user has already read on
 * iOS, and the alert copy in particular was written to avoid revealing the correct
 * recovery words.
 *
 * **Public, though it names a feature module.** BIT-97's PIN gate lives in `:app` and
 * reuses these screens, so it needs the same PIN titles; the alternative was a second
 * copy of "Confirm your PIN" in a second module, which is how two strings that are
 * supposed to be one start to drift. When the `shared/strings/` extraction lands this
 * object goes away and the coupling with it — until then one copy in the wrong module
 * beats two copies in the right ones.
 */
object SignupStrings {

    // Signup1 — create or restore.
    const val WELCOME = "welcome"
    const val CREATE_YOUR_OWN_WALLET =
        "Create your own bittr wallet and buy bitcoin directly from your banking app."
    const val CREATE_WALLET = "Create wallet"
    const val RESTORE_WALLET = "Restore wallet"

    // Signup2 — the two things the user confirms before a seed exists.
    const val CHECK_AND_CONFIRM =
        "Check and confirm that you understand the following details."
    const val CHECK_AND_CONFIRM_1 =
        "With bitcoin, you are your own bank. No one else has access to your private keys."
    const val CHECK_AND_CONFIRM_2 =
        "If you lose access to this app and your backup, your bitcoin cannot be recovered."
    const val I_UNDERSTAND = "I understand"

    // Signup3 — the phrase.
    const val RECOVERY_PHRASE =
        "This is your 12-word recovery phrase. It's crucial that you store it safely " +
            "where no one can access it."
    const val RECOVERY_PHRASE_2 = "This is your only opportunity to see it and save it."

    // Signup4 — the check.
    const val CONFIRM_RECOVERY_PHRASE = "Enter these words to confirm your recovery phrase."
    const val ENTER_WORD = "Enter word"
    const val MISSING_WORDS = "Missing words"
    const val MISSING_WORDS_2 =
        "Please enter all 3 words to confirm your recovery phrase. This helps ensure you " +
            "have backed up your wallet correctly."
    const val INVALID_WORDS = "Invalid words"
    const val INVALID_WORDS_2 =
        "Some of the words you entered are not valid recovery phrase words. Please check " +
            "your backup and try again."
    const val INCORRECT_PHRASE = "Incorrect recovery phrase"
    const val INCORRECT_PHRASE_2 =
        "Some of the words you've entered are incorrect. Please double-check your recovery " +
            "phrase backup and try again.\n\nFor your security, we recommend taking a fresh " +
            "backup of your recovery phrase to ensure you have the correct words."

    // Restore — the twelve fields. Restore2 / Restore3 reuse the PIN copy below,
    // exactly as iOS does: one `PinViewController`, three embeddings.
    const val ENTER_RECOVERY_PHRASE = "Enter your 12-word recovery phrase."
    const val INCOMPLETE_PHRASE_2 =
        "Please enter all 12 words of your recovery phrase to restore your wallet."
    const val INVALID_PHRASE_2 =
        "The recovery phrase you entered is not valid. Please double-check your backup " +
            "and try again.\n\nFor your security, we recommend taking a fresh backup of " +
            "your recovery phrase to ensure you have the correct words."
    const val CANCEL = "Cancel"

    /**
     * The forgot-PIN screen's removal button — `removewalletfromdevice`, which reads "Remove
     * wallet"; the storyboard's "Remove wallet from device" is replaced at `setWords`.
     */
    const val REMOVE_WALLET = "Remove wallet"

    // Signup5 / Signup6 — the PIN.
    const val SET_A_PIN = "Set a PIN for secure access to your wallet"
    const val CONFIRM_YOUR_PIN = "Confirm your PIN"
    const val ENTER_YOUR_PIN = "Enter your PIN"
    const val INCORRECT_PIN = "Incorrect PIN"
    const val PIN_REQUIRED = "PIN Required"
    const val REPEAT_NUMBER = "Repeat the same number."
    const val PIN_SHOULD_BE_4_TO_8 = "PIN should be between 4 and 8 digits"

    // Signup7 — done.
    const val WALLET_IS_READY = "Your wallet is ready!"

    // Storage failure — the abort-loudly path.
    const val ERROR = "Error"
    const val OOPS = "Oops!"
    const val MNEMONIC_SAVE_FAIL =
        "Something went wrong securely saving your wallet. Please try again."
    const val WALLET_EXISTS =
        "There's already a wallet on this device. Please close and reopen the app to open it."
    const val PIN_SAVE_FAIL = "Something went wrong securely saving your PIN. Please try again."

    // `keychainunavailabletitle` / `keychainunavailable`.
    const val WALLET_UNREADABLE = "Couldn't access your wallet"
    const val WALLET_UNREADABLE_2 =
        "We couldn't securely read your wallet just now. This can happen right after unlocking your " +
            "device or when the phone is busy — your wallet and funds are safe.\n\nPlease tap Try again. " +
            "Do not delete the app from your phone."

    // Shared.
    const val NEXT = "Next"
    const val CONFIRM = "Confirm"
    const val BACK = "Back"
    const val OKAY = "Okay"
    const val TRY_AGAIN = "Try again"
    const val CONTINUE = "Continue"
    const val SKIP = "Skip"

    /** `firstbitcoin` — under "Your wallet is ready!" (Signup7). */
    const val FIRST_BITCOIN = "Get your first bitcoin, hassle-free, here with one of our partners."
}
