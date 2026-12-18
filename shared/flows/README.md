# Maestro flows

Single source of truth for end-to-end UI tests. The same YAML drives iOS and Android, using shared test IDs from `shared/test-ids/`.

## Layout

```
shared/flows/
  onboarding/      Wallet + bittr signup flows.
    fresh_install.yaml    Wipes state, then runs happy_path_wallet +
                          happy_path_signup (Signup1 → Home). Top-level entry.
    fresh_install_skip_signup.yaml
                          Wipes state, runs happy_path_wallet, then taps
                          "Skip" on Signup7 to land on Home without the
                          bittr signup. Top-level entry.
    fresh_install_unhappy.yaml
                          Wipes state and walks wallet creation through every
                          validation gate — confirm-statements alert, the seed
                          screenshot warning (real screenshot triggered via
                          scripts/screenshot_server.js; best-effort), an invalid
                          non-BIP39 word then a wrong recovery phrase, and the PIN
                          too-short / too-long / mismatch alerts — before
                          creating the wallet, then continuing into the bittr
                          signup and exiting via "I don't have an IBAN" →
                          "Go to wallet" to Home. The error-branch counterpart
                          to happy_path_wallet. Top-level entry.
    seed_gate_rejects_wrong_words.yaml
                          Wipes state and proves the Signup4 seed-confirmation
                          gate REJECTS wrong input: valid-but-wrong BIP39 words,
                          a non-BIP39 string, and an empty field each raise
                          their own alert (asserted by test id, not by copy) and
                          leave the flow still on Signup4 — then the right words
                          advance it. Parity-critical: recovery is mnemonic-only
                          (BIT-8), so this gate is the whole recovery guarantee,
                          and every other flow types the RIGHT words. Runs first
                          in suite.yaml. Top-level entry.
    happy_path_wallet.yaml  Reusable subflow: wallet creation, Signup1 →
                          the wallet-ready screen (Signup7).
    happy_path_signup.yaml  Reusable subflow: bittr signup, Signup7 → Home,
                          confirming the exclusive-initiative alert.
    restore_wallet.yaml   Wipes state and runs the "Restore wallet" path
                          from Signup1 with a fixed test mnemonic, PIN 1234.
    smoke.yaml            Bare-minimum check that the test-ID pipeline reaches Maestro.
  features/        One file per feature, run against a non-clean state.
    buy_incoming.yaml     First-time top up — opens the lightning channel.
    buy_more.yaml         Subsequent top up — channel already open.
    notification_information.yaml  Injects the three push types that render in
                          the QuestionViewController — `.information`
                          (`bittr_notification`), `.htlcExpired`
                          (`htlc_notification` + `expired: true`) and `.unknown`
                          (unrecognised payload → fallback "Oops!") — back-to-back
                          via scripts/push_notification.js, asserting each opens
                          with the expected header + body, then closing it. Each
                          is re-pushed until the app's 10s dedup of
                          identical pushes lets it through. Independent of wallet state
                          (auto-provisions if needed); needs
                          scripts/push_server.js.
    notification_lnurl.yaml  Fires a `.lnUrl`
                          (`lightning_address_notification`) push on the PIN
                          screen → the "Payment Request — please sign in" alert,
                          unlocks, taps Handle now when the request asks again,
                          and asserts it is processed (generate invoice → POST) and fails gracefully
                          ("Payment Request Failed") since no e2e endpoint accepts
                          the invoice. Metadata is gathered from the e2e Lightning
                          Address via scripts/resolve_lnurl.js. Auto-provisions a
                          wallet if needed; needs scripts/push_server.js.
    notification_htlcincoming.yaml  Fires a `.htlcIncoming` (`htlc_notification`)
                          push on the PIN screen (silent while locked), pauses so
                          it's handled before sign-in (scripts/sleep.js), unlocks,
                          and follows the deferred path through the "syncing
                          wallet" → "receiving payment" pending views to the
                          terminal "Incoming payment" alert (the no-real-payment
                          terminal state). Auto-provisions a wallet if needed;
                          needs scripts/push_server.js.
    receive.yaml          Receive screen (auto-recovers via happy_path if no wallet).
    receive_onchain.yaml  Onchain receive → send round-trip: show the onchain
                          address (waiting out the verification spinner), read
                          its info + copy it, paste into Send and assert it
                          lands as Regular/onchain (no amount, then with a 5000
                          sat amount), then renew the address until the pool is
                          exhausted. Uses helpers/show_onchain_address.yaml.
    receive_invoice.yaml  Lightning invoice receive → send round-trip: switch
                          the type to a lightning invoice, read its info + copy
                          it, paste into Send and assert it lands as lightning
                          (no amount, then with a 2000 sat amount). Needs an
                          active channel. Uses helpers/show_invoice.yaml.
    receive_lnurl.yaml    The Receive screen's LNURL / Lightning-Address mode —
                          the user's OWN lightning address (not the inbound push
                          in notification_lnurl.yaml, nor the outbound pay in
                          send_lightning.yaml). Parks on the onchain address
                          first so More → "Show LNURL" is a real type change,
                          then reads the info alert and copies the address.
                          Captures either the populated state (label + QR) or
                          the "Unavailable" state (QR hidden). Read-only; needs
                          an active channel for the More button. Uses
                          helpers/show_onchain_address.yaml + show_lnurl.yaml.
    send_onchain.yaml     Onchain send end-to-end: open Send, check the
                          scanner and NFC alerts, enter an address (which
                          picks Regular), wait out the BDK sync spinner,
                          enter a 5 EUR amount, confirm on the Confirm
                          screen (address + euro amount, fast fee), send,
                          mine 6 blocks, then open the new transaction from
                          the history table.
    send_onchain_all.yaml Onchain send of the maximum balance: tap "Send all",
                          then exercise the tight-fee path — fast fee exceeds
                          the balance → Update amount, and on a failed broadcast
                          retry with the slowest fee — before mining and opening
                          the new transaction.
    send_lightning.yaml   Lightning send end-to-end across all three invoice
                          types — a normal (amount-bearing) invoice, a
                          zero-amount invoice (enter the amount in BTC), and a
                          Lightning Address (LNURL-pay). All three targets are
                          server-side now: the two invoices come from the e2e
                          endpoint (scripts/request_invoice.js) and the address
                          is the fixed e2e e2ebittr@staging.getbittr.com — no env vars.
                          The Paste steps need scripts/clipboard_server.js
                          running. Requires an active channel with outbound
                          capacity.
    send_swap_suggestion_lightning.yaml  Pay a lightning invoice with NO channel:
                          Send → paste an amount-bearing invoice → Next → the
                          "insufficient funds / Swap and pay" suggestion →
                          SwapViewController auto-runs an onchain→lightning swap
                          that pays the recipient (reusing swap.yaml's reverse-
                          swap mine → "Swap complete" arc), then opens the new
                          transaction from Home. Requires a wallet with onchain
                          funds and no usable channel; needs
                          scripts/clipboard_server.js.
    send_swap_suggestion_onchain.yaml  The mirror image: pay an onchain address
                          with too little onchain balance but a funded channel.
                          Reads the Move-screen balances (asserts regular < 50000
                          and instant > 75000), sizes the payment off the lightning
                          balance (50000 + any lightning above 75000), and copies
                          one of its own onchain receive addresses as the target.
                          Send → paste that address (switches to Regular) → enter
                          the computed amount → Next → the "insufficient funds /
                          Swap and pay" suggestion → SwapViewController auto-runs a
                          lightning→onchain swap that pays the address (same arc
                          as swap.yaml's first leg: Proceed → "Swap complete" →
                          mine), then opens the new transaction from Home.
                          Requires a wallet with < 50000 sats onchain and > 75000
                          sats of Lightning outbound. No clipboard helper (it
                          copies its own address in-app).
    swap.yaml             Lightning ↔ onchain, both directions.
    payment_mode.yaml     The lightning/onchain payout-mode toggle on the Buy
                          card (PATCH /customer/payment-mode). Self-provisions:
                          restores a wallet if none and creates an order
                          (buy_signup) if there's no deposit code, then toggles
                          the switch and asserts the server-confirmed state.
    forgot_pin.yaml       Forgot-PIN recovery from the unlock screen — types
                          the cached mnemonic and resets the PIN. Requires
                          the MNEMONIC env var (see Running below).
    buy_signup.yaml       Bittr signup from inside the Buy page — assumes a
                          wallet without a bittr account (run
                          onboarding/restore_wallet.yaml first). Confirms the
                          exclusive-initiative alert on the first Transfer1
                          submit.
    buy_signup_no_notifications.yaml
                          The unhappy-path counterpart to buy_signup: walks
                          the "I don't have an IBAN" alert, the invalid-IBAN
                          and invalid-email validation alerts, the
                          exclusive-initiative alert on the first valid Verify,
                          the OTP resend
                          flow (resend → "email resent" alert; a second tap in
                          cooldown → "wait 30 seconds" alert → "Change email"
                          back to Transfer1, then re-verify), a wrong OTP
                          (incorrect-code alert), and the OTP notification gate
                          (Receive-notifications prompt → iOS system dialog,
                          which Maestro auto-denies via launchApp permissions
                          notifications:deny → the denied-notifications gate).
                          It then re-enters the correct OTP and, at each gate,
                          taps "Continue" to finish signup via the on-chain
                          fallback (payment_mode=onchain). On the Transfer3
                          success screen it copies the IBAN / name / code (each a
                          "Copied" alert) and taps Screenshot (saves to Photos →
                          "Saved" alert); on Transfer4 it taps Back → Transfer3 →
                          Finish (round-trip) before continuing, then reuses
                          buy_signup's tail and ends on the Buy page with the new
                          cell and the payout-mode switch OFF. Requires an
                          existing wallet without a bittr account (run
                          onboarding/fresh_install_skip_signup.yaml first) —
                          it only unlocks, since auto-creating a wallet would
                          wipe the permissions config.
    remove_wallet.yaml    Settings → Device details → Remove wallet. Handles
                          both branches (active channel → close → mine →
                          re-trigger; no channel → direct confirm).
    forgot_pin_remove_wallet.yaml
                          Forgot PIN → Reset → RestoreVC → Remove wallet. The
                          resettingPin removal, same two branches as
                          remove_wallet.yaml. Destructive (drops to Signup1);
                          no MNEMONIC env var needed.
    wrong_pin.yaml        PIN lockout with NO open channel — ten wrong PINs
                          wipe the wallet (immediately, nothing to close) and
                          drop back to Signup1. Self-provisions: restores a
                          wallet first if none exists. Shares the 10 attempts via
                          helpers/wrong_pin_until_lockout.yaml.
    wrong_pin_with_channel.yaml  PIN lockout WITH an open channel — the wipe
                          cooperatively closes the channel and runs the "still
                          closing" → mine → Try again retry loop before landing
                          on Signup1. Self-provisions: restores a wallet if
                          needed and builds a channel (via
                          helpers/ensure_bittr_channel.yaml) if none is detected.
                          Same shared lockout helper.
    pin_warning.yaml      The 3-wrong-attempt warning on the unlock screen,
                          then recovery via its Forgot PIN button. Self-
                          contained — runs restore_wallet.yaml first (runFlow)
                          for a clean counter, so no env var or separate setup
                          is needed.
    bitcoin_value.yaml    Bitcoin price chart (ValueViewController) — unlock,
                          open it from Home's currency icon, wait for the
                          price data, scrub the graph, switch span to m/y/5y.
    bitcoin_map.yaml      Bitcoin map (MapViewController) — unlock, open it
                          from Home's map icon, wait for the places to sync,
                          open a place, optionally open/close its website in the
                          in-app browser, tap "Open in Maps" → Apple Maps and
                          return via a coordinate tap on the "‹ bittr regtest"
                          status-bar breadcrumb (fixed iPhone 15 geometry), close
                          the place, move the map, recentre on user.
    academy.yaml          Academy tab (AcademyViewController) — unlock, open
                          the latest available lesson, page through it to
                          Complete (on page 2 also tapping Back to page 1 and
                          forward again), then open the next freshly-unlocked
                          lesson.
    settings.yaml         Settings pop-up end to end — visits Get support /
                          Privacy / Terms (WebsiteViewController), then every
                          Device-details row: dark-mode toggle, language,
                          currency (EUR↔CHF, verified on Home), device token,
                          public key, Bittr peer / pending payout, and
                          Lightning connections (an alert without a ready
                          connection, else QuestionViewController).
    inactivity_lock.yaml  Inactivity lockout — unlock, wait for the sync to
                          finish, background the app with pressKey: Home, wait
                          out the two-minute window (scripts/sleep.js), then tap
                          the home screen icon to resume and check the PIN
                          screen is back with Home no longer showing. Unlocks
                          again at the end so the wallet is left as found.
                          Self-provisioning: unlocks an existing wallet, or
                          creates one in place via happy_path_wallet + Skip if
                          there is none — deliberately not
                          fresh_install_skip_signup, whose relaunch would move
                          the app's home screen icon. Reopens by coordinate tap
                          on that icon — see "Inactivity lockout" under
                          Running. Takes over two minutes.
  diagnostics/     One-off device checks. NOT in suite.yaml and NOT part of the
                   parity scoreboard: each one is meaningful only on a specific
                   simulator, so running it in suite order on the canonical
                   capture device proves nothing. Writes to
                   shared/docs/device-checks/, never to shared/docs/screenshots/,
                   which is single-device by contract (BIT-3).
    btcmap_alert_iphone_se.yaml
                          BIT-82. Opens the "Powered by BTCMap.org" alert — the
                          app's longest message, in one unscrollable UILabel — on
                          a 375x667 iPhone SE and captures it, to confirm the
                          final location-disclosure paragraph is not clipped.
                          Needs an existing wallet (PIN 1234). Not yet run on iOS.
  helpers/         Reusable subflows invoked via runFlow.
    unlock.yaml           Enters PIN 1234 on the unlock screen.
    start_on_home.yaml    Gets the app onto a clear Home: reuses the running
                          app when it already shows a clear Home (checked
                          within about a second), and relaunches it
                          otherwise. Replaces
                          launchApp + wait_for_launch + unlock; never clears
                          state. Honours output.APP_ID. ONBOARDING (env)
                          set to create or restore provisions a wallet on
                          the relaunch path when there is none. Used by
                          most feature flows.
    paste_into_send.yaml  Taps Paste on Send, and allows the paste when iOS asks
                          (a clipboard set from outside the app). Used by every
                          flow that pastes.
    register_iban.yaml    Registers the e2e IBAN and email with bittr, from
                          Transfer1 to Done on "Open your banking app", tapping
                          Try again if notification registration fails. Used by
                          happy_path_signup.yaml and buy_signup.yaml.
    wrong_pin_until_lockout.yaml  Enters the wrong PIN ten times on the unlock
                          screen to trigger the lockout + background wipe; stops
                          at the 10th confirm so the caller can handle the
                          channel/no-channel divergence. Used by wrong_pin.yaml
                          and wrong_pin_with_channel.yaml.
    ensure_bittr_channel.yaml  Ensures the wallet has an open Lightning channel:
                          runs buy_signup (if no bittr account) + buy_incoming.
                          Invoked by wrong_pin_with_channel.yaml only when no
                          channel is detected. (Best-effort / unverified.)
    show_onchain_address.yaml  From a freshly-opened Receive screen, waits out
                          the QR spinner and switches the type to the onchain
                          Address (via More → Address) when a channel is present.
    show_invoice.yaml     From a freshly-opened Receive screen, switches the
                          type to a lightning invoice (via More → Create
                          invoice) and waits out the QR spinner. Needs a channel.
    show_lnurl.yaml       From a freshly-opened Receive screen, switches the
                          type to the user's own lightning address (via More →
                          Show LNURL) and asserts the LNURL card row — Copy +
                          More, no renew, no add-amount. The title is unusable
                          for this (it reads "Address" for both onchain and
                          LNURL), hence the structural check. Needs a channel.
    capture_mnemonic_words.yaml  Reads all 12 words off Signup3 into
                          output.words[1..12] (1-based, matching the on-screen
                          numbering and the index Signup4 asks for). Used by
                          seed_gate_rejects_wrong_words.yaml. happy_path_wallet
                          and fresh_install_unhappy still inline their own
                          copies — deliberately, since both are proven against
                          the simulator and sit on the critical path of nearly
                          every flow; consolidate on a run where they can be
                          re-run.
  scripts/         Maestro `runScript` helpers (GraalJS).
    mine_blocks.js              POST /e2e/mine-blocks on the regtest backend.
    trigger_bank_transaction.js POST /e2e/bank-transaction (incoming SEPA).
    push_notification.js        POSTs an APNS payload to push_server.js.
    push_server.js              Local helper bridging Maestro → `xcrun simctl push`.
    set_clipboard.js            POSTs output.clipboardText to clipboard_server.js.
    clipboard_server.js         Local helper that seeds the simulator clipboard
                                for the in-app Paste button (send_lightning.yaml).
                                Copies on the Mac too (pasteboard sync carries
                                it over; `simctl pbcopy` alone doesn't on
                                Xcode 27), then verifies with `simctl pbpaste`.
    parse_mnemonic.js           Splits the MNEMONIC env var into
                                output.words[1..12] for forgot_pin.yaml.
    resolve_lnurl.js            GETs a Lightning Address's /.well-known/lnurlp
                                params (metadata + username) so
                                notification_lnurl.yaml can build a realistic
                                `.lnUrl` payload; static fallback if offline.
    sleep.js                    Busy-waits output.sleepMs ms (Maestro has no
                                native sleep) so a flow can let the app handle a
                                push before the next step (notification_htlcincoming),
                                let a Boltz timer fire (swap), or sit out the
                                two-minute lock window (inactivity_lock).
    trigger_screenshot.js       Asks screenshot_server.js to fire a real
                                Simulator screenshot (posts the screenshot
                                notification, unlike Maestro's takeScreenshot);
                                best-effort (fresh_install_unhappy).
    screenshot_server.js        Local helper bridging Maestro → `osascript`
                                clicking the Simulator's "Device > Trigger
                                Screenshot". Needs Accessibility permission, and
                                the device's Settings > General > Screen Capture >
                                "Full-Screen Previews" turned OFF (else the
                                preview covers the app and blocks the flow).
```

