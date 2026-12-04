package com.bittr.android.push

import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The bittr payout whose Lightning payment is on its way — iOS's `lightningNotification`, which
 * `.paymentReceived` checks to tell a bittr payout (`checkPaymentWithBittr`, then the confetti
 * summary) from any other incoming payment.
 *
 * Set just before `POST /payout/lightning`, because bittr can pay the invoice before its answer
 * arrives; cleared when the call fails or once the payment has been checked with bittr. It expires
 * after [WINDOW_MILLIS], so a payout that never paid doesn't turn a later payment into a payout.
 *
 * Each payout invoice made in this process is also remembered by its payment hash (iOS's
 * `payoutsWithInvoice`), so its payment is recognised, and matched to its own payout, even once
 * another payout has taken over or the expected one was cleared.
 */
@Singleton
class BittrPayoutTracker @Inject constructor() {

    private data class Expected(val notificationId: String, val sinceMillis: Long)

    @Volatile
    private var expected: Expected? = null

    private val invoices = ConcurrentHashMap<String, String>()

    fun expect(notificationId: String, nowMillis: Long) {
        expected = Expected(notificationId, nowMillis)
    }

    fun rememberInvoice(paymentHash: String, notificationId: String) {
        invoices[paymentHash.lowercase()] = notificationId
    }

    /** The payout's notification id, if one is expected and not stale. */
    fun awaiting(nowMillis: Long): String? =
        expected?.takeIf { nowMillis - it.sinceMillis <= WINDOW_MILLIS }?.notificationId

    /** The payout a payment with [paymentHash] belongs to: its invoice's, or else the one expected. */
    fun payoutFor(paymentHash: String, nowMillis: Long): String? = invoices[paymentHash.lowercase()] ?: awaiting(nowMillis)

    fun stopExpecting(notificationId: String? = null) {
        val current = expected ?: return
        if (notificationId == null || current.notificationId == notificationId) expected = null
    }

    fun clear() {
        expected = null
        invoices.clear()
    }

    companion object {
        const val WINDOW_MILLIS = 10 * 60_000L
    }
}
