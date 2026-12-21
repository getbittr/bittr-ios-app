package com.bittr.android.events

import android.util.Log
import androidx.lifecycle.ViewModel
import com.bittr.android.core.swaps.SwapCoordinator
import com.bittr.android.core.swaps.SwapEvent
import com.bittr.android.core.wallet.WalletOverview
import com.bittr.android.core.wallet.WalletOverviewSource
import com.bittr.android.core.wallet.WalletService
import com.bittr.android.core.wallet.WalletState
import com.bittr.android.core.wallet.ldk.lightning.NodeEvent
import com.bittr.android.core.wallet.ldk.lightning.PaymentFailureReasonView
import com.bittr.android.di.WalletComposition
import com.bittr.android.push.PushCoordinator
import com.bittr.android.push.PushStore
import com.bittr.android.removal.WalletRemovalCoordinator
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A transaction to open, and whether as the bittr payout summary (`showConfetti`). */
data class TransactionRequest(
    val id: String,
    val confetti: Boolean = false,
    // Shown in the transaction's place when another screen is open over Home.
    val alertOverOtherScreens: PaymentAlert? = null,
)

/** iOS's `paymentfailed` alert, or the result of a payment whose Send was closed. */
data class PaymentAlert(val title: String, val message: String)

/**
 * What the confirmations ask bittr — `checkPaymentWithBittr` over `GET /transaction_info`.
 * `:app` binds it over the customer store; see `BittrConfirmationsModule`.
 */
interface BittrLookup {

    /** `CacheManager.getSentToBittr().contains(txid)`. */
    fun alreadySent(txId: String): Boolean

    /** bittr has already confirmed [txId] as a purchase or payout. */
    fun isPurchase(txId: String): Boolean

    /**
     * Send [txId] to `/transaction_info`, remember it was sent, and store what bittr returns.
     *
     * @return true when bittr returned exactly this transaction — iOS's
     *   `bittrApiTransactions.count == 1 && first.txId == paymentPreimage`.
     */
    suspend fun check(txId: String): Boolean

    /** `CacheManager.storeInvoiceDescription(preimage:desc:)`, keyed as the history reads descriptions. */
    fun storeDescription(key: String, description: String)

    /**
     * The purchase that funded a new channel, confirmed: kept as a row of Home's history, as iOS's
     * `launchTransactionVC` caches it (`storeLightningTransaction`) and adds it to the table.
     */
    fun rememberFunding(txId: String) = Unit

    object None : BittrLookup {
        override fun alreadySent(txId: String) = false
        override fun isPurchase(txId: String) = false
        override suspend fun check(txId: String) = false
        override fun storeDescription(key: String, description: String) = Unit
    }
}

/**
 * The transaction screen once a payment completes — iOS opens `TransactionViewController` from
 * wherever the user is when LDK reports `.paymentReceived` (`launchTransactionVC`) or
 * `.paymentSuccessful` (`addNewPaymentToTable`), and when a swap completes
 * (`openCompletedSwapTransaction`).
 *
 * A payment is looked for by its payment hash in the node's history, then shown as the row the
 * transaction screen reads. The row can lag the event — the node publishes after a sync — so the
 * lookup refreshes and retries, as iOS retries its swap lookup. A payment that belongs to a swap
 * is left to the swap, which opens the combined swap row once both legs are in (iOS:
 * `!isSwap, !isSwapPayment`).
 *
 * ### bittr payouts and purchases (`checkPaymentWithBittr`)
 *
 * A payment that pays one of the payout invoices ([PushStore], iOS's `payoutForInvoice`) is checked
 * with bittr before it opens: already sent to bittr → the payout summary straight away; otherwise,
 * three seconds later, `/transaction_info` — confirmed → the summary (with the notification id stored
 * as the payment's description), not confirmed → the ordinary transaction screen. A new channel
 * (`.channelPending`) is checked the same way with its funding transaction, and opens the summary of
 * the purchase that funded it only when bittr confirms. A confirmed payout no longer waits in the
 * push handler ([onPayoutConfirmed]).
 *
 * `.paymentFailed` raises iOS's `paymentfailed` alert with the reason, and a payment whose Send was
 * closed raises its result alert the same way.
 *
 * Nothing opens while the wallet is locked or during the 10-wrong-PIN removal: a transaction asked for
 * then waits until the wallet is unlocked, and is dropped with the wallet, as is a check that finishes
 * after the wallet is gone. An alert waits for the unlock too. A transaction is asked for once: Send's
 * own result and the node's event name the same payment.
 *
 * @param raw the node's overview, where a Lightning row still has its payment hash.
 * @param history the matched overview the transaction screen reads (descriptions and swaps applied).
 * @param refresh sync and take a reading, so a just-completed payment reaches [raw].
 * @param swapPayment hands a received payment to the swap it completes, if it is one; true when it
 *   was, and the swap opens its own transaction.
 * @param unlocked whether the wallet is unlocked; each unlock opens what waited behind the PIN pad.
 * @param onPayoutConfirmed bittr confirmed the payment or new channel of the payout with this notification id.
 */