## Conventions

- **Filename**: `<state>.yaml` within the appropriate subdir. Reusable subflows live in `helpers/`.
- **Test IDs only** for selectors — text-based selectors are too brittle across platforms.
- **Screenshots**: each `takeScreenshot` path is `shared/docs/screenshots/<flow_name>/<step>` — Maestro resolves it against the CWD where `maestro test` is run (the repo root), so the prefix must be the full repo-relative path. With `--test-output-dir` it resolves against that dir instead: `test_suite_android.sh` uses one per flow and copies the frames to `shared/docs/screenshots/android/<flow_name>/` (see `shared/docs/screenshots/README.md`).
- **Mocks**: backend calls stubbed via Maestro Mocks. Fixtures for on-chain / lightning state come from the regtest environment (see `../docs/regtest.md`).
- **Setup/teardown**: use `runScript` to reset wallet state and seed fixtures.

## Running

```sh
# Whole suite (starts the helper servers, then runs suite.yaml in order)
shared/flows/test_suite.sh
shared/flows/test_suite.sh --device "iPhone 15"   # extra args pass to maestro

# The same suite on Android (emulator or phone). --boot starts the bittr-gapi AVD,
# --install builds and installs the regtest app first (node settings from
# ~/.bittr/android-regtest.env — never committed). Single flows work too.
shared/flows/test_suite_android.sh --boot --install --keep-going
shared/flows/test_suite_android.sh features/receive.yaml
shared/flows/test_suite_android.sh --device <serial> --from bitcoin_map

# Single flow — needs APP_ID, see "App id" below
maestro test --env APP_ID=com.bittr.bittr-regtest \
             shared/flows/onboarding/fresh_install.yaml
```

