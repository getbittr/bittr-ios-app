# Android port — decisions and open questions

Calls made while porting the iOS app to Android on `android-parity` without someone to ask.
Each entry says what was decided, why, and what would change it. **Review these together.**

Status key: **Decided** (done, reversible) · **Question** (needs your answer) · **Gap** (not ported yet, shown honestly in the app)

---

## Everyday wallet (Home, Receive, Send, Transaction, Move)

1. **Decided — `send_onchain.yaml` is a self-send on the Android emulator.**
   The flow's fixed address `bcrt1qz2d3feqzlr3ggslt3ugs768utz8kmweah95qgv` belongs to the e2e wallet that
   `restore_wallet.yaml` restores (iOS sends to it from a different wallet). The new transaction therefore
   reads "+ 0 sats" with only "Fees paid". The mapping is identical to iOS (`amountMsat`, `feePaidMsat`), so
   nothing was changed.

2. **Decided — the confirm page's fee quote can differ from the fee actually paid.**
   The quote uses BDK's transaction-size preview (as iOS does); ldk-node picks the coins when it broadcasts.
   Seen: quoted 624 sats at the fast tier, paid 422. Same design as iOS, left as is.

3. **Decided — Lightning routing-fee estimate uses LDK's default cap** (1 % of the amount + 50 sats).
   iOS reads the cap off LDK's route parameters for the invoice; ldk-node does not expose that call, so
   Android computes LDK's default formula directly.

4. **Decided — "Add a note" on the transaction screen** is ported (`transaction.addNoteButton`, `alert.addNote`),
   with the LNURL work.

5. **Decided — Home shows the balance in fiat under the balance** ("CHF 190", iOS `conversionLabel`),
   and refetches the price when the currency changes in Settings.

5a. **Decided — pull-to-refresh on Home** (iOS `ReloadWallet.swift`): once the wallet has synced, pulling Home's
    list down spins `home.headerSpinner`, marks the wallet as not synced (Send and Receive show their syncing
    guard), resyncs the node and the on-chain wallet and takes a fresh reading. **Ruben, 2026-09-17:** the balance
    and history stay on screen during the refresh instead of blanking as iOS's `resetWallet()` does. The pull
    triggers at 120 dp (iOS 200 pt) and first checks the connection. Home's header and history are one scrolling
    list so the pull works from the header too, as `remove_wallet.yaml`'s swipe needs.

5b. **Decided — a swap's transaction screen shows what was swapped** (iOS `setTransactionData`): a completed swap
    shows the amount that arrived, unsigned, with the type "Onchain to Lightning" / "Lightning to Onchain" and fees =
    sent − received + fee. A pending swap shows the swap file's amount; a refunded on-chain → Lightning swap shows
    0 sats; a Swap & Pay leg shows "- <amount paid>". Home's history row keeps the signed net amount, as on iOS.

5c. **Decided — the transaction screen opens when a payment or swap completes**, as iOS does: a received or sent
    Lightning payment (found by payment hash, retrying while the wallet catches up; Receive closes first) and a
    completed swap (once both legs are in history). Nothing opens while locked or during the 10-wrong-PIN removal
    (since section 62, what comes in while locked opens after the PIN).
    This also fixes Send falling back to a plain "success" alert after a Lightning payment (it looked the row up
    by payment id instead of payment hash).

