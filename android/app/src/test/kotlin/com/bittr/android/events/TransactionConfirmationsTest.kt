package com.bittr.android.events

import com.bittr.android.core.wallet.SwapActivity
import com.bittr.android.core.wallet.SwapActivityDirection
import com.bittr.android.core.wallet.SwapActivityStatus
import com.bittr.android.core.wallet.WalletActivity
import com.bittr.android.core.wallet.WalletOverview
import com.bittr.android.core.wallet.ldk.lightning.NodeEvent
import com.bittr.android.core.wallet.ldk.lightning.PaymentFailureReasonView
import com.bittr.android.push.PushStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransactionConfirmationsTest {

    private val nodeEvents = MutableSharedFlow<NodeEvent>(extraBufferCapacity = 8)
    private val swapCompletions = MutableSharedFlow<String>(extraBufferCapacity = 8)
    private val raw = MutableStateFlow(WalletOverview(hasNode = true, hasSynced = true))
    private val history = MutableStateFlow(WalletOverview(hasNode = true, hasSynced = true))
    private var showable = true
    private var removing = false
    private var refreshes = 0
    private var onRefresh: (Int) -> Unit = {}
    private val opened = mutableListOf<TransactionRequest>()

    /** bittr, faked: which ids it has seen and which it confirms. */
    private val lookup = object : BittrLookup {
        val sent = mutableSetOf<String>()
        val purchases = mutableSetOf<String>()
        val confirms = mutableSetOf<String>()
        val checked = mutableListOf<String>()
        val descriptions = mutableMapOf<String, String>()
        val funding = mutableListOf<String>()
        override fun rememberFunding(txId: String) {
            funding += txId
        }
        override fun alreadySent(txId: String) = txId in sent
        override fun isPurchase(txId: String) = txId in purchases
        override suspend fun check(txId: String): Boolean {
            checked += txId
            sent += txId
            return txId in confirms
        }
        override fun storeDescription(key: String, description: String) {
            descriptions[key] = description
        }
    }
    private val payouts = PushStore()
    private val unlocks = MutableSharedFlow<Boolean>(extraBufferCapacity = 8)
    private val confirmedPayouts = mutableListOf<String>()
    private var pauseGate: CompletableDeferred<Unit>? = null
    private var waitingPayout: String? = null

    private val confirmations = TransactionConfirmations(
        scope = CoroutineScope(Dispatchers.Unconfined),
        nodeEvents = nodeEvents,
        swapCompletions = swapCompletions,
        raw = raw,
        history = history,
        refresh = { refreshes += 1; onRefresh(refreshes) },
        canShow = { showable },
        removing = { removing },
        pause = { pauseGate?.await() },
        bittr = lookup,
        payouts = payouts,
        unlocked = unlocks,
        onPayoutConfirmed = { confirmedPayouts += it },
        waitingPayout = { waitingPayout },
    )

    init {
        CoroutineScope(Dispatchers.Unconfined).launch { confirmations.requests.collect { opened += it } }
    }

    private fun lightningRow(id: String, hash: String, description: String? = null, swap: SwapActivity? = null) =
        WalletActivity(id, 1_000, 0, 0, 100, true, null, paymentHash = hash, description = description, swap = swap)

    private fun publish(vararg rows: WalletActivity) {
        raw.value = raw.value.copy(transactions = rows.toList())
        history.value = history.value.copy(transactions = rows.toList())
    }

    private val openedIds get() = opened.map { it.id }

    @Test
    fun `a received payment opens its row, found by payment hash`() {
        publish(lightningRow("preimage1", "hash1"))
        nodeEvents.tryEmit(NodeEvent.PaymentReceived("HASH1", 1_000_000))
        assertEquals(listOf(TransactionRequest("preimage1")), opened)
        assertTrue("no bittr check for a payment to no payout invoice", lookup.checked.isEmpty())
    }

    @Test
    fun `a payment that has not reached the history yet is retried until it has`() {
        onRefresh = { count -> if (count == 3) publish(lightningRow("preimage2", "hash2")) }
        nodeEvents.tryEmit(NodeEvent.PaymentSuccessful("hash2", 1_000))
        assertEquals(listOf("preimage2"), openedIds)
        assertEquals(3, refreshes)
    }

    @Test
    fun `a payment that never shows up opens nothing`() {
        nodeEvents.tryEmit(NodeEvent.PaymentReceived("missing", 1))
        assertTrue(opened.isEmpty())
        assertEquals(4, refreshes)
    }

    @Test
    fun `a swap's own payment is left to the swap, which opens the combined row`() {
        val leg = lightningRow("preimage3", "hash3", description = "Swap onchain to lightning 1")
        raw.value = raw.value.copy(transactions = listOf(leg))
        history.value = history.value.copy(
            transactions = listOf(
                WalletActivity(
                    "1", 49_000, 50_000, 0, 100, false, null,
                    swap = SwapActivity("Swap onchain to lightning 1", "boltz", SwapActivityStatus.Succeeded, SwapActivityDirection.OnchainToLightning, lightningId = "preimage3"),
                ),
            ),
        )
        nodeEvents.tryEmit(NodeEvent.PaymentReceived("hash3", 49_000_000))
        assertTrue(opened.isEmpty())

        swapCompletions.tryEmit("1")
        assertEquals(listOf("1"), openedIds)
    }

    @Test
    fun `nothing opens while the wallet is locked or being removed`() {
        showable = false
        publish(lightningRow("preimage4", "hash4"))
        nodeEvents.tryEmit(NodeEvent.PaymentReceived("hash4", 1))
        swapCompletions.tryEmit("swap")
        nodeEvents.tryEmit(NodeEvent.PaymentFailed("hash4", PaymentFailureReasonView.RouteNotFound))
        assertTrue(opened.isEmpty())
        assertNull(confirmations.paymentAlert.value)
    }

    @Test
    fun `a transaction asked for while locked opens after the unlock, once`() {
        showable = false
        publish(lightningRow("preimage14", "hash14"))
        nodeEvents.tryEmit(NodeEvent.PaymentReceived("hash14", 1))
        unlocks.tryEmit(false)
        assertTrue(opened.isEmpty())

        showable = true
        unlocks.tryEmit(true)
        unlocks.tryEmit(true)
        assertEquals(listOf("preimage14"), openedIds)
    }

    @Test
    fun `a transaction waiting behind the PIN is dropped with the wallet`() {
        showable = false
        publish(lightningRow("preimage15", "hash15"))
        nodeEvents.tryEmit(NodeEvent.PaymentReceived("hash15", 1))
        confirmations.reset()

        showable = true
        unlocks.tryEmit(true)
        assertTrue(opened.isEmpty())
    }

    @Test
    fun `a payout's payment is recognised by its invoice`() {
        payouts.rememberPayoutInvoice("HASH16", "notification-16")
        lookup.confirms += "preimage16"
        publish(lightningRow("preimage16", "hash16"))
        nodeEvents.tryEmit(NodeEvent.PaymentReceived("hash16", 1_000_000))
        assertEquals(listOf(TransactionRequest("preimage16", confetti = true)), opened)
        assertEquals("notification-16", lookup.descriptions["hash16"])
    }

    @Test
    fun `a payout's payment takes its own payout's id, whichever payout is held`() {
        payouts.rememberPayoutInvoice("hash17", "notification-17")
        payouts.rememberPayoutInvoice("hash18", "notification-18")
        waitingPayout = "notification-18"
        lookup.confirms += "preimage17"
        publish(lightningRow("preimage17", "hash17"))
        nodeEvents.tryEmit(NodeEvent.PaymentReceived("hash17", 1_000_000))
        assertEquals("notification-17", lookup.descriptions["hash17"])
        assertEquals(listOf("notification-17"), confirmedPayouts)
    }

    @Test
    fun `a confirmed payout is reported for its payment, not for the channel it opened`() {
        payouts.rememberPayoutInvoice("hash19", "notification-19")
        waitingPayout = "notification-19"
        lookup.confirms += "funding-19"
        lookup.confirms += "preimage19"
        nodeEvents.tryEmit(NodeEvent.ChannelPending("channel-19", "funding-19"))
        publish(lightningRow("preimage19", "hash19"))
        nodeEvents.tryEmit(NodeEvent.PaymentReceived("hash19", 1_000_000))
        assertEquals(listOf("notification-19"), confirmedPayouts)
    }

    @Test
    fun `a payment bittr doesn't confirm reports no payout`() {
        payouts.rememberPayoutInvoice("hash20", "notification-20")
        publish(lightningRow("preimage20", "hash20"))
        nodeEvents.tryEmit(NodeEvent.PaymentReceived("hash20", 1_000_000))
        assertEquals(listOf(TransactionRequest("preimage20")), opened)
        assertTrue(confirmedPayouts.isEmpty())
    }

    @Test
    fun `a check that finishes after the wallet is gone stores and opens nothing`() {
        payouts.rememberPayoutInvoice("hash21", "notification-21")
        lookup.confirms += "preimage21"
        showable = false
        publish(lightningRow("preimage21", "hash21"))
        val gate = CompletableDeferred<Unit>()
        pauseGate = gate
        nodeEvents.tryEmit(NodeEvent.PaymentReceived("hash21", 1_000_000))
        confirmations.reset()
        gate.complete(Unit)

        showable = true
        unlocks.tryEmit(true)
        assertTrue(opened.isEmpty())
        assertTrue(lookup.descriptions.isEmpty())
        assertTrue(confirmedPayouts.isEmpty())
    }

    @Test
    fun `the same transaction is asked for once`() {
        publish(lightningRow("preimage5", "hash5"))
        nodeEvents.tryEmit(NodeEvent.PaymentSuccessful("hash5", null))
        nodeEvents.tryEmit(NodeEvent.PaymentSuccessful("hash5", null))
        assertEquals(listOf("preimage5"), openedIds)
    }

    @Test
    fun `a bittr payout bittr confirms opens as the payout summary, with its notification id as the description`() {
        payouts.rememberPayoutInvoice("hash6", "notification-1")
        lookup.confirms += "preimage6"
        publish(lightningRow("preimage6", "hash6"))
        nodeEvents.tryEmit(NodeEvent.PaymentReceived("hash6", 1_000_000))

        assertEquals(listOf(TransactionRequest("preimage6", confetti = true)), opened)
        assertEquals(listOf("preimage6"), lookup.checked)
        assertEquals("notification-1", lookup.descriptions["hash6"])
    }

    @Test
    fun `a payment bittr doesn't confirm opens as an ordinary transaction`() {
        payouts.rememberPayoutInvoice("hash7", "notification-2")
        publish(lightningRow("preimage7", "hash7"))
        nodeEvents.tryEmit(NodeEvent.PaymentReceived("hash7", 1_000))
        assertEquals(listOf(TransactionRequest("preimage7")), opened)
        assertTrue(lookup.descriptions.isEmpty())
    }

    @Test
    fun `a payout bittr already confirmed opens as the summary, with its description, without asking again`() {
        payouts.rememberPayoutInvoice("hash8", "notification-3")
        lookup.sent += "preimage8"
        lookup.purchases += "preimage8"
        publish(lightningRow("preimage8", "hash8"))
        nodeEvents.tryEmit(NodeEvent.PaymentReceived("hash8", 1_000))
        assertEquals(listOf(TransactionRequest("preimage8", confetti = true)), opened)
        assertTrue(lookup.checked.isEmpty())
        // buy_more.yaml: the profit lookup got to bittr first, and the description was never stored.
        assertEquals("notification-3", lookup.descriptions["hash8"])
    }

    @Test
    fun `a payout sent to bittr before bittr knew it is asked about again`() {
        payouts.rememberPayoutInvoice("hash10", "notification-10")
        lookup.sent += "preimage10"
        lookup.confirms += "preimage10"
        publish(lightningRow("preimage10", "hash10"))
        nodeEvents.tryEmit(NodeEvent.PaymentReceived("hash10", 1_000))
        assertEquals(listOf("preimage10"), lookup.checked)
        assertEquals(listOf(TransactionRequest("preimage10", confetti = true)), opened)
        assertEquals("notification-10", lookup.descriptions["hash10"])
    }

    @Test
    fun `a payment to no payout invoice is not a payout, even with a payout held`() {
        waitingPayout = "notification-9"
        payouts.rememberPayoutInvoice("other-hash", "notification-9")
        publish(lightningRow("preimage9", "hash9"))
        nodeEvents.tryEmit(NodeEvent.PaymentReceived("hash9", 1_000))
        assertEquals(listOf(TransactionRequest("preimage9")), opened)
    }

    @Test
    fun `a new channel opens its funding purchase once bittr confirms it, and nothing otherwise`() {
        nodeEvents.tryEmit(NodeEvent.ChannelPending("channel-1", "funding-unknown"))
        assertTrue(opened.isEmpty())
        assertEquals(listOf("funding-unknown"), lookup.checked)

        lookup.confirms += "funding-1"
        nodeEvents.tryEmit(NodeEvent.ChannelPending("channel-2", "funding-1"))
        assertEquals(listOf(TransactionRequest("funding-1", confetti = true)), opened)
        // Only the confirmed purchase becomes a history row.
        assertEquals(listOf("funding-1"), lookup.funding)
    }

    @Test
    fun `a payout that funded a new channel gives the funding its notification id as the description`() {
        payouts.rememberPayoutInvoice("hash11", "notification-11")
        waitingPayout = "notification-11"
        lookup.confirms += "funding-11"
        nodeEvents.tryEmit(NodeEvent.ChannelPending("channel-11", "funding-11"))
        assertEquals(listOf(TransactionRequest("funding-11", confetti = true)), opened)
        assertEquals("notification-11", lookup.descriptions["funding-11"])
        assertTrue(confirmedPayouts.isEmpty())
    }

    @Test
    fun `a payout that funds a channel and pays over it labels both, however the checks interleave`() {
        payouts.rememberPayoutInvoice("hash13", "notification-13")
        waitingPayout = "notification-13"
        lookup.confirms += "funding-13"
        lookup.confirms += "preimage13"
        // The funding's check finishes first.
        nodeEvents.tryEmit(NodeEvent.ChannelPending("channel-13", "funding-13"))
        assertEquals("notification-13", lookup.descriptions["funding-13"])

        publish(lightningRow("preimage13", "hash13"))
        nodeEvents.tryEmit(NodeEvent.PaymentReceived("hash13", 1_000_000))

        assertEquals("notification-13", lookup.descriptions["hash13"])
        assertEquals(
            listOf(TransactionRequest("funding-13", confetti = true), TransactionRequest("preimage13", confetti = true)),
            opened,
        )
    }

    @Test
    fun `a new channel before the held payout's invoice exists is not that payout's`() {
        waitingPayout = "notification-14"
        lookup.confirms += "funding-14"
        nodeEvents.tryEmit(NodeEvent.ChannelPending("channel-14", "funding-14"))

        assertTrue(confirmedPayouts.isEmpty())
        assertNull(lookup.descriptions["funding-14"])
    }

    @Test
    fun `a funding purchase with no payout held stores no description`() {
        lookup.confirms += "funding-12"
        nodeEvents.tryEmit(NodeEvent.ChannelPending("channel-12", "funding-12"))
        assertTrue(lookup.descriptions.isEmpty())
    }

    @Test
    fun `a confirmed funding purchase is kept for the history even while nothing can open`() {
        showable = false
        lookup.confirms += "funding-4"
        nodeEvents.tryEmit(NodeEvent.ChannelPending("channel-5", "funding-4"))
        assertTrue(opened.isEmpty())
        assertEquals(listOf("funding-4"), lookup.funding)
    }

    @Test
    fun `a funding transaction bittr already knows opens only when its purchase is stored`() {
        lookup.sent += listOf("funding-2", "funding-3")
        lookup.purchases += "funding-3"
        nodeEvents.tryEmit(NodeEvent.ChannelPending("channel-3", "funding-2"))
        nodeEvents.tryEmit(NodeEvent.ChannelPending("channel-4", "funding-3"))
        assertEquals(listOf(TransactionRequest("funding-3", confetti = true)), opened)
        assertEquals(listOf("funding-3"), lookup.funding)
    }

    @Test
    fun `a failed payment raises the payment failed alert with its reason`() {
        nodeEvents.tryEmit(NodeEvent.PaymentFailed("hash10", PaymentFailureReasonView.RouteNotFound))
        val alert = confirmations.paymentAlert.value!!
        assertEquals("Payment failed", alert.title)
        assertTrue(alert.message, alert.message.startsWith("Your Lightning payment didn't go through. Route not found.\n\n"))

        confirmations.dismissPaymentAlert(confirmations.paymentAlert.value!!)
        nodeEvents.tryEmit(NodeEvent.PaymentFailed(null, null))
        assertTrue(confirmations.paymentAlert.value!!.message.startsWith("Your Lightning payment didn't go through.\n\n"))
    }

    @Test
    fun `a closed Send's result alert waits out a lock, but not a wallet removal`() {
        showable = false
        confirmations.showAlert("Error", "Not sent.")
        assertEquals("Error", confirmations.paymentAlert.value!!.title)

        confirmations.dismissPaymentAlert(confirmations.paymentAlert.value!!)
        removing = true
        confirmations.showAlert("Error", "Not sent.")
        assertNull(confirmations.paymentAlert.value)
    }

    @Test
    fun `a second payment alert shows once the first is closed`() {
        confirmations.showAlert("Error", "Not sent.")
        nodeEvents.tryEmit(NodeEvent.PaymentFailed(null, null))
        val first = confirmations.paymentAlert.value!!
        assertEquals("Error", first.title)

        confirmations.dismissPaymentAlert(first)
        confirmations.dismissPaymentAlert(first)
        val second = confirmations.paymentAlert.value!!
        assertEquals("Payment failed", second.title)

        confirmations.dismissPaymentAlert(second)
        assertNull(confirmations.paymentAlert.value)
    }

    /** After a wallet removal the next wallet's transactions open again, and the old alert is gone. */
    @Test
    fun `a reset forgets what was opened and drops the payment failed alert`() {
        publish(lightningRow("preimage1", "hash1"))
        nodeEvents.tryEmit(NodeEvent.PaymentReceived("hash1", 1_000_000))
        nodeEvents.tryEmit(NodeEvent.PaymentFailed(null, null))
        assertEquals(1, opened.size)

        confirmations.reset()
        assertNull(confirmations.paymentAlert.value)
        nodeEvents.tryEmit(NodeEvent.PaymentReceived("hash1", 1_000_000))
        assertEquals(listOf(TransactionRequest("preimage1"), TransactionRequest("preimage1")), opened)
    }
}
