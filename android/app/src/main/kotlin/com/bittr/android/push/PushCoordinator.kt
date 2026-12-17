package com.bittr.android.push

import android.util.Log
import com.bittr.android.core.common.TestID
import com.bittr.android.core.network.BittrEnvironment
import com.bittr.android.core.network.BittrRequestSigner
import com.bittr.android.core.network.HtlcReady
import com.bittr.android.core.network.HttpClient
import com.bittr.android.core.network.LightningPayout
import com.bittr.android.core.network.OnchainPayout
import com.bittr.android.core.push.PushEnvelope
import com.bittr.android.core.wallet.WalletOverview
import com.bittr.android.core.wallet.WalletState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A card with a spinner — iOS `showLoading(id:message:)`. [testTag] sits on the card. */
data class PushLoading(val testTag: String?, val message: String)

/** One alert button, in iOS `buttons:` order, which is `alert.button.N` order. */
data class PushAlertButton(val label: String, val dismisses: Boolean, val onClick: (() -> Unit)? = null)

/** An alert — iOS `showAlert(id:title:message:buttons:)`. [testTag] sits on the card. */
data class PushAlert(val testTag: String?, val title: String, val message: String, val buttons: List<PushAlertButton>)

/** The Question card a push opens — iOS `launchQuestion`. [title] is already lowercased, as `addHeader` does. */
data class PushQuestion(val title: String, val answer: String)

data class PushUiState(
    val loading: PushLoading? = null,
    val alert: PushAlert? = null,
    val question: PushQuestion? = null,
)

/**
 * What a bittr push does once it reaches the app — iOS's `handleNotification`,
 * `CoreViewController.newNotification` and the handlers in `Notifications/`.
 *
 * ### Dedup, then a one-second delay
 *
 * A push is accepted only if the last accepted one had a different id (or none) **and**
 * is more than ten seconds old, exactly iOS's `CacheManager.getLastNotification()` test,
 * and is handled a second later. `notification_information.yaml` re-pushes until a card
 * opens, and relies on the window swallowing the early re-pushes.
 *
 * ### Locked, then syncing, then ready
 *
 * Payouts and incoming HTLCs are *pending* while the wallet is locked — no alert, so the
 * user can unlock quickly — and `wasNotified` records that the push, not the user,
 * started it. Unlocking with a push pending shows `loading.syncingWallet`
 * (`lowerPinView`), and the first finished sync re-dispatches it (`finalizeSync`), which
 * then skips the "you're receiving a payment" alert and goes straight to the payout.
 * An incoming HTLC never asks, locked or not: it goes straight to `loading.receivingPayment`, and
 * bittr is told once the app is connected to its node.
 * Information, expired and unknown pushes open their card at once, locked or not.
 *
 * The loading card is only drawn while unlocked, so it never blocks the PIN pad, and one
 * still loading at unlock comes back. The syncing card isn't kept at the lock: the unlock shows it
 * again when a push still waits for the sync.
 *
 * ### One payout at a time, and each once
 *
 * A payout request ignores every trigger while it runs, and a payout bittr has answered (paid,
 * already processed, or sent on-chain) is never requested again in this process. One bittr is still
 * paying stops waiting, so nothing resends it, but a new push for it is handled. Each
 * payout button carries its own payout, and does nothing once that payout is no longer the one waiting,
 * or, on the channel-full alert, once the wallet it was for is gone.
 */