class TransactionConfirmations(
    private val scope: CoroutineScope,
    nodeEvents: Flow<NodeEvent>,
    swapCompletions: Flow<String>,
    private val raw: StateFlow<WalletOverview>,
    private val history: StateFlow<WalletOverview>,
    private val refresh: suspend () -> Unit,
    private val canShow: () -> Boolean,
    private val removing: () -> Boolean = { false },
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val bittr: BittrLookup = BittrLookup.None,
    private val payouts: PushStore = PushStore(),
    private val log: (String) -> Unit = { runCatching { Log.i(TAG, it) } },
    private val swapPayment: (String) -> Boolean = { false },
    private val unlocked: Flow<Boolean> = emptyFlow(),
    private val onPayoutConfirmed: (notificationId: String) -> Unit = {},
    // iOS `lightningNotification`: the payout a push is waiting to request, which a new channel may already have delivered.
    private val waitingPayout: () -> String? = { null },
) {

    private val _requests = MutableSharedFlow<TransactionRequest>(extraBufferCapacity = REQUEST_BUFFER)

    /** Transactions to open, in the matched history's terms. */
    val requests: SharedFlow<TransactionRequest> = _requests.asSharedFlow()

    private val _paymentAlert = MutableStateFlow<PaymentAlert?>(null)

    /** The `paymentfailed` or payment result alert on screen, if any. */
    val paymentAlert: StateFlow<PaymentAlert?> = _paymentAlert.asStateFlow()

    // The alert on screen first, then the ones that came in before it was closed.
    private val paymentAlerts = ArrayDeque<PaymentAlert>()

    private val asked = ArrayDeque<String>()

    private val waiting = ArrayDeque<TransactionRequest>()

    private var wallet = 0

    private val _transactionScreenOpen = MutableStateFlow(false)

    /**
     * A transaction screen is on top. iOS presents `TransactionViewController` modally over `CoreViewController`,
     * where `AlertManager` adds its alerts, so an alert raised while it is up sits behind it until it closes.
     */
    val transactionScreenOpen: StateFlow<Boolean> = _transactionScreenOpen.asStateFlow()

    fun onTransactionScreen(open: Boolean) {
        _transactionScreenOpen.value = open
    }

    init {
        scope.launch {
            nodeEvents.collect { event ->
                when (event) {
                    // iOS: `isSwapPayment` → `openCompletedSwapTransaction`, straight from the event.
                    is NodeEvent.PaymentReceived ->
                        if (!runCatching { swapPayment(event.paymentHash) }.getOrDefault(false)) {
                            scope.launch { openReceived(event.paymentHash) }
                        }
                    is NodeEvent.PaymentSuccessful -> scope.launch { openPayment(event.paymentHash) }
                    is NodeEvent.ChannelPending -> scope.launch { openFunding(event.fundingTxId) }
                    is NodeEvent.PaymentFailed -> paymentFailed(event.reason)
                    is NodeEvent.ChannelClosed -> Unit
                }
            }
        }
        scope.launch { swapCompletions.collect { request(TransactionRequest(it)) } }
        scope.launch {
            unlocked.collect { isUnlocked ->
                if (!isUnlocked) return@collect
                val held = waiting.toList()
                waiting.clear()
                held.forEach(::request)
            }
        }
    }

    fun openOverHome(id: String, alertTitle: String, alertMessage: String) {
        scope.launch { request(TransactionRequest(id, alertOverOtherScreens = PaymentAlert(alertTitle, alertMessage))) }
    }

    // Held through a lock, as the screen shows the alert only while the wallet is unlocked.
    fun showAlert(title: String, message: String) {
        if (removing()) return
        addPaymentAlert(PaymentAlert(title, message))
    }

    private fun addPaymentAlert(alert: PaymentAlert) = synchronized(paymentAlerts) {
        paymentAlerts.addLast(alert)
        _paymentAlert.value = paymentAlerts.first()
    }

    fun dismissPaymentAlert(alert: PaymentAlert) = synchronized(paymentAlerts) {
        if (paymentAlerts.firstOrNull() === alert) paymentAlerts.removeFirst()
        _paymentAlert.value = paymentAlerts.firstOrNull()
    }

    /**
     * The wallet is gone: forget which transactions were already opened (the next wallet's ids are
     * new), drop those waiting behind the PIN pad, the old wallet's checks still running and a
     * payment alert about it. On the scope that owns [asked].
     */
    fun reset() {
        scope.launch {
            wallet++
            asked.clear()
            waiting.clear()
            synchronized(paymentAlerts) {
                paymentAlerts.clear()
                _paymentAlert.value = null
            }
        }
    }

    internal sealed interface Lookup {
        data object NotYet : Lookup
        data object SwapPayment : Lookup
        data class Row(val id: String) : Lookup
    }

    /** Where the payment with [paymentHash] is in the history the screen reads, if it is there yet. */
    internal fun lookup(paymentHash: String): Lookup {
        val leg = raw.value.transactions.firstOrNull { it.paymentHash.equals(paymentHash, ignoreCase = true) }
            ?: return Lookup.NotYet
        val rows = history.value.transactions
        val mergedIntoSwap = rows.any { row ->
            row.id != leg.id && row.swap?.let { it.lightningId == leg.id || it.onchainId == leg.id } == true
        }
        if (mergedIntoSwap) return Lookup.SwapPayment
        val row = rows.firstOrNull { it.id == leg.id } ?: return Lookup.NotYet
        if (row.swap != null || row.description?.startsWith("Swap ") == true) return Lookup.SwapPayment
        return Lookup.Row(row.id)
    }

    /** The payment's row once it is in the history, retrying while the wallet catches up. */
    private suspend fun findRow(paymentHash: String): Lookup {
        for (wait in RETRY_WAITS_MS) {
            if (wait > 0) pause(wait)
            runCatching { refresh() }
            val found = lookup(paymentHash)
            if (found != Lookup.NotYet) return found
        }
        return Lookup.NotYet
    }

    private suspend fun openPayment(paymentHash: String) {
        val since = wallet
        val found = findRow(paymentHash) as? Lookup.Row ?: return
        request(TransactionRequest(found.id), since)
    }

    /** `.paymentReceived`: a bittr payout is checked with bittr first; anything else opens as it is. */
    private suspend fun openReceived(paymentHash: String) {
        val notificationId = payouts.payoutFor(paymentHash)
        val since = wallet
        val lookup = findRow(paymentHash)
        val found = lookup as? Lookup.Row
        log("Payment received: ${lookup::class.simpleName}, payout: ${notificationId != null}")
        if (found == null || since != wallet) return
        if (notificationId == null) {
            request(TransactionRequest(found.id), since)
            return
        }
        checkWithBittr(
            txId = found.id,
            inHistory = true,
            otherwise = TransactionRequest(found.id),
            since = since,
            onPurchase = {
                bittr.storeDescription(paymentHash, notificationId)
                onPayoutConfirmed(notificationId)
            },
        )
    }

    /** `.channelPending`: the purchase that funded the new channel, once bittr confirms it. */
    private suspend fun openFunding(fundingTxId: String) {
        // Only a payout whose request has gone out can have opened it.
        val notificationId = waitingPayout()?.takeIf { payouts.payoutInvoiceHashes(it).isNotEmpty() }
        checkWithBittr(
            txId = fundingTxId,
            inHistory = false,
            otherwise = null,
            since = wallet,
            onPurchase = {
                bittr.rememberFunding(fundingTxId)
                // A new channel doesn't prove which payout it's for; that payout's payment does.
                notificationId?.let { bittr.storeDescription(fundingTxId, it) }
            },
        )
    }

    /**
     * `checkPaymentWithBittr(paymentPreimage:paymentDetails:isFundingTransaction:payoutId:)`.
     *
     * @param inHistory the transaction is a row of this wallet's history, which iOS looks it up in
     *   when bittr already knows it. The funding transaction is not; bittr's stored record stands in.
     * @param otherwise what opens when bittr doesn't confirm it (iOS: the payment details, if any).
     * @param since the wallet the check is for; nothing is stored or opened once it is gone.
     * @param onPurchase it is a purchase bittr confirmed, now or on an earlier check — whether or not
     *   the screen can open, since iOS adds the row to Home either way.
     */
    private suspend fun checkWithBittr(
        txId: String,
        inHistory: Boolean,
        otherwise: TransactionRequest?,
        since: Int,
        onPurchase: () -> Unit = {},
    ) {
        val sent = bittr.alreadySent(txId)
        log("bittr check: already sent $sent, purchase ${bittr.isPurchase(txId)}, in history $inHistory")
        if (sent) {
            if (bittr.isPurchase(txId)) {
                onPurchase()
                request(TransactionRequest(txId, confetti = true), since)
                return
            }
            if (!inHistory) return
            // Sent, but bittr didn't know it as a purchase. `AppProfits` sends a payment to bittr the
            // moment it reaches the history, which can be before bittr has recorded the payout — so
            // ask again after the delay rather than open the summary without its description.
        }
        pause(BITTR_CHECK_DELAY_MS)
        val confirmed = runCatching { bittr.check(txId) }
            .onFailure { log("bittr check failed: ${it.javaClass.simpleName}: ${it.message}") }
            .getOrDefault(false)
        log("bittr check: confirmed $confirmed")
        if (since != wallet) return
        if (confirmed) {
            onPurchase()
            request(TransactionRequest(txId, confetti = true), since)
        } else if (otherwise != null) {
            request(otherwise, since)
        }
    }

    private fun paymentFailed(reason: PaymentFailureReasonView?) {
        if (!canShow()) return
        val reasonText = reason?.let(::reasonWords).orEmpty()
        addPaymentAlert(
            PaymentAlert(
                title = PAYMENT_FAILED,
                message = PAYMENT_FAILED_2.replace("<reason>", if (reasonText.isEmpty()) "" else " $reasonText."),
            ),
        )
    }

    private fun request(request: TransactionRequest, since: Int = wallet) {
        if (since != wallet || request.id in asked) return
        if (!canShow()) {
            if (waiting.none { it.id == request.id }) waiting.addLast(request)
            while (waiting.size > REQUEST_BUFFER) waiting.removeFirst()
            return
        }
        asked.addLast(request.id)
        while (asked.size > REMEMBERED) asked.removeFirst()
        _requests.tryEmit(request)
    }

    internal companion object {
        const val TAG = "TxConfirmations"
        /** An immediate look, a quick second one for the matched history to catch up, then iOS's 5 s. */
        val RETRY_WAITS_MS = listOf(0L, 1_000L, 5_000L, 5_000L)
        const val REMEMBERED = 16
        const val REQUEST_BUFFER = 8

        /** `DispatchQueue.global().asyncAfter(deadline: .now() + 3)` before `/transaction_info`. */
        const val BITTR_CHECK_DELAY_MS = 3_000L

        /** `paymentfailed`. */
        const val PAYMENT_FAILED = "Payment failed"

        /** `paymentfailed2`. */
        const val PAYMENT_FAILED_2 =
            "Your Lightning payment didn't go through.<reason>\n\nLightning payments can fail when the receiver is offline or doesn't have the app open, when their wallet doesn't have enough receiving capacity, when there's no affordable route through the network, or when the invoice has expired. Try again later or ask the receiver to open their app."

        /** The reason ids iOS looks up; `noReason` has no dictionary entry, so no reason is shown. */
        fun reasonWords(reason: PaymentFailureReasonView): String = when (reason) {
            PaymentFailureReasonView.RecipientRejected -> "Recipient rejected"
            PaymentFailureReasonView.UserAbandoned -> "User abandoned"
            PaymentFailureReasonView.RetriesExhausted -> "Retries exhausted"
            PaymentFailureReasonView.PaymentExpired -> "Payment expired"
            PaymentFailureReasonView.RouteNotFound -> "Route not found"
            PaymentFailureReasonView.UnexpectedError -> "Unexpected error"
            PaymentFailureReasonView.UnknownRequiredFeatures -> "Unknown required features"
            PaymentFailureReasonView.InvoiceRequestExpired -> "Invoice request expired"
            PaymentFailureReasonView.InvoiceRequestRejected -> "Invoice request rejected"
            PaymentFailureReasonView.BlindedPathCreationFailed -> "Blinded path creation failed"
        }
    }
}

