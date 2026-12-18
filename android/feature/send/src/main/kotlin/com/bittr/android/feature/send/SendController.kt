package com.bittr.android.feature.send

import com.bittr.android.core.common.TestID
import com.bittr.android.core.common.destination.BitcoinNetwork
import com.bittr.android.core.common.destination.Destination
import com.bittr.android.core.common.destination.DestinationParser
import com.bittr.android.core.common.destination.LnurlTarget
import com.bittr.android.core.lnurl.LnurlAction
import com.bittr.android.core.lnurl.LnurlAuthKeys
import com.bittr.android.core.lnurl.LnurlEndpoint
import com.bittr.android.core.lnurl.LnurlEndpointCheck
import com.bittr.android.core.lnurl.LnurlPayCallback
import com.bittr.android.core.lnurl.LnurlPermission
import com.bittr.android.core.lnurl.LnurlService
import com.bittr.android.core.lnurl.LnurlServiceResponse
import com.bittr.android.core.lnurl.LnurlSource
import com.bittr.android.core.lnurl.LnurlSourcePolicy
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One alert button. Its position is its `alert.button.N` id; the first is the way out.
 *
 * @property onText on an alert with a [SendAlert.field], what the button does with the text.
 *   Before [onTap] so that a trailing lambda still means "on tap".
 */
data class SendAlertButton(val label: String, val onText: ((String) -> Unit)? = null, val onTap: () -> Unit = {})

/** The text field of an alert like `alert.withdrawRequest`. */
data class SendAlertField(val placeholder: String)

/**
 * @property tag the alert's own test id (`alert.amountMissing`, …) where iOS gives it one.
 * @property field a text field above the buttons, as `showTextFieldAlert` draws.
 */
data class SendAlert(
    val title: String,
    val message: String,
    val buttons: List<SendAlertButton>,
    val tag: String? = null,
    val field: SendAlertField? = null,
)

/** Something the screen does outside itself. */
sealed interface SendEffect {
    data class OpenTransaction(val id: String) : SendEffect
    data object OpenLightningQuestion : SendEffect

    /** Swap & Pay: Lightning cannot cover [invoice], the on-chain balance can (`swapAndPayLightning`). */
    data class SwapAndPayInvoice(val invoice: String, val amountSats: Long) : SendEffect

    /** Swap & Pay: the on-chain balance cannot cover the payment, Lightning can (`swapAndPayOnchain`). */
    data class SwapAndPayAddress(val address: String, val amountSats: Long) : SendEffect
}

/**
 * The confirm page — `ConfirmSendViewController`'s values.
 *
 * @property vsize zero for Lightning, which has no fee tiers.
 * @property invoiceHasAmount a Lightning invoice that carries its own amount is paid as is.
 */
data class ConfirmState(
    val mode: SendMode,
    val addressOrInvoice: String,
    val displayedAddress: String,
    val amountSats: Long,
    val amountFiat: String?,
    val pricePerBitcoin: Double?,
    val fiatSymbol: String,
    val lightningFeesSats: Long? = null,
    val invoiceHasAmount: Boolean = false,
    val vsize: Long = 0,
    val fees: FeeEstimates? = null,
    val sendingMaximum: Boolean = false,
    val drainTotalSats: Long? = null,
    val selectedFee: FeeTier = FeeTier.Medium,
    val maxAvailableFeePerVb: Double? = null,
    val sending: Boolean = false,
) {
    /** `selectedFeeRatePerVb()`. */
    val selectedRate: Double
        get() {
            val estimates = fees ?: return 1.0
            return when (selectedFee) {
                FeeTier.High -> estimates.fastest
                FeeTier.Medium -> estimates.hour
                FeeTier.Low -> maxAvailableFeePerVb ?: estimates.economy
            }
        }

    fun feeFor(tier: FeeTier): Long {
        val estimates = fees ?: return 0
        val rate = when (tier) {
            FeeTier.High -> estimates.fastest
            FeeTier.Medium -> estimates.hour
            FeeTier.Low -> maxAvailableFeePerVb ?: estimates.economy
        }
        return SendMath.feeSats(rate, vsize)
    }
}

/** Everything the Send screen draws. */
data class SendUiState(
    val network: BitcoinNetwork,
    val mode: SendMode = SendMode.Lightning,
    val toText: String = "",
    val amountText: String = "",
    val currency: AmountCurrency = AmountCurrency.Satoshis,
    val fiatCode: String,
    val available: String = SendMath.availableLabel(0),
    val availableLoading: Boolean = false,
    val nextLoading: Boolean = false,
    val confirm: ConfirmState? = null,
    val alert: SendAlert? = null,
    /** `loading.handlingLnurl` — "Handling lightning request" while an LNURL service answers. */
    val lnurlLoading: Boolean = false,
    /** Bumped when the amount field should take focus — a pay request with a range. */
    val focusAmountRequests: Int = 0,
    /** A combined QR's address and invoice are both at hand, for Regular and Instant. */
    val combinedQr: Boolean = false,
    /** Waiting for an NFC tag, while its prompt shows. */
    val nfcReading: Boolean = false,
) {
    private val code: Destination by lazy { DestinationParser.parse(toText, network) }

    val showsAmount: Boolean
        get() = code is Destination.OnChain || code is Destination.Lightning || code is Destination.Lnurl

    val showsSwitch: Boolean get() = showsAmount && combinedQr

    val toTitle: String get() = if (mode == SendMode.Onchain) SendStrings.ADDRESS else SendStrings.INVOICE

    /** An invoice that carries an amount is paid for exactly that amount. */
    val invoiceAmountSats: Long?
        get() = (code as? Destination.Lightning)?.amountSats?.takeIf { mode == SendMode.Lightning }

    /** As on Confirm: an address shows whole, an invoice or LNURL in three lines, and a lightning address as typed. */
    val groupedLines: Int?
        get() {
            val entered = toText.trim()
            return when (val code = code) {
                is Destination.OnChain -> Int.MAX_VALUE.takeIf { code.address == entered }
                is Destination.Lightning -> 3.takeIf { code.invoice == entered.lowercase() }
                is Destination.Lnurl -> 3.takeIf { code.raw == entered.lowercase() && '@' !in entered }
                else -> null
            }
        }

    /** `btcLabel`. */
    val currencyLabel: String
        get() = when (currency) {
            AmountCurrency.Satoshis -> SendStrings.SATS_LABEL
            AmountCurrency.Bitcoin -> SendStrings.BTC_LABEL
            AmountCurrency.Fiat -> fiatCode
        }
}

/**
 * `SendViewController` and `ConfirmSendViewController`'s behaviour, without UIKit.
 *
 * Send opens on Instant. Switching to Regular quotes the most that can be sent on-chain
 * — waiting for the BDK scan first, behind the "Syncing" alert, if it has not finished.
 * Next validates the address and amount and moves to the confirm page; Send there
 * broadcasts and opens the new transaction, or shows the success alert if the wallet
 * has not seen it yet.
 *
 * LNURL and Lightning addresses follow `SendLNURL.swift`: a pay request with one amount asks
 * `payrequest1`; one with a range takes the amount field and fetches the invoice on Done; a
 * withdraw asks for its amount in `alert.withdrawRequest`; a login asks `lnauth1`. Every
 * service URL passes [LnurlEndpoint.validate] before it is fetched.
 *
 * Not ported yet, and said so rather than faked: the swap offered when one balance is short
 * but the other would cover it.
 */