Don't run `maestro test shared/flows/` to get the whole suite: a folder run
executes flows in alphabetical order with no dependency awareness, but the
feature flows deliberately share wallet state and several are destructive
(`send_onchain_all` drains the onchain balance; `wrong_pin` / `remove_wallet`
/ `forgot_pin_remove_wallet` wipe the wallet). `suite.yaml` is a hand-ordered orchestrator that runs them so
dependencies hold and the wipes come last; `test_suite.sh` wraps it, starting
the `push`/`clipboard` helper servers (which Maestro can't start itself) and
passing the `MNEMONIC` env that `forgot_pin` needs. A failure aborts the suite
at that flow — run the individual flow above to debug.

### The remove-wallet channel-close arc

`features/remove_wallet.yaml` branches on whether the wallet has an open
Lightning channel, and in `suite.yaml` the channel branch can never fire: the
flow runs last, right after `restore_wallet.yaml` re-creates a wallet with no
channel, so the guard is always false. Seven screenshots
(`remove_wallet/04`–`09b` — the close-connection warnings, the on-chain close
and its confirmation popup) are therefore unreachable in suite order, however
often the suite runs.

Reordering isn't the fix — `remove_wallet` wipes the wallet, so moving it
earlier strands every flow after it. Instead the arc has its own pass, which
builds a funded, channelled wallet first:

```sh
shared/flows/test_suite.sh suite_remove_wallet_channel.yaml
```

Destructive and self-contained: it wipes app data at the start and ends on
Signup1 with no wallet. Run it on its own, not interleaved with `suite.yaml`.
### App id

No flow names an app id. Every one of them declares `appId: ${APP_ID}` and the
runner supplies the value, because the id is the one thing that legitimately
differs between the two platforms:

| | app id | supplied by |
|---|---|---|
| iOS debug | `com.bittr.bittr-regtest` | `test_suite.sh` (default; override with `APP_ID=…`) |
| Android debug | `com.bittr.android.regtest` | `test_suite_android.sh` locally; `.github/workflows/android-maestro.yml` → `android/scripts/ci-smoke.sh` in CI |

Android `applicationId`s cannot contain hyphens, which is the entire reason the
two differ. Parameterising it is what lets the **same flow file** run on both — a
shared flow and its Android twin used to be two files that drifted apart.

**It has to be `--env`.** A shell variable named `APP_ID` never reaches the flow:
Maestro forwards shell vars into a flow's scope only when the name starts with
`MAESTRO_`, and it does not strip the prefix, so there is no shell name that can
set `${APP_ID}`. `APP_ID=… maestro test …` and `export APP_ID=…` look right and
resolve to nothing — two Android READMEs documented that form until BIT-143. (The
`APP_ID=…` override in the table above is a different thing: that is `test_suite.sh`
reading a shell variable and passing it on as `--env` itself.)

`shared/flows/check_app_ids.py` (run in the Android CI build job, seconds in) fails
the build if a literal id reappears in a flow. It also catches the subtler form,
a hardcoded default inside an `evalScript`; a runner that invokes a flow without
supplying the id; and — since BIT-143 — any *documented* invocation that omits it,
which covers the `# Run:` header on each flow and the command blocks in the
READMEs. Those are copy-pasted, so they are run, so they are checked. It matches on
the `--env`/`-e` flag rather than on the name `APP_ID`, which is what makes it see
the shell-variable form above.

There is a second variable, `EVIL_APP_ID`, for the `Debug-EvilBoltz` build the
`--evil` flows tamper with. That is a second *app*, not a second platform: the
evil flows onboard it alongside the regtest app, so it cannot share `APP_ID` —
pointing `APP_ID` at Android would otherwise make them unrunnable. `test_suite.sh`
defaults it; running an evil flow by hand needs it passed:

```sh
maestro test --env APP_ID=com.bittr.bittr-regtest \
             --env EVIL_APP_ID=com.bittr.bittr-evil \
             shared/flows/features/evil_boltz_wrong_invoice.yaml
```

One directive in the shared flows is iOS-only — `clearKeychain`, on the
`launchApp` in the fresh-install flows. It is deliberately **not** guarded per
platform: Maestro's `AndroidDriver` implements it as an empty method, so it costs
nothing there, and it is the only no-op in that driver (nothing in it throws
"unsupported"). Every other directive these flows use is implemented on both.

### Push notifications

Flows that exercise incoming-payment alerts (`features/buy_more.yaml`) need a fake APNS push delivered to the simulator. Maestro's JS sandbox can't shell out, so a local helper bridges the gap:

```sh
# In a separate terminal, before running the flow:
node shared/flows/scripts/push_server.js
```

The flow then POSTs the payload to `http://localhost:8888/push`, which `xcrun simctl push`'s it to the booted simulator.

### Forgot PIN

`features/forgot_pin.yaml` exercises the "Forgot PIN" recovery path. The flow has to type the wallet's 12-word mnemonic on the RestoreVC screen, and Maestro's JS sandbox can't read it out of the simulator on its own — pass it in via env var:

```sh
maestro test --env APP_ID=com.bittr.bittr-regtest \
             --env MNEMONIC="word1 word2 ... word12" \
             shared/flows/features/forgot_pin.yaml
```

Use the same mnemonic the wallet was set up with (the one happy_path_wallet generated during onboarding). `parse_mnemonic.js` validates the count and splits the words into `output.words[1..12]`.

### Inactivity lockout

`features/inactivity_lock.yaml` backgrounds the app and comes back in by tapping
the home screen icon, because that is the only way to *resume* an app under
Maestro — `launchApp` stops and restarts it, and a cold launch shows the PIN
screen whether the lockout works or not.

Maestro can't address the home screen by name (its selectors query the app under
test, which by then is SpringBoard), so the tap is a coordinate: `62%,25%` —
**row 2, column 3** on the iPhone 15 simulator these flows always use, where
"bittr regtest" sits by default. `maestro-driver-iOS` installs itself into column
4, after it, so the position holds for the duration of a run.

