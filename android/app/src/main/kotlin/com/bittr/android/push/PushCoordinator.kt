package com.bittr.android.push

import android.util.Log
import com.bittr.android.core.common.TestID
import com.bittr.android.core.network.BittrEnvironment
import com.bittr.android.core.network.BittrRequestSigner
import com.bittr.android.core.network.HtlcReady
import com.bittr.android.core.network.HttpClient
import com.bittr.android.core.network.LightningPayout
import com.bittr.android.core.network.OnchainPayout
import com.bittr.android.core.network.PendingPayouts
import com.bittr.android.core.push.PushEnvelope
import com.bittr.android.core.wallet.SyncStep
import com.bittr.android.core.wallet.WalletOverview
import com.bittr.android.core.wallet.WalletState
import java.util.UUID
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
 * ### Kept until acted on
 *
 * Each push is stored in [PushStore] and handled a second later, oldest first. A push whose id or content has
 * already arrived is not stored again, but still brings back a held payout whose alert has gone. A payout, swap or
 * Lightning address push waits until the one before it is done, and nothing starts during a wallet removal.
 *
 * ### Locked, then syncing, then ready
 *
 * Payouts and incoming payments wait silently while the wallet is locked, so the user can unlock quickly. Unlocking
 * with a push held shows `loading.syncingWallet` until the node runs, which is when a payout, an incoming payment or a
 * Lightning address request is handled; a swap update waits for the first finished sync. A payout then asks first,
 * unless it was confirmed on the Device screen, and only for its first attempt. An incoming payment and a Lightning
 * address request never ask, and bittr is told once the app is connected to its node. Information, expired and unknown pushes
 * open their card at once, and stay stored until it closes.
 *
 * ### Each payout once
 *
 * A payout request ignores every trigger while it runs, and a payout bittr has answered, or whose invoice has been
 * paid, is never requested again. Closing a payout's retry alert gives it up, and bittr offers it again through the
 * pending-payout check after the next sync. Each payout button carries its own payout, and does nothing once that
 * payout is no longer held. A site that releases its push shows its own alert first, so the next push waits for it.
 */