class SendController(
    private val source: SendSource,
    private val scope: CoroutineScope,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {

    private val paymentScope = source.paymentScope ?: scope

    private val _state = MutableStateFlow(SendUiState(network = source.network, fiatCode = source.fiatCurrency().code))
    val state: StateFlow<SendUiState> = _state.asStateFlow()

    // A queue, not a broadcast: the screen's collector stops while the app is in the background —
    // Send is a dialog destination, out of composition until the app starts again — and a payment
    // that finished meanwhile still has to open its transaction when the user comes back. Broadcast
    // to no one, it was dropped, and Send came back emptied with nothing to say the payment went:
    // an invitation to pay again. One collector, the screen, so each effect is delivered once.
    private val _effects = Channel<SendEffect>(Channel.BUFFERED)
    val effects: Flow<SendEffect> = _effects.receiveAsFlow()

    // Told while a payment runs, also when the screen is out of composition.
    var onSendingChange: (Boolean) -> Unit = {}

    private var maxSendableOnchainSats: Long? = null
    private var didTapAvailable = false

    /** The amount the app itself last put in the amount field. */
    private var filledInAmount: String? = null
    private var bitcoinQr = ""
        set(value) {
            field = value
            _state.update { it.copy(combinedQr = value.isNotEmpty()) }
        }
    private var bitcoinQrInvoice = ""
    private var toTextIsTyped = false
    private var fees: FeeEstimates? = null
    private var availableJob: Job? = null
    private var balancesMovedWhileConfirming = false
    private var readinessJob: Job? = null
    private var started = false

    /** The LNURL or lightning address the pending data belongs to. */
    private var lnurlSource: String? = null

    /** `pendingLNURLCallback` & co.: a pay request with a range, waiting for the amount. */
    private class PendingPay(val request: LnurlServiceResponse.Pay, val displayed: String)

    private var pendingPay: PendingPay? = null

    /** `pendingLnurlNote`: the paid request's description, stored as the transaction's note. */
    private var pendingNote: String? = null

    /**
     * `viewDidLoad`: the label for the default type, and a refresh whenever balances move. The
     * default is Instant, except in a wallet with no Lightning channel, which cannot pay one —
     * there Send opens on Regular. Once: the controller outlives the screen's composition, which
     * runs this again when the app comes back to it.
     */
    fun start() {
        if (started) return
        started = true
        if (!source.hasLightningChannel()) _state.update { it.copy(mode = SendMode.Onchain) }
        refreshAvailable(quiet = true)
        scope.launch {
            source.walletUpdates.drop(1).collect {
                if (_state.value.confirm == null) refreshAvailable(quiet = true) else balancesMovedWhileConfirming = true
            }
        }
    }

    // ---- The send page. ----

    /**
     * `switchTapped`, which only shows for a combined QR: the field swaps between its address and
     * invoice. The type that's already selected keeps what was entered.
     */
    fun onModeSelected(mode: SendMode) {
        if (mode == _state.value.mode || !_state.value.combinedQr) return
        clearPendingLnurl()
        didTapAvailable = false
        val code = if (mode == SendMode.Onchain) bitcoinQr else bitcoinQrInvoice
        _state.update { it.copy(mode = mode, toText = code) }
        lockInvoiceAmount()
        refreshAvailable()
    }

    /**
     * Any edit to the address drops a pending LNURL request and a combined QR's address. A code
     * [inserted] in one go is handled as the Paste button handles it. Returns whether it was.
     */
    fun onToChange(text: String, inserted: String): Boolean {
        clearPendingLnurl()
        bitcoinQr = ""
        bitcoinQrInvoice = ""
        // As iOS's `paste`, only the inserted text is read.
        val code = inserted.trim()
        if (code.length > 1) {
            val destination = DestinationParser.parse(code, source.network)
            if (destination != Destination.Unrecognised) {
                onDestination(destination, code, LnurlSource.ManualEntry)
                return true
            }
        }
        toTextIsTyped = true
        // A typed code decides between onchain and lightning, as the switch only shows for a combined QR.
        val typedMode = when (DestinationParser.parse(text, source.network)) {
            is Destination.Lightning, is Destination.Lnurl -> SendMode.Lightning
            is Destination.OnChain -> SendMode.Onchain
            else -> null
        }
        val modeChanges = typedMode != null && typedMode != _state.value.mode
        if (modeChanges) didTapAvailable = false
        _state.update { it.copy(toText = text, mode = typedMode ?: it.mode) }
        lockInvoiceAmount()
        if (modeChanges) refreshAvailable()
        return false
    }

    fun onAmountChange(text: String) {
        if (_state.value.invoiceAmountSats != null) return
        didTapAvailable = false
        // Spaces go: the keyboards offer them and no amount uses them. Anything else stays — a
        // separator in satoshis, a `-` or a second separator — for Next to refuse with an
        // explanation. Dropped instead, a pasted "50000.00" would read as 5 000 000 satoshis.
        _state.update { it.copy(amountText = text.filterNot(Char::isWhitespace)) }
    }

    /**
     * `confirmEnteredCode`, the address field's return key: a recognised code is handled as the
     * Paste button handles it, then an invoice with an amount goes straight on, an LNURL is under
     * way and an address or other invoice moves to the amount. Returns whether to focus the amount.
     */
    fun onToReturn(): Boolean {
        val entered = _state.value.toText.trim()
        val destination = DestinationParser.parse(entered, source.network)
        if (destination !is Destination.Lnurl && SendMath.isLnurl(entered)) {
            _state.update { it.copy(mode = SendMode.Lightning) }
            refreshAvailable()
            handleLnurl(entered, null, LnurlSource.ManualEntry)
            return false
        }
        if (destination == Destination.Unrecognised) return false
        if (toTextIsTyped) {
            onDestination(destination, entered, LnurlSource.ManualEntry)
        } else if (destination is Destination.Lnurl && pendingPay == null && !_state.value.lnurlLoading) {
            handleLnurl(entered, destination, LnurlSource.ManualEntry)
            return false
        }
        return when (val handled = DestinationParser.parse(_state.value.toText, source.network)) {
            is Destination.Lightning -> if (handled.amountSats != null) {
                checkLightning()
                false
            } else {
                true
            }
            is Destination.OnChain -> true
            else -> false
        }
    }

    /** `availableButtonTapped`: fill in the most that can be sent. */
    fun onAvailableTapped() {
        if (invoiceAmountIsFixed()) return
        val onchain = _state.value.mode == SendMode.Onchain
        val sats = if (onchain) {
            maxSendableOnchainSats ?: maxOf(source.onchainSpendableSats(), 0L)
        } else {
            source.lightningSendableSats()
        }
        fillInAmount(sats.toString(), sendsEverything = onchain)
    }

    /** `btcButtonTapped`: Cancel, Bitcoin, Satoshis, the fiat symbol. */
    fun onCurrencyButton() {
        if (invoiceAmountIsFixed()) return
        raise(currencyAlert())
    }

    /** `amountButtonTapped` while an invoice fixes the amount. */
    fun onFixedAmountTapped() {
        invoiceAmountIsFixed()
    }

    private fun currencyAlert() =
        SendAlert(
            title = SendStrings.SELECT_CURRENCY,
            message = SendStrings.SELECT_CURRENCY_MESSAGE,
            buttons = listOf(
                SendAlertButton(SendStrings.CANCEL),
                SendAlertButton(SendStrings.BITCOIN) { selectCurrency(AmountCurrency.Bitcoin) },
                SendAlertButton(SendStrings.SATOSHIS) { selectCurrency(AmountCurrency.Satoshis) },
                SendAlertButton(source.fiatCurrency().symbol) { selectCurrency(AmountCurrency.Fiat) },
            ),
        )

    /** `switchQuestionTapped`. */
    fun onSwitchQuestion() = raise(okay(SendStrings.TRANSACTION_TYPE, SendStrings.TRANSACTION_TYPE_3))

    /** `availableQuestionTapped`. */
    fun onAvailableQuestion() {
        if (_state.value.mode == SendMode.Lightning) {
            if (source.hasActiveChannel()) {
                _effects.trySend(SendEffect.OpenLightningQuestion)
            } else {
                raise(okay(SendStrings.SEND_BITCOIN, SendStrings.QUESTION_VC_13))
            }
        } else {
            raise(okay(SendStrings.SEND_BITCOIN, SendStrings.MAXIMUM_ONCHAIN))
        }
    }

    /** `toPasteButtonTapped`. */
    fun onPaste(text: String?) {
        if (text != null) onDestination(DestinationParser.parse(text, source.network), text.trim(), LnurlSource.ManualEntry)
    }

    /** `didTapNFC`: the prompt while the reader waits for a tag, or why it can't. */
    fun onNfcTapped(supported: Boolean, enabled: Boolean) {
        when {
            !supported -> raise(okay(SendStrings.NFC_NOT_SUPPORTED, SendStrings.NFC_NOT_AVAILABLE))
            !enabled -> raise(okay(SendStrings.NFC_OFF, SendStrings.NFC_OFF_MESSAGE))
            else -> {
                raise(SendAlert(SendStrings.NFC, SendStrings.NFC_MESSAGE, listOf(SendAlertButton(SendStrings.CANCEL))))
                _state.update { it.copy(nfcReading = true) }
            }
        }
    }

    /** `readerSession(_:didDetectNDEFs:)`: one tag, a record that is a payment code first, handled as Paste. */
    fun onNfcCodes(codes: List<String>) {
        if (!_state.value.nfcReading) return
        val code = codes.firstOrNull { DestinationParser.parse(it, source.network) != Destination.Unrecognised }
            ?: return raise(okay(SendStrings.OOPS, SendStrings.NFC_NO_CODE))
        _state.update { it.copy(nfcReading = false, alert = null) }
        onPaste(code)
    }

    /**
     * `handleLNURL(code:)` for an LNURL from outside Send — a first-party page's Lightning link in
     * the in-app browser. [origin] is what [LnurlSourcePolicy] judges it by, so a web page gets
     * LNURL-auth and a refusal for pay or withdraw.
     */
    fun onLnurl(raw: String, origin: LnurlSource) {
        forgetEarlierCode()
        _state.update { it.copy(toText = raw, mode = SendMode.Lightning) }
        refreshAvailable()
        handleLnurl(raw, null, origin)
    }

    /** `checkForPendingURI`: a link from another app only fills in Send, so an LNURL waits for Next. */
    fun onPaymentLink(link: String) = onDestination(DestinationParser.parse(link, source.network), link.trim(), fromOtherApp = true)

    /**
     * `handleScannedOrPastedString`, fed by the scanner or by [onPaste]. An LNURL is handled
     * straight away, as iOS calls `handleLNURL` from here.
     */
    fun onDestination(
        destination: Destination,
        raw: String = "",
        lnurlSource: LnurlSource = LnurlSource.QrScan,
        fromOtherApp: Boolean = false,
    ) {
        val tappedAvailable = didTapAvailable
        val earlierAmount = _state.value.amountText
        forgetEarlierCode()
        when (destination) {
            is Destination.Lnurl -> {
                _state.update { it.copy(toText = destination.raw, mode = SendMode.Lightning) }
                refreshAvailable()
                if (!fromOtherApp) handleLnurl(destination.raw, destination, lnurlSource)
                return
            }
            is Destination.Lightning -> {
                val amount = destination.amountSats
                val fallback = destination.onChainFallback
                if (amount != null && amount > source.lightningSendableSats() && fallback != null) {
                    onDestination(fallback.copy(amountSats = fallback.amountSats ?: amount))
                    return
                }
                _state.update { it.copy(toText = destination.invoice, mode = SendMode.Lightning) }
                if (amount != null) fillInAmount(amount.toString())
                if (fallback != null) {
                    bitcoinQr = fallback.address
                    bitcoinQrInvoice = destination.invoice
                }
            }
            is Destination.OnChain -> {
                _state.update { it.copy(toText = destination.address, mode = SendMode.Onchain) }
                val amount = destination.amountSats?.takeIf { it != 0L }
                if (amount != null) {
                    fillInAmount(amount.toString())
                } else if (tappedAvailable) {
                    // Only an address without an amount of its own keeps the tapped maximum.
                    fillInAmount(earlierAmount, currency = _state.value.currency, sendsEverything = true)
                }
            }
            Destination.Unrecognised -> {
                _state.update { it.copy(toText = "", amountText = "") }
                raise(okay(SendStrings.NO_BITCOIN_ADDRESS_FOUND, SendStrings.PLEASE_SCAN))
                return
            }
            Destination.UnsupportedLink, Destination.InvalidLink -> {
                _state.update { it.copy(toText = "", amountText = "") }
                raise(refusedLink(destination))
                return
            }
        }
        refreshAvailable()
    }

    /** `nextButtonTapped`, and the amount field's Done. */
    fun onNext() {
        if (_state.value.nextLoading || _state.value.lnurlLoading) return
        if (_state.value.showsAmount && !SendMath.isWellFormedAmount(_state.value.amountText, _state.value.currency)) {
            return raise(okay(SendStrings.OOPS, SendStrings.ENTER_VALID_AMOUNT))
        }
        // Pending LNURL data only belongs to the LNURL it came from.
        if (!_state.value.toText.trim().equals(lnurlSource, ignoreCase = true)) clearPendingLnurl()
        // A pay request with a range is waiting for this amount — `handleLNURLAmountCompletion`.
        if (pendingPay != null) {
            completePayAmount()
            return
        }
        if (_state.value.mode == SendMode.Onchain) {
            if (!source.onchainReady()) onchainUnavailable(quiet = false) else checkOnchain()
        } else {
            checkLightning()
        }
    }

    // ---- The confirm page. ----

    /** `backButtonTapped`. */
    fun onBack() {
        if (_state.value.confirm?.sending == true) return
        closeConfirm()
    }

    // Every way off the confirm page catches up on balances that moved behind it.
    private fun closeConfirm() {
        _state.update { it.copy(confirm = null) }
        if (balancesMovedWhileConfirming) {
            balancesMovedWhileConfirming = false
            refreshAvailable(quiet = true)
        }
    }

    /** `feeButtonTapped` → `switchToFee`. */
    fun onFee(tier: FeeTier) {
        val confirm = _state.value.confirm ?: return
        if (confirm.sending || confirm.vsize <= 0) return
        switchToFee(confirm, tier)
    }

    /** `confirmButtonTapped`. */
    fun onConfirm() {
        val confirm = _state.value.confirm ?: return
        if (confirm.sending) return
        if (confirm.mode == SendMode.Lightning) {
            payLightning(confirm)
        } else if (confirm.maxAvailableFeePerVb != null && confirm.selectedFee == FeeTier.Low) {
            raise(
                SendAlert(
                    title = SendStrings.LOW_FEE,
                    message = SendStrings.LOW_FEE_2,
                    buttons = listOf(SendAlertButton(SendStrings.CHANGE_FEE), SendAlertButton(SendStrings.CONTINUE) { confirmOnchain() }),
                    tag = TestID.Alert.lowFee,
                ),
            )
        } else {
            confirmOnchain()
        }
    }

    /** `lightningFeesTapped`. */
    fun onLightningFeesQuestion() = raise(okay(SendStrings.ALERT_LIGHTNING_FEES, SendStrings.ALERT_LIGHTNING_FEES_2))

    /** A button on the current alert, by position. */
    fun onAlertButton(position: Int) {
        val button = _state.value.alert?.buttons?.getOrNull(position) ?: return
        _state.update { it.copy(alert = null, nfcReading = false) }
        button.onTap()
    }

    /** A button on an alert with a text field, with what was typed into it. */
    fun onAlertText(position: Int, text: String) {
        val button = _state.value.alert?.buttons?.getOrNull(position) ?: return
        _state.update { it.copy(alert = null, nfcReading = false) }
        button.onText?.invoke(text) ?: button.onTap()
    }

    // ---- Internals. ----

    /** Without a conversion rate, the fiat currency is taken back and explained. */
    private fun selectCurrency(currency: AmountCurrency) {
        val before = _state.value
        _state.update { it.copy(currency = currency) }
        if (currency != AmountCurrency.Fiat) return
        scope.launch {
            if (source.fiatPricePerBitcoin() != null || _state.value.currency != AmountCurrency.Fiat) return@launch
            // An amount typed meanwhile was meant in fiat, so it keeps its currency and Next refuses it.
            _state.update { if (it.amountText == before.amountText) it.copy(currency = before.currency) else it }
            raise(okay(SendStrings.OOPS, SendStrings.CONVERSION_FAIL_SEND))
        }
    }

    /** `clearPendingLnurlState`. */
    private fun clearPendingLnurl() {
        lnurlSource = null
        pendingPay = null
        pendingNote = null
    }

    /** An LNURL, a combined QR's address, a tap on Available and an amount the app filled in don't belong to a new code; a typed amount stays. */
    private fun forgetEarlierCode() {
        clearPendingLnurl()
        bitcoinQr = ""
        bitcoinQrInvoice = ""
        toTextIsTyped = false
        didTapAvailable = false
        _state.update { if (it.amountText == filledInAmount) it.copy(amountText = "") else it }
    }

    private fun fillInAmount(
        amount: String,
        currency: AmountCurrency = AmountCurrency.Satoshis,
        sendsEverything: Boolean = false,
    ) {
        filledInAmount = amount
        didTapAvailable = sendsEverything
        _state.update { it.copy(amountText = amount, currency = currency) }
    }

    /** `resetFields`. */
    private fun resetFields() {
        didTapAvailable = false
        bitcoinQr = ""
        bitcoinQrInvoice = ""
        _state.update { it.copy(toText = "", amountText = "") }
    }

    /** `updateAmountLock`: an invoice's own amount, in satoshis. */
    private fun lockInvoiceAmount() {
        val sats = _state.value.invoiceAmountSats ?: return
        if (_state.value.amountText != sats.toString() || _state.value.currency != AmountCurrency.Satoshis) fillInAmount(sats.toString())
    }

    /** `showInvoiceAmountFixed`, when an invoice fixes the amount. */
    private fun invoiceAmountIsFixed(): Boolean {
        val sats = _state.value.invoiceAmountSats ?: return false
        raise(okay(SendStrings.INVOICE, SendStrings.INVOICE_AMOUNT_FIXED.replace("<amount>", SendMath.group(sats))))
        return true
    }

    /** `setSendAllLabel`. */
    private fun refreshAvailable(quiet: Boolean = false) {
        if (_state.value.mode == SendMode.Lightning) {
            availableJob?.cancel()
            _state.update { it.copy(available = SendMath.availableLabel(source.lightningSendableSats()), availableLoading = false) }
            return
        }
        if (!source.onchainReady()) {
            onchainUnavailable(quiet)
            return
        }
        _state.update { it.copy(availableLoading = true) }
        availableJob?.cancel()
        availableJob = scope.launch {
            val estimates = fees ?: source.feeEstimates()?.also { fees = it }
            val spendable = maxOf(source.onchainSpendableSats(), 0L)
            val sendable = if (estimates == null) {
                spendable
            } else {
                (source.drainQuote(null, SendMath.wholeSatPerVb(estimates.hour))?.sendableSats ?: spendable)
                    .also { maxSendableOnchainSats = it }
            }
            _state.update { it.copy(available = SendMath.availableLabel(sendable), availableLoading = false) }
        }
    }

    /** `bdkWalletUnavailable`: the syncing alert, and a wait for the scan. */
    private fun onchainUnavailable(quiet: Boolean) {
        _state.update {
            it.copy(
                available = SendMath.availableLabel(0),
                availableLoading = true,
                alert = if (quiet) it.alert else okay(SendStrings.SYNCING, SendStrings.AWAITING_BDK_SYNC),
                nfcReading = quiet && it.nfcReading,
            )
        }
        if (readinessJob?.isActive == true) return
        readinessJob = scope.launch {
            if (source.awaitOnchainReady()) {
                if (_state.value.mode == SendMode.Onchain) refreshAvailable(quiet = true)
            } else {
                _state.update {
                    it.copy(availableLoading = false, alert = okay(SendStrings.ONCHAIN_SYNC_FAILED_TITLE, SendStrings.ONCHAIN_SYNC_FAILED), nfcReading = false)
                }
            }
        }
    }

    /** `checkSendOnchain`. */
    private fun checkOnchain() {
        // A typed address is sent and shown as a scanned one is.
        val typed = _state.value.toText.trim()
        val normalised = (DestinationParser.parse(typed, source.network) as? Destination.OnChain)?.address
        if (normalised != null && normalised != typed && normalised.equals(typed, ignoreCase = true)) {
            _state.update { it.copy(toText = normalised) }
        }
        val snapshot = _state.value
        val address = snapshot.toText.trim()
        if (address.isEmpty()) return raise(okay(SendStrings.OOPS, SendStrings.PLEASE_ENTER_ADDRESS_OR_INVOICE))

        val parsed = DestinationParser.parse(address, source.network)
        if (SendMath.isLnurl(address) || parsed is Destination.Lightning || parsed is Destination.Lnurl) {
            _state.update { it.copy(mode = SendMode.Lightning) }
            refreshAvailable()
            checkLightning()
            return
        }
        when (parsed) {
            is Destination.OnChain -> Unit
            Destination.UnsupportedLink, Destination.InvalidLink -> return raise(refusedLink(parsed))
            else -> return raise(okay(SendStrings.NO_BITCOIN_ADDRESS_FOUND, SendStrings.PLEASE_SCAN))
        }

        if (snapshot.amountText.isBlank()) return raise(okay(SendStrings.OOPS, SendStrings.PLEASE_ENTER_AMOUNT))

        val tappedAvailable = didTapAvailable
        _state.update { it.copy(nextLoading = true) }
        // An answer for input the user changed meanwhile says nothing about the new input.
        fun stop(alert: SendAlert?) = stopNext(alert.takeIf { isUnchangedSince(snapshot) })
        scope.launch {
            val price = pricePerBitcoin(isRequired = snapshot.currency == AmountCurrency.Fiat)
            var sats = SendMath.parseSats(snapshot.amountText, snapshot.currency, price)
            if (sats == null) return@launch stop(conversionProblem(snapshot.amountText, snapshot.currency, price))
            if (sats <= 0) return@launch stop(okay(SendStrings.OOPS, SendStrings.PLEASE_ENTER_AMOUNT))
            val spendable = source.onchainSpendableSats()
            if (sats > spendable) {
                // `checkSendOnchain`: offer Swap & Pay when Lightning could cover it instead.
                val lightning = source.lightningSendableSats()
                val requested: Long = sats
                if (lightning >= requested) {
                    return@launch stop(
                        SendAlert(
                            title = SendStrings.INSUFFICIENT_FUNDS,
                            message = SendStrings.ONCHAIN_INSUFFICIENT_FUNDS.replace("<amount>", SendMath.group(spendable)) +
                                "\n\n" + SendStrings.SWAP_INSUFFICIENT_FUNDS_LIGHTNING.replace("<amount>", SendMath.group(lightning)),
                            buttons = listOf(
                                // `cancelSwapOffer` clears the amount.
                                SendAlertButton(SendStrings.CANCEL) { _state.update { it.copy(amountText = "") } },
                                SendAlertButton(SendStrings.SWAP_AND_PAY) { _effects.trySend(SendEffect.SwapAndPayAddress(address, requested)) },
                            ),
                        ),
                    )
                }
                return@launch stop(okay(SendStrings.OOPS, SendStrings.SPENDABLE_BALANCE))
            }

            val estimates = source.feeEstimates()
                ?: return@launch stop(okay(SendStrings.OOPS, "${SendStrings.CANNOT_PROCEED}. Error: Couldn't fetch recommended fees."))
            fees = estimates

            val drain = source.drainQuote(address, SendMath.wholeSatPerVb(estimates.hour))
            val sendingMaximum = drain != null && (tappedAvailable || sats == maxSendableOnchainSats || sats == drain.sendableSats)
            if (drain != null && !sendingMaximum && sats > drain.sendableSats) {
                val shortfall = SendMath.group(sats - drain.sendableSats)
                return@launch stop(okay(SendStrings.OOPS, SendStrings.SEND_FEWER_SATOSHIS.replace("<less>", shortfall)))
            }
            var drainTotal: Long? = null
            if (sendingMaximum) {
                sats = drain.sendableSats
                drainTotal = drain.sendableSats + drain.feeSats
            }

            val vsize = if (sendingMaximum) {
                drain.vsize
            } else {
                source.transactionVsize(address, sats, SendMath.wholeSatPerVb(estimates.hour)).getOrElse { failure ->
                    return@launch stop(okay(SendStrings.OOPS, failure.message ?: "${SendStrings.CANNOT_PROCEED}."))
                }
            }

            val symbol = source.fiatCurrency().symbol
            var confirm = ConfirmState(
                mode = SendMode.Onchain,
                addressOrInvoice = address,
                displayedAddress = address,
                amountSats = sats,
                amountFiat = SendMath.formattedFiat(sats, price, symbol),
                pricePerBitcoin = price,
                fiatSymbol = symbol,
                vsize = vsize,
                fees = estimates,
                sendingMaximum = sendingMaximum,
                drainTotalSats = drainTotal,
            )
            // Not even the cheapest tier fits: offer the most the balance can pay, as "Slow".
            val lowest = SendMath.feeSats(estimates.economy, vsize)
            val availableForFee = spendable - sats
            if (lowest > availableForFee) {
                val perVb = if (vsize > 0) availableForFee.toDouble() / vsize else 1.0
                confirm = confirm.copy(maxAvailableFeePerVb = maxOf(perVb, 1.0), selectedFee = FeeTier.Low)
            }
            if (!isUnchangedSince(snapshot)) return@launch stopNext()
            if (sendingMaximum) fillInAmount(sats.toString(), sendsEverything = true)
            _state.update { it.copy(nextLoading = false, confirm = confirm) }
        }
    }

    /** `checkSendLightning`. */
    private fun checkLightning() {
        val snapshot = _state.value
        val entered = snapshot.toText.trim()
        if (entered.isEmpty()) return raise(okay(SendStrings.OOPS, SendStrings.PLEASE_ENTER_ADDRESS_OR_INVOICE))

        val destination = DestinationParser.parse(entered, source.network)
        if (destination is Destination.Lnurl || SendMath.isLnurl(entered)) {
            return handleLnurl(entered, destination as? Destination.Lnurl, LnurlSource.ManualEntry)
        }

        when (destination) {
            is Destination.OnChain -> {
                _state.update { it.copy(toText = destination.address, mode = SendMode.Onchain) }
                refreshAvailable()
                if (source.onchainReady()) checkOnchain()
                return
            }
            is Destination.Lightning -> Unit
            Destination.UnsupportedLink, Destination.InvalidLink -> return raise(refusedLink(destination))
            else -> {
                val message = if (entered.lowercase().startsWith("lno")) SendStrings.BOLT12_NOT_SUPPORTED
                else SendStrings.INVALID_INVOICE_2.replace("<invoice>", entered)
                return raise(okay(SendStrings.OOPS, message))
            }
        }

        // A plain invoice drops any LNURL description left from an earlier request.
        pendingNote = null
        _state.update { it.copy(nextLoading = true) }
        scope.launch { confirmInvoice(destination, destination.invoice, snapshot) }
    }

    /**
     * The rest of `checkSendLightning`: an amount (the invoice's, else the field's), the balance
     * check, and the confirm page showing [displayed] as the address. Next shows as loading
     * until then, so a second tap can't ask for another invoice.
     */
    private suspend fun confirmInvoice(
        destination: Destination.Lightning,
        displayed: String,
        snapshot: SendUiState,
    ) {
        val invoiceAmount = destination.amountSats
        val price = pricePerBitcoin(isRequired = invoiceAmount == null && snapshot.currency == AmountCurrency.Fiat)
        stopNext()
        if (!isUnchangedSince(snapshot)) return
        val sats = invoiceAmount ?: SendMath.parseSats(snapshot.amountText, snapshot.currency, price)?.takeIf { it > 0 }
        if (sats == null) {
            raise(conversionProblem(snapshot.amountText, snapshot.currency, price) ?: amountMissing())
            return
        }
        val sendable = source.lightningSendableSats()
        if (sats > sendable) {
            val lightningShort = SendStrings.LIGHTNING_INSUFFICIENT_FUNDS.replace("<amount>", SendMath.group(sendable))
            // `checkAvailableOnchainBalance`: offer Swap & Pay when the on-chain balance could cover it.
            val onchain = source.onchainSpendableSats()
            if (onchain >= sats) {
                raise(
                    SendAlert(
                        title = SendStrings.INSUFFICIENT_FUNDS,
                        message = lightningShort + "\n\n" + SendStrings.SWAP_INSUFFICIENT_FUNDS.replace("<amount>", SendMath.group(onchain)),
                        buttons = listOf(
                            SendAlertButton(SendStrings.CANCEL),
                            SendAlertButton(SendStrings.SWAP_AND_PAY) { _effects.trySend(SendEffect.SwapAndPayInvoice(destination.invoice, sats)) },
                        ),
                    ),
                )
            } else {
                raise(okay(SendStrings.INSUFFICIENT_FUNDS, lightningShort))
            }
            return
        }
        val symbol = source.fiatCurrency().symbol
        if (snapshot.amountText != filledInAmount && SendMath.parseSats(snapshot.amountText, snapshot.currency, price) == sats) {
            // A typed amount stays the user's own.
            filledInAmount = null
            _state.update { it.copy(amountText = sats.toString(), currency = AmountCurrency.Satoshis) }
        } else {
            fillInAmount(sats.toString())
        }
        _state.update {
            it.copy(
                confirm = ConfirmState(
                    mode = SendMode.Lightning,
                    addressOrInvoice = destination.invoice,
                    displayedAddress = displayed,
                    amountSats = sats,
                    amountFiat = SendMath.formattedFiat(sats, price, symbol),
                    pricePerBitcoin = price,
                    fiatSymbol = symbol,
                    lightningFeesSats = SendMath.maxRoutingFeeSats(sats),
                    invoiceHasAmount = invoiceAmount != null,
                ),
            )
        }
    }

    private fun refusedLink(link: Destination) =
        okay(
            SendStrings.OOPS,
            if (link == Destination.UnsupportedLink) SendStrings.UNSUPPORTED_PAYMENT_LINK else SendStrings.INVALID_PAYMENT_LINK,
        )

    /** Why a fiat amount couldn't be converted; null when the rate isn't the problem. */
    private fun conversionProblem(amountText: String, currency: AmountCurrency, price: Double?): SendAlert? =
        okay(SendStrings.OOPS, SendStrings.CONVERSION_FAIL_SEND)
            .takeIf { currency == AmountCurrency.Fiat && amountText.isNotBlank() && price == null }

    private fun amountMissing() = SendAlert(
        title = SendStrings.INVOICE,
        message = SendStrings.AMOUNT_MISSING,
        buttons = listOf(SendAlertButton(SendStrings.OKAY)),
        tag = TestID.Alert.amountMissing,
    )

    private fun switchToFee(confirm: ConfirmState, tier: FeeTier) {
        var next = confirm.copy(selectedFee = tier)
        val feeInSats = next.feeFor(tier)
        val drainTotal = next.drainTotalSats
        if (next.sendingMaximum && drainTotal != null) {
            val amount = maxOf(drainTotal - feeInSats, 0L)
            next = next.copy(amountSats = amount, amountFiat = SendMath.formattedFiat(amount, next.pricePerBitcoin, next.fiatSymbol))
        }
        _state.update { it.copy(confirm = next) }

        // `canAffordFees`.
        val spendable = source.onchainSpendableSats()
        if (!next.sendingMaximum && feeInSats + next.amountSats > spendable) {
            raise(
                SendAlert(
                    title = SendStrings.BALANCE_2,
                    message = SendStrings.INSUFFICIENT_ONCHAIN_BALANCE.replace("<fee>", "$spendable sats"),
                    buttons = listOf(SendAlertButton(SendStrings.UPDATE_AMOUNT) { updateAmountToFit(feeInSats) }, SendAlertButton(SendStrings.CLOSE)),
                    tag = TestID.Alert.insufficientOnchainBalance,
                ),
            )
            return
        }
        // `checkHighFeeRate`.
        if (next.amountSats > 0 && feeInSats.toDouble() / next.amountSats > 0.1) {
            raise(okay(SendStrings.HIGH_FEE_RATE, SendStrings.HIGH_FEE_RATE_2))
        }
    }

    /** `handleAmountChange`: the spendable balance less the selected fee. */
    private fun updateAmountToFit(feeInSats: Long) {
        val confirm = _state.value.confirm ?: return
        val amount = maxOf(source.onchainSpendableSats() - feeInSats, 0L)
        val updated = confirm.copy(amountSats = amount, amountFiat = SendMath.formattedFiat(amount, confirm.pricePerBitcoin, confirm.fiatSymbol))
        fillInAmount(String.format(java.util.Locale.US, "%.8f", amount / 100_000_000.0), AmountCurrency.Bitcoin)
        _state.update { it.copy(confirm = updated) }
        switchToFee(updated, updated.selectedFee)
    }

    /** `proceedWithOnchainConfirmation`. */
    private fun confirmOnchain() {
        val confirm = _state.value.confirm ?: return
        val fee = SendMath.feeSats(confirm.selectedRate, confirm.vsize)
        raise(
            SendAlert(
                title = SendStrings.SEND_TRANSACTION,
                message = SendStrings.SEND_CONFIRMATION
                    .replace("<amount>", SendMath.group(confirm.amountSats))
                    .replace("<fees>", SendMath.group(fee))
                    .replace("<address>", confirm.addressOrInvoice),
                buttons = listOf(SendAlertButton(SendStrings.CANCEL), SendAlertButton(SendStrings.CONFIRM) { performOnchain() }),
            ),
        )
    }

    /** `performOnchainTransaction`. */
    private fun performOnchain() {
        val confirm = _state.value.confirm ?: return
        if (confirm.sending) return
        onSendingChange(true)
        setSending(true)
        paymentScope.launch {
            val result = source.sendOnchain(
                address = confirm.addressOrInvoice,
                amountSats = confirm.amountSats,
                satPerVb = SendMath.wholeSatPerVb(confirm.selectedRate),
                sendAll = confirm.sendingMaximum,
            )
            val txId = result.getOrElse { failure ->
                setSending(false)
                raisePaymentResult(
                    SendAlert(
                        title = SendStrings.ERROR,
                        message = "${SendStrings.TRANSACTION_ERROR}: ${failure.message}",
                        buttons = listOf(SendAlertButton(SendStrings.OKAY)),
                        tag = TestID.Alert.transactionError,
                    ),
                )
                return@launch
            }
            finishSend(txId)
        }.invokeOnCompletion { onSendingChange(false) }
    }

    /** `performLightningPayment`. */
    private fun payLightning(confirm: ConfirmState) {
        onSendingChange(true)
        setSending(true)
        paymentScope.launch {
            val result = source.payInvoice(confirm.addressOrInvoice, if (confirm.invoiceHasAmount) null else confirm.amountSats)
            val note = pendingNote
            pendingNote = null
            val paymentId = result.getOrElse { failure ->
                closeConfirm()
                if (failure is LightningPaymentFailedException) {
                    // The network gave up on it: the node's `paymentFailed` alert explains why, as on
                    // iOS, where Send only resets its fields. A second alert here would stack on it.
                    setSending(false)
                } else {
                    raisePaymentResult(okay(SendStrings.UNEXPECTED_ERROR, SendStrings.FAILED_INVOICE_PAYMENT_1.replace("<message>", failure.message.orEmpty())))
                }
                return@launch
            }
            finishSend(paymentId, note, isLightning = true)
        }.invokeOnCompletion { onSendingChange(false) }
    }

    /**
     * `addNewPaymentToTable`, or the success alert when the wallet has not seen it yet.
     *
     * @param note an LNURL description, stored against the history row's id as iOS stores it
     *   against `kind.transactionID ?? id`.
     */
    private suspend fun finishSend(id: String, note: String? = null, isLightning: Boolean = false) {
        val historyId = source.settledTransactionId(id)
        if (note != null) source.storeTransactionNote(historyId ?: id, note)
        // Also for a closed Send, whose sheet can be rebuilt open after sliding away.
        resetFields()
        _state.update { it.copy(confirm = null) }
        if (sendIsClosed) {
            // A payment that is still pending is reported by the node once it ends.
            if (isLightning && source.lightningPaymentIsPending(id)) return
            if (historyId != null) {
                source.openTransactionOutsideSend(historyId, SendStrings.SUCCESS, SendStrings.TRANSACTION_SUCCESS)
            } else {
                source.alertOutsideSend(SendStrings.SUCCESS, SendStrings.TRANSACTION_SUCCESS)
            }
            return
        }
        balancesMovedWhileConfirming = false
        refreshAvailable(quiet = true)
        if (historyId != null) {
            _effects.send(SendEffect.OpenTransaction(historyId))
        } else {
            raise(okay(SendStrings.SUCCESS, SendStrings.TRANSACTION_SUCCESS))
        }
    }

    // ---- LNURL — `SendLNURL.swift`. ----

    /** `handleLNURL(code:)`. [parsed] is what [DestinationParser] made of [entered], if anything. */
    private fun handleLnurl(entered: String, parsed: Destination.Lnurl?, origin: LnurlSource) {
        val lnurl = parsed ?: DestinationParser.parse(entered, source.network) as? Destination.Lnurl
            ?: return raise(lnurlStatus(SendStrings.LNURL_FAIL_3))
        clearPendingLnurl()
        lnurlSource = lnurl.raw
        _state.update { it.copy(toText = lnurl.raw) }
        when (val target = lnurl.target) {
            is LnurlTarget.Auth -> showAuth(target.callbackUrl, target.k1Hex, target.action, origin)
            is LnurlTarget.Service -> fetchService(target.url, displayed = lnurl.raw, origin)
        }
    }

    private fun fetchService(url: String, displayed: String, origin: LnurlSource) {
        endpointProblem(url)?.let { return raise(it) }
        setLnurlLoading(true)
        scope.launch {
            val reply = source.lnurlGet(url)
            // Drop the answer if the recipient changed while it loaded.
            if (lnurlSource != displayed) return@launch setLnurlLoading(false)
            val body = reply.getOrNull()
            if (body == null) {
                setLnurlLoading(false)
                return@launch raise(lnurlRequestFailed(reply.exceptionOrNull()) { fetchService(url, displayed, origin) })
            }
            when (val response = LnurlService.parse(body)) {
                is LnurlServiceResponse.Pay -> if (permitted(LnurlAction.Pay, origin)) handlePay(response, displayed)
                is LnurlServiceResponse.Withdraw -> {
                    setLnurlLoading(false)
                    if (permitted(LnurlAction.Withdraw, origin)) handleWithdraw(response)
                }
                is LnurlServiceResponse.Login -> {
                    setLnurlLoading(false)
                    showAuth(response.callback, response.k1, response.action, origin)
                }
                LnurlServiceResponse.Unsupported -> {
                    setLnurlLoading(false)
                    raise(lnurlStatus(SendStrings.LNURL_FAIL_4))
                }
                LnurlServiceResponse.Unreadable -> {
                    // iOS's decode failure, which its `.failure` branch answers with a retry.
                    setLnurlLoading(false)
                    raise(lnurlRequestFailed(null) { fetchService(url, displayed, origin) })
                }
            }
        }
    }

    private fun permitted(action: LnurlAction, origin: LnurlSource): Boolean =
        when (val permission = LnurlSourcePolicy.permit(action, origin)) {
            LnurlPermission.Allowed -> true
            is LnurlPermission.Denied -> {
                setLnurlLoading(false)
                raise(lnurlStatus(permission.reason))
                false
            }
        }

    /** `handlePayRequest`. One amount is confirmed in an alert; a range waits for the amount field. */
    private fun handlePay(pay: LnurlServiceResponse.Pay, displayed: String) {
        val validAmounts = pay.minSendableMsat >= 1 && pay.minSendableMsat <= pay.maxSendableMsat
        val problem = endpointProblem(pay.callback) ?: lnurlStatus(SendStrings.LNURL_INVALID_AMOUNTS).takeIf { !validAmounts }
        if (problem != null) {
            setLnurlLoading(false)
            return raise(problem)
        }
        if (pay.minSendableMsat == pay.maxSendableMsat) {
            setLnurlLoading(false)
            raise(
                SendAlert(
                    title = SendStrings.PAY_REQUEST,
                    message = SendStrings.PAY_REQUEST_1.replace("<payable>", "${pay.minSendableMsat / MSAT_PER_SAT}"),
                    buttons = listOf(
                        SendAlertButton(SendStrings.CANCEL),
                        SendAlertButton(SendStrings.CONFIRM) { sendPayRequest(pay, pay.minSendableMsat, displayed) },
                    ),
                ),
            )
            return
        }
        pendingPay = PendingPay(pay, displayed)
        if (_state.value.amountText.isNotBlank()) {
            completePayAmount()
        } else {
            setLnurlLoading(false)
            _state.update { it.copy(amountText = "", focusAmountRequests = it.focusAmountRequests + 1) }
        }
    }

    /** `handleLNURLAmountCompletion`. */
    private fun completePayAmount() {
        val pending = pendingPay ?: return
        val pay = pending.request
        val snapshot = _state.value
        _state.update { it.copy(nextLoading = true) }
        scope.launch {
            val price = if (snapshot.currency == AmountCurrency.Fiat) source.fiatPricePerBitcoin() else null
            stopNext()
            if (pendingPay !== pending || !isUnchangedSince(snapshot)) return@launch setLnurlLoading(false)
            val sats = SendMath.parseSats(snapshot.amountText.trim(), snapshot.currency, price)?.takeIf { it > 0 }
            if (sats == null) {
                setLnurlLoading(false)
                return@launch raise(conversionProblem(snapshot.amountText, snapshot.currency, price) ?: amountMissing())
            }
            val msat = sats * MSAT_PER_SAT
            if (msat < pay.minSendableMsat || msat > pay.maxSendableMsat) {
                setLnurlLoading(false)
                return@launch raise(
                    okay(
                        SendStrings.OOPS,
                        SendStrings.LNURL_BETWEEN
                            .replace("<min>", "${pay.minSendableMsat / MSAT_PER_SAT}")
                            .replace("<max>", "${pay.maxSendableMsat / MSAT_PER_SAT}"),
                    ),
                )
            }
            pendingPay = null
            sendPayRequest(pay, msat, pending.displayed)
        }
    }

    /**
     * `sendPayRequest`: fetch the invoice, check it is for this amount, this network and the
     * service's metadata, then the confirm page — the user's consent — rather than paying on arrival.
     */
    private fun sendPayRequest(pay: LnurlServiceResponse.Pay, amountMsat: Long, displayed: String) {
        val requestedFor = lnurlSource
        setLnurlLoading(true)
        scope.launch {
            val reply = source.lnurlGet(LnurlService.withQuery(pay.callback, "amount" to amountMsat.toString()))
            val body = reply.getOrNull()
            setLnurlLoading(false)
            // Drop the invoice if the recipient changed while it loaded.
            if (lnurlSource != requestedFor) return@launch
            if (body == null) {
                return@launch raise(lnurlRequestFailed(reply.exceptionOrNull()) { sendPayRequest(pay, amountMsat, displayed) })
            }
            when (val answer = LnurlService.parsePayCallback(body)) {
                is LnurlPayCallback.Refused ->
                    raise(okay(SendStrings.PAY_REQUEST, "${SendStrings.LNURL_FAIL_2} ${answer.detail ?: SendStrings.UNEXPECTED_ERROR}"))
                LnurlPayCallback.Unreadable ->
                    raise(lnurlRequestFailed(null) { sendPayRequest(pay, amountMsat, displayed) })
                is LnurlPayCallback.Invoice -> {
                    val snapshot = _state.value
                    _state.update { it.copy(nextLoading = true) }
                    val invoice = DestinationParser.parse(answer.pr, source.network) as? Destination.Lightning
                    val facts = invoice?.let { source.decodeInvoice(it.invoice) }
                    if (invoice == null || facts == null ||
                        !LnurlService.invoiceMatches(amountMsat, pay.metadata, facts.amountMsat, facts.descriptionHashHex)
                    ) {
                        return@launch stopNext(okay(SendStrings.PAY_REQUEST, SendStrings.LNURL_INVOICE_MISMATCH))
                    }
                    if (lnurlSource != requestedFor) return@launch stopNext()
                    pendingNote = pay.description
                    confirmInvoice(invoice, displayed, snapshot)
                }
            }
        }
    }

    /** `handleWithdrawRequest`. */
    private fun handleWithdraw(withdraw: LnurlServiceResponse.Withdraw) {
        endpointProblem(withdraw.callback)?.let { return raise(it) }
        val min = withdraw.minWithdrawableMsat
        // LUD-03 allows a minimum of 0, but something must be on offer.
        if (min < 0 || min > withdraw.maxWithdrawableMsat || withdraw.maxWithdrawableMsat <= 0) {
            return raise(lnurlStatus(SendStrings.LNURL_INVALID_AMOUNTS))
        }
        if (min == withdraw.maxWithdrawableMsat) {
            raise(
                SendAlert(
                    title = SendStrings.WITHDRAW_REQUEST,
                    message = SendStrings.WITHDRAW_REQUEST_3.replace("<withdrawable>", "${min / MSAT_PER_SAT}"),
                    buttons = listOf(
                        SendAlertButton(SendStrings.CANCEL),
                        SendAlertButton(SendStrings.CONFIRM) { sendWithdrawRequest(withdraw, min) },
                    ),
                ),
            )
        } else {
            askWithdrawAmount(withdraw, note = null)
        }
    }

    /** `askForWithdrawAmount`: re-asked, with the reason first, until the amount is in range. */
    private fun askWithdrawAmount(withdraw: LnurlServiceResponse.Withdraw, note: String?) {
        val range = SendStrings.WITHDRAW_REQUEST_1
            .replace("<minwithdrawable>", "${withdraw.minWithdrawableMsat / MSAT_PER_SAT}")
            .replace("<maxwithdrawable>", "${withdraw.maxWithdrawableMsat / MSAT_PER_SAT}")
        raise(
            SendAlert(
                title = SendStrings.WITHDRAW_REQUEST,
                message = note?.let { "$it\n\n$range" } ?: range,
                buttons = listOf(
                    SendAlertButton(SendStrings.CANCEL),
                    SendAlertButton(SendStrings.CONFIRM, onText = { text ->
                        val msat = text.trim()
                            .takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
                            ?.toLongOrNull()
                            ?.takeIf { it > 0 }
                            ?.times(MSAT_PER_SAT)
                        if (msat == null || msat < withdraw.minWithdrawableMsat || msat > withdraw.maxWithdrawableMsat) {
                            askWithdrawAmount(withdraw, SendStrings.WITHDRAW_OUT_OF_RANGE)
                        } else {
                            sendWithdrawRequest(withdraw, msat)
                        }
                    }),
                ),
                tag = TestID.Alert.withdrawRequest,
                field = SendAlertField(SendStrings.AMOUNT_IN_SATOSHIS),
            ),
        )
    }

    /** `sendWithdrawRequest`: an invoice for the amount, handed to the service. Success is silent. */
    private fun sendWithdrawRequest(withdraw: LnurlServiceResponse.Withdraw, amountMsat: Long) {
        setLnurlLoading(true)
        scope.launch {
            val invoice = source.createInvoice(amountMsat, "").getOrElse {
                setLnurlLoading(false)
                return@launch raise(okay(SendStrings.UNEXPECTED_ERROR, SendStrings.INVOICE_CREATE_FAIL))
            }
            withdrawTo(withdraw, invoice, amountMsat, nowMillis())
        }
    }

    /** A retry hands the service the same [invoice], so one k1 is never given two, until it is about to expire. */
    private suspend fun withdrawTo(withdraw: LnurlServiceResponse.Withdraw, invoice: String, amountMsat: Long, createdAtMillis: Long) {
        setLnurlLoading(true)
        val reply = source.lnurlGet(LnurlService.withQuery(withdraw.callback, "k1" to withdraw.k1, "pr" to invoice))
        val body = reply.getOrNull()
        setLnurlLoading(false)
        val retry: () -> Unit = {
            if (nowMillis() - createdAtMillis < WITHDRAW_INVOICE_REUSE_MILLIS) {
                scope.launch { withdrawTo(withdraw, invoice, amountMsat, createdAtMillis) }
            } else {
                sendWithdrawRequest(withdraw, amountMsat)
            }
        }
        if (body == null) return raise(lnurlRequestFailed(reply.exceptionOrNull(), retry))
        val status = LnurlService.parseStatus(body) ?: return raise(lnurlRequestFailed(null, retry))
        if (!status.ok) {
            raise(okay(SendStrings.WITHDRAW_REQUEST, "${SendStrings.LNURL_FAIL_1} ${status.reason ?: SendStrings.UNEXPECTED_ERROR}"))
        }
    }

    /** `showLNURLAuthConfirmation`: https, a 32-byte k1, and the user's go-ahead. */
    private fun showAuth(callback: String, k1Hex: String, action: String?, origin: LnurlSource) {
        val endpoint = LnurlEndpoint.validate(callback)
        if (endpoint is LnurlEndpointCheck.Rejected && endpoint.insecure) return raise(lnurlStatus(SendStrings.LNURL_INSECURE))
        val validK1 = k1Hex.length == 64 && k1Hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        if (endpoint !is LnurlEndpointCheck.Usable || !validK1) return raise(lnurlStatus(SendStrings.LNAUTH_3))
        if (!permitted(LnurlAction.Auth, origin)) return
        val actionText = LnurlAuthKeys.actionText(action)
        raise(
            SendAlert(
                title = SendStrings.LNURL_STATUS,
                message = SendStrings.LNAUTH_1.replace("<action>", actionText.lowercase()).replace("<domain>", endpoint.host),
                buttons = listOf(
                    SendAlertButton(SendStrings.CANCEL),
                    SendAlertButton(actionText) { performAuth(callback, endpoint.host, k1Hex.lowercase()) },
                ),
            ),
        )
    }

    /** `performLnurlAuth`. */
    private fun performAuth(callback: String, host: String, k1Hex: String) {
        setLnurlLoading(true)
        scope.launch {
            val signed = source.lnurlAuthSign(host, k1Hex).getOrNull()
            if (signed == null) {
                setLnurlLoading(false)
                return@launch raise(lnurlStatus(SendStrings.LNAUTH_3))
            }
            val (key, signature) = signed
            val body = source.lnurlGet(LnurlService.withQuery(callback, "k1" to k1Hex, "sig" to signature, "key" to key)).getOrNull()
            setLnurlLoading(false)
            if (body == null) return@launch raise(lnurlStatus(SendStrings.LNAUTH_3))
            val status = LnurlService.parseStatus(body)
            raise(lnurlStatus(if (status?.ok == true) SendStrings.LNAUTH_2 else status?.reason ?: SendStrings.LNAUTH_3))
        }
    }

    private fun setLnurlLoading(loading: Boolean) = _state.update { it.copy(lnurlLoading = loading) }

    /** Why [url] can't be used, or null when it can. */
    private fun endpointProblem(url: String): SendAlert? =
        (LnurlEndpoint.validate(url) as? LnurlEndpointCheck.Rejected)
            ?.let { lnurlStatus(if (it.insecure) SendStrings.LNURL_INSECURE else SendStrings.LNURL_FAIL_3) }

    private fun lnurlStatus(message: String) = okay(SendStrings.LNURL_STATUS, message)

    /**
     * `lnurlfail3` after an LNURL request that failed, with Cancel and Try again — iOS's
     * `.failure` branches in `handleLNURL`, `sendPayRequest` and `sendWithdrawRequest` (#100).
     * A request that can never succeed, like a rejected endpoint or a 404, keeps its single Okay.
     */
    private fun lnurlRequestFailed(failure: Throwable?, retry: () -> Unit): SendAlert =
        if ((failure as? LnurlHttpException)?.permanent == true) {
            lnurlStatus(SendStrings.LNURL_FAIL_3)
        } else {
            SendAlert(
                title = SendStrings.LNURL_STATUS,
                message = SendStrings.LNURL_FAIL_3,
                buttons = listOf(
                    SendAlertButton(SendStrings.CANCEL),
                    SendAlertButton(SendStrings.TRY_AGAIN, onTap = retry),
                ),
            )
        }

    private fun setSending(sending: Boolean) = _state.update { state ->
        state.copy(confirm = state.confirm?.copy(sending = sending))
    }

    // A price that only adds the fiat value to the confirm page isn't worth a long wait.
    private suspend fun pricePerBitcoin(isRequired: Boolean): Double? =
        if (isRequired) source.fiatPricePerBitcoin() else withTimeoutOrNull(DISPLAY_PRICE_TIMEOUT_MS) { source.fiatPricePerBitcoin() }

    /** The send page still shows, with the input it had in [snapshot]. */
    private fun isUnchangedSince(snapshot: SendUiState): Boolean = _state.value.let {
        it.confirm == null && it.toText == snapshot.toText && it.amountText == snapshot.amountText &&
            it.currency == snapshot.currency && it.mode == snapshot.mode
    }

    private var closing = false

    // The sheet slides away before its entry is popped and the scope ends, and comes back when rebuilt.
    fun onClosingChange(closing: Boolean) {
        this.closing = closing
    }

    private val sendIsClosed: Boolean get() = closing || !scope.isActive

    private fun raisePaymentResult(alert: SendAlert) {
        if (sendIsClosed) source.alertOutsideSend(alert.title, alert.message) else raise(alert)
    }

    private fun stopNext(alert: SendAlert? = null) {
        _state.update { it.copy(nextLoading = false, alert = alert ?: it.alert, nfcReading = it.nfcReading && alert == null) }
    }

    private fun raise(alert: SendAlert) = _state.update { it.copy(alert = alert, nfcReading = false) }

    private fun okay(title: String, message: String) = SendAlert(title, message, listOf(SendAlertButton(SendStrings.OKAY)))

    private companion object {
        const val MSAT_PER_SAT = 1_000L
        const val DISPLAY_PRICE_TIMEOUT_MS = 5_000L

        // The invoice expires after an hour, so leave the service time to pay it.
        const val WITHDRAW_INVOICE_REUSE_MILLIS = 50 * 60_000L
    }
}