That ordering only survives while the app is not reinstalled. A `clearState`
launch reinstalls it, and iOS then re-places its icon *after* the driver's —
bittr lands in column 4 and the tap misses. That is why the no-wallet branch
provisions with `happy_path_wallet` + Skip instead of
`fresh_install_skip_signup`: no `launchApp`, no reinstall, icon stays in column
3. Keep it that way if you edit the flow.

Before running it the first time on a fresh simulator, glance at the home screen
and check bittr is in row 2 column 3; installing other apps alongside it shifts
the grid. If it has moved, either move it back or update the `tapOn: point` in
the flow. A wrong coordinate taps wallpaper, and the flow then fails at the final
gate rather than doing any damage.

It runs against either starting state: with a wallet on the simulator it unlocks,
and with none it creates one in place (`happy_path_wallet` + Skip). Nothing is
cleared in either branch, so the flow is non-destructive either way, and both
leave the PIN at 1234.

Two other things worth knowing:

- It takes over two minutes, nearly all of it `scripts/sleep.js` spinning the
  host CPU. It is deliberately not in `suite.yaml`.
- Across a two-minute background iOS may terminate the app under memory
  pressure. The tap would then cold-launch it, which also lands on the PIN
  screen — so a pass is good evidence rather than proof. A failure is
  unambiguous.