@Module
@InstallIn(SingletonComponent::class)
object TransactionConfirmationsModule {

    @Provides
    @Singleton
    fun provideTransactionConfirmations(
        composition: WalletComposition,
        history: WalletOverviewSource,
        wallet: WalletService,
        removal: WalletRemovalCoordinator,
        swaps: SwapCoordinator,
        bittr: BittrLookup,
        payouts: PushStore,
        push: PushCoordinator,
    ): TransactionConfirmations = TransactionConfirmations(
        // Main, like the push coordinator: one thread owns what has been asked for.
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        nodeEvents = composition.nodeEvents.events,
        swapCompletions = swaps.events.filterIsInstance<SwapEvent.OpenTransaction>().map { it.transactionId },
        raw = composition.overview.overview,
        history = history.overview,
        refresh = {
            withContext(Dispatchers.IO) {
                runCatching { composition.lightning.syncWallets() }
                composition.refresh()
            }
        },
        canShow = { wallet.state.value == WalletState.Ready && !removal.isLockoutRemoval },
        removing = { removal.isLockoutRemoval },
        bittr = bittr,
        payouts = payouts,
        swapPayment = swaps::onPaymentReceived,
        unlocked = wallet.state.map { it == WalletState.Ready },
        onPayoutConfirmed = push::payoutConfirmed,
        waitingPayout = push::waitingPayout,
    )
}

/** How the navigation graph reaches [TransactionConfirmations]. */
@HiltViewModel
class TransactionConfirmationsViewModel @Inject constructor(val confirmations: TransactionConfirmations) : ViewModel()