class PushCoordinator(
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val walletState: StateFlow<WalletState>,
    private val overview: StateFlow<WalletOverview>,
    // iOS `walletIsBeingRemoved`: no payout starts while the wallet is being erased.
    private val walletIsBeingRemoved: StateFlow<Boolean>,
    private val signer: BittrRequestSigner,
    private val node: PushNode,
    private val http: HttpClient,
    private val environment: BittrEnvironment,
    private val depositCodes: DepositCodeSource,
    private val swapHandler: SwapPushHandler?,
    private val lnurlHandler: LnurlPushHandler?,
    private val payoutSwap: PayoutSwapLauncher?,
    /** Tells a payout's payment from any other incoming payment; see [BittrPayoutTracker]. */
    private val payoutTracker: BittrPayoutTracker = BittrPayoutTracker(),
    /** A payout notification that is finished — paid, or "already processed" by bittr. */
    private val onPayoutFinished: (notificationId: String) -> Unit = {},
    /**
     * The payout's invoice exists: its payment will be the payout, so the notification id is stored as
     * that payment's description now (iOS: `storeInvoiceDescription` once bittr confirms the payment).
     * Not left to the confirmation, which a race with the profit lookup could skip. Returns the
     * invoice's payment hash, by which the payout's payment is recognised.
     */
    private val onPayoutInvoice: (invoice: String, notificationId: String) -> String? = { _, _ -> null },
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val log: (String) -> Unit = { Log.i(TAG, it) },
) {

    private val _uiState = MutableStateFlow(PushUiState())
    val uiState: StateFlow<PushUiState> = _uiState.asStateFlow()

    private var lastAcceptedId: String? = null
    private var lastAcceptedAt: Long? = null

    /** iOS `lightningNotification`. */
    private var pending: PushEnvelope? = null

    /**
     * iOS `wasNotified`: a push arrived while the wallet was locked, so signing in was the consent
     * and payouts go ahead without the "you're receiving a payment" alert.
     *
     * **Kept for the wallet**, as on iOS (decision 19, Ruben 2026-09-15: "pay out silently"): once a push
     * has arrived while locked, later payment pushes pay out silently too, until the wallet is reset.
     */
    private var wasNotified = false

    /** iOS `isHandlingIncomingHTLC`. */
    private var handlingHtlc = false

    /**
     * An incoming HTLC waiting for unlock and sync. Its own slot rather than [pending], so it never
     * takes the place of a payout whose alert is still up.
     */
    private var htlcWaiting = false

    private var handlingPayout = false

    // iOS `payoutsAnsweredByBittr`: kept for the process, through a wallet reset too.
    private val answeredPayouts = mutableSetOf<String>()

    // iOS `pendingNotificationId`: the payout the channel-full alert's buttons are for.
    private var channelFullPayout: String? = null

    private var loading: PushLoading? = null

    // iOS `deferredPresentation`: a channel-full choice made over the PIN pad, carried out once signed in and synced.
    private var afterSignIn: (() -> Unit)? = null

    private var resultAfterUnlock: PushAlert? = null

    private val signedIn: Boolean get() = walletState.value == WalletState.Ready
    private val synced: Boolean get() = overview.value.hasSynced

    init {
        scope.launch {
            var wasSignedIn = signedIn
            var wasSynced = synced
            combine(walletState, overview) { state, wallet -> (state == WalletState.Ready) to wallet.hasSynced }
                .distinctUntilChanged()
                .collect { (nowSignedIn, nowSynced) ->
                    val waiting = pending
                    val htlc = htlcWaiting
                    if (wasSignedIn && !nowSignedIn && loading?.testTag == TestID.Loading.syncingWallet) loading = null
                    if (nowSignedIn != wasSignedIn) publishLoading()
                    if (wasSignedIn && !nowSignedIn) {
                        // iOS `lockForReauthentication`: nothing left on screen can be tapped past the PIN pad.
                        closeQuestion()
                        // An alert that only reports a result is shown again after the unlock.
                        resultAfterUnlock = _uiState.value.alert?.takeIf { alert -> alert.buttons.all { it.onClick == null } }
                        _uiState.update { it.copy(alert = null) }
                    }
                    if (nowSignedIn && !wasSignedIn) {
                        resultAfterUnlock?.let { result -> _uiState.update { if (it.alert == null) it.copy(alert = result) else it } }
                        resultAfterUnlock = null
                    }
                    if ((waiting != null || htlc) && nowSignedIn && !wasSignedIn && !nowSynced) {
                        // lowerPinView: a push will be handled once the wallet has synced.
                        showLoading(TestID.Loading.syncingWallet, PushStrings.SYNCING_WALLET_3)
                    }
                    if (nowSignedIn && nowSynced && !(wasSignedIn && wasSynced)) {
                        // finalizeSync: payout, HTLC, swap and LNURL pushes are replayed.
                        val choice = afterSignIn?.also { afterSignIn = null }
                        choice?.invoke()
                        if (htlc) handleHtlc()
                        // A channel-full choice made over the PIN pad has just been carried out for this payout.
                        val choiceWasForWaitingPayout = choice != null && (waiting as? PushEnvelope.LightningPayout)?.notificationId == channelFullPayout
                        if (waiting != null && !choiceWasForWaitingPayout) dispatch(waiting)
                    }
                    wasSignedIn = nowSignedIn
                    wasSynced = nowSynced
                }
        }
    }

    /** A decoded push, from FCM or the debug receiver. [id] is the message id when there is one. */
    fun receive(envelope: PushEnvelope, id: String? = null) {
        scope.launch {
            val now = clockMillis()
            val lastAt = lastAcceptedAt
            val fresh = lastAt == null ||
                ((lastAcceptedId == null || lastAcceptedId != id) && now - lastAt > DEDUP_WINDOW_MILLIS)
            if (!fresh) {
                log("Push already handled; ignoring ${envelope::class.simpleName}.")
                return@launch
            }
            lastAcceptedId = id
            lastAcceptedAt = now
            pause(HANDLE_DELAY_MILLIS)
            dispatch(envelope)
        }
    }

    /**
     * Device details → Pending payout → Confirm (`handlePendingPayout`): the payout bittr is
     * still holding, handled as if its push had been tapped — no "you're receiving a payment"
     * alert, straight to the payout.
     */
    fun handlePendingPayout(notificationId: String, amountMsats: Long) {
        scope.launch {
            wasNotified = true
            handlePayout(PushEnvelope.LightningPayout(notificationId, amountMsats))
        }
    }

    fun onAlertButton(button: PushAlertButton) {
        _uiState.update { it.copy(alert = null) }
        button.onClick?.invoke()
    }

    fun closeQuestion() {
        _uiState.update { it.copy(question = null) }
    }

    // iOS `performWalletReset`: nothing of the old wallet's pushes is kept for the next one.
    fun reset() {
        scope.launch {
            pending = null
            htlcWaiting = false
            handlingPayout = false
            wasNotified = false
            channelFullPayout = null
            resultAfterUnlock = null
            hideLoading()
        }
    }

    fun waitingPayout(): String? = (pending as? PushEnvelope.LightningPayout)?.notificationId

    // iOS `checkPaymentWithBittr`: bittr confirmed this payout's payment or new channel, so it's answered.
    fun payoutConfirmed(notificationId: String) {
        scope.launch { rememberAnsweredPayout(notificationId) }
    }

    private fun dispatch(envelope: PushEnvelope) {
        log("Handling push ${envelope::class.simpleName}.")
        when (envelope) {
            is PushEnvelope.LightningPayout -> handlePayout(envelope)
            PushEnvelope.HtlcIncoming -> handleHtlc()
            is PushEnvelope.Information ->
                question(envelope.headerText ?: PushStrings.OOPS, envelope.bodyText ?: PushStrings.BITTR_NOTIFICATION_FAIL)
            is PushEnvelope.HtlcExpired -> {
                htlcWaiting = false
                question(envelope.headerText ?: PushStrings.HTLC_EXPIRED_TITLE, envelope.bodyText ?: PushStrings.HTLC_EXPIRED_BODY)
            }
            is PushEnvelope.Unknown -> question(PushStrings.OOPS, PushStrings.BITTR_NOTIFICATION_FAIL)
            is PushEnvelope.Swap -> handleSwap(envelope)
            is PushEnvelope.LightningAddress -> handleLightningAddress(envelope)
        }
    }

    // ---- Swap status (`HandlePaymentNotification.swift:602-650`). ----

    /**
     * `handleSwapNotificationFromBackground`: an alert over an open swap screen; locked, the
     * user is asked to sign in and the push is kept; syncing, it waits; synced, the latest swap's
     * status opens. Nothing here claims or refunds.
     */
    private fun handleSwap(push: PushEnvelope.Swap) {
        val handler = swapHandler
        if (handler == null) {
            log("No swap handler bound; swap push dropped.")
            return
        }
        if (push.swapId.isNullOrBlank()) {
            if (pending === push) pending = null
            return
        }
        if (signedIn && handler.swapScreenOpen()) {
            log("A swap screen is already open; only alerting about the update.")
            if (pending === push) pending = null
            scope.launch {
                val message = handler.anotherSwapUpdate(push) ?: return@launch
                alert(null, PushStrings.EARLIER_SWAP_UPDATE, message, okay())
            }
            return
        }
        when {
            !signedIn -> {
                wasNotified = true
                pending = push
                alert(null, PushStrings.SWAP_STATUS_UPDATE, PushStrings.PLEASE_SIGN_IN, okay())
            }
            !synced -> {
                pending = push
                showLoading(TestID.Loading.syncingWallet, PushStrings.SYNCING_WALLET_3)
            }
            else -> {
                // `handleSwapNotificationImmediately`.
                if (pending === push) pending = null
                hideLoading()
                scope.launch { handler.onSwapPush(push) }
            }
        }
    }

    // ---- Lightning payout (`HandlePaymentNotification.swift:13-37, 144-303`). ----

    private fun handlePayout(push: PushEnvelope.LightningPayout) {
        if (payoutIsAlreadyRunning()) return
        if (walletIsBeingRemoved.value) {
            log("Wallet is being removed; ignoring payout.")
            return
        }
        if (push.notificationId in answeredPayouts) {
            log("bittr has already answered this payout; ignoring replay.")
            return
        }
        pending = push
        when {
            !signedIn -> wasNotified = true
            !synced -> showLoading(TestID.Loading.syncingWallet, PushStrings.SYNCING_WALLET_3)
            !wasNotified -> alert(
                null,
                PushStrings.BITTR_PAYOUT,
                PushStrings.NEW_BITTR_PAYMENT,
                PushAlertButton(PushStrings.OKAY, dismisses = false) { triggerPayout(push.notificationId) },
            )
            else -> triggerPayout(push.notificationId)
        }
    }

    private fun payoutIsAlreadyRunning(): Boolean {
        if (handlingPayout) log("Payout already being handled; ignoring duplicate trigger.")
        return handlingPayout
    }

    private fun payoutIsStillWaiting(notificationId: String?): Boolean {
        val current = pending as? PushEnvelope.LightningPayout
        val waiting = current != null && current.notificationId == notificationId && notificationId !in answeredPayouts
        if (!waiting) log("This payout is no longer waiting; ignoring old button.")
        return waiting
    }

    private fun rememberAnsweredPayout(notificationId: String) {
        answeredPayouts += notificationId
        stopWaitingForPayout(notificationId)
    }

    private fun stopWaitingForPayout(notificationId: String) {
        if ((pending as? PushEnvelope.LightningPayout)?.notificationId == notificationId) pending = null
    }

    private fun triggerPayout(notificationId: String?) {
        if (payoutIsAlreadyRunning() || !payoutIsStillWaiting(notificationId)) return
        showLoading(TestID.Loading.receivingPayment, PushStrings.RECEIVING_PAYMENT)
        launchPayout {
            pause(1_000)
            if (payoutIsStillWaiting(notificationId)) facilitatePayout() else hideLoading()
        }
    }

    private fun launchPayout(block: suspend () -> Unit) {
        handlingPayout = true
        scope.launch {
            try {
                block()
            } finally {
                handlingPayout = false
            }
        }
    }

    private suspend fun facilitatePayout() {
        if (walletIsBeingRemoved.value) {
            log("Wallet is being removed; not starting payout.")
            hideLoading()
            return
        }
        val push = pending as? PushEnvelope.LightningPayout
        val notificationId = push?.notificationId
        val amountMsat = push?.amountMsats ?: 0L
        if (notificationId == null || amountMsat <= 0L) {
            hideLoading()
            pending = null
            alert(null, PushStrings.BITTR_PAYOUT, PushStrings.BITTR_PAYOUT_FAIL, close())
            return
        }
        if (notificationId in answeredPayouts) {
            log("bittr has already answered this payout; not requesting it again.")
            hideLoading()
            rememberAnsweredPayout(notificationId)
            return
        }

        val pubkey = withContext(io) { signer.pubkey() }
        if (pubkey == null) {
            hideLoading()
            alert(null, PushStrings.BITTR_PAYOUT, PushStrings.BITTR_PAYOUT_FAIL_2, close(), retryPayout(notificationId))
            return
        }

        // The loading card stays up while the peer is (re)connected: the alert only comes once
        // every attempt has failed, as on iOS.
        if (!node.ensureConnectedToBittr()) {
            hideLoading()
            alert(
                null,
                PushStrings.BITTR_PAYOUT,
                PushStrings.COULDNT_CONNECT,
                close(),
                retryPayout(notificationId),
            )
            return
        }

        val invoice = withContext(io) { node.invoice(amountMsat, notificationId, INVOICE_EXPIRY_SECS) }
        val signature = invoice?.let { withContext(io) { signer.sign(notificationId) } }
        if (invoice == null || signature == null) {
            hideLoading()
            pending = null
            alert(null, PushStrings.BITTR_PAYOUT, PushStrings.BITTR_PAYOUT_FAIL, close())
            return
        }

        // Expected before the call: the payment can settle before bittr's answer arrives.
        payoutTracker.expect(notificationId, clockMillis())
        runCatching { onPayoutInvoice(invoice, notificationId) }.getOrNull()
            ?.let { payoutTracker.rememberInvoice(it, notificationId) }
        val outcome = withContext(io) {
            try {
                val response = http.execute(LightningPayout.request(environment, notificationId, invoice, signature, pubkey))
                log("POST payout/lightning (notification $notificationId) -> HTTP ${response.code}: ${redactedBody(response.body)}")
                LightningPayout.parse(response)
            } catch (e: Exception) {
                log("POST payout/lightning (notification $notificationId) failed: ${e.javaClass.simpleName}: ${e.message}")
                LightningPayout.Outcome.Unclear
            }
        }
        log("Payout outcome: ${outcome::class.simpleName}")
        val alreadyProcessed = outcome is LightningPayout.Outcome.Error && ALREADY_PROCESSED in outcome.message.lowercase()
        if (outcome is LightningPayout.Outcome.Paid || alreadyProcessed) onPayoutFinished(notificationId)
        if (outcome is LightningPayout.Outcome.Paid || alreadyProcessed) rememberAnsweredPayout(notificationId)
        // Nothing resends it by itself, but bittr can still ask again.
        if (outcome is LightningPayout.Outcome.Processing) stopWaitingForPayout(notificationId)
        // A processing payout's payment is still recognised by its invoice.
        if (outcome !is LightningPayout.Outcome.Paid) payoutTracker.stopExpecting(notificationId)
        hideLoading()
        when (outcome) {
            // The payment itself arrives through the node; there is nothing left to replay.
            is LightningPayout.Outcome.Paid -> Unit
            is LightningPayout.Outcome.ChannelFull -> channelFull(outcome, notificationId)
            is LightningPayout.Outcome.Processing -> alert(null, PushStrings.BITTR_PAYOUT, outcome.message, close())
            // Silent if the payout has arrived meanwhile.
            LightningPayout.Outcome.Unclear -> if (payoutIsStillWaiting(notificationId)) {
                alert(null, PushStrings.BITTR_PAYOUT, PushStrings.BITTR_PAYOUT_RETRY, close(), retryPayout(notificationId))
            }
            is LightningPayout.Outcome.TooLarge -> {
                alert(null, PushStrings.BITTR_PAYOUT, outcome.message, close())
                pending = null
            }
            is LightningPayout.Outcome.Error -> if ("try again" in outcome.message && pending != null) {
                alert(null, PushStrings.BITTR_PAYOUT, outcome.message, close(), retryPayout(notificationId))
            } else {
                alert(null, PushStrings.BITTR_PAYOUT, outcome.message, close())
                pending = null
            }
        }
    }

    private fun retryPayout(notificationId: String) = PushAlertButton(PushStrings.TRY_AGAIN, dismisses = false) {
        if (payoutIsAlreadyRunning() || !payoutIsStillWaiting(notificationId)) return@PushAlertButton
        showLoading(TestID.Loading.receivingPayment, PushStrings.RECEIVING_PAYMENT)
        launchPayout { facilitatePayout() }
    }

    /** `handleChannelFullWithSwapSuggestion`. */
    private fun channelFull(outcome: LightningPayout.Outcome.ChannelFull, notificationId: String) {
        channelFullPayout = notificationId
        val suggested = outcome.suggestedSwapSats.toLongOrNull() ?: DEFAULT_SUGGESTED_SWAP_SATS
        val recommendation = PushStrings.CHANNEL_FULL_SWAP_RECOMMENDATION.replace("<amount>", outcome.suggestedSwapSats)
        alert(
            null,
            PushStrings.INSUFFICIENT_FUNDS,
            "${outcome.message}\n\n$recommendation",
            PushAlertButton(PushStrings.RECEIVE_ONCHAIN, dismisses = false) { receiveOnchain(notificationId) },
            PushAlertButton(PushStrings.SWAP_AND_RECEIVE_INSTANTLY, dismisses = false) { swapForPayout(notificationId, suggested) },
        )
    }

    /** `swapAndPayForNotification`. */
    private fun swapForPayout(notificationId: String, suggested: Long) {
        if (!signedIn) {
            log("Swap for a payout while locked; waiting for the PIN.")
            afterSignIn = { swapForPayout(notificationId, suggested) }
            return
        }
        if (channelFullPayout != notificationId) return
        if (payoutSwap?.startSwapForPayout(notificationId, suggested) != true) {
            alert(
                null,
                PushStrings.INSUFFICIENT_FUNDS,
                PushStrings.SWAP_UNAVAILABLE,
                PushAlertButton(PushStrings.RECEIVE_ONCHAIN, dismisses = false) { receiveOnchain(notificationId) },
            )
        }
    }

    /** `receiveOnchainForNotification`. */
    private fun receiveOnchain(notificationId: String) {
        if (!signedIn) {
            log("Receive on-chain while locked; waiting for the PIN.")
            afterSignIn = { receiveOnchain(notificationId) }
            return
        }
        if (channelFullPayout != notificationId) {
            log("This payout is no longer waiting; ignoring old button.")
            return
        }
        if (payoutIsAlreadyRunning()) return
        if (notificationId in answeredPayouts) {
            log("bittr has already answered this payout; not requesting it on-chain.")
            return
        }
        showLoading(TestID.Loading.receivingPayment, PushStrings.RECEIVING_PAYMENT)
        launchPayout {
            val pubkey = withContext(io) { signer.pubkey() }
            val failure: String? = if (pubkey == null) {
                PushStrings.WALLET_NOT_SYNCED
            } else {
                withContext(io) {
                    val signature = signer.sign(notificationId)
                    if (signature == null) {
                        LightningPayout.NO_DATA
                    } else {
                        try {
                            val response = http.execute(OnchainPayout.request(environment, notificationId, signature, pubkey))
                            log("POST payout/onchain (notification $notificationId) -> HTTP ${response.code}: ${redactedBody(response.body)}")
                            OnchainPayout.parse(response)
                        } catch (e: Exception) {
                            log("POST payout/onchain (notification $notificationId) failed: ${e.javaClass.simpleName}: ${e.message}")
                            OnchainPayout.COULD_NOT_CONNECT
                        }
                    }
                }
            }
            hideLoading()
            if (failure == null) {
                rememberAnsweredPayout(notificationId)
                if (channelFullPayout == notificationId) channelFullPayout = null
                alert(null, PushStrings.ONCHAIN_PAYOUT_SCHEDULED, PushStrings.ONCHAIN_PAYOUT_SCHEDULED_2, okay())
            } else {
                alert(null, PushStrings.ERROR, PushStrings.ONCHAIN_PAYOUT_FAIL.replace("<message>", failure), okay())
            }
        }
    }

    // ---- Lightning address (`HandleLightningAddressNotification.swift:13-130`). ----

    /**
     * Someone is paying the user's Lightning address. Locked: ask them to sign in and keep the push.
     * Syncing: wait. Synced: ask [Cancel, Handle now], unless the push arrived while locked, in which
     * case signing in was the consent. The invoice is made and posted by [lnurlHandler].
     */
    private fun handleLightningAddress(push: PushEnvelope.LightningAddress) {
        val handler = lnurlHandler
        val amountMsats = push.amountMsats?.takeIf { it > 0 }
        if (handler == null || amountMsats == null) {
            log("Lightning-address push not handled: ${if (handler == null) "no handler bound" else "no amount"}.")
            return
        }
        pending = push
        val amount = PushStrings.PAYMENT_REQUEST_SIGN_IN.replace("<amount>", PushStrings.groupedSats(amountMsats))
        when {
            !signedIn -> {
                wasNotified = true
                alert(TestID.Alert.paymentRequest, PushStrings.PAYMENT_REQUEST, amount, okay())
            }
            !synced -> showLoading(TestID.Loading.syncingWallet, PushStrings.SYNCING_WALLET_3)
            wasNotified -> answerLightningAddress(push, handler)
            else -> alert(
                TestID.Alert.paymentRequest,
                PushStrings.PAYMENT_REQUEST,
                PushStrings.PAYMENT_REQUEST_HANDLE_NOW.replace("<amount>", PushStrings.groupedSats(amountMsats)),
                PushAlertButton(PushStrings.CANCEL, dismisses = true) { pending = null },
                PushAlertButton(PushStrings.HANDLE_NOW, dismisses = false) { answerLightningAddress(push, handler) },
            )
        }
    }

    private fun answerLightningAddress(push: PushEnvelope.LightningAddress, handler: LnurlPushHandler) {
        pending = null
        showLoading(null, PushStrings.GENERATING_INVOICE)
        scope.launch {
            val answered = withContext(io) { runCatching { handler.answer(push) }.getOrDefault(false) }
            hideLoading()
            if (!answered) {
                alert(TestID.Alert.paymentRequestFailed, PushStrings.PAYMENT_REQUEST_FAILED, PushStrings.PAYMENT_REQUEST_FAILED_2, okay())
            }
        }
    }

    // ---- Incoming HTLC (`HandlePaymentNotification.swift:40-142`). ----

    private fun handleHtlc() {
        when {
            !signedIn -> {
                htlcWaiting = true
                wasNotified = true
            }
            !synced -> {
                htlcWaiting = true
                showLoading(TestID.Loading.syncingWallet, PushStrings.SYNCING_WALLET_3)
            }
            handlingHtlc -> {
                log("Incoming HTLC already being handled; ignoring duplicate trigger.")
                htlcWaiting = false
            }
            else -> {
                // Also in the background, unlike iOS: the foreground service's node can take the payment (section 64).
                handlingHtlc = true
                triggerHtlcReady()
            }
        }
    }

    private fun triggerHtlcReady() {
        showLoading(TestID.Loading.receivingPayment, PushStrings.RECEIVING_PAYMENT)
        htlcWaiting = false
        scope.launch {
            pause(500)
            facilitateHtlcReady()
        }
    }

    private suspend fun facilitateHtlcReady() {
        // Whatever throws, the loading card and the lock go: a lock left set would ignore every later
        // incoming payment until a restart.
        val problem = try {
            htlcReadyProblem()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            htlcReadyFriendlyMessage(null)
        } finally {
            hideLoading()
            handlingHtlc = false
        }
        when (problem) {
            null -> Unit
            PushStrings.COULDNT_CONNECT -> {
                // Still waiting, so the next unlock tries again if the lock takes this alert away.
                htlcWaiting = true
                alert(
                    TestID.Alert.incomingPayment,
                    PushStrings.INCOMING_PAYMENT,
                    problem,
                    PushAlertButton(PushStrings.CLOSE, dismisses = true) { htlcWaiting = false },
                    PushAlertButton(PushStrings.TRY_AGAIN, dismisses = false) { handleHtlc() },
                )
            }
            else -> incomingPaymentAlert(problem)
        }
    }

    /** Tells bittr to send the held payment: what to tell the user, or null once it is on its way. */
    private suspend fun htlcReadyProblem(): String? {
        val depositCode = withContext(io) { depositCodes.firstDepositCode() }?.takeIf { it.isNotEmpty() }
            ?: return PushStrings.BITTR_PAYOUT_FAIL
        val pubkey = withContext(io) { signer.pubkey() } ?: return PushStrings.BITTR_PAYOUT_FAIL_2
        // bittr can only release the payment over a live peer connection.
        if (!node.ensureConnectedToBittr()) return PushStrings.COULDNT_CONNECT
        val timestamp = clockMillis() / 1_000
        val outcome = withContext(io) {
            val signature = signer.sign(HtlcReady.message(depositCode, timestamp))
            if (signature == null) {
                HtlcReady.Outcome.Failed(null)
            } else {
                HtlcReady.parse(http.execute(HtlcReady.request(environment, depositCode, timestamp, pubkey, signature)))
            }
        }
        return when (outcome) {
            // The payment completes through the node; no alert.
            HtlcReady.Outcome.Resumed -> null
            HtlcReady.Outcome.TimedOut -> PushStrings.BITTR_PAYOUT_FAIL
            is HtlcReady.Outcome.Failed -> htlcReadyFriendlyMessage(outcome.code)
        }
    }

    private fun incomingPaymentAlert(message: String) =
        alert(TestID.Alert.incomingPayment, PushStrings.INCOMING_PAYMENT, message, close())

    // ---- Presentation. ----

    private fun question(title: String, answer: String) {
        _uiState.update { it.copy(question = PushQuestion(title = title.lowercase(), answer = answer)) }
    }

    private fun showLoading(testTag: String?, message: String) {
        loading = PushLoading(testTag, message)
        publishLoading()
    }

    private fun hideLoading() {
        loading = null
        publishLoading()
    }

    private fun publishLoading() {
        _uiState.update { it.copy(loading = loading.takeIf { signedIn }) }
    }

    private fun alert(testTag: String?, title: String, message: String, vararg buttons: PushAlertButton) {
        _uiState.update { it.copy(alert = PushAlert(testTag, title, message, buttons.toList())) }
    }

    private fun close() = PushAlertButton(PushStrings.CLOSE, dismisses = true)

    /**
     * A response body for logcat: the first 500 characters, with the values of fields that carry
     * payment secrets or credentials blanked, so a failed payout can be diagnosed from the logs.
     */
    private fun redactedBody(body: String): String =
        body.replace(Regex("\"(pre_image|preimage|invoice|signature|token)\"\\s*:\\s*\"[^\"]*\""), "\"$1\":\"…\"")
            .take(500)
            .ifEmpty { "(empty body)" }

    private fun okay() = PushAlertButton(PushStrings.OKAY, dismisses = true)

    companion object {
        private const val TAG = "PushCoordinator"
        const val DEDUP_WINDOW_MILLIS = 10_000L

        /** bittr's answer for a payout that was already paid out: "This payment has already been processed." */
        private const val ALREADY_PROCESSED = "already been processed"
        const val HANDLE_DELAY_MILLIS = 1_000L
        private const val INVOICE_EXPIRY_SECS = 3_600
        private const val DEFAULT_SUGGESTED_SWAP_SATS = 50_000L

        /** `htlcReadyFriendlyMessage(forCode:)`: backend codes never reach the alert. */
        fun htlcReadyFriendlyMessage(code: String?): String =
            if (code == "no_held_htlc") PushStrings.HTLC_NO_HELD else PushStrings.BITTR_PAYOUT_FAIL_2
    }
}