### Lightning send

`features/send_lightning.yaml` pays a normal invoice, a zero-amount invoice and a Lightning Address. All three targets are server-side now — the two invoices are generated per run via the e2e endpoint (`scripts/request_invoice.js`, always fresh) and the address is the fixed e2e `e2ebittr@staging.getbittr.com` — so no env vars are needed. The flow also exercises the in-app **Paste** button, and Maestro can't write the OS clipboard itself (`copyTextFrom` only fills Maestro's own variable), so a bridge — the same pattern as `push_server.js` — puts the text on the simulator's clipboard:

```sh
# In a separate terminal, before running the flow:
node shared/flows/scripts/clipboard_server.js

maestro test --env APP_ID=com.bittr.bittr-regtest shared/flows/features/send_lightning.yaml
```

The flow sets `output.clipboardText` before each paste; `set_clipboard.js` POSTs it to the helper, which copies it on the Mac and on the booted simulator, then checks that the simulator holds it. During a run, the Mac clipboard holds the pasted text; the helper puts back its earlier text when it stops. iOS may show a one-off "Allow Paste" prompt — the flow accepts it automatically.

If a paste step fails with the helper's `verify` error (the simulator's clipboard still holds older text, often something the app copied itself), the simulator's clipboard has stopped taking text from the Mac. Restart the simulator (Device → Restart, or `xcrun simctl shutdown booted && xcrun simctl boot <UDID>`) and run the flow again. The restart keeps the wallet; only the app stops.

## CI

Both platforms run on every PR. Both must pass; in-flight Android features are tracked on an allowlist in `../docs/parity.md`.