5d. **Decided — bittr payouts and purchases open the celebration version of the transaction screen** (iOS
    `checkPaymentWithBittr` → `showConfetti`): a Lightning payment to a payout's invoice, or a new
    channel's funding transaction, is checked with bittr's `/transaction_info` (a payment counts as a payout only when
    it pays one of that payout's invoices, as on iOS); if bittr confirms it, the screen
    opens with the piggy header, "Good job", the reminder card and hearts, plus the purchase breakdown (surcharge,
    bittr fee, transfer fee, purchase value, rate, current value, profit). Also ported: the "Payment failed" alert
    (Send no longer shows a second one) and the internet check before pull-to-refresh. Differences from iOS:
    - A funding purchase's screen is built from bittr's record, since that transaction isn't in the wallet history.
    - After a failed Lightning payment Send keeps the form filled in (iOS clears it).
    - The hearts are a hand-made animation (iOS uses SPConfetti) and need a visual check.

5e. **Decided — Home shows the last known data on launch** (iOS `WalletCache` + `showCachedData()`): the last
    synced balance, fiat line, profit pill and history appear immediately while the header spinner runs, and the
    live sync replaces them. As on iOS the wallet still counts as not synced, so Send, Receive, the balance card
    and pull-to-refresh keep their guards; cached history rows can be opened. Saved per backend under `no_backup`
    and cleared when the wallet is removed. Differences: rates are saved per currency (iOS saves EUR and CHF
    only), and the profit summary is saved as numbers rather than recalculated from the cached history.

5f. **Decided — removing a wallet clears the old wallet's figures from memory too**, so a new or restored wallet
    never briefly shows them: the overview (and its refresh snapshot), profits, the saved bittr accounts and
    purchases, the waiting pushes, answered payouts and payout invoices, and the confirmations' opened ids. The
    sent-to-bittr ids and swap files are kept,
    as on iOS (`deleteClientInfo`).

## Scanner and alerts

6. **Decided — every Compose dialog exposes its test ids** (`Modifier.exposeTestTags()`), and
   `DialogTestTagGuardTest` fails any new dialog that doesn't. Without it no `alert.button.N` was tappable
   by Maestro on Android.

7. **Decided — the scanner's alerts are drawn in-window** (`BittrInlineAlert`), not as dialogs, because
   `send_onchain.yaml` asserts `scanner.scannerView` and `alert.button.0` together and a dialog window hides
   the screen behind it from Maestro. Other alerts stay dialogs.

8. **Decided — "no camera" means no camera device**, not just no camera feature flag. A device can declare
   camera features and list no camera (the CI emulator with `-camera-back none`); the scanner now shows the
   "Scanning not supported" alert there, like iOS.

## Device details

8a. **Decided — Public key, Bittr peer and Pending payout are ported** (they showed "syncing wallet" whatever
    the wallet's state). Public key shows the node id with [Copy, Close]. Bittr peer shows connected, or not
    connected with [Close, Connect]. Pending payout makes the signed `GET /notifications` call and hands a
    payout to the push handler. Lightning connections shows the channel count once the wallet has synced. Two
    notes:
    - iOS crashes on Pending payout when there's no node (it force-unwraps `nodeId()`); Android shows
      "syncing wallet" instead.
    - Like iOS, the pending-payout list stops reading at the first notification missing a field such as
      `sent_at`, so a half-filled notification hides the ones after it. Ported as-is so both platforms agree.
      **Answered 2026-09-15:** a bug — tracked in https://github.com/getbittr/bittr-ios-app/issues/96; Android changes
      with the iOS fix.

8b. **Decided — the pending-payout check skips payouts that are already finished.** bittr's `GET /notifications`
    kept listing a payout that `POST /payout/lightning` then answered "This payment has already been processed.",
    so the same payout was offered forever. Android now remembers payouts that paid out or got that answer
    (`processedPayouts` in the customer store) as well as payouts the app answered itself (69), offers only a `payout`
    notification bittr still marks `sent`, as iOS does, and of those the one attempted last; each listed
    notification's id and status is logged (`PushCoordinator` tag). Reported with the
    observed statuses on issue #96. iOS has the same problem; **Question:** should the backend
    drop processed notifications from the list, and keep `status` in sync (one processed payout stayed `sent`)?

## Wallet removal (Device details, Forgot PIN, 10 wrong PINs)

11. **Decided — one removal coordinator, ported from `ResetApp.swift`, for all three entry points.**
    The wallet is only erased when `WipeSafety.channelsFullyClosedAndSwept` is true: no open channel, no
    Lightning balance, nothing still sweeping. If the node isn't running or can't be read, nothing is erased
    and the user gets `removalfailed` (with "Try again" when locked out). Before this, the Android 10-wrong-PIN
    wipe erased the seed with no channel check at all, which could have lost channel funds.

12. **Decided (Ruben, 2026-09-15) — when the bittr node can't be reached for a cooperative close, the manual
    removal force-closes straight away, as iOS does** ("if the peer is not reachable something must be wrong").
    A close call that fails with the peer connected still asks via `closechannel6`/`closechannel7`, also as iOS.
    The 10-wrong-PIN lockout never force-closes.
    **Superseded by iOS PR #143 (2026-12-04):** an unreachable bittr node now asks via `closechannel6`/`closechannel7`
    too, as iOS does; see 63.

13. **Decided — the lockout shows `pinlock` first and works behind it (iOS order),** and never force-closes:
    locked out, an open channel is closed cooperatively and the only button is "Try again" until the funds
    have settled. A failed erase on the lockout path also offers "Try again" (iOS shows Okay and relies on a
    relaunch).

14. **Decided — Forgot PIN → "Remove wallet from device" always asks `removewallet1` first**, then starts the
    node in the background (without unlocking), syncs, and applies the same channel rules.

15. **Decided — the "removal in progress" flag is a marker file under `no_backup`,** so a phone restored from
    backup doesn't offer to remove a wallet it never started removing. The launch prompt (`removalinprogress`)
    matches iOS.

16. **Decided — removing a wallet keeps its LDK state on the device.** It is only ever reached once channels are
    closed and swept. Since `4a69d49e` the removal itself quarantines it rather than deleting it. iOS deletes its
    documents directory.

17. **Decided — the "lightning connection closed" Question card** (`question.yellowCard` after a close, which the
    channel branch of `remove_wallet.yaml` / `forgot_pin_remove_wallet.yaml` dismisses) opens from LDK's
    `ChannelClosed` event (LNURL port), and is not shown during the 10-wrong-PIN removal, as on iOS.

## Notifications (merged from `port/notifications`)

Full log: `android/docs/port-specs/notifications-decisions.md`. The two that need you:

18. **Decided — "Swap & Instant Receive" on the "channel full" payout alert opens a Lightning → on-chain swap of
    the suggested amount**, as iOS's `handleNotificationSwap`. The "Swapping isn't available…" copy is only left
    as a fallback for tests.

19. **Replaced by section 69 — payouts ask first, as on iOS.** Only a payout
    confirmed in a pending-payout alert skips the "You're receiving a payment, tap Okay" alert, and only for its
    first attempt. Arriving while locked no longer pays out silently (decided with Ruben on 2026-09-15,
    changed by iOS in the keep-pushes PR). A Lightning address request is answered without asking since 2026-12-21,
    as on iOS: locked, it asks to sign in and is answered after the unlock.

20. **Decided — pushes are tested on Android through a debug-only broadcast receiver.** Start
    `BITTR_PUSH_PLATFORM=android node shared/flows/scripts/push_server.js` and the flows run unchanged.

## Buy, bittr signup and profits (merged from `port/buy`)

Full log: `android/docs/port-specs/buy-decisions.md`. What needs you:

21. **Decided (Ruben, 2026-09-17) — the app explains notifications first, then Android asks**, as on iOS. The flow
    `buy_signup_no_notifications.yaml` gets an Android-only step that taps the system dialog's "Don't allow" after
    the in-app prompt, because Maestro's `notifications: deny` doesn't answer that dialog on Android.

22. **Decided — onboarding continues into the bittr signup** as on iOS: Continue on "Your wallet is ready" opens
    the Buy signup pages (IBAN, email, code, success, transfer); Skip still goes to the wallet. The navigation
    graph's start destination is now read once at launch, so unlocking during onboarding no longer resets it.

23. **Decided (Ruben, 2026-09-15) — no push token halts the signup**, and the user is asked whether they want
    on-chain-only payouts, as iOS does: with notifications allowed the code is sent once a token arrives (up to
    15 s); without one the signup stops on `tokenregistrationfail` [Try again, Continue], and Continue registers
    for on-chain payouts. A registration that carried a token is recorded, so the next launch doesn't re-send it.

24. **Decided — two iOS quirks not copied:**
    - A payout-mode change is applied even when the IBAN and other details didn't change. iOS only checks it
      inside the "details changed" branch, which contradicts its own comment.
    - A missing `lightning_address_username` doesn't count as a change, so "Update details" doesn't fire every
      time Buy opens.

25. **Decided — profits count the channel-funding purchase** (its txid goes to `/transaction_info`, as iOS's
    `getTxoID()`). Still not ported: the article cards on the signup pages, the connectivity check between pages,
    and the Sentry signup metric.

26. **Decided — the push handlers read the deposit code from the Buy customer store**
    (`BuyPushHooksModule`), so `htlc-interceptor/ready` and payouts work once a customer has signed up.

## Swaps (merged from `port/swaps`)

Full log: `android/docs/port-specs/swaps-decisions.md`. Crypto (Taproot lockup, MuSig2 claim/refund) is on
bitcoin-kmp, with every iOS check on Boltz's answers and the evil-Boltz cases as JVM tests.

27. **Decided — Android checks Boltz's partial signature and the final signature before broadcasting** a claim
    or refund. iOS broadcasts unchecked; this doesn't change the happy path.

28. **Decided — claims and refunds keep running after the swap screen closes** (process scope). iOS ties them
    to the view controller.

29. **Decided (Ruben, 2026-09-15) — test on an emulator with Google Play services.** The local AVD moves from the
    plain `default` image (no Play services, so no Firebase token) to `google_apis`, which can mint real FCM tokens
    like a phone. `google_apis` rather than `google_apis_playstore`: same Play services, but it keeps `adb root`
    and a writable system, which is why the `fcm-delivery.yml` CI job already uses it. The CI Maestro job still
    boots `aosp_atd` (lightest, fastest); flows that need a real token (swaps, the signup's token step) need a
    `google_apis` leg there too.

30. **Decided (Ruben, 2026-09-15) — swap pushes behave as on iOS:** while a swap screen is open, an alert about
    another swap and nothing else (section 67, iOS #148);
    locked → "Your swap status has been updated / please sign in" and the push is kept; syncing → loading card;
    synced → open the latest swap's status, only while the app is on screen. A push never claims or refunds.

31. **Decided — swap history is ported** (`performSwapMatching`): a swap's two legs are one row, a lone leg is a
    pending swap row (`history.swapComplete<N>` / `history.swapPending<N>`), and the transaction screen shows the
    swap id and status with `transaction.swapStatusButton` / `transaction.copyBottomIdButton`. Received Lightning
    payments show their invoice description, and "Swap & Instant Receive" on a channel-full payout opens a
    Lightning → on-chain swap of the suggested amount. **Gaps left:** a Swap & Pay leg doesn't show iOS's second
    id or the amount from the swap file, a pending swap's amount isn't read from the swap file, payout
    notification ids aren't stored as descriptions, no Live Activity equivalent, and the `-evilBoltz` harness
    isn't ported (JVM tests cover it).

## LNURL, Lightning address, channel chart, sync overlay, notes (merged from `port/lnurl`)

Full log: `android/docs/port-specs/lnurl-decisions.md`.

32. **Superseded by iOS PR #137 — an LNURL-pay invoice must be for the exact amount and the service's metadata.**
    Both apps now refuse any other invoice, with iOS's copy. Section 60 has the differences left.

33. **Decided — LNURL service URLs, callbacks and the Lightning-address push endpoint must be public https.**
    Since PR #137, iOS's LNURL services need https too, but may be private hosts. `notification_lnurl.yaml` still
    ends on `alert.paymentRequestFailed`.

34. **Decided — LNURL-auth uses iOS's own key derivation** (HMAC of the mnemonic, not LUD-05), so an account on a
    site carries over from iOS. Not tested against a live site.

35. **Gap — still missing here:**
    - An Android clipboard bridge for the invoice-paste steps in `send_lightning.yaml` / `receive_invoice.yaml`.
    - iOS's injected script that finds Lightning links on a web page: it needs a JavaScript bridge, which the
      app's WebView guard tests forbid. Tapping a link works.

35a. **Decided — LNURL links in the in-app browser** (`lightning:`, `lnurl:`, bare `lnurl1…`, https with
    `tag=login`) are handed to Send, only from the main frame of a `getbittr.com` page, as iOS does. From a web
    page only LNURL-auth is allowed, not pay or withdraw. The link travels in memory only, never in a route.
    Two differences from iOS: only exactly `getbittr.com` counts (iOS also accepts subdomains), and the login
    prompt appears on Send rather than over the page.

35b. **Decided — Send's "why a limit" card shows the channel chart** and balance/reserve/limit text when a
    channel is active. Without a channel the header reads "why can't I *receive* instant payments?", as on iOS
    (Ruben, 2026-09-17: keep it).

36. **Decided — the channel-closed card** (`question.yellowCard`, "closed lightning connection") now opens from
    LDK's `ChannelClosed` event, as `remove_wallet.yaml` expects, and like iOS it stays hidden during the
    10-wrong-PIN wipe.

## Test environment

9. **Decided — local emulator runs with `-memory 4096 -cores 6 -camera-back none`.** With the AVD's 4 cores /
   2 GB, cold starts took 8–36 s and the flows' 15 s launch wait failed; with 6 cores / 4 GB, 0.4–0.5 s.
   CI already uses `-camera-back none`.

10b. **Gap — none of tonight's new screens have passed a Maestro flow on the emulator yet.** Everything merged
    tonight passes its JVM unit tests (app, send, home, settings, buy, swaps, LNURL, network, wallet-ldk), but
    three emulator runs (23:30, 01:05 and a health-gated rerun until 03:45) failed on the emulator, not the app:
    - The emulator's Android system repeatedly hung and restarted, even right after fresh cold boots. Its watchdog
      logged `StorageManagerService`, `ActivityManagerService` and `PowerManagerService` blocked for 60–151 s,
      from 22:38 on (before the merges). Once system_server crashed writing a battery-stats system property. After
      each hang the apps died with `DeadSystemException`, and twice the package service broke.
    - The app itself was not stuck: its only ANR (02:30) shows the main thread idle, waiting for a focus event
      from the system. In the one run that got past unlocking, Home was on screen with the new fiat line, profit pill
      and Buy button, but Maestro's driver could not read it (`DEADLINE_EXCEEDED`).
    - The Mac had 18 of 19 GB swap in use and was busy (Spotlight, Wi-Fi daemon, browser). Disk had 199 GB free.
    **Next step:** run the flows on a quiet Mac (reboot first) or the CI emulator, starting with `settings`,
    `pin_warning`, `forgot_pin`, `notification_information`, `buy_signup`, `payment_mode`, then the destructive
    `forgot_pin_remove_wallet`, `remove_wallet`, `wrong_pin`. The helper scripts are described in the summary.

10a. **Decided — `notification_information.yaml` not run to a result yet.** It needs pushes delivered to the
    app, which the iOS runs inject through the simulator; on Android that path belongs to the notifications
    port. The overnight batch stuck in its timeouts was stopped so the emulator could be reused.

## Branches

10. **Decided — kept on GitHub:** `k1-run/*` and `regtest-run/bit-147-first` (they are how the K1/K7/K8 CI runs
    are requested, and `k1-result.py` looks runs up by branch name), the four unmerged `snapshot/*` branches,
    Tom's `fix/home-header-refactor` (open PR #94), and `ios-parity`. Deleted: 49 merged `feature/bit-*` and
    `merge/bit-63-tokens-into-android`. **Answered 2026-09-15:** the `k1-run/*`, `regtest-run/*` and `snapshot/*`
    branches were deleted from GitHub too (11 branches).

## Porting status (2026-09-15)

Every iOS feature area is ported: everyday wallet, Receive/Send, Lightning address and LNURL, swaps, Buy and the
bittr signup, profits, notifications, wallet removal and the PIN flows, Device details, pull-to-refresh, and the
transaction confirmations. All of it passes JVM unit tests. What remains:

- **Verification:** only `restore_wallet`, `receive`, `receive_onchain`, `send_onchain`, `send_onchain_all`,
  `bitcoin_value` and `academy` have passed Maestro on the emulator (2026-09-14). Everything since has been
  tried by hand on Ruben's phone only (item 10b). Next: run the suite on `bittr-gapi` or CI.
- **Open questions:** 8b (backend: processed payouts in `/notifications`, issue #96).
- **Known gaps (2026-09-17):** fixed — signup article cards (Buy signup pages; the create-wallet pages' cards
  aren't ported yet), the connection check between signup pages, Swap & Pay's second id, a clipboard helper for
  the paste steps in flows (`BITTR_CLIPBOARD_PLATFORM=android node shared/flows/scripts/clipboard_server.js`),
  and Lightning links on `getbittr.com` pages (checked once a second with `evaluateJavascript`, no JS bridge;
  iOS observes the DOM). Not done: the Sentry signup metric (Android has no Sentry SDK — adding one is a
  separate decision), the `-evilBoltz` harness (JVM tests cover it), and no Live Activity (not needed).
## 37. Resolved — a second wallet on the same install cannot start its node

**Found 2026-09-18, running the suite.** Create a wallet, remove it, create another one on the same
install, and the node refuses to come up:

```
BittrNode: Node start failed
org.lightningdevkit.ldknode.BuildException$WalletSetupFailed: Failed to setup onchain wallet.
```

Nothing then works that needs the node — `forgot_pin_remove_wallet.yaml` fails because the removal
cannot read the channel it has to close ("Something went wrong removing your wallet"), and a signup
in that state cannot sign `POST /customer` either. Wiping the app's data makes the same flow pass, which
is why it only shows up mid-suite, after `wrong_pin_with_channel` has removed a wallet.

**Why.** `WalletService.removeWallet` erases the seed and deliberately leaves ldk-node's state directory
where it is (`NodeBackedWalletService`'s comment: force-close sweep material is not ours to delete). The
piece that was supposed to deal with the leftovers on the way in — `SeedImportGuard`, which quarantines
state whose discriminator does not match the new seed, and `SeedImporter` around it — **is not wired into
the app**: nothing outside its own tests calls `prepareForImport`. So the next wallet builds a node over
the previous wallet's on-chain store.

**The decision to take, Ruben:** what should happen to the old node state when a new wallet appears on a
device that already had one — quarantine it (what the guard was written for, keeping the old channel's
sweep material), or delete it? And should removal itself quarantine on the way out, rather than leaving it
for the next seed? Both touch material that a force-close needs, so this is not a call to make in passing.

**Decided 2026-09-18 (Ruben): quarantine, don't delete.** `NodeBackedWalletService.createWallet` and
`restoreWallet` now take the node down, write the seed, and run `SeedImportGuard.prepareStateFor` on the new
phrase: state that is this seed's is kept, anything else (a mismatched or missing discriminator) is moved to
`no_backup/wallet/foreign_ldk_state/<n>-<random>/`, and the new seed's discriminator is recorded. Nothing is
deleted, and removal itself still leaves the state where it is. The guard ran after the seed write, because
a seed with no PIN was not a wallet. A quarantine is logged (`WalletModule` tag) and not
yet shown to the user; iOS's `didQuarantineForeignState` isn't read by any screen either.

**Changed 2026-12-03, with iOS PR #129's counterpart.** A seed without a PIN is now kept
(`WalletState.PinMissing`), so old state has to be out of the way before the seed is written. `restoreWallet`
runs the guard first. `createWallet` quarantines any Lightning state first, since a new seed never owns it, and
runs the guard afterwards to record the discriminator. Since `4a69d49e`, removal quarantines the state too.

**Changed 2026-12-09, with the iOS change that keeps a new mnemonic in memory until its PIN is set.** No seed is
written before its PIN, so `createWallet` and `restoreWallet` are replaced by `storeWallet`, which stores both
together. `NodeBackedWalletService.storeWallet` takes the node down, runs the guard on the phrase, and then writes
the seed: state that is this seed's is kept, anything else is quarantined, for a new phrase as for a restored one.

## 38. Design review, pass 1 — where the build departs from the review

**2026-09-18.** Claude Design compared the Android build with its Android proposal (`Bittr Android
Onboarding.html`), screen by screen, from Maestro screenshots. Nearly all of it went in as written
(`70251eac` shared components, `5ec98a52` screens). These are the places it did not, and why:

- **The canvas stays `#FFC502`**, not the review's `#FFC107`. The mock's value is Material amber in a
  tweak panel; `#FFC502` is the iOS brand colour, signed off as DEV-01.
- **Gold labels and word numerals use `rowLabel` (`#8A6A00`)**, not `#EFA900`. On a white row `#EFA900`
  is about 2 : 1; `rowLabel` is the darkened gold signed off for exactly this (DEV-40, 5.07 : 1).
- **The disabled button's label is ink @ 50 %**, not Material's 38 %. 38 % is 2.26 : 1 on the disabled
  fill, under the 3 : 1 floor `TokenContrastTest` holds a disabled label to; 50 % is 3.05 : 1. The fill is
  the review's ink @ 12 %.
- **S7 (fields "drawn fully rounded") was not reproduced.** The recovery-phrase rows, send fields and Buy
  fields already use the 16 dp field shape; the ones on 8 or 12 dp were moved to 16 dp as they were
  touched. The grey word numerals the same finding mentions are gold now.
- **The article card's title is `onTonalFill` (ink)** rather than `#2A2118`, so it also reads in dark mode,
  where the card is blue.
- **Settings in the bottom bar is a labelled tab** (S9), which changes Home's bottom bar from the mock's
  unlabelled gear square.

Pass 2 of the review (academy, map, value, settings, swap, send on-chain, receive on-chain, payment mode,
removal and PIN flows) has not happened yet.

## 39. Design review, pass 2 — where the build departs from the review

**2026-09-18.** Pass 2 went in as `7d8b08c4` (shared components and screens) and the Academy and
Bitcoin-value branches merged after it. Not taken, or taken differently:

- **S3 was already as specified.** The disabled pill is ink @ 12 % over `#FFC502` under an ink @ 50 %
  label; the review measured `#C9A21A` off a JPEG. No change.
- **S14 ("previous screen left painted") is the navigation crossfade caught mid-way by the screenshot**,
  not a screen left behind: every destination paints its own canvas.
- **The payout confetti falls over the whole screen**, header included, as iOS's `SPConfetti` draws
  over the window: iOS parity overrides this finding (2026-10-23, `fix/android-confetti-on-top`). It
  first fell behind the rows (`5ec98a52`). The Reminder card is below the fold of a scrolling screen,
  not clipped.
- **The switch's off state stays see-through with a 70 % ink border and thumb.** The review asked for a
  cream track with a white thumb and a 20 % ink outline, which is well under the 3 : 1 edge WCAG 1.4.11
  needs; `CanvasComponentColorsTest` (BIT-95) holds the current tokens for that reason.
- **A copied value is one line with a middle ellipsis**, not two: Compose middle-ellipsizes single
  lines only. Start and end of the hash stay visible; TalkBack and the flows read all of it.
- **"How to recover my wallet?" sits under the Restore card** on the forgot-PIN restore screen, where the
  restore arc already has it, rather than between Cancel and "Remove wallet from device".
- **"Academy (beta)" is unchanged** — a product-copy question for Ruben (drop "(beta)", or show it as a
  chip beside the title).
- **Bitcoin value keeps the shared type scale** (title 26/32, price 36) rather than one-off 28/34 and
  34 sp; if headings should be 28 sp, that belongs in `BittrTypography`, for every screen.
- **Chart axis labels are 13 sp at 70 % ink**, not 12 sp at 55 %: 55 % on white is 4.3 : 1, under AA.
- **The chart line is ink, and the selected range segment is cream with a check**: the card is white,
  so the review's white line and white selected segment would not show on it.
- **Semibold (600) renders bold** throughout: the app bundles Gilroy Regular and Bold only.
- **Not done yet:** numbering the three removal dialogs ("Step 2 of 3") is a copy change for iOS and
  Android together; the receive on-chain address wrap (`send_swap_suggestion_onchain/01b`).

## 40. The map's tiles come from OpenFreeMap, not bittr's own host

**2026-09-18, Ruben.** The self-hosted tile plan (map-sdk-decision.md, 2026-09-11; `tiles.getbittr.com`,
BIT-139) never got its hosting, so the Android map drew only a blank background. Asked what Google Maps
would imply instead, Ruben chose the middle option: **keep MapLibre and point it at a hosted tile
service**, OpenFreeMap's Liberty style.

- **Why not Google's map SDK:** on top of viewport and IP, it sends Google a pseudonymous install id and
  pan/zoom interaction data (all declarable in the Play data-safety form), needs Play services, and
  would have been a rewrite of the map screen.
- **Why OpenFreeMap:** no API key, no account, no cookies; commercial use allowed; its privacy policy
  keeps no IP addresses by default (30 days at most, for incidents). **Costs:** no SLA, it can stop
  without notice; it may be behind Cloudflare, which would then see the IP too.
- **What still leaves the device:** the viewport and the client IP, to OpenFreeMap, on every pan — as
  with any tile host. The shipped copy already says this without naming anyone, so no copy change.
- **In the code:** `MapBasemap.STYLE_URI`, the credit `MapCopy.BASEMAP_ATTRIBUTION` rendered under the
  BTCMap line, and `TileHostGuardTest.APPROVED_VENDOR_HOSTS` naming `tiles.getbittr.com`'s stand-in by
  exact hostname. Going back to self-hosted tiles is that constant again.

## 41. Design review, pass 3 — where the build departs from the review

**2026-09-18.** Pass 3 went in as `6f6729cf` (shared pieces, Settings, Send, Receive), the Scanner,
Bitcoin-value/Academy and Map branches merged after it, and `c3fce62f`. Not taken, or taken differently:

- **S24's blank Support page was not reproducible.** It renders in about a second on the emulator; the
  screenshot was taken the instant it opened. The explorer's DOM-storage fix (pass 2) covers the real cause.
- **The value chart's line stays ink** (asked a third time for white): the card is white.
- **S26 (one locale-driven number formatter) is not done.** The chart price now groups with a space like
  the rest of the app; a locale-driven formatter touches every amount the flows assert, and is its own job.
- **The map's credit line stays on screen**, one small centred line under "Powered by BTCMap.org", rather
  than only in MapLibre's ⓘ sheet: `BasemapAttributionGuardTest` requires a visible credit for the
  OpenMapTiles licence, which a tap-to-see sheet does not meet.
- **Academy tile titles reserve two lines but allow three**: the longest titles need three at tile width,
  and capping at two would cut them.
- **The Question sheet's track is ink @ 25 %** as specified; on the white card that reads grey.
- **The scanner's camera card stays black** in both themes (no theme token stays dark in both), and its
  helper line "Point your camera at a QR code." is new copy iOS does not have — not yet approved.
- **Decisions for Ruben:** keep the in-app "Copied" alert, or rely on Android 13+'s own clipboard chip
  (the flows assert the alert today); "Academy (beta)"; numbering the removal dialogs.

## 42. CI: two stale workflows removed, and why the main one was red

**2026-09-19.** `android-maestro.yml` had been red on every push since 2026-09-15 13:14, always in the
**build** job, so the Maestro, S-36 and wallet emulator jobs never ran. Two causes, one behind the other:

1. **The copy-lock check** (`shared/strings/check_flow_copy.py`) found a flow matching on text nobody had
   classified — `"Don.t allow"`, Android 13+'s notification-permission deny button, added to
   `buy_signup_no_notifications.yaml` on 2026-09-17. Classified as `system` in `copy-lock.json`.
2. **Behind it, the website module's instrumented tests no longer compiled**: `HardenedWebView.create`
   gained a required `onLnurl` with the Lightning-links port (2026-09-17). The three third-party isolation
   tests now pass a handler that fails the test if a third-party page ever delivers a Lightning link.

Removed, as stale:

- **`k1-keystore-lockscreen.yml`** — the one-off BIT-18 Keystore/lock-screen measurement. 0 of 9 runs green,
  last 2026-09-12, triggered only from `k1-run/*` branches that no longer exist. `docs/k1-keystore-lockscreen.md`
  keeps the findings.
- **`wallet-regtest-nightly.yml`** — the K7/K8 regtest node suite. 0 of 4 runs green (the private
  electrs/LND network never came up healthy on a hosted runner), and its nightly schedule could never
  fire: GitHub runs scheduled workflows from the default branch only, and `master` has no workflows.
  `android/regtest/`, `docs/wallet-node-device-tests.md` and the `androidTestRegtest` sources stay, and
  `android-maestro.yml` still compiles those sources.
- With them, the five build-job steps that only self-tested their harness scripts (K1, the regtest
  environment deriver and results gate, K7's host phase, K8's soak harness). The scripts stay in
  `android/scripts/` as the record; nothing in CI runs them now.

Kept: `android-maestro.yml`, `fcm-delivery.yml` (9 of 9 green), `workflow-lint.yml` (21 of 21 green).
Local checks before pushing: actionlint 1.7.12 with shellcheck, the duplicate-key check, the copy-lock
check and its 13 self-tests, every other script step of the build job, `./gradlew test`, and the three
instrumented-test compiles.

## 43. The launch animation, and why the splash mark is tiny

**2026-09-22.** `LogoAnimation.swift` is three stages — the coin slides into the slot, the logo widens to
unveil the word, the logo rises into the app bar — and `LaunchAnimation.kt` keeps iOS's 0.3 / 0.6 / 0.3 / 0.7 s
timings and its 0.65 spring damping. Three things were measured off a recording of the iOS app rather than
read out of the storyboard, because the storyboard's constants are relative to views this port does not have:

- **The lockup is 29.6 dp of mark height**, not the 49 dp of the first attempt. iOS's lockup is 26 % of the
  screen's width; 49 dp put it at 38 %, which is what "it looks terrible" was mostly about (Ruben, 2026-09-22).
- **The coin is clipped to the disc the ring traces, not to its own box.** The coin is the same size as that
  disc, so any travel takes it across the box's corners: clipped square it ended as a white block beside the
  word. Clipped to the circle it is only ever seen *through* the ring, it crosses from upper right to lower
  left, and it is gone by the end of stage 1 — `COIN_HIDDEN` in `Logo.kt` is the travel at which it has left
  the disc entirely. iOS gets the same result by hiding five coin views and fading in `finalLogo`.
- **What widens in stage 2 is the whole tail of the lockup, gap included.** The word does not begin
  where the mark ends — `WORDMARK_LEFT` is 219.1 against the mark's 170 — so revealing `BittrWordmark`
  alone settled on `◯bittr`, jammed together, and then snapped wider when the app bar's `BittrLogo` took
  over. `LOGO_TAIL_RATIO` is that whole tail, so the animation's last frame is the app bar's logo to the unit.
- **The splash drawable is scaled to that same 29.6 dp.** At the drawable's own size the platform drew the mark
  five times larger than the animation's first frame, so the mark snapped down the instant Compose drew. The
  splash is the animation's first frame; both ends of the coin's slide are the plain mark, so the hand-off is
  now invisible. `values-night/colors.xml` and `drawable-night/ic_splash_mark.xml` do the same for dark mode,
  which until now flashed brand yellow before dropping to the blue canvas.

**`core.launchComplete` moves with this**: the root is tagged when stage 3 ends, as iOS sets the identifier at
the end of `logoSlidesToTop`, so no flow taps into a cover that still swallows taps. That adds about 2.5 s to
every Maestro launch, and `AppLaunchTest` now waits for the tag on the virtual clock rather than asserting it
on the first frame.

**Not ported**: iOS's second and third coins (`secondCoin`, `coin3`, `blackCoin`). One coin is what the
recording shows at this size; the others are indistinguishable from it in 600 ms at 29.6 dp.

## 44. The launcher icon needs rasters, not just the adaptive one

**2026-09-22.** The adaptive icon shipped in decision 43's commit was correct — App info on the phone drew
the mark properly — but the OnePlus launcher (ColorOS, `com.android.launcher`) showed a black disc on yellow
in both the home screen and the app drawer, before and after a launcher restart (Ruben, 2026-09-22).

The cause was not an icon cache. `mipmap-anydpi-v26/ic_launcher.xml` was the *only* launcher resource in the
APK: no `mipmap-*dpi` raster and no `android:roundIcon`. A launcher that resolves the icon through
`getDrawableForDensity`, or that asks for the round icon first, then has nothing to resolve and falls back to
a system default. Every Android Studio template ships both halves for exactly this reason, and the raster is
also what a device below API 26 would use.

Added: `ic_launcher.png` and `ic_launcher_round.png` at all five densities (48/72/96/144/192 px), rendered
from the same two paths `BittrLogo` draws — the mark at 72 % of the icon on the brand yellow, square for
`ic_launcher` and circular for the round one — plus `mipmap-anydpi-v26/ic_launcher_round.xml` so API 26+
still gets the adaptive icon whichever attribute a launcher reads, and `android:roundIcon` in the manifest.
The launcher drew the mark immediately after the reinstall, with no reboot and no cache clearing.

## 45. What the launch animation's last second had wrong, measured on a recording

**2026-09-22.** The phone has no `screenrecord` (ColorOS does not ship the binary) and the emulator was
wedged, so stage 3 had only ever been checked on ~1 fps stills. With `scrcpy` recording the phone properly,
three faults showed up in the hand-off into the app bar, each hidden by the one before it:

1. **The springs were far too quick.** Compose springs take their duration from stiffness, and the stock
   constants settle in 0.31 s (`StiffnessMediumLow`) and 0.2 s (`StiffnessLow`) against iOS's 0.6 s and 0.7 s.
   The widen now uses stiffness 105, which lands on iOS's 0.6 s with the bounce still in it.
2. **The landing was 22 dp below the app bar's own logo.** Reading `WindowInsets.statusBars` and subtracting
   it by hand did not reproduce what `BittrCanvas` does. The cover now puts its logo inside the *same*
   `statusBarsPadding().navigationBarsPadding()` box the canvas lays the bar out in, so the landing is
   measured in the bar's own coordinates and there is no inset arithmetic left to get wrong.
3. **The rise is a 0.7 s tween, not a spring** — see `RISE_MS`. Sprung at iOS's 0.65 damping it overshot the
   bar by ~25 dp and hung above the real logo for half a second; critically damped it was still 34 dp short
   when `core.launchComplete` fired at 700 ms and vanished in mid-air. A fixed 0.7 s ease lands on the frame
   the cover is removed.

The logo also no longer fades out as it rises. It is a *second* copy of the app bar's logo, so fading it
crossed two lockups over each other; landing it exactly on the real one and taking it away with the cover
has no seam to show.

## 46. The launcher icon is the iOS app icon's own pixels

**2026-09-28.** Decision 44's icon was redrawn from `BittrLogo`'s paths rather than taken from the iOS icon,
and it did not match: the mark filled 83 % of the 72 dp a launcher shows (iOS: 57 %), sat off centre, and in
the legacy rasters ran off the right edge. The yellow was also `canvas` (#FFC502), not the icon's #FFC400.

`android/scripts/render-launcher-icon.swift` now renders every launcher resource from
`ios/bittr/Assets.xcassets/AppIcon.appiconset`. The legacy square and round rasters are that PNG scaled
down. For the adaptive icon, the mark is unmixed from the yellow into a transparent foreground: every pixel
of the source is a blend of the yellow with at most one of the arc or the wedge, so its coverage solves
exactly, and the script refuses a source where recompositing misses by more than 2/255 (it is within 1).
The 1024 px square maps onto the central 72 dp of the 108 dp layers, so the mark keeps its iOS size and
position under any launcher mask. The monochrome layer is the same coverage as one white silhouette.
The drawable foreground and monochrome vectors are gone; `ic_splash_mark` is unaffected.

When the iOS icon changes, rerun the script from the repo root and update `source` if the file name moved.

## 47. Signup1's piggy and "welcome" are white again, and the piggy is iOS's asset

**2026-09-28.** Tom asked for Signup1 to match iOS: the piggy and "welcome" white in light mode and yellow in
dark (`Signup1ViewController.changeColors`: `whiteoryellow`, `iconpiggywhite`/`iconpiggyyellow`), where the
port drew both in ink. That ink was deliberate. White on the card is **1.43 : 1**, below the large-text
floor, and DEV-47 (founder sign-off, BIT-15) took `whiteoryellow` off all 16 of its call sites for exactly
that. This decision reverses it on **this screen only**, knowingly: the token is `welcomeHeader`, documented
as having one call site, and `emphasis` — every other screen title and alert title — stays ink.
`TokenContrastTest` still asserts that white on the card fails the floor.

The piggy was a hand-drawn path of a different pig. `BittrPiggy` now draws iOS's `iconpiggywhite`
(1x/2x/3x copied to mdpi/xhdpi/xxhdpi as `bittr_piggy_icon.png`) tinted with a colour it is given, so one
asset covers iOS's white and yellow variants; the yellow is the brand yellow, 1/255 from iOS's `#FEC401`.
On Signup1 it is 18 dp with a 10 dp gap to the word, as the storyboard has it. Home's "Your wallet" piggy
gets the same shape and keeps its colour and 30 dp size; the `addHeader`-style screen headers in
`Chrome.kt` still draw the old path.

## 48. iOS's card shadow, and why its radius is 17.3 dp

**2026-09-28.** Signup1's card now has the shadow iOS gives it (`centerCard.setShadow()`: black at 10 %,
7 pt down, `shadowRadius` 10), via `BittrCard(shadow = true)` and `Modifier.iosShadow`.

The radius is 17.3 dp, not 10. Core Animation's `shadowRadius` is the Gaussian's sigma: fitting the edge of
this card's shadow in an iOS screenshot with the offset and opacity held at iOS's values gives rms 0.45 for
sigma = 10 pt, against 0.74 for 12 and 2.03 for 5. Compose's `dropShadow` passes its radius to
`BlurMaskFilter`, where Skia uses sigma = 0.57735 r + 0.5 px, so sigma 10 is r ≈ 17.3.

A shadowed card is filled with the wash pre-composited over the canvas, so the same colour but opaque;
behind the translucent wash the shadow would show through. Other cards are unchanged. iOS also still
differs in the card itself: 13 pt corners on a fill equal to the page yellow, where Android's is 28 dp and
the lighter wash.

## 49. Signup1 laid out from the storyboard, and the logo at iOS's size

**2026-09-28.** Tom compared Signup1 side by side with iOS and asked for iOS's layout. Values are from
`Signup1ViewController`'s scene and `viewDidLoad`:

- **Card:** 13 pt corners (was 28 dp), 15 pt from the screen edges (was 18), header 20 in from the top
  and leading edge, body 25 from both sides, 35 / 30 between header, body and button. The bottom
  padding is 25 less the part of Restore's 48 dp touch target that iOS's 25 pt row does not have, so the
  label lands where iOS's does while the target stays 48 dp.
- **"welcome":** Gilroy Bold 18, the piggy's own height (was 22).
- **Create wallet:** `BittrCompactButton`, iOS's `createWalletView`: 40 pt high, 8 pt corners, sized to
  17 + label (Gilroy Bold 14) + 10 + the 11 pt `arrowrightwhite` asset + 17, centred. `BittrPrimaryButton`
  (full-width pill) is unchanged for the other screens. 40 dp is under Android's 48 dp touch-target
  guideline; it is iOS's size, as asked.
- **Article card:** `ArticleCard` is iOS's `cardView`, which all five iOS screens that show one lay out the
  same way: 45 pt high, 8 pt corners, `setShadow()`, a 45 pt image, the title in Gilroy Bold 15 at 60 pt
  from the edge and 20 from the right. It is as wide as its content, capped by its slot, and centres itself,
  so every caller gets the change without a layout edit.
- **Logo:** `BittrAppBarLogoHeight` = 29.6 dp (iOS's 106 pt lockup at the artwork's 3.58 : 1), in the
  app bar and on Home; it was 19. The app bar is 50 dp, iOS's safe area + 50, so the logo is 10 below
  the status bar as iOS's `logoTopInset` puts it. The launch animation no longer shrinks the logo as it
  rises; iOS never did.

Follow-up, same day: Signup1's card is filled with `canvas`, not the wash. iOS fills `centerCard` with
`yelloworblue1` — yellow in light, `blue1` in dark — which is exactly `canvas` in both schemes, so on iOS
the card is the page's own colour and only its shadow separates it. `BittrCard(fill = …)`; other cards keep
the wash.

## 50. One logo during the launch animation's rise

**2026-09-28.** During stage 3 the cover fades (`alpha = 1 − rise`) while its logo travels up, and the
screen behind it already had its own logo in the app bar. That one showed through the fading cover sitting
at the top while the cover's was still on its way, so there were two logos (Tom). On iOS the logo that rises
is the top bar's own, so there is only ever one.

`LocalAppBarLogoVisible`, provided by `MainActivity` as `launched`, keeps the app bar's and Home's logo at
alpha 0 until `onFinished`. The cover's logo lands exactly on it (same height, 10.2 dp below the status bar
against Home's 10), and the app's takes over as the cover goes. The hidden logo keeps its space, so nothing
moves when it appears.

Follow-up, same day: with only one logo on screen, the rise springs again at iOS's damping 0.65 (stiffness
77, settling in iOS's 0.7 s), overshooting ~25 dp and settling back, as `logoSlidesToTop` does. Decision
45's two reasons for the tween no longer apply: the logo that hung above the bar was the app's own showing
through, now hidden; and `onFinished` runs when `animateTo` returns, after the spring has settled, so the
hand-off and `core.launchComplete` still come with the logo at rest. The cover's fade is clamped to 0…1
because the spring's value passes 1.

## 51. The lockup's proportions are iOS's, not the SVG's

**2026-09-28.** The mark and the word sat closer together on Android than on iOS (Tom). Measured on a
side-by-side screenshot, per mark height: the gap is 0.365 on iOS and 0.28 on Android, and iOS's word is
0.94 of the size the SVG gives it — the storyboard's own 0.94 multiplier on `bittrtext`, and the ratio of
the two word widths measured against their marks (0.940). The SVG sets the word as tall as the mark; iOS
does not.

`Logo.kt` now scales the word by 0.94 about its left edge and centre, starts it 0.365 × the mark's height
after the mark, and centres it 0.5/30 of the height below the mark's (`centerY` constant 0.5). Everything
downstream — `BittrLogo`, `BittrWordmark`, `LOGO_TAIL_RATIO` — derives from those constants, so the launch
animation's last frame is still the app bar's logo to the unit. The lockup comes out 3.525 : 1, against
iOS's 106 × 30 at 3.533, so its height is 30 dp, iOS's 30 pt mark, rather than decision 49's 29.6; the
app bar logo lands 10 dp below the status bar, exactly `logoTopInset`, and the splash marks are rescaled
from 0.1984 to 0.2011 so the splash is still the animation's first frame. Earlier decisions quoting 29.6
describe the lockup before this.

## 52. iOS's card and button are the defaults, not Signup1's options

**2026-09-28.** Decisions 47–49 gave Signup1 iOS's card and button as opt-in arguments, so Signup2 — and
every other screen — kept the mock's translucent 28 dp card and full-width pill (Tom). They are one design on
iOS, so they are the components' defaults now:

- **`BittrCard`**: `canvas` fill (iOS's `yelloworblue1`), 13 pt corners (`IosCardShape` — every iOS card
  has them) and `setShadow()`. Its inner padding is still the mock's 22/28 by default; a screen matched to its
  storyboard passes its own.
- **`BittrPrimaryButton`**: iOS's 40 pt plate — 8 pt corners, sized to 17 + label (Gilroy Bold 14, 1 pt below
  centre) + 10 + `arrowrightwhite` + 17, at least 80 wide, centred. `fullWidth = true` keeps the pill for the
  buttons iOS does not draw this way: the PIN pad's (Tom), and those in `BittrAlert`, `BittrTextFieldAlert`
  and Buy's choice dialog, which fill the dialog. `BittrCompactButton` is folded into it.

Every screen with a `BittrCard` or a non-dialog `BittrPrimaryButton` changes with this — the signup and Buy
signup pages, Swap, Send, Receive, Move, Transaction, Profits, the Question screen and the push overlay — and
only Signup1 and Signup2 have been checked against their storyboards so far.

Signup2 (`ConfirmScreen`) is laid out from its storyboard: 15 pt gutters, title in Gilroy Bold 16 30 from the
top and 25 from the sides, the statements in Gilroy Regular 15 20 from the sides with 20 between switch and
text and between the two, 40 to the button, and **Cancel**, which the port had dropped although
`fresh_install_unhappy.yaml` taps `signup.create.confirm.cancelButton`. It goes back, as the app bar's arrow
does.

## 53. The signup pages slide as iOS's do

**2026-09-28.** The signup steps swapped instantly; on iOS they slide (Tom). `SignupViewController` lays every
signup page side by side in one strip (`embedViewIdentifiers`: Restore3, Restore2, Restore, Signup1 … Signup7,
Transfer1 …) and `moveToPage` moves the strip to `-width × page` with a 0.7 s spring at damping 0.65. So a
move from page `from` to page `to` slides both pages `to − from` widths — create goes rightwards from Signup1
(page 3), restore leftwards (Restore is 2, its PIN pages 1 and 0).

`pageSlide` / `pageSlideIn` / `pageSlideOut` in `PageSlide.kt` are that move (stiffness 77 = 0.7 s at damping
0.65, as the launch animation's rise). `SignupPage` holds iOS's page numbers. `CreateWalletScreen` and
`RestoreWalletScreen` put their steps in an `AnimatedContent` with it, and the Signup1 ↔ Restore edge — a
separate destination here — uses the same slide as its enter and exit transitions. The page leaving recomposes
with the new state while it slides, so the "data has gone, go back" fallbacks on the phrase and verify steps
act only on the page arriving.

**The logo stays put.** On iOS it belongs to the top bar above the strip; here each page draws its own app bar.
While everything on screen is a page with the logo in that place (the signup destinations, Home, PIN) and one
of them is a signup page, `BittrNavHost` lays `BittrAppBarLogoOverlay` over them and the pages' own logos hide,
so one logo stays still while the pages move under it. The overlay follows the launch animation's
`LocalAppBarLogoVisible` like the rest.

Not yet: Signup7 → the bittr signup (Transfer1, page 10) and the Transfer pages among themselves.

## 54. No back arrow in the signup pages' app bar

**2026-09-28.** Signup2, Signup4, Signup6/Restore3 and Restore drew a back arrow top left as well as their own
Cancel or Back under the main button; Tom found the arrow redundant, and iOS has none. `ConfirmScreen`,
`VerifyScreen`, `PinScreen`, `RestoreScreen` and `MnemonicScreen` no longer pass `onBack` to `BittrCanvas`.

The arrow was the only back these pages had: nothing handled the system back gesture, so on Signup2 it
popped the whole signup destination and left the app. Each of them now has a `BackHandler` bound to its own
Cancel or Back, so the gesture does what the card's button does. Value, Map, Academy and a lesson still draw
the arrow; they are outside the signup flow and have not been compared with iOS yet.

## 55. Restore laid out as RestoreViewController is

**2026-09-28.** Restore put its twelve words, each in its own white 56 dp field, inside the yellow card, with
the heading pinned top left; iOS has no yellow card (Tom). From the scene and `viewDidLoad`:

- The heading, Gilroy Bold 16, centred 40 from the screen edges; 30 below it `mnemonicView`, white, 13 pt
  corners, `setShadow()`, 40 from the edges and 15 inside, two columns of six 35 pt rows (the storyboard's
  240 pt card). Each row: the number 15 in, 20 wide, Gilroy Bold 16 in the brand yellow; 3 pt; the word in
  Gilroy Regular 18, black, placeholder `UIColor.gray`; both 2 pt below the row's centre. The white, black and
  gray are fixed in both schemes, as iOS has them: `phraseCard`, `onPhraseCard`, `phrasePlaceholder`.
- The button 30 below the card, without an arrow; Cancel; the article card 50 below Cancel's row. The group is
  centred 40 above the middle, as the scene's centre view is.

**The numbers are the brand yellow on white, 1.59 : 1** — the pairing DEV-40 (founder sign-off, BIT-15)
darkened for the `DetailRow` labels. Matched to iOS here at Tom's request, on this screen only.

The heading now scrolls with the card, as on iOS, so the keyboard parking changed with it: a focused field
puts the heading at the top of the visible area rather than the field one row from it. The compact card fits
heading and all twelve fields above the keyboard, and `forgot_pin.yaml` still finds the heading to tap.

## 56. The article is iOS's page sheet

**2026-09-28.** The article faded in over a yellow page under the modal header's piggy and down arrow (Tom).
On iOS, `CoreToArticle` is a plain show segue from a view controller outside any navigation stack, so UIKit
presents it as a page sheet: a card rising from the bottom over the dimmed screen it came from.

- **Presentation.** `Routes.ARTICLE` is a navigation `dialog` destination, full-screen and edge to edge, so
  the screen underneath stays drawn; `BittrSheet` turns off the window's dim and animation and does its own —
  the sheet slides up, critically damped (~0.4 s), over a 20 % black scrim, top at the bottom of the status bar,
  10 dp corners — and slides back down before popping, on the chevron, on Back and on the existing pull-down.
  The dim and corner radius are estimates off a screenshot; iOS also scales the screen behind, which is not
  reproduced.
- **Page.** No app bar, no piggy (that was `BittrModalHeader`, which iOS's `addHeader` screens have and the
  article does not). One list, as iOS's table: the image full width and 280 tall with iOS's white
  `downarrow32` 20 in and 15 down in a 40 pt button, then the blocks. White in light mode, blue1 in dark
  (`articleSurface`), `blackorwhite` text (`onArticleSurface`).
- **Text.** `OneArticleTableViewCell` renders each block's HTML with `line-height: 1.2`; measured, that is lines
  at 1.2 × their size, 12 between paragraphs, an empty `<p>&nbsp;</p>` as a ~13.8 line (UIKit's default 12 pt
  HTML font) — the gap under the byline, which `ArticleMarkup` used to drop — and 12 plus a trailing empty line
  after each block, whose text sits 20 in from the sides and 20 below the one above.

## 57. The privacy cover, and what Recents can still see

**2026-11-20.** iOS raises its privacy cover (`yelloworblue3` with the logo) on `willResignActive` and drops
it on `didBecomeActive`, so the app switcher never shows the wallet (`CoreViewController.showPrivacyCover`).

- **Android 13 and up.** The app asks Recents for no picture at all (`setRecentsScreenshotEnabled(false)`) and
  gives its card the cover's colour, which Android draws without a logo.
- **Android 8 to 12.** There is no switch for the picture, so `PrivacyCover` is up while the app is paused,
  as its own window over every sheet. With the Home or Recents button, the picture is taken after the pause
  and shows the cover. Gesture navigation on 10 to 12 takes it as the swipe starts, before the pause, so
  there the wallet can still show. The cover also lies behind the share sheet, the browser and permission
  dialogs while they are open.
- **Raising the minimum to Android 13 instead** was considered and declined (Tom): in October 2026 about a
  third of active Android devices ran something older.

## 58. A wallet without its PIN, where Android differs from iOS PRs #129 and #134

**2026-12-03.**

- **The "PIN missing" alert shows again when the app is reopened** while its process is still alive, because
  Android keeps the process running behind a closed app. A rotation doesn't repeat it.
- **The signup pages are blocked for such a wallet**, also when Android restores an old back stack, because
  signup could replace its seed.

## 59. The wallet's start, where Android differs from iOS PR #135

**2026-12-03.**

- **No reading clears the funding outpoint before a successful on-chain scan.** The first reading follows the node
  sync, as on iOS, where it can clear the outpoint before the scan has used it. That can lose the label on a
  channel-closing transaction.
- **On a pull to refresh, the reading follows the on-chain rebuild**, so Home spins until that ends or times out.
- **A failed on-chain open or scan is tried again** on each return to the foreground, on a pull to refresh, or when
  Send or Swap needs it.
- **A scan isn't given up when the app returns from the background**, only after 180 seconds. A foreground service
  keeps the process running, so a scan usually carries on, and giving up would restart it on every app switch.
- **A node that fails to start has no retry alert**, and no 15-second limit. Its row on the sync status card turns red.
  The alert is still to be ported.

## 63. Wallet removal, where Android differs from iOS PR #143

**2026-12-04.** Decision 12 is superseded: an unreachable bittr node asks before a force close, as iOS does.

- **The last check reads the stopped node before it is released.** iOS keeps its stopped `Node` object and reads it
  afterwards. Android's lifecycle closes a node as it drops it, so the check runs between the stop and the close, under
  the lock that every node start takes. No node can start between the check and the erase, as with iOS's
  `claimWalletRemoval`.
- **A start already in flight is waited for, not refused.** iOS's claim fails while a start is running and the removal
  counts as blocked. Android's lock makes the removal wait for that start and then stop the node it brought up.
- **LDK state is quarantined, not deleted.** iOS deletes its documents but keeps `foreign_ldk_state`. Android already
  moved the Lightning state into quarantine on erase, so nothing changed there.

## 62. Payouts and transaction screens, where Android differs from iOS PR #140

**2026-12-04.**

- **A transaction screen asked for while locked opens right after the PIN**, over whatever screen is showing. iOS waits
  until Home is in view. Android already opened transactions from any screen (5c).
- **A payment received while a transaction screen is open opens on top of it**, and Back returns to the first. iOS
  waits until the first closes. This was already so on Android.
- **No check that a held loading card would cover an alert.** Android always draws push alerts above the loading card.
- **A wallet reset also drops an incoming payment that waited for the unlock**, and a payment check that finishes after
  the reset. Alerts stay up, as on iOS; their buttons do nothing once their payout is gone, including the channel-full
  alert's Receive on-chain and Swap.
- **A loading card held at the lock comes back as soon as the PIN is accepted**, while the PIN pad slides away. iOS
  waits until Home is in view.

## 64. Incoming payments, where Android differs from iOS PR #145

**2026-12-04.**

- **bittr is told in the background too.** iOS tells bittr only while the app is in front, after the user has tapped
  the push's banner. Android shows no notification for this push, so waiting would let the payment expire unnoticed,
  and its foreground service keeps the node connected while the unlocked app is in the background. So Android tells
  bittr at once, as long as it is signed in, synced and connected to bittr's node.
- **Already on Android before this PR:** the waiting payment's own flag, telling bittr at once with no alert, the wait
  for unlock and sync, and clearing the flag on an expired push and on a wallet reset.

## 65. Payout retries, where Android differs from iOS PR #146

**2026-12-04.**

- **No pending-payout check to hold off during a removal.** Android checked only from Device details. Since section
  69 it also checks after every sync, as iOS does, and skips the check during a removal.
- **No crashes to fix.** iOS's payout node calls force-unwrapped the node. Android's already return nothing, or throw
  an error the payout handles, when there is no node.

## 66. Alerts at the lock, where Android differs from iOS PR #147

**2026-12-04.**

- **The removal alerts close at the lock too.** iOS draws them on the main screen with the push alerts, so one call
  closes both. Android draws them separately, so each coordinator closes its own. A lockout or Forgot PIN alert, which
  belongs on the PIN screen, stays.
- **The transfer pages needed nothing.** On iOS their alerts could open Home past the PIN. On Android the lock puts
  the PIN screen over the signup page, which then isn't drawn, so its buttons can't be reached.
- **The swap screen waits too.** Android opened the payout swap screen over the PIN screen, as iOS did; both choices on
  the channel-full alert now wait until the user is signed in and synced, as on iOS.

## 69. Waiting pushes, where Android differs from the iOS keep-pushes PR

**2026-12-10.**

- **No banner to open.** Android shows no notification for bittr's pushes, so only a payout confirmed in a
  pending-payout alert skips the "You're receiving a payment" alert. On iOS, a push opened from its banner skips it
  too. A Lightning address request no longer asks on either platform (2026-12-21).
- **The pending-payout check after a sync is new on Android**, as iOS has it (65): once signed in and synced, with a
  bittr account, no payout under way and no removal, the app asks bittr for a payout it still holds and offers it.
  A payout given up with Close or Swap comes back this way. Android also drops the offer when, by the time bittr
  answers, the wallet has locked, another alert is up, a payout or removal has started, or the payout was answered.
- **A wider removal guard.** Nothing starts during a committed removal, a PIN reset's removal or a lockout removal, not
  only during the erase, and waiting pushes are handled again as soon as none is under way. A forgot-PIN removal
  that stops short ends once the PIN reset is left, by Back or an unlock, as on iOS.
- **No single-push record to move over.** iOS moves an unhandled push from its old single-push key into the list.
  Android never stored one.
- **No count of alerts on their way.** iOS counts an alert or loading card from the moment it is asked for, since it
  appears a moment later, and handles the next push a moment after a push is released. Android handles the next push
  at once, so a place that releases its push shows its own alert or screen first.
- **An information, expired or unknown push stays stored until its card closes.** Android can handle a push before any
  screen exists, and shows no notification for it, so it is not forgotten when the card is only waiting to be drawn.
  One card shows at a time, and the lock hides it until the next sync. iOS forgets it when it opens.
- **Unknown pushes are told apart by why they were unknown.** Android's carry no title or body.
- **Already on Android:** an alert's x and Back run its closing button's action.
- **Incoming payments are still told to bittr in the background (64)**, and a stored one older than an hour is dropped,
  as on iOS.
- **Receiving waits for the node, not the sync (2026-12-21).** A payout, an incoming payment and a Lightning address
  request are handled once the node runs, on both platforms; a swap update still waits for the sync. iOS also waits
  for its peer connection attempt, starts listening for node events at the node start, and holds the channel-full
  swap choice until the sync. Android connects inside each handler, already listens from the node start, and takes
  the swap's address from the node's own wallet, so it needs none of those.

## 61. On-chain rebuilds and light syncs, where Android differs from iOS PR #139

**2026-12-03.**

- **A light sync at the start is waited on for two minutes**, and then the next one takes it over on a new connection.
  A slow one that still succeeds counts. After three attempts at most, the wallet is scanned in full. iOS waits for a
  return to the foreground.
- **A loaded wallet isn't checked against the current seed.** The sync loop opens and closes the wallet, and a stop waits
  for the loop to end, so a removed seed's wallet can't stay open.
- **Send and Swap needed no change.** They wait for the attempt that is running, and only start one after a failed one.

## 67. Swap screens, where Android differs from iOS PR #148

**2026-12-04.**

- **Proceed already paid the right swap.** Android's fees alert carries the swap it priced, and the payment and the lockup
  go to that swap. A push never changed the swap on a screen: its handler ignored the push while a swap screen was up.
  The unused path that would have changed it is gone. What's new is iOS's alert about another swap.
- **A completed swap already updated Home and Move.** Android refreshes the wallet before it looks up the completed
  swap's transaction, so both legs are matched before the transaction screen opens.
- **The fee estimate.** A lightning-to-onchain swap's file already held it. An onchain-to-lightning swap's file got it
  only once its payment was sent; it's now saved at the fee step, as on iOS. The status screen opened from a transaction
  already showed the file's figures.
- **A claim on a confirmed lockup, or one in the mempool,** is skipped once a claim for that swap has been broadcast,
  remembered across restarts, where iOS remembers it per status screen.
- **A waiting push is cleared only if it is this swap push.** iOS clears whatever push was waiting when a swap screen
  is up, a payout's too; Android keeps that payout waiting.
- **No fallback to the real fees.** iOS's status screen shows the real fees for a swap file without an estimate.
  Android's swap files always hold one before a transaction can lead to them: a lightning-to-onchain swap's from its
  creation, an onchain-to-lightning swap's from the fee step.

## 60. Sending, where Android differs from iOS PR #137

**2026-12-03.**

- **A payment link from another app** (`bitcoin:` or `lightning:`) that arrives before sign-in is held in memory
  only, as the in-app browser's LNURL is, so it's gone if the app is swiped away first. iOS keeps it in
  UserDefaults. Both forget it after 10 minutes.
- **Only lower-case `bitcoin:` and `lightning:` links open bittr.** Android matches intent-filter schemes
  case-sensitively, and lint refuses upper-case ones. iOS accepts any case.
- **The app runs as `singleTask`**, so a link opens the one bittr task, as iOS does, instead of a second copy of
  the app inside the app that sent it.
- **An LNURL service on a `.onion` address over http is refused.** iOS accepts it. The manifest blocks plain
  http for the whole app, and the HTTP client never follows a redirect between https and http.
- **A private or malformed host is refused** with the general LNURL error, as before.
- **A login link behind `lightning:` and an LNURL behind `lnurl:` are still read**, because the in-app browser hands
  these over. A login always asks first and never pays.
- **Choosing the fiat currency without a conversion rate** selects it and then takes it back with iOS's explanation,
  because Android may have to fetch the rate first.
- **An invoice with its own amount can be paid without a conversion rate**, also when the fiat currency is selected.

## 68. Send, where Android differs from iOS PR #150

**2026-12-04.**

- **"You can send" was never refreshed too early.** Android refreshes it from the stored balances, so iOS's ordering
  bug didn't exist. It did skip the refresh while the confirm page was up and never caught up after Back; now it does.
  iOS refreshes the hidden label at once, Android at Back, which looks the same.
