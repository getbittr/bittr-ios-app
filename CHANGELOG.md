# Changelog

All notable changes to the bittr apps are documented in this file. Entries are about the iOS app unless they sit under an **Android** heading.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project aims to adhere to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

We started tracking the changelog at **0.1.184** (the TestFlight build current when this file was added); earlier releases are not itemized here. Changes land under `[Unreleased]` and are renamed to the version + date when a TestFlight build is cut.

## [Unreleased]

## [0.1.186] - 2026-12-03

### Security

- Debug/regtest builds no longer read **production** notification state. `GET /api/notifications` is authenticated by a lightning-pubkey signature, and the Settings screen was calling it on a hard-coded `https://getbittr.com` URL regardless of build configuration, so a test build read real customer payout state for whatever pubkey it held. It now goes through `EnvironmentConfig.bittrAPIBaseURL` like the rest of the client. (BIT-32)
- The in-app browser's LNURL bridge is now limited to pages on `getbittr.com`. It was previously installed on every page the browser opened — including a merchant's website reached from the Bitcoin map and the block explorer — which let a page bittr does not control hand the wallet an LNURL-auth request and have it signed with the user's identity for the attacker's domain. (BIT-34)
- LNURL links are now recognised by their scheme and by a strict bech32 parse, rather than by testing whether the URL contains the text `lnurl` or `tag=login` anywhere in it.
- **The app locks after 2 minutes in the background** and asks for the PIN again. This also covers the last wallet-creation page and the bittr signup pages, which return to the same page after the PIN. (#95, #133)
- **A privacy cover hides the app's contents** while it is in the background or the app switcher. (#95)
- **A wallet's recovery phrase is no longer deleted when its PIN is missing.** Launch treated a mnemonic without a PIN as no wallet and deleted the mnemonic and the swap refund keys, so a PIN that failed to save during signup or restore cost the user their seed on the next launch. A PIN must now be confirmed in the Keychain before signup or restore continues, and a wallet without a PIN opens the Forgot PIN flow to set a new one. (#129)
- Creating or restoring a wallet can no longer replace a mnemonic that is already stored. Only an unfinished creation (no PIN, no Lightning state) is replaced. (#133, #134)
- Third-party keyboards are no longer allowed in the app, so they can't read typed recovery words. (#133)
- The recovery phrase is hidden while the screen is recorded, mirrored or shared, both when it is shown at creation and when it is typed at restore. (#133, #134)
- A waiting `bitcoin:` or `lightning:` link can no longer open the Send screen before the PIN is entered. Pending work now waits until the user is signed in. (#134)
- A PIN that can't be read from the Keychain is no longer treated as missing or wrong. Before, the re-lock after backgrounding was skipped and the wallet stayed open, and on the PIN screen a failed read could count towards the 10-attempt wipe. (#132)
- Earlier signup pages are released once the user has moved on, so the phrase and the typed PIN don't stay in memory. (#133)
- Restore no longer starts the wallet and connects to the LSP before the user has set a PIN. (#134)

### Added

- A `Check hard-coded API URLs` build phase fails the build on a literal bittr API host outside `BittrAPIEnvironment.swift`. Seven such literals had accumulated independently, so this is enforced rather than reviewed. Runnable by hand: `sh ios/Scripts/check-hardcoded-api-urls.sh`.
- **The exclusive-initiative confirmation required by Terms & Conditions §2.5** is now collected in the app. It is asked once per registration, in the app's own alert on the IBAN + email screen, before the IBAN and email are sent to Bittr — the first moment Bittr provides a Service. The wording is taken from §2.5 and the getbittr.com interstitial (sources and the exact departures are recorded in `shared/docs/exclusive-initiative-copy.md`). The confirmation is timestamped (ISO-8601, UTC), stored against the IBAN entity, and sent to the backend as `exclusive_initiative_confirmed_at` at registration. Cancelling leaves the customer on the screen with nothing sent and nothing recorded, and going back to correct the email doesn't ask again. The website has had this since launch; the apps never did. (#106)
- **Value and Map cards on Home**, below the balance card. The Value card shows this week's price line and percentage change; the Map card opens the Bitcoin map. They replace the two icons in the balance card's corner. (#97)
- **A medium-size widget.** It shows the QR code of the user's Lightning Address, or the week's bitcoin price chart for a user without one. The app shares the Lightning Address with the widget through an App Group. (#98)
- A failed LNURL request now offers **Try again** next to Cancel. (#100)
- A red exclamation mark in the Home header when the wallet sync failed at start, as already shown for missing conversion rates. Tapping it explains that the information may be outdated and to pull down to try again. The sync status list has its own "Sync wallet" step. (#135)

### Changed

- An LNURL pay request that offers a single fixed amount now asks for confirmation before paying, matching the withdraw flow. Previously this was the one pay path that reached the payment step with no confirmation dialog.
- **Much faster launches: the stored on-chain wallet is loaded instead of rebuilt.** The BDK wallet used to be wiped and scanned in full at every launch. It is now kept, and a launch needs only a light sync. A full scan runs when the store is missing, corrupt or belongs to another seed or network, and on pull to refresh. (#99)
- Unlocking, finishing signup, forgetting the PIN and removing the wallet now move between PIN, Signup and Home in one smooth slide, and the signup pages slide with a soft bounce. (#94, #102)
- Addresses and invoices on the Receive screen and the send confirmation are shown monospaced in groups of four, so they can be checked group by group. On the confirmation an address is never shortened; an invoice is shortened to three lines. Copy, Share and VoiceOver still get the unspaced string. (#119, #121)
- Closing "Add amount" on Receive removes the amount and description from the QR and the invoice. (#119)
- Alerts fit long content: the message scrolls instead of running off the screen, and button titles wrap. (#106)
- The Send, Receive and Buy icons on Home are filled in. (#97)
- The balance card at the top of Home is a table view cell instead of a storyboard view. (#94)

### Fixed

- Six further BTC price call sites (Home, Value, the widget, and the historical EUR/CHF series) also had the production host hard-coded and now follow the build environment. No behaviour change — the price is the same in both environments — but they were the same latent bug.
- **The Receive QR always encodes the right data** (#120):
  - A Bitcoin QR without an amount read `bitcoin:<address>&lightning=…`; its parameters now always start with `?`.
  - The description is percent-encoded, so `#`, `&`, `=`, spaces and emoji can't cut off the invoice or add parameters.
  - The amount is written in ASCII digits. On phones set to Arabic, Persian or Devanagari numerals it read `amount=٠٫٠٠١`.
  - The description is limited to 100 bytes. A very long one made a QR that couldn't be drawn and crashed the app.
  - A missing address or invoice shows "Unavailable" with no QR and nothing to copy, instead of a QR of the word `Unavailable`.
  - The code is made again whenever its amount, description or currency changes, Copy and Share wait for the new code, and a slow invoice can't appear under the Address cards.
- A new wallet could show the previous wallet's Lightning Address on Receive and use its deposit code, because the old bittr details stayed in memory after the launch cleanup. The widget drops the old address too. (#130)
- After an interrupted wallet removal, a device without a wallet could still be offered to remove one. The removal check now runs only when a wallet is found, including when the Keychain was locked at launch. (#131)
- A wallet whose sync failed at start showed its stored balance and transactions as current, with no sign of the failure. (#135)
- A failed on-chain wallet start (Keychain, database or Electrum) was never retried, leaving on-chain sending unavailable until a relaunch. It is retried when the user comes back to the app. (#135)
- A Keychain read error during wallet creation showed an empty recovery phrase and then crashed. It now shows "Couldn't access your wallet" with Try again. In Forgot PIN, a read error no longer says the phrase is incorrect. (#133, #134)
- A double tap on Create Wallet or Restore could create two mnemonics. (#133)
- Recovery words typed with capitals are accepted at restore. (#134)
- A crash in Academy and in articles when the table header was laid out at the wrong time. (#100)
- The on-chain scan picks up again after the app returns from the background. (#95)
- After removing the wallet, the app goes straight to signup without briefly showing the PIN screen. (#102)

### Android

The Android app has not been released yet; these are the changes to it since the previous `develop`.

- The screens were brought in line with their iOS counterparts throughout, and dark mode now uses iOS's dark colours. (#104, #125)
- The spring animations run at iOS's speed. They were about 1.7 times slower. (#127)
- The stored on-chain wallet is loaded instead of rebuilt at every launch, as on iOS. (#109)
- The exclusive-initiative confirmation uses the app's own alert instead of a custom sheet, as on iOS. (#107)
- Privacy cover: on Android 13 and up the app's contents are kept out of Recents. (#128)
- The keyboard is asked not to learn recovery words. Gboard and Samsung Keyboard honour this. (#116)
- Removing the wallet checks again at the final confirmation that no channel has opened in the meantime, so a channel opened by a payout while the alerts were on screen isn't erased with the wallet. (#114)
- An incoming payment is acknowledged to bittr straight away instead of after tapping Okay, and a replaced alert can no longer block later incoming payments until a restart. (#117)
- The loading card comes down when the wallet locks, so it can't cover the PIN pad. Back no longer dismisses it and leaves the app looking frozen. (#110, #115)
- Home's value card and the Value screen use the currency chosen in Device settings instead of always euros, and share one price fetch. (#111)
- A warning in the Home header when the conversion rates could not be fetched. (#113)
- A failed LNURL request offers Try again. (#112)
- Receive and the send confirmation show addresses and invoices monospaced in groups of four, and the Receive QR got the same encoding fixes as iOS. Amounts typed with a grouping comma are read correctly; before, `1,000` euros asked for one euro. (#122, #123, #124)
- The confetti on a bittr payout falls over the whole transaction screen. (#126)
- The Buy screen's header uses the shared header test IDs, following the rename in the flows.

### Internal / tests

- `swift-secp256k1` is pinned to a revision, since the branch it tracked doesn't build under Swift 6.4. An Xcode Cloud manifest is tracked. (#101)
- Conversion-rate rate limits, LNURL decoding errors and regtest payout errors are no longer sent to Sentry. (#100)
- The API environment switch covers the two price requests added with the Value card and the widget chart.
- New Maestro flow `features/inactivity_lock.yaml`. `receive_onchain` and `send_lightning` are fixed for the Xcode 27 simulator; `clipboard_server.js` also copies on the Mac and reads the simulator clipboard back, so a failed copy fails at the clipboard step. (#95, #105)
- The signup flows confirm the exclusive-initiative alert, and `buy_signup_no_notifications` also covers cancelling it. (#106, #107)
- Android Maestro screenshots are kept in `shared/docs/screenshots/android/`. `remove_wallet` closes Settings only when it is still open. The BDK opener test that failed every Android run is fixed. (#108, #118, #138)

## [0.1.185] - 2026-09-08

### Added

- **Swap Live Activity in the Dynamic Island and on the Lock Screen** for onchain→lightning swaps: a boarding-pass-style status with a live elapsed timer and progress bar, updated in real time, that deep-links back into the app — including the incoming-payment (HTLC-resume) flow during the final leg so the wallet comes online to receive. (#89)
- Payout errors `PAYMENT_PROCESSING` and `PAYMENT_TOO_LARGE` are now handled explicitly and close-only (no retry). `PAYMENT_PROCESSING` prevents a double-payment when a payout is committed but its outcome is still ambiguous.
- BTCMap.org attribution on the Bitcoin map. (#87)

### Changed

- Production Electrum server switched to bittr's own (`ssl://esplora.getbittr.com:50002`) instead of Blockstream's public server.
- Entering the shown swap **maximum** now works: onchain→lightning drains the on-chain wallet (fee-aware), and lightning→onchain caps at outbound capacity minus the Boltz fee, claim fee, and a small routing headroom. (#89)
- The Home screen refreshes when a swap completes, merging the on-chain and lightning legs into a single row instead of leaving a stale outgoing payment behind. (#89)
- Friendlier, consumer-facing error messages throughout the Send flow, with guards against sending to the wrong network or paying your own invoice; unsupported BOLT12 offers are rejected up front. (#80)
- Remaining system alerts and action sheets replaced with the app's own alert style (LNURL withdraw amount, receive currency picker). (#90)
- Improvements to the app launch animation. (#85)
- The RegisterIban screen uses the standard header and supports dark mode. (#78)

### Fixed

- The swap flow no longer hangs when the Boltz fee API is unreachable, and the loading spinner is always cleared on failure. (#81, #88)
- The Bitcoin map re-downloads the full dataset when nothing is cached. (#86)
- Swept a class of `try!` crashes in the swap refund/claim, key-derivation and message-signing paths; alert rendering (`String.attributed()`) falls back to plain text instead of crashing when run off the main thread. (#89)
- Fixed an `NSInvalidArgumentException` when opening the swap status screen from a Dynamic Island / silent-push tap. (#89)
- On-chain payouts are broadcast off the main thread. (#73)

### Security

- Boltz swap responses are validated before any satoshis are sent — the invoice, the lockup address, and the reverse-swap claim leaf are checked against our own keys/preimage, so a tampered Boltz response can't misdirect funds. (#79, #89)
- Confined LightningDevKit usage to a single file, reducing the dependency's surface area. (#88)

### Internal / tests

- Refactors with no user-facing change: SendVC, ValueVC, the PIN keypad, balance-label rendering, and caching; console logging is centralized and kept out of release builds. (#69, #70, #71, #72, #80, #83, #84)
- Maestro end-to-end suite: `test_suite.sh` now runs the full `suite.yaml` in order (with a `--from` flag to resume after a failure); added reverse-swap lockup validation unit tests; fixed several flow/permission issues surfaced by running the full suite.
