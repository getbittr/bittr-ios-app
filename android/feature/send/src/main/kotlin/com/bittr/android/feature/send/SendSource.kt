package com.bittr.android.feature.send

import com.bittr.android.core.common.destination.BitcoinNetwork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

/**
 * Everything Send reads from and asks of the wallet. `:app` implements it over the node,
 * the BDK wallet and the price and fee endpoints; tests implement it with fixed answers.
 */
interface SendSource {

    /** Which chain an address or invoice has to be on. */
    val network: BitcoinNetwork

    /** Emits whenever the wallet's balances may have changed, so "You can send" can refresh. */
    val walletUpdates: Flow<Any>

    /** The BDK wallet is open and scanned, so on-chain amounts can be quoted. */
    fun onchainReady(): Boolean

    /** Waits for [onchainReady]; false if the scan failed or took too long. */
    suspend fun awaitOnchainReady(): Boolean

    /** ldk-node's spendable on-chain balance — `satoshisOnchainSpendable`. */
    fun onchainSpendableSats(): Long

    /** The active channel's outbound capacity. */
    fun lightningSendableSats(): Long

    /** Whether the wallet has a Lightning channel at all; without one Send opens on Regular. */
    fun hasLightningChannel(): Boolean = true

    /** `getActiveChannel() != nil`: a channel ready to pay. */
    fun hasActiveChannel(): Boolean = true

    suspend fun feeEstimates(): FeeEstimates?

    /** The drain to [address] (or to the largest common output), clamped; null if it cannot be built. */
    suspend fun drainQuote(address: String?, satPerVb: Long): DrainQuote?

    /** The vsize of paying [amountSats] to [address]; a failure carries a message to show. */
    suspend fun transactionVsize(address: String, amountSats: Long, satPerVb: Long): Result<Long>

    /** Broadcast; the txid on success. [sendAll] drains, keeping the channel reserve. */
    suspend fun sendOnchain(address: String, amountSats: Long, satPerVb: Long, sendAll: Boolean): Result<String>

    /**
     * Pay a BOLT11 invoice and wait for it to settle; the payment id on success.
     * [amountSats] is only passed for an invoice without an amount.
     */
    suspend fun payInvoice(invoice: String, amountSats: Long?): Result<String>

    /**
     * Sync the wallet and return the history id of the payment [id] if it has shown up —
     * iOS's `syncWallets()` then `listPayments().first { ... }`. Null when it has not yet.
     */
    suspend fun settledTransactionId(id: String): String?

    fun fiatCurrency(): FiatCurrency

    suspend fun fiatPricePerBitcoin(): Double?

    // ---- LNURL. Defaulted so a source that has no LNURL wiring still compiles; each says so. ----

    /** A GET to an LNURL service or callback: the body of a 2xx or of any JSON answer, a failure otherwise. */
    suspend fun lnurlGet(url: String): Result<String> = Result.failure(UnsupportedOperationException("No LNURL client"))

    /** What a pay request's [invoice] commits to; null when it can't be read, so it isn't paid. */
    suspend fun decodeInvoice(invoice: String): InvoiceFacts? = null

    /** A BOLT11 invoice for an LNURL withdraw — `getInvoice(amountMsat:description:expirySecs: 3600)`. */
    suspend fun createInvoice(amountMsat: Long, description: String): Result<String> =
        Result.failure(UnsupportedOperationException("No node"))

    /**
     * LNURL-auth: the linking key for [domain] and its DER signature over [k1Hex] —
     * (compressed public key hex, signature hex).
     */
    suspend fun lnurlAuthSign(domain: String, k1Hex: String): Result<Pair<String, String>> =
        Result.failure(UnsupportedOperationException("No signer"))

    /** `CacheManager.storeTransactionNote` — an LNURL pay request's description, once paid. */
    fun storeTransactionNote(transactionId: String, note: String) = Unit

    // Send can be closed while a payment is being sent, so the payment runs here and its result shows outside Send.
    val paymentScope: CoroutineScope? get() = null

    // The wait for a Lightning payment ran out before the payment ended.
    suspend fun lightningPaymentIsPending(id: String): Boolean = false

    // The alert shows in its place when another screen is open over Home.
    fun openTransactionOutsideSend(id: String, alertTitle: String, alertMessage: String) = Unit

    fun alertOutsideSend(title: String, message: String) = Unit
}

/** A BOLT11 invoice's exact amount and description hash, each null when it has none. */
data class InvoiceFacts(val amountMsat: Long?, val descriptionHashHex: String?)

/** An LNURL service answered with an HTTP error status and no JSON body. */
class LnurlHttpException(val code: Int) : Exception("HTTP $code") {

    /** A client error other than a timeout or rate limit: asking again gets the same answer. */
    val permanent: Boolean get() = code in 400..499 && code != 408 && code != 429
}