class PushCoordinator(
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val walletState: StateFlow<WalletState>,
    private val overview: StateFlow<WalletOverview>,
    // A removal, PIN reset or lockout removal under way: nothing starts until it ends.
    private val removalIsUnderWay: StateFlow<Boolean>,
    private val signer: BittrRequestSigner,
    private val node: PushNode,
    private val http: HttpClient,
    private val environment: BittrEnvironment,
    private val depositCodes: DepositCodeSource,
    private val swapHandler: SwapPushHandler?,
    private val lnurlHandler: LnurlPushHandler?,
    private val payoutSwap: PayoutSwapLauncher?,
    private val store: PushStore = PushStore(),
    // Payouts bittr has finished, which its pending-payout list may still name.
    private val processedPayouts: () -> Set<String> = { emptySet() },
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

    // iOS `lightningNotification`: a push leaving this slot has been acted on.
    private var pending: WaitingPush? = null
        set(value) {
            val old = field
            field = value
            if (old != null && old.id != value?.id) store.forgetPush(old.id)
            if (value == null) handleWaitingPushes()
        }

    // iOS `wasNotified`: confirmed in a pending-payout alert, so it needs no other. Kept for this process only.
    private val notifiedKeys = mutableSetOf<String>()

    // The information, expired or unknown push whose card is open: stored until it closes.
    private var questionPush: String? = null

    private var handlingWaitingPushes = false
    private var handleWaitingPushesAgain = false

    /** iOS `isHandlingIncomingHTLC`. */
    private var handlingHtlc = false

    /**
     * An incoming HTLC waiting for the unlock and the running node. Its own slot rather than [pending], so it never
     * takes the place of a payout whose alert is still up.
     */
    private var htlcWaiting = false

    private var handlingPayout = false

    // iOS `pendingNotificationId`: the payout the channel-full alert's buttons are for.
    private var channelFullPayout: String? = null

    private var loading: PushLoading? = null

    // iOS `deferredPresentation`: a channel-full choice made over the PIN pad, carried out once signed in and synced.
    private var afterSignIn: (() -> Unit)? = null

    private var resultAfterUnlock: PushAlert? = null

    private val signedIn: Boolean get() = walletState.value == WalletState.Ready
    private val synced: Boolean get() = overview.value.hasSynced
    private val nodeRuns: Boolean get() = overview.value.nodeRuns
    private val nothingShown: Boolean get() = _uiState.value.alert == null && loading == null
    private val syncingCardIsUp: Boolean get() = loading?.testTag == TestID.Loading.syncingWallet

    init {
        // Also the pushes stored before this process started.
        scope.launch {
            removalIsUnderWay.collect { if (!it) handleWaitingPushes() }
        }
        scope.launch {
            var wasSignedIn = signedIn
            var wasSynced = synced
            var nodeRan = nodeRuns
            combine(walletState, overview) { state, wallet -> Triple(state == WalletState.Ready, wallet.hasSynced, wallet.nodeRuns) }
                .distinctUntilChanged()
                .collect { (nowSignedIn, nowSynced, nodeRunsNow) ->
                    val waiting = pending
                    val htlc = htlcWaiting
                    if (wasSignedIn && !nowSignedIn) hideSyncingCard()
                    if (nowSignedIn != wasSignedIn) publishLoading()
                    if (wasSignedIn && !nowSignedIn) {
                        // iOS `lockForReauthentication`: nothing left on screen can be tapped past the PIN pad.
                        questionPush = null
                        // An alert that only reports a result is shown again after the unlock.
                        resultAfterUnlock = _uiState.value.alert?.takeIf { alert -> alert.buttons.all { it.onClick == null } }
                        _uiState.update { it.copy(question = null, alert = null) }
                    }
                    if (nowSignedIn && !wasSignedIn) {
                        resultAfterUnlock?.let { result -> _uiState.update { if (it.alert == null) it.copy(alert = result) else it } }
                        resultAfterUnlock = null
                    }
                    val handledReceive = nowSignedIn && nodeRunsNow && !(wasSignedIn && nodeRan) && handleHeldReceives()
                    // A receive held behind an alert is handled when that alert closes, so it needs no card.
                    val waitsForSync = !nodeRunsNow || waiting?.envelope is PushEnvelope.Swap || afterSignIn != null
                    if ((waiting != null || htlc) && nowSignedIn && !wasSignedIn && !nowSynced && !handledReceive && waitsForSync) {
                        // lowerPinView: a push will be handled once the node runs, or the wallet has synced.
                        showLoading(TestID.Loading.syncingWallet, PushStrings.SYNCING_WALLET_3)
                    }
                    if (nowSignedIn && nowSynced && !(wasSignedIn && wasSynced)) {
                        // finalizeSync: a push held for the sync is handled now, even with the syncing card still up.
                        val choice = afterSignIn?.also { afterSignIn = null }
                        choice?.invoke()
                        if (htlcWaiting) handleHtlc()
                        // A channel-full choice made over the PIN pad has just been carried out for this payout.
                        val choiceWasForWaitingPayout = choice != null && (waiting?.envelope as? PushEnvelope.LightningPayout)?.notificationId == channelFullPayout
                        // Not a push whose alert or card is already up.
                        val stillHeld = pending?.takeIf { it.envelope is PushEnvelope.Swap || nothingShown || syncingCardIsUp }
                        if (!choiceWasForWaitingPayout) stillHeld?.let(::handlePush)
                        handleWaitingPushes()
                        checkPendingPayout()
                    }
                    wasSignedIn = nowSignedIn
                    wasSynced = nowSynced
                    nodeRan = nodeRunsNow
                }
        }
    }

    // iOS `handleHeldReceives`: receiving needs the running node, not the sync. A swap update still waits for the sync.
    private fun handleHeldReceives(): Boolean {
        if (!signedIn || !nodeRuns || removalIsUnderWay.value) return false
        var handled = false
        if (htlcWaiting) {
            handleHtlc()
            if (handlingHtlc) return true
            handled = true
        }
        val held = pending
        if (held != null && held.envelope !is PushEnvelope.Swap && afterSignIn == null && (nothingShown || syncingCardIsUp)) {
            handlePush(held)
            handled = true
        }
        return handled
    }

    /** A decoded push, from FCM or the debug receiver. [id] is the message id when there is one. */
    fun receive(envelope: PushEnvelope, id: String? = null) {
        // Stored before FCM's callback returns, so a kill right after cannot lose it.
        val push = WaitingPush(id ?: UUID.randomUUID().toString(), clockMillis(), envelope)
        val stored = store.storeWaitingPush(push)
        log(if (stored) "Stored push ${envelope::class.simpleName}." else "Push ${envelope::class.simpleName} already received.")
        scope.launch {
            pause(HANDLE_DELAY_MILLIS)
            // Also for a repeat, which brings back a payout whose alert has gone.
            handleWaitingPushes()
        }
    }

    // Pending payout → Confirm: stored like a push, so it waits for a payout already being handled.
    fun handlePendingPayout(notificationId: String, amountMsats: Long) {
        scope.launch {
            val push = WaitingPush(UUID.randomUUID().toString(), clockMillis(), PushEnvelope.LightningPayout(notificationId, amountMsats))
            notifiedKeys += push.key
            store.storeWaitingPush(push, confirmedByUser = true)
            handleWaitingPushes()
        }
    }

    fun onAlertButton(button: PushAlertButton) {
        _uiState.update { it.copy(alert = null) }
        button.onClick?.invoke()
        handleWaitingPushes()
    }

    fun closeQuestion() {
        questionPush?.let(store::forgetPush)
        questionPush = null
        _uiState.update { it.copy(question = null) }
        handleWaitingPushes()
    }

    // bittr's latest payout still to be handled, or null without a node.
    suspend fun pendingPayout(): PendingPayouts.Outcome? = withContext(io) {
        val pubkey = signer.pubkey() ?: return@withContext null
        val timestamp = clockMillis() / 1_000
        val signature = signer.sign(PendingPayouts.message(pubkey, timestamp)) ?: return@withContext null
        val response = runCatching { http.execute(PendingPayouts.request(environment, timestamp, signature, pubkey)) }
            .getOrNull() ?: return@withContext PendingPayouts.Outcome.None
        log("GET notifications: ${PendingPayouts.describe(response)}")
        var skip = processedPayouts() + store.answeredPayouts()
        var outcome = PendingPayouts.parse(response, skip)
        // A payout whose invoice has been paid may still be listed; the one before it is offered instead.
        while (outcome is PendingPayouts.Outcome.Available && payoutIsAnswered(outcome.notificationId)) {
            skip = skip + outcome.notificationId
            outcome = PendingPayouts.parse(response, skip)
        }
        outcome
    }

    // iOS `performWalletReset`: nothing of the old wallet's pushes is kept for the next one.
    fun reset() {
        scope.launch {
            htlcWaiting = false
            handlingPayout = false
            channelFullPayout = null
            pending = null
            resultAfterUnlock = null
            hideLoading()
        }
    }

    fun waitingPayout(): String? = (pending?.envelope as? PushEnvelope.LightningPayout)?.notificationId

    // iOS `checkPaymentWithBittr`: bittr confirmed this payout's payment, so it's answered.
    fun payoutConfirmed(notificationId: String) {
        scope.launch { rememberAnsweredPayout(notificationId) }
    }

    // iOS `checkPendingPayout` after a sync: a payout bittr still holds, whose push was given up or never came.
    private fun checkPendingPayout() {
        val payoutIsUnderWay = { pending != null || handlingPayout || store.waitingPushes().any { it.envelope is PushEnvelope.LightningPayout } }
        if (payoutIsUnderWay() || removalIsUnderWay.value) return
        scope.launch {
            if (withContext(io) { depositCodes.firstDepositCode() }.isNullOrEmpty()) return@launch
            val payout = runCatching { pendingPayout() }.getOrNull() as? PendingPayouts.Outcome.Available ?: return@launch
            if (!signedIn || !nothingShown || payoutIsUnderWay() || removalIsUnderWay.value || payoutIsAnswered(payout.notificationId)) return@launch
            alert(
                TestID.Alert.pendingPayout,
                PushStrings.PENDING_PAYOUT,
                PushStrings.PENDING_PAYOUT_3,
                PushAlertButton(PushStrings.CANCEL, dismisses = true),
                PushAlertButton(PushStrings.CONFIRM, dismisses = false) { handlePendingPayout(payout.notificationId, payout.amountMsats) },
            )
        }
    }

    // Oldest first. A payout, swap or Lightning address push waits until the one before it is done.
    private fun handleWaitingPushes() {
        if (handlingWaitingPushes) {
            handleWaitingPushesAgain = true
            return
        }
        handlingWaitingPushes = true
        try {
            do {
                handleWaitingPushesAgain = false
                if (removalIsUnderWay.value) return
                // A held push whose alert has gone is shown again.
                pending?.takeIf { signedIn && !handlingPayout && nothingShown }?.let(::handlePush)
                for (push in store.waitingPushes()) {
                    if (push.id == pending?.id || push.id == questionPush) continue
                    if (push.envelope == PushEnvelope.HtlcIncoming && htlcWaiting) continue
                    if (push.waitsForPushBeforeIt && (pending != null || handlingPayout || signedIn && !nothingShown)) continue
                    handlePush(push)
                }
            } while (handleWaitingPushesAgain)
        } finally {
            handlingWaitingPushes = false
        }
    }

    private fun handlePush(push: WaitingPush) {
        log("Handling push ${push.envelope::class.simpleName}.")
        when (val envelope = push.envelope) {
            is PushEnvelope.LightningPayout -> handlePayout(push, envelope)
            // Bittr no longer holds the payment by then.
            PushEnvelope.HtlcIncoming -> if (clockMillis() - push.arrivedAtMillis < INCOMING_PAYMENT_HELD_MILLIS) handleHtlc()
            is PushEnvelope.Information ->
                question(push, envelope.headerText ?: PushStrings.OOPS, envelope.bodyText ?: PushStrings.BITTR_NOTIFICATION_FAIL)
            is PushEnvelope.HtlcExpired -> {
                // A later one may still be waiting.
                store.forgetIncomingPaymentPushes(push.arrivedAtMillis)
                htlcWaiting = htlcWaiting && store.waitingPushes().any { it.envelope == PushEnvelope.HtlcIncoming }
                question(push, envelope.headerText ?: PushStrings.HTLC_EXPIRED_TITLE, envelope.bodyText ?: PushStrings.HTLC_EXPIRED_BODY)
            }
            is PushEnvelope.Unknown -> question(push, PushStrings.OOPS, PushStrings.BITTR_NOTIFICATION_FAIL)
            is PushEnvelope.Swap -> handleSwap(push, envelope)
            is PushEnvelope.LightningAddress -> handleLightningAddress(push, envelope)
        }
        // A push still waiting for the PIN, the sync or the user stays stored.
        val asksQuestion = push.envelope is PushEnvelope.Information || push.envelope is PushEnvelope.HtlcExpired || push.envelope is PushEnvelope.Unknown
        val isWaiting = pending?.id == push.id || asksQuestion || (push.envelope == PushEnvelope.HtlcIncoming && htlcWaiting)
        if (!isWaiting) store.forgetPush(push.id)
    }

    // ---- Swap status (`HandlePaymentNotification.swift:602-650`). ----

    /**
     * `handleSwapNotificationFromBackground`: an alert over an open swap screen; locked, the
     * user is asked to sign in and the push is kept; syncing, it waits; synced, the latest swap's
     * status opens. Nothing here claims or refunds.
     */
    private fun handleSwap(push: WaitingPush, swap: PushEnvelope.Swap) {
        val handler = swapHandler
        if (handler == null) {
            log("No swap handler bound; swap push dropped.")
            return
        }
        if (signedIn && synced) hideSyncingCard()
        if (swap.swapId.isNullOrBlank()) {
            if (pending?.id == push.id) pending = null
            return
        }
        if (signedIn && handler.swapScreenOpen()) {
            log("A swap screen is already open; only alerting about the update.")
            pending = push
            scope.launch {
                val message = handler.anotherSwapUpdate(swap)
                if (!signedIn || pending?.id != push.id) return@launch
                // The alert first, so the next push waits for it.
                if (message != null) alert(null, PushStrings.EARLIER_SWAP_UPDATE, message, okay())
                pending = null
            }
            return
        }
        when {
            !signedIn -> {
                pending = push
                alert(null, PushStrings.SWAP_STATUS_UPDATE, PushStrings.PLEASE_SIGN_IN, okay())
            }
            !synced -> {
                pending = push
                showLoading(TestID.Loading.syncingWallet, PushStrings.SYNCING_WALLET_3)
            }
            else -> {
                // `handleSwapNotificationImmediately`.
                scope.launch { handler.onSwapPush(swap) }
                if (pending?.id == push.id) pending = null
                hideLoading()
            }
        }
    }

    // ---- Lightning payout (`HandlePaymentNotification.swift:13-37, 144-303`). ----

    private fun handlePayout(push: WaitingPush, payout: PushEnvelope.LightningPayout) {
        if (payoutIsAlreadyRunning()) return
        if (removalIsUnderWay.value) {
            log("Wallet is being removed; ignoring payout.")
            return
        }
        val notificationId = payout.notificationId
        if (notificationId != null && payoutIsAnswered(notificationId)) {
            log("bittr has already answered this payout; ignoring replay.")
            // A held payout may still show the syncing card.
            if (waitingPayout() == notificationId) hideLoading()
            stopWaitingForPayout(notificationId)
            return
        }
        pending = push
        if (signedIn && nodeRuns) hideSyncingCard()
        when {
            // No alert: let them unlock as quickly as possible.
            !signedIn -> Unit
            !nodeRuns -> showLoading(TestID.Loading.syncingWallet, PushStrings.SYNCING_WALLET_3)
            push.key !in notifiedKeys -> alert(
                TestID.Alert.payout,
                PushStrings.BITTR_PAYOUT,
                PushStrings.NEW_BITTR_PAYMENT,
                PushAlertButton(PushStrings.OKAY, dismisses = false) { triggerPayout(notificationId) },
            )
            else -> triggerPayout(notificationId)
        }
    }

    private fun payoutIsAlreadyRunning(): Boolean {
        if (handlingPayout) log("Payout already being handled; ignoring duplicate trigger.")
        return handlingPayout
    }

    private fun payoutIsStillWaiting(notificationId: String?): Boolean {
        val waiting = pending?.envelope is PushEnvelope.LightningPayout && waitingPayout() == notificationId &&
            notificationId?.let(::payoutIsAnswered) != true
        if (!waiting) log("This payout is no longer waiting; ignoring old button.")
        return waiting
    }

    // Answered by bittr, or paid through one of its invoices.
    private fun payoutIsAnswered(notificationId: String): Boolean =
        store.payoutWasAnswered(notificationId) || store.payoutInvoiceHashes(notificationId).any(node::paymentSucceeded)

    private fun rememberAnsweredPayout(notificationId: String) {
        store.rememberAnsweredPayout(notificationId)
        stopWaitingForPayout(notificationId)
    }

    private fun stopWaitingForPayout(notificationId: String) {
        store.forgetPayoutPushes(notificationId)
        if (waitingPayout() == notificationId) pending = null
    }

    private fun triggerPayout(notificationId: String?) {
        if (payoutIsAlreadyRunning() || !payoutIsStillWaiting(notificationId)) return
        // Anything after this first attempt asks the user again.
        pending?.let { notifiedKeys -= it.key }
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
                handleWaitingPushes()
            }
        }
    }

    private suspend fun facilitatePayout() {
        if (removalIsUnderWay.value) {
            log("Wallet is being removed; not starting payout.")
            hideLoading()
            return
        }
        val payout = pending?.envelope as? PushEnvelope.LightningPayout
        val notificationId = payout?.notificationId
        val amountMsat = payout?.amountMsats ?: 0L
        if (notificationId == null || amountMsat <= 0L) {
            hideLoading()
            pending = null
            alert(null, PushStrings.BITTR_PAYOUT, PushStrings.BITTR_PAYOUT_FAIL, close())
            return
        }
        if (payoutIsAnswered(notificationId)) {
            log("bittr has already answered this payout; not requesting it again.")
            hideLoading()
            rememberAnsweredPayout(notificationId)
            return
        }

        val pubkey = withContext(io) { signer.pubkey() }
        if (pubkey == null) {
            hideLoading()
            payoutRetryAlert(PushStrings.BITTR_PAYOUT_FAIL_2, notificationId)
            return
        }

        // The loading card stays up while the peer is (re)connected: the alert only comes once
        // every attempt has failed, as on iOS.
        if (!node.ensureConnectedToBittr()) {
            hideLoading()
            payoutRetryAlert(PushStrings.COULDNT_CONNECT, notificationId)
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

        // Its payment is recognised by this hash alone, and can settle before bittr's answer arrives.
        runCatching { onPayoutInvoice(invoice, notificationId) }.getOrNull()
            ?.let { store.rememberPayoutInvoice(it, notificationId) }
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
        hideLoading()
        when (outcome) {
            // The payment itself arrives through the node; there is nothing left to replay.
            is LightningPayout.Outcome.Paid -> Unit
            is LightningPayout.Outcome.ChannelFull -> channelFull(outcome, notificationId)
            is LightningPayout.Outcome.Processing -> alert(null, PushStrings.BITTR_PAYOUT, outcome.message, close())
            // Silent if the payout has arrived meanwhile.
            LightningPayout.Outcome.Unclear -> if (payoutIsStillWaiting(notificationId)) {
                payoutRetryAlert(PushStrings.BITTR_PAYOUT_RETRY, notificationId)
            }
            is LightningPayout.Outcome.TooLarge -> {
                alert(null, PushStrings.BITTR_PAYOUT, outcome.message, close())
                pending = null
            }
            is LightningPayout.Outcome.Error -> if ("try again" in outcome.message && pending != null) {
                payoutRetryAlert(outcome.message, notificationId)
            } else {
                alert(null, PushStrings.BITTR_PAYOUT, outcome.message, close())
                pending = null
            }
        }
    }

    // Close gives the payout up; bittr offers it again through the pending-payout check.
    private fun payoutRetryAlert(message: String, notificationId: String) = alert(
        null,
        PushStrings.BITTR_PAYOUT,
        message,
        close { stopWaitingForPayout(notificationId) },
        PushAlertButton(PushStrings.TRY_AGAIN, dismisses = false) {
            if (payoutIsAlreadyRunning() || !payoutIsStillWaiting(notificationId)) return@PushAlertButton
            showLoading(TestID.Loading.receivingPayment, PushStrings.RECEIVING_PAYMENT)
            launchPayout { facilitatePayout() }
        },
    )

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
            PushAlertButton(PushStrings.SWAP_AND_RECEIVE_INSTANTLY, dismisses = false) {
                swapForPayout(notificationId, suggested)
                stopWaitingForPayout(notificationId)
            },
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
        if (removalIsUnderWay.value || payoutIsAnswered(notificationId)) {
            log("Payout already answered, or the wallet is being removed; not requesting it on-chain.")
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
     * Node not started: wait. Node running: answer at once. The invoice is made and posted by [lnurlHandler].
     */
    private fun handleLightningAddress(push: WaitingPush, request: PushEnvelope.LightningAddress) {
        val handler = lnurlHandler
        val amountMsats = request.amountMsats?.takeIf { it > 0 }
        if (handler == null || amountMsats == null) {
            log("Lightning-address push not handled: ${if (handler == null) "no handler bound" else "no amount"}.")
            return
        }
        // The sign-in alert or the syncing card announced a request that was already held.
        val wasAnnounced = pending?.id == push.id
        pending = push
        val amount = PushStrings.PAYMENT_REQUEST_SIGN_IN.replace("<amount>", PushStrings.groupedSats(amountMsats))
        if (signedIn && nodeRuns) hideSyncingCard()
        when {
            !signedIn -> alert(TestID.Alert.paymentRequest, PushStrings.PAYMENT_REQUEST, amount, okay())
            !nodeRuns -> showLoading(TestID.Loading.syncingWallet, PushStrings.SYNCING_WALLET_3)
            else -> answerLightningAddress(request, handler, quietly = !wasAnnounced)
        }
    }

    private fun answerLightningAddress(push: PushEnvelope.LightningAddress, handler: LnurlPushHandler, quietly: Boolean) {
        if (!quietly) showLoading(null, PushStrings.GENERATING_INVOICE)
        pending = null
        scope.launch {
            val answered = withContext(io) { runCatching { handler.answer(push) }.getOrDefault(false) }
            if (!answered) {
                alert(TestID.Alert.paymentRequestFailed, PushStrings.PAYMENT_REQUEST_FAILED, PushStrings.PAYMENT_REQUEST_FAILED_2, okay())
            }
            if (!quietly) hideLoading()
        }
    }

    // ---- Incoming HTLC (`HandlePaymentNotification.swift:40-142`). ----

    private fun handleHtlc() {
        when {
            !signedIn -> htlcWaiting = true
            !nodeRuns -> {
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
        store.forgetIncomingPaymentPushes(clockMillis())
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
            hideLoading()
            throw e
        } catch (e: Exception) {
            htlcReadyFriendlyMessage(null)
        } finally {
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
        hideLoading()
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

    private fun question(push: WaitingPush, title: String, answer: String) {
        // One card at a time: the next waits until this one closes.
        if (questionPush != null && questionPush != push.id) return
        questionPush = push.id
        _uiState.update { it.copy(question = PushQuestion(title = title.lowercase(), answer = answer)) }
    }

    private fun showLoading(testTag: String?, message: String) {
        loading = PushLoading(testTag, message)
        publishLoading()
    }

    private fun hideLoading() {
        loading = null
        publishLoading()
        handleWaitingPushes()
    }

    // The push it waited for is shown now, so the next push isn't kept waiting behind it.
    private fun hideSyncingCard() {
        if (loading?.testTag != TestID.Loading.syncingWallet) return
        loading = null
        publishLoading()
    }

    private fun publishLoading() {
        _uiState.update { it.copy(loading = loading.takeIf { signedIn }) }
    }

    private fun alert(testTag: String?, title: String, message: String, vararg buttons: PushAlertButton) {
        _uiState.update { it.copy(alert = PushAlert(testTag, title, message, buttons.toList())) }
    }

    private fun close(onClick: (() -> Unit)? = null) = PushAlertButton(PushStrings.CLOSE, dismisses = true, onClick)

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

        /** bittr's answer for a payout that was already paid out: "This payment has already been processed." */
        private const val ALREADY_PROCESSED = "already been processed"
        const val HANDLE_DELAY_MILLIS = 1_000L
        private const val INVOICE_EXPIRY_SECS = 3_600
        private const val DEFAULT_SUGGESTED_SWAP_SATS = 50_000L
        private const val INCOMING_PAYMENT_HELD_MILLIS = 3_600_000L

        /** `htlcReadyFriendlyMessage(forCode:)`: backend codes never reach the alert. */
        fun htlcReadyFriendlyMessage(code: String?): String =
            if (code == "no_held_htlc") PushStrings.HTLC_NO_HELD else PushStrings.BITTR_PAYOUT_FAIL_2
    }
}

// A wallet that has synced has a running node, also in a build that publishes no node start.
private val WalletOverview.nodeRuns: Boolean get() = nodeStart == SyncStep.Done || hasSynced
