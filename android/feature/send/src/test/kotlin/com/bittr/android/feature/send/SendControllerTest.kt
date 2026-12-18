package com.bittr.android.feature.send

import com.bittr.android.core.common.destination.BitcoinNetwork
import com.bittr.android.core.common.destination.Destination
import com.bittr.android.core.lnurl.LnurlSource
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun sha256(text: String) =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

class SendControllerTest {

    private val address = "bcrt1qz2d3feqzlr3ggslt3ugs768utz8kmweah95qgv"

    // As a user types it: one character at a time, never a paste.
    private fun SendController.type(text: String) = text.indices.forEach { onToChange(text.take(it + 1), text.substring(it, it + 1)) }

    private class FakeSource(
        private val lightningBalance: Long = 0L,
        private val responses: Map<String, String> = emptyMap(),
        private val hasChannel: Boolean = true,
        override val walletUpdates: Flow<Any> = emptyFlow(),
    ) : SendSource {
        override val network: BitcoinNetwork = BitcoinNetwork.entries.first { it.bech32Hrp == "bcrt" }
        var sent: Triple<String, Long, Boolean>? = null
        val fetched = mutableListOf<String>()
        val notes = mutableMapOf<String, String>()

        /** URLs whose next fetch fails, as a dropped connection would, before they answer. */
        val failOnce = mutableSetOf<String>()

        /** URLs whose next answer is an HTML page, as a proxy's error page would be, before they answer. */
        val htmlOnce = mutableSetOf<String>()

        /** URLs that answer HTTP 404 with no JSON, as a mistyped lightning address does. */
        val notFound = mutableSetOf<String>()

        /** Runs once, while the request for this URL, "price", "fees" or "decode" is under way. */
        var during: Pair<String, suspend () -> Unit>? = null
        private suspend fun underWay(request: String) {
            val (awaited, action) = during ?: return
            if (awaited != request) return
            during = null
            action()
        }

        override suspend fun lnurlGet(url: String): Result<String> {
            fetched += url
            underWay(url)
            if (failOnce.remove(url)) return Result.failure(java.io.IOException("connection reset"))
            if (url in notFound) return Result.failure(LnurlHttpException(404))
            if (htmlOnce.remove(url)) return Result.success("<html>busy</html>")
            return responses[url]?.let { Result.success(it) } ?: Result.failure(IllegalStateException("404"))
        }
        var invoiceFacts: InvoiceFacts? = InvoiceFacts(150_000, sha256("""[["text/plain","Pay to e2ebittr"]]"""))
        override suspend fun decodeInvoice(invoice: String): InvoiceFacts? {
            underWay("decode")
            return invoiceFacts
        }
        var invoicesCreated = 0
        override suspend fun createInvoice(amountMsat: Long, description: String): Result<String> {
            invoicesCreated++
            return Result.success("lnbcrt-withdraw-$amountMsat")
        }
        override fun storeTransactionNote(transactionId: String, note: String) {
            notes[transactionId] = note
        }

        override fun onchainReady() = true
        override suspend fun awaitOnchainReady() = true
        override fun onchainSpendableSats() = 294_424L
        var lightning = lightningBalance
        var lightningReads = 0
        override fun lightningSendableSats() = lightning.also { lightningReads++ }
        override fun hasLightningChannel() = hasChannel
        var activeChannel = true
        override fun hasActiveChannel() = activeChannel
        override suspend fun feeEstimates(): FeeEstimates {
            underWay("fees")
            return FeeEstimates(fastest = 10.0, hour = 5.0, economy = 1.0)
        }
        var drainSendable = 290_000L
        override suspend fun drainQuote(address: String?, satPerVb: Long) = DrainQuote(sendableSats = drainSendable, feeSats = 2_000, vsize = 150)
        override suspend fun transactionVsize(address: String, amountSats: Long, satPerVb: Long) = Result.success(141L)
        var duringSend: () -> Unit = {}
        var sendFails = false
        override suspend fun sendOnchain(address: String, amountSats: Long, satPerVb: Long, sendAll: Boolean): Result<String> {
            duringSend()
            yield()
            sent = Triple(address, amountSats, sendAll)
            return if (sendFails) Result.failure(IllegalStateException("insufficient funds")) else Result.success("txid")
        }
        override var paymentScope: CoroutineScope? = null
        val openedOutsideSend = mutableListOf<String>()
        val alertsOutsideSend = mutableListOf<String>()
        var paymentIsPending = false
        override suspend fun lightningPaymentIsPending(id: String) = paymentIsPending
        override fun openTransactionOutsideSend(id: String, alertTitle: String, alertMessage: String) {
            openedOutsideSend += id
        }
        override fun alertOutsideSend(title: String, message: String) {
            alertsOutsideSend += title
        }
        var payment: Result<String> = Result.success("hash")
        override suspend fun payInvoice(invoice: String, amountSats: Long?): Result<String> {
            duringSend()
            yield()
            return payment
        }
        var settled = true
        override suspend fun settledTransactionId(id: String) = id.takeIf { settled }
        override fun fiatCurrency() = FiatCurrency("EUR", "€")
        var price: Double? = 100_000.0
        override suspend fun fiatPricePerBitcoin(): Double? {
            underWay("price")
            return price
        }
    }

    private val invoice150Sats =
        "lnbcrt1500n1qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0jqgfzyvjz2f389q5" +
            "j52ev95hz7vp3xgengdfkxuurjw3m8s7nu06qg9pyx3z9ger5sj22fdxy6nj0dnuknp"

    private val lightningAddress = "e2ebittr@pay.example.com"
    private val wellKnown = "https://pay.example.com/.well-known/lnurlp/e2ebittr"
    private val callback = "https://pay.example.com/lnurlp/cb/e2ebittr"

    private fun payRequest(min: Long, max: Long) =
        """{"tag":"payRequest","callback":"$callback","minSendable":$min,"maxSendable":$max,"metadata":"[[\"text/plain\",\"Pay to e2ebittr\"]]"}"""

    @Test
    fun `a bitcoin amount drops spaces and refuses a minus or a second separator`() = runTest {
        val controller = SendController(FakeSource(), this)
        controller.type(address)
        controller.onCurrencyButton()
        controller.onAlertButton(1) // Bitcoin
        controller.onAmountChange(" 0.000 01 ")
        assertEquals("0.00001", controller.state.value.amountText)

        for (malformed in listOf("-0.1", "0.1.2", "0,1.2", "1,,2")) {
            controller.onAmountChange(malformed)
            controller.onNext()
            assertEquals(malformed, SendStrings.ENTER_VALID_AMOUNT, controller.state.value.alert?.message)
            controller.onAlertButton(0)
        }
        advanceUntilIdle()
    }

    @Test
    fun `a satoshi amount with a separator is refused, not read as more satoshis`() = runTest {
        val controller = SendController(FakeSource(), this)
        controller.type(address)
        controller.onAmountChange("50 000")
        assertEquals("50000", controller.state.value.amountText)

        for (malformed in listOf("50000.00", "1.500,5", "-5")) {
            controller.onAmountChange(malformed)
            assertEquals(malformed, controller.state.value.amountText)
            controller.onNext()
            assertEquals(malformed, SendStrings.ENTER_VALID_AMOUNT, controller.state.value.alert?.message)
            controller.onAlertButton(0)
        }
        advanceUntilIdle()
    }

    @Test
    fun `send opens on Instant with a channel and on Regular without one`() = runTest {
        val withChannel = SendController(FakeSource(hasChannel = true), this)
        withChannel.start()
        assertEquals(SendMode.Lightning, withChannel.state.value.mode)

        val withoutChannel = SendController(FakeSource(hasChannel = false), this)
        withoutChannel.start()
        assertEquals(SendMode.Onchain, withoutChannel.state.value.mode)
        advanceUntilIdle()
    }

    @Test
    fun `Instant's question mark explains in an alert while no connection is ready`() = runTest {
        val source = FakeSource()
        val controller = SendController(source, this)
        controller.start()
        val effects = mutableListOf<SendEffect>()
        val collecting = launch(UnconfinedTestDispatcher(testScheduler)) { controller.effects.toList(effects) }

        controller.onAvailableQuestion()
        assertEquals(listOf<SendEffect>(SendEffect.OpenLightningQuestion), effects)
        assertEquals(null, controller.state.value.alert)

        source.activeChannel = false
        controller.onAvailableQuestion()
        assertEquals(SendStrings.QUESTION_VC_13, controller.state.value.alert?.message)
        assertEquals(1, effects.size)
        collecting.cancel()
        advanceUntilIdle()
    }

    @Test
    fun `a lightning address with a range takes the amount, then confirms the address and keeps the note`() = runTest {
        val source = FakeSource(
            lightningBalance = 10_000,
            responses = mapOf(
                wellKnown to payRequest(min = 1_000, max = 1_000_000_000),
                "$callback?amount=150000" to """{"pr":"$invoice150Sats","routes":[]}""",
            ),
        )
        val controller = SendController(source, this)
        controller.type(lightningAddress)
        val focusAmount = controller.onToReturn()
        advanceUntilIdle()

        // send_lightning.yaml: the spinner goes, then "1500"-style typing lands in the amount field.
        assertEquals(false, focusAmount)
        assertEquals(false, controller.state.value.lnurlLoading)
        assertEquals(1, controller.state.value.focusAmountRequests)
        assertEquals(null, controller.state.value.alert)

        controller.onAmountChange("150")
        controller.onNext()
        advanceUntilIdle()

        val confirm = controller.state.value.confirm!!
        assertEquals(lightningAddress, confirm.displayedAddress)
        assertEquals(invoice150Sats, confirm.addressOrInvoice)
        assertEquals(150L, confirm.amountSats)

        controller.onConfirm()
        advanceUntilIdle()
        assertEquals("Pay to e2ebittr", source.notes["hash"])
    }

    /** The in-app browser's hand-off: a first-party page gets LNURL-auth, and a refusal for pay. */
    @Test
    fun `a first-party page may start a login but not a payment`() = runTest {
        val web = LnurlSource.FirstPartyWeb(origin = "https://getbittr.com", pageTitle = "Support")
        val source = FakeSource(lightningBalance = 10_000, responses = mapOf(wellKnown to payRequest(min = 1_000, max = 1_000_000_000)))
        val controller = SendController(source, this)

        controller.onLnurl(lightningAddress, web)
        advanceUntilIdle()
        val refused = controller.state.value.alert!!
        assertTrue(refused.message, refused.message.contains("Payments can only be started"))
        assertEquals(null, controller.state.value.confirm)
        assertEquals(0, controller.state.value.focusAmountRequests)
        controller.onAlertButton(0)

        val k1 = "a".repeat(64)
        controller.onLnurl("https://getbittr.com/lnurl/auth?tag=login&k1=$k1&action=login", web)
        advanceUntilIdle()
        val login = controller.state.value.alert!!
        assertEquals(2, login.buttons.size)
        assertTrue(login.message, login.message.contains("getbittr.com"))
    }

    @Test
    fun `an amount outside the range says between what`() = runTest {
        val source = FakeSource(lightningBalance = 10_000, responses = mapOf(wellKnown to payRequest(min = 1_000_000, max = 2_000_000)))
        val controller = SendController(source, this)
        controller.type(lightningAddress)
        controller.onToReturn()
        advanceUntilIdle()
        controller.onAmountChange("5")
        controller.onNext()
        advanceUntilIdle()

        assertEquals("Amount must be between 1000 and 2000 satoshis.", controller.state.value.alert!!.message)
        assertEquals(listOf(wellKnown), source.fetched)
    }

    @Test
    fun `a fixed amount is confirmed in an alert first, and a mismatched invoice is refused`() = runTest {
        val source = FakeSource(
            lightningBalance = 10_000,
            responses = mapOf(
                wellKnown to payRequest(min = 200_000, max = 200_000),
                "$callback?amount=200000" to """{"pr":"$invoice150Sats"}""",
            ),
        )
        val controller = SendController(source, this)
        controller.type(lightningAddress)
        controller.onToReturn()
        advanceUntilIdle()

        val ask = controller.state.value.alert!!
        assertEquals("Are you sure you'd like to pay 200 satoshis?", ask.message)
        controller.onAlertButton(1)
        advanceUntilIdle()

        // The service returned a 150-sat invoice for a 200-sat request.
        assertTrue(controller.state.value.alert!!.message.contains("doesn't match"))
        assertEquals(null, controller.state.value.confirm)
    }

    // ---- A failed LNURL request offers Cancel and Try again, as iOS since #100. ----

    private fun assertRetryAlert(alert: SendAlert?) {
        assertEquals(SendStrings.LNURL_FAIL_3, alert?.message)
        assertEquals(listOf(SendStrings.CANCEL, SendStrings.TRY_AGAIN), alert?.buttons?.map { it.label })
    }

    @Test
    fun `a failed service fetch offers try again, which fetches it again`() = runTest {
        val source = FakeSource(lightningBalance = 10_000, responses = mapOf(wellKnown to payRequest(min = 1_000, max = 1_000_000_000)))
        source.failOnce += wellKnown
        val controller = SendController(source, this)
        controller.type(lightningAddress)
        controller.onToReturn()
        advanceUntilIdle()
        assertRetryAlert(controller.state.value.alert)

        controller.onAlertButton(1)
        advanceUntilIdle()

        assertEquals(listOf(wellKnown, wellKnown), source.fetched)
        assertEquals(null, controller.state.value.alert)
        assertEquals("the amount field is asked for, as on a first success", 1, controller.state.value.focusAmountRequests)
    }

    @Test
    fun `Return requests an LNURL again after its request failed`() = runTest {
        val source = FakeSource(lightningBalance = 10_000, responses = mapOf(wellKnown to payRequest(min = 1_000, max = 1_000_000_000)))
        source.failOnce += wellKnown
        val controller = SendController(source, this)
        controller.onPaste(lightningAddress)
        advanceUntilIdle()
        controller.onAlertButton(0)

        assertEquals(false, controller.onToReturn())
        advanceUntilIdle()
        assertEquals(listOf(wellKnown, wellKnown), source.fetched)
        assertEquals(1, controller.state.value.focusAmountRequests)

        controller.onToReturn()
        advanceUntilIdle()
        assertEquals("a request waiting for its amount isn't fetched again", listOf(wellKnown, wellKnown), source.fetched)
    }

    @Test
    fun `a service that answers HTML offers try again, which fetches it again`() = runTest {
        val source = FakeSource(lightningBalance = 10_000, responses = mapOf(wellKnown to payRequest(min = 1_000, max = 1_000_000_000)))
        source.htmlOnce += wellKnown
        val controller = SendController(source, this)
        controller.type(lightningAddress)
        controller.onToReturn()
        advanceUntilIdle()
        assertRetryAlert(controller.state.value.alert)
        assertEquals(false, controller.state.value.lnurlLoading)

        controller.onAlertButton(1)
        advanceUntilIdle()

        assertEquals(listOf(wellKnown, wellKnown), source.fetched)
        assertEquals(1, controller.state.value.focusAmountRequests)
    }

    @Test
    fun `a service that answers 404 gets okay only, not try again`() = runTest {
        val source = FakeSource()
        source.notFound += wellKnown
        val controller = SendController(source, this)
        controller.type(lightningAddress)
        controller.onToReturn()
        advanceUntilIdle()

        val alert = controller.state.value.alert
        assertEquals(SendStrings.LNURL_FAIL_3, alert?.message)
        assertEquals(listOf(SendStrings.OKAY), alert?.buttons?.map { it.label })
        assertEquals(false, controller.state.value.lnurlLoading)
    }

    @Test
    fun `cancel on a failed request does nothing more`() = runTest {
        val source = FakeSource(responses = mapOf(wellKnown to payRequest(min = 1_000, max = 1_000_000_000)))
        source.failOnce += wellKnown
        val controller = SendController(source, this)
        controller.type(lightningAddress)
        controller.onToReturn()
        advanceUntilIdle()

        controller.onAlertButton(0)
        advanceUntilIdle()

        assertEquals(listOf(wellKnown), source.fetched)
        assertEquals(null, controller.state.value.alert)
    }

    @Test
    fun `a pay callback that answers HTML offers try again, as iOS's decode failure does`() = runTest {
        val payCall = "$callback?amount=150000"
        val source = FakeSource(
            lightningBalance = 10_000,
            responses = mapOf(
                wellKnown to payRequest(min = 1_000, max = 1_000_000_000),
                payCall to """{"pr":"$invoice150Sats","routes":[]}""",
            ),
        )
        source.htmlOnce += payCall
        val controller = SendController(source, this)
        controller.type(lightningAddress)
        controller.onToReturn()
        advanceUntilIdle()
        controller.onAmountChange("150")
        controller.onNext()
        advanceUntilIdle()
        assertRetryAlert(controller.state.value.alert)

        controller.onAlertButton(1)
        advanceUntilIdle()

        assertEquals(invoice150Sats, controller.state.value.confirm?.addressOrInvoice)
    }

    @Test
    fun `a failed pay callback offers try again, which asks for the invoice again`() = runTest {
        val payCall = "$callback?amount=150000"
        val source = FakeSource(
            lightningBalance = 10_000,
            responses = mapOf(
                wellKnown to payRequest(min = 1_000, max = 1_000_000_000),
                payCall to """{"pr":"$invoice150Sats","routes":[]}""",
            ),
        )
        source.failOnce += payCall
        val controller = SendController(source, this)
        controller.type(lightningAddress)
        controller.onToReturn()
        advanceUntilIdle()
        controller.onAmountChange("150")
        controller.onNext()
        advanceUntilIdle()
        assertRetryAlert(controller.state.value.alert)

        controller.onAlertButton(1)
        advanceUntilIdle()

        assertEquals(invoice150Sats, controller.state.value.confirm?.addressOrInvoice)
        assertEquals(2, source.fetched.count { it == payCall })
    }

    @Test
    fun `a failed withdraw callback offers try again, which hands the service the same invoice`() = runTest {
        val service = "https://lnbits.example.com/withdraw"
        val cb = "https://lnbits.example.com/withdraw/cb"
        val withdrawCall = "$cb?k1=abc&pr=lnbcrt-withdraw-20000"
        val source = FakeSource(
            responses = mapOf(
                service to """{"tag":"withdrawRequest","callback":"$cb","k1":"abc","minWithdrawable":1000,"maxWithdrawable":50000}""",
                withdrawCall to """{"status":"OK"}""",
            ),
        )
        source.failOnce += withdrawCall
        val controller = SendController(source, this)
        controller.onDestination(
            Destination.Lnurl(raw = "lnurl1", target = com.bittr.android.core.common.destination.LnurlTarget.Service(service)),
        )
        advanceUntilIdle()
        controller.onAlertText(1, "20")
        advanceUntilIdle()
        assertRetryAlert(controller.state.value.alert)

        controller.onAlertButton(1)
        advanceUntilIdle()

        assertEquals(null, controller.state.value.alert)
        assertEquals(2, source.fetched.count { it == withdrawCall })
        assertEquals(1, source.invoicesCreated)
    }

    @Test
    fun `try again after the invoice has nearly expired hands the service a new invoice`() = runTest {
        val service = "https://lnbits.example.com/withdraw"
        val cb = "https://lnbits.example.com/withdraw/cb"
        val withdrawCall = "$cb?k1=abc&pr=lnbcrt-withdraw-20000"
        val source = FakeSource(
            responses = mapOf(
                service to """{"tag":"withdrawRequest","callback":"$cb","k1":"abc","minWithdrawable":1000,"maxWithdrawable":50000}""",
                withdrawCall to """{"status":"OK"}""",
            ),
        )
        source.failOnce += withdrawCall
        var now = 0L
        val controller = SendController(source, this) { now }
        controller.onDestination(
            Destination.Lnurl(raw = "lnurl1", target = com.bittr.android.core.common.destination.LnurlTarget.Service(service)),
        )
        advanceUntilIdle()
        controller.onAlertText(1, "20")
        advanceUntilIdle()
        assertRetryAlert(controller.state.value.alert)

        now = 50 * 60_000L
        controller.onAlertButton(1)
        advanceUntilIdle()

        assertEquals(null, controller.state.value.alert)
        assertEquals(2, source.invoicesCreated)
    }

    @Test
    fun `a pasted invoice is confirmed as exactly what is paid`() = runTest {
        val controller = SendController(FakeSource(lightningBalance = 10_000), this)
        controller.type(invoice150Sats)
        controller.onNext()
        advanceUntilIdle()

        val confirm = controller.state.value.confirm!!
        assertEquals(invoice150Sats, confirm.displayedAddress)
        assertEquals(invoice150Sats, confirm.addressOrInvoice)
    }

    @Test
    fun `a withdraw with a range asks for the amount and re-asks when it is out of range`() = runTest {
        val service = "https://lnbits.example.com/withdraw"
        val cb = "https://lnbits.example.com/withdraw/cb"
        val source = FakeSource(
            responses = mapOf(
                service to """{"tag":"withdrawRequest","callback":"$cb","k1":"abc","minWithdrawable":1000,"maxWithdrawable":50000}""",
                "$cb?k1=abc&pr=lnbcrt-withdraw-20000" to """{"status":"OK"}""",
            ),
        )
        val controller = SendController(source, this)
        controller.onDestination(
            Destination.Lnurl(raw = "lnurl1", target = com.bittr.android.core.common.destination.LnurlTarget.Service(service)),
        )
        advanceUntilIdle()

        val ask = controller.state.value.alert!!
        assertEquals("alert.withdrawRequest", ask.tag)
        assertNotNull(ask.field)
        controller.onAlertText(1, "999")
        assertTrue(controller.state.value.alert!!.message.startsWith("Please enter an amount within the range shown."))

        controller.onAlertText(1, "20")
        advanceUntilIdle()
        assertEquals(null, controller.state.value.alert)
        assertEquals("$cb?k1=abc&pr=lnbcrt-withdraw-20000", source.fetched.last())
    }

    @Test
    fun `an unsupported tag and a private host are refused without paying`() = runTest {
        val source = FakeSource(responses = mapOf(wellKnown to """{"tag":"channelRequest"}"""))
        val controller = SendController(source, this)
        controller.type(lightningAddress)
        controller.onToReturn()
        advanceUntilIdle()
        assertEquals("We currently only support lightning pay and withdraw requests.", controller.state.value.alert!!.message)

        controller.onAlertButton(0)
        controller.onDestination(
            Destination.Lnurl(raw = "lnurl1", target = com.bittr.android.core.common.destination.LnurlTarget.Service("https://192.168.1.10/pay")),
        )
        advanceUntilIdle()
        assertEquals("LNURL status", controller.state.value.alert!!.title)
        assertEquals(listOf(wellKnown), source.fetched)
    }

    @Test
    fun `an on-chain payment the balance cannot cover offers Swap & Pay when Lightning can`() = runTest {
        val source = FakeSource().apply { lightning = 400_000 }
        val controller = SendController(source, this)
        val effects = mutableListOf<SendEffect>()
        val collecting = launch(UnconfinedTestDispatcher(testScheduler)) { controller.effects.toList(effects) }

        controller.type(address)
        controller.onAmountChange("300000")
        controller.onNext()
        advanceUntilIdle()

        val alert = controller.state.value.alert!!
        assertEquals(SendStrings.INSUFFICIENT_FUNDS, alert.title)
        assertEquals(listOf("Cancel", "Swap & Pay"), alert.buttons.map { it.label })
        controller.onAlertButton(1)
        advanceUntilIdle()

        assertEquals(listOf<SendEffect>(SendEffect.SwapAndPayAddress(address, 300_000)), effects)
        collecting.cancel()
    }

    @Test
    fun `the currency alert lists Cancel, Bitcoin, Satoshis and the fiat symbol`() = runTest {
        val controller = SendController(FakeSource(), this)
        controller.onCurrencyButton()
        assertEquals(listOf("Cancel", "Bitcoin", "Satoshis", "€"), controller.state.value.alert!!.buttons.map { it.label })

        controller.onAlertButton(3)
        assertEquals("EUR", controller.state.value.currencyLabel)
    }

    @Test
    fun `a fiat amount to an address reaches the confirm page converted to sats`() = runTest {
        val controller = SendController(FakeSource(), this)
        controller.type(address)
        controller.onCurrencyButton()
        controller.onAlertButton(3)
        controller.onAmountChange("5")
        controller.onNext()
        advanceUntilIdle()

        val confirm = assertNotNull(controller.state.value.confirm).let { controller.state.value.confirm!! }
        // Shown in groups of four only because it is exactly what is paid.
        assertEquals(address, confirm.displayedAddress)
        assertEquals(address, confirm.addressOrInvoice)
        assertEquals(5_000L, confirm.amountSats)
        assertEquals("5.00 €", confirm.amountFiat)
        assertEquals(141L, confirm.vsize)
        assertEquals(false, confirm.sendingMaximum)
        assertEquals(FeeTier.Medium, confirm.selectedFee)
    }

    @Test
    fun `an amount at the drain sends the maximum`() = runTest {
        val controller = SendController(FakeSource(), this)
        controller.type(address)
        controller.onAmountChange("290000")
        controller.onNext()
        advanceUntilIdle()

        val confirm = controller.state.value.confirm!!
        assertTrue(confirm.sendingMaximum)
        assertEquals(292_000L, confirm.drainTotalSats)
        assertEquals(150L, confirm.vsize)
    }

    @Test
    fun `balances that moved while confirming update what you can send after Back`() = runTest {
        // A channel, so the flow ends with the test; the first value stands for the balances at start.
        val updates = Channel<Any>(Channel.UNLIMITED).apply { trySend(0) }
        val source = FakeSource(walletUpdates = updates.receiveAsFlow())
        val controller = SendController(source, this)
        controller.start()
        controller.type(address)
        advanceUntilIdle()
        assertEquals(SendMath.availableLabel(290_000), controller.state.value.available)
        controller.onAmountChange("5000")
        controller.onNext()
        advanceUntilIdle()

        source.drainSendable = 390_000
        updates.trySend(1)
        advanceUntilIdle()
        assertEquals(SendMath.availableLabel(290_000), controller.state.value.available)

        controller.onBack()
        advanceUntilIdle()
        assertEquals(SendMath.availableLabel(390_000), controller.state.value.available)
        updates.close()
    }

    @Test
    fun `balances that moved while confirming update what you can send after a failed lightning payment`() = runTest {
        val updates = Channel<Any>(Channel.UNLIMITED).apply { trySend(0) }
        val source = FakeSource(lightningBalance = 10_000, walletUpdates = updates.receiveAsFlow())
        val controller = SendController(source, this)
        controller.start()
        controller.onModeSelected(SendMode.Lightning)
        controller.onPaste(invoice150Sats)
        controller.onNext()
        advanceUntilIdle()
        assertNotNull(controller.state.value.confirm)

        source.lightning = 20_000
        updates.trySend(1)
        advanceUntilIdle()
        source.payment = Result.failure(LightningPaymentFailedException())
        controller.onConfirm()
        advanceUntilIdle()
        assertNull(controller.state.value.confirm)
        assertEquals(SendMath.availableLabel(20_000), controller.state.value.available)
        updates.close()
    }

    @Test
    fun `a payment is reported as being sent until it ends`() = runTest {
        val reports = mutableListOf<Boolean>()
        val source = FakeSource(lightningBalance = 10_000)
        source.payment = Result.failure(LightningPaymentFailedException())
        val controller = SendController(source, this)
        controller.onSendingChange = { reports += it }
        controller.onPaste(invoice150Sats)
        controller.onNext()
        advanceUntilIdle()

        controller.onConfirm()
        assertEquals(listOf(true), reports)
        advanceUntilIdle()
        assertEquals(listOf(true, false), reports)
    }

    @Test
    fun `a payment cut off by closing Send is no longer reported as being sent`() = runTest {
        val reports = mutableListOf<Boolean>()
        val sendScope = CoroutineScope(coroutineContext + Job())
        val controller = SendController(FakeSource(lightningBalance = 10_000), sendScope)
        controller.onSendingChange = { reports += it }
        controller.onPaste(invoice150Sats)
        controller.onNext()
        advanceUntilIdle()

        controller.onConfirm()
        sendScope.cancel()
        advanceUntilIdle()
        assertEquals(listOf(true, false), reports)
    }

    @Test
    fun `a finished send catches up on moved balances, so the next Back refreshes nothing`() = runTest {
        val updates = Channel<Any>(Channel.UNLIMITED).apply { trySend(0) }
        val source = FakeSource(lightningBalance = 10_000, walletUpdates = updates.receiveAsFlow())
        val controller = SendController(source, this)
        controller.start()
        controller.onModeSelected(SendMode.Lightning)
        controller.onPaste(invoice150Sats)
        controller.onNext()
        advanceUntilIdle()
        updates.trySend(1)
        advanceUntilIdle()
        controller.onConfirm()
        advanceUntilIdle()
        assertNull(controller.state.value.confirm)

        controller.onPaste(invoice150Sats)
        controller.onNext()
        advanceUntilIdle()
        assertNotNull(controller.state.value.confirm)
        val reads = source.lightningReads
        controller.onBack()
        advanceUntilIdle()
        assertEquals(reads, source.lightningReads)
        updates.close()
    }

    @Test
    fun `a payment that finishes while no one collects still opens its transaction when the screen is back`() = runTest {
        val source = FakeSource()
        val controller = SendController(source, this)

        // Confirmed, then the app goes to the background: Send leaves composition and with it the
        // screen's collector, and the payment finishes with no one listening.
        controller.type(address)
        controller.onAmountChange("5000")
        controller.onNext()
        advanceUntilIdle()
        controller.onConfirm()
        controller.onAlertButton(1)
        advanceUntilIdle()
        assertEquals(Triple(address, 5_000L, false), source.sent)

        // Back in the app: the screen collects again and is told to open the transaction.
        val effects = mutableListOf<SendEffect>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { controller.effects.toList(effects) }
        advanceUntilIdle()
        assertEquals(listOf<SendEffect>(SendEffect.OpenTransaction("txid")), effects)
    }

    private fun TestScope.confirmOnchain(controller: SendController) {
        controller.onModeSelected(SendMode.Onchain)
        controller.type(address)
        controller.onAmountChange("5000")
        controller.onNext()
        advanceUntilIdle()
        controller.onConfirm()
    }

    @Test
    fun `back does nothing while the payment is being sent`() = runTest {
        val source = FakeSource()
        val controller = SendController(source, this)
        confirmOnchain(controller)
        var confirmAfterBack: ConfirmState? = null
        source.duringSend = {
            controller.onBack()
            confirmAfterBack = controller.state.value.confirm
        }
        controller.onAlertButton(1)
        advanceUntilIdle()

        assertNotNull(confirmAfterBack)
        assertEquals(Triple(address, 5_000L, false), source.sent)
    }

    @Test
    fun `a payment whose Send was closed opens its transaction outside Send`() = runTest {
        val source = FakeSource().apply { paymentScope = this@runTest }
        val sendScope = CoroutineScope(coroutineContext + Job())
        val controller = SendController(source, sendScope)
        confirmOnchain(controller)
        source.duringSend = { sendScope.cancel() }
        controller.onAlertButton(1)
        advanceUntilIdle()

        assertEquals(listOf("txid"), source.openedOutsideSend)
    }

    @Test
    fun `a payment whose Send was closed shows its error outside Send`() = runTest {
        val source = FakeSource().apply {
            paymentScope = this@runTest
            sendFails = true
        }
        val sendScope = CoroutineScope(coroutineContext + Job())
        val controller = SendController(source, sendScope)
        confirmOnchain(controller)
        source.duringSend = { sendScope.cancel() }
        controller.onAlertButton(1)
        advanceUntilIdle()

        assertEquals(listOf("Error"), source.alertsOutsideSend)
        assertEquals(null, controller.state.value.alert)
    }

    @Test
    fun `a sheet rebuilt after it started closing keeps its result in Send`() = runTest {
        val source = FakeSource().apply { paymentScope = this@runTest }
        val controller = SendController(source, this)
        val effects = mutableListOf<SendEffect>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { controller.effects.toList(effects) }
        confirmOnchain(controller)
        source.duringSend = {
            controller.onClosingChange(true)
            controller.onClosingChange(false)
        }
        controller.onAlertButton(1)
        advanceUntilIdle()

        assertTrue(source.openedOutsideSend.isEmpty())
        assertEquals(listOf<SendEffect>(SendEffect.OpenTransaction("txid")), effects)
    }

    @Test
    fun `a payment whose Send is sliding away shows its result outside Send`() = runTest {
        val source = FakeSource().apply { paymentScope = this@runTest }
        val controller = SendController(source, this)
        confirmOnchain(controller)
        source.duringSend = { controller.onClosingChange(true) }
        controller.onAlertButton(1)
        advanceUntilIdle()

        assertEquals(listOf("txid"), source.openedOutsideSend)
        assertNull("a sheet rebuilt open isn't left on a confirm page that is sending", controller.state.value.confirm)
        assertEquals("", controller.state.value.toText)
    }

    @Test
    fun `an on-chain payment not yet in the history shows its success outside a closed Send`() = runTest {
        val source = FakeSource().apply {
            paymentScope = this@runTest
            settled = false
        }
        val sendScope = CoroutineScope(coroutineContext + Job())
        val controller = SendController(source, sendScope)
        confirmOnchain(controller)
        source.duringSend = { sendScope.cancel() }
        controller.onAlertButton(1)
        advanceUntilIdle()

        assertEquals(listOf(SendStrings.SUCCESS), source.alertsOutsideSend)
        assertTrue(source.openedOutsideSend.isEmpty())
    }

    @Test
    fun `a lightning address payment whose Send was closed keeps its note and opens outside Send`() = runTest {
        val source = FakeSource(
            lightningBalance = 10_000,
            responses = mapOf(
                wellKnown to payRequest(min = 1_000, max = 1_000_000_000),
                "$callback?amount=150000" to """{"pr":"$invoice150Sats","routes":[]}""",
            ),
        ).apply { paymentScope = this@runTest }
        val sendScope = CoroutineScope(coroutineContext + Job())
        val controller = SendController(source, sendScope)
        controller.type(lightningAddress)
        controller.onToReturn()
        advanceUntilIdle()
        controller.onAmountChange("150")
        controller.onNext()
        advanceUntilIdle()
        source.duringSend = { sendScope.cancel() }
        controller.onConfirm()
        advanceUntilIdle()

        assertEquals("Pay to e2ebittr", source.notes["hash"])
        assertEquals(listOf("hash"), source.openedOutsideSend)
    }

    private suspend fun TestScope.payInvoiceAndCloseSend(result: Result<String>, pending: Boolean = false): FakeSource {
        val source = FakeSource(lightningBalance = 10_000).apply {
            paymentScope = this@payInvoiceAndCloseSend
            payment = result
            paymentIsPending = pending
        }
        val sendScope = CoroutineScope(coroutineContext + Job())
        val controller = SendController(source, sendScope)
        controller.type(invoice150Sats)
        controller.onNext()
        advanceUntilIdle()
        source.duringSend = { sendScope.cancel() }
        controller.onConfirm()
        advanceUntilIdle()
        return source
    }

    @Test
    fun `a lightning payment that fails at once shows its error outside a closed Send`() = runTest {
        val source = payInvoiceAndCloseSend(Result.failure(IllegalStateException("route not found")))

        assertEquals(listOf(SendStrings.UNEXPECTED_ERROR), source.alertsOutsideSend)
    }

    @Test
    fun `a lightning payment still pending after the wait leaves its result to the node`() = runTest {
        val source = payInvoiceAndCloseSend(Result.success("hash"), pending = true)

        assertTrue(source.alertsOutsideSend.isEmpty())
        assertTrue(source.openedOutsideSend.isEmpty())
    }

    @Test
    fun `a lightning payment the network gave up on leaves its alert to the node`() = runTest {
        val source = payInvoiceAndCloseSend(Result.failure(LightningPaymentFailedException()))

        assertTrue(source.alertsOutsideSend.isEmpty())
        assertTrue(source.openedOutsideSend.isEmpty())
    }

    @Test
    fun `confirming broadcasts and opens the new transaction`() = runTest {
        val source = FakeSource()
        val controller = SendController(source, this)
        val effects = mutableListOf<SendEffect>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { controller.effects.toList(effects) }

        controller.type(address)
        controller.onAmountChange("5000")
        controller.onNext()
        advanceUntilIdle()
        controller.onConfirm()
        assertEquals("Send transaction", controller.state.value.alert!!.title)
        controller.onAlertButton(1)
        advanceUntilIdle()

        assertEquals(Triple(address, 5_000L, false), source.sent)
        assertEquals(listOf<SendEffect>(SendEffect.OpenTransaction("txid")), effects)
        assertEquals("", controller.state.value.toText)
        assertEquals(null, controller.state.value.confirm)
    }

    @Test
    fun `something that is not an address or invoice says so`() = runTest {
        val controller = SendController(FakeSource(), this)
        controller.onDestination(Destination.Unrecognised)
        assertEquals("No bitcoin address found.", controller.state.value.alert!!.title)
    }

    // ---- iOS #137: nothing from an earlier code or tap is used for a new one. ----

    private fun rangeSource() = FakeSource(
        lightningBalance = 10_000,
        responses = mapOf(
            wellKnown to payRequest(min = 1_000, max = 1_000_000_000),
            "$callback?amount=150000" to """{"pr":"$invoice150Sats"}""",
        ),
    )

    @Test
    fun `a pending LNURL is never paid instead of a new recipient`() = runTest {
        val source = rangeSource()
        val controller = SendController(source, this)
        for (replace in listOf<() -> Unit>(
            { controller.onPaste(invoice150Sats) },
            { controller.onDestination(Destination.OnChain(address)) },
            { controller.onModeSelected(SendMode.Lightning); controller.type(invoice150Sats) },
        )) {
            controller.onPaste(lightningAddress)
            advanceUntilIdle()
            replace()
            controller.onAmountChange("150")
            controller.onNext()
            advanceUntilIdle()

            assertEquals(controller.state.value.toText, controller.state.value.confirm!!.displayedAddress)
            assertTrue(source.fetched.none { it.startsWith(callback) })
            controller.onBack()
            controller.onAmountChange("")
        }
    }

    @Test
    fun `a payment link from another app only fills in its LNURL, which next then pays`() = runTest {
        val source = rangeSource()
        val controller = SendController(source, this)
        controller.onPaymentLink("lightning:$lightningAddress")
        advanceUntilIdle()
        assertEquals(lightningAddress, controller.state.value.toText)
        assertEquals(SendMode.Lightning, controller.state.value.mode)
        assertTrue(source.fetched.isEmpty())

        controller.onAmountChange("150")
        controller.onNext()
        advanceUntilIdle()
        assertEquals(invoice150Sats, controller.state.value.confirm?.addressOrInvoice)
    }

    @Test
    fun `return puts the bare LNURL in the field, so next still pays it`() = runTest {
        val controller = SendController(rangeSource(), this)
        controller.type("lightning:$lightningAddress")
        controller.onToReturn()
        advanceUntilIdle()
        assertEquals(lightningAddress, controller.state.value.toText)

        controller.onAmountChange("150")
        controller.onNext()
        advanceUntilIdle()
        assertEquals(invoice150Sats, controller.state.value.confirm?.addressOrInvoice)
    }

    @Test
    fun `an answer for an earlier recipient is dropped`() = runTest {
        val controller = SendController(rangeSource(), this)
        controller.type(lightningAddress)
        controller.onToReturn()
        controller.onToChange("someone else", "e")
        advanceUntilIdle()

        assertEquals(0, controller.state.value.focusAmountRequests)
        assertEquals(false, controller.state.value.lnurlLoading)
    }

    @Test
    fun `an invoice for an earlier recipient is dropped`() = runTest {
        val source = rangeSource()
        val controller = SendController(source, this)
        controller.onPaste(lightningAddress)
        advanceUntilIdle()
        controller.onAmountChange("150")
        source.during = "$callback?amount=150000" to { controller.onToChange("someone else", "e") }
        controller.onNext()
        advanceUntilIdle()

        assertEquals(null, controller.state.value.confirm)
        assertEquals(null, controller.state.value.alert)
        assertEquals(false, controller.state.value.nextLoading)
    }

    @Test
    fun `a second tap on next while the price loads asks for no second invoice`() = runTest {
        val source = rangeSource()
        val controller = SendController(source, this)
        controller.onPaste(lightningAddress)
        advanceUntilIdle()
        controller.onAmountChange("150")
        source.during = "price" to {
            assertTrue(controller.state.value.nextLoading)
            controller.onNext()
        }
        controller.onNext()
        advanceUntilIdle()

        assertEquals(listOf(wellKnown, "$callback?amount=150000"), source.fetched)
        assertEquals(invoice150Sats, controller.state.value.confirm?.addressOrInvoice)
        assertEquals(false, controller.state.value.nextLoading)
    }

    @Test
    fun `an LNURL amount that changes while the price loads isn't requested`() = runTest {
        val source = rangeSource()
        val controller = SendController(source, this)
        controller.onPaste(lightningAddress)
        advanceUntilIdle()
        controller.onCurrencyButton()
        controller.onAlertButton(3)
        advanceUntilIdle()
        controller.onAmountChange("5")
        source.during = "price" to { controller.onAmountChange("0.15") }
        controller.onNext()
        advanceUntilIdle()
        assertEquals(listOf(wellKnown), source.fetched)
        assertEquals("0.15", controller.state.value.amountText)
        assertEquals(false, controller.state.value.nextLoading)

        controller.onNext()
        advanceUntilIdle()
        assertEquals(150L, controller.state.value.confirm?.amountSats)
    }

    @Test
    fun `an LNURL invoice for an amount that changes while it's checked opens nothing`() = runTest {
        val source = rangeSource()
        val controller = SendController(source, this)
        controller.onPaste(lightningAddress)
        advanceUntilIdle()
        controller.onAmountChange("150")
        source.during = "decode" to { controller.onAmountChange("200") }
        controller.onNext()
        advanceUntilIdle()

        assertEquals(null, controller.state.value.confirm)
        assertEquals("200", controller.state.value.amountText)
        assertEquals(false, controller.state.value.nextLoading)
    }

    @Test
    fun `a slow price holds up no payment that doesn't need it`() = runTest {
        for (code in listOf(invoice150Sats, "bitcoin:$address?amount=0.0001")) {
            val source = FakeSource(lightningBalance = 10_000)
            val controller = SendController(source, this)
            controller.onPaste(code)
            advanceUntilIdle()
            source.during = "price" to { delay(60_000) }
            val before = testScheduler.currentTime
            controller.onNext()
            advanceUntilIdle()

            assertEquals(5_000L, testScheduler.currentTime - before)
            assertNotNull(controller.state.value.confirm)
            assertEquals(null, controller.state.value.confirm?.amountFiat)
        }
    }

    @Test
    fun `an on-chain check of input that changed meanwhile opens nothing`() = runTest {
        val source = FakeSource()
        val controller = SendController(source, this)
        advanceUntilIdle()
        controller.onPaste(address)
        controller.onAvailableTapped()
        source.during = "fees" to { controller.onPaste("bitcoin:$address?amount=0.0001") }
        controller.onNext()
        advanceUntilIdle()
        assertEquals(null, controller.state.value.confirm)
        assertEquals("10000", controller.state.value.amountText)
        assertEquals(false, controller.state.value.nextLoading)

        controller.onNext()
        advanceUntilIdle()
        assertEquals(false, controller.state.value.confirm!!.sendingMaximum)
        assertEquals(10_000L, controller.state.value.confirm!!.amountSats)
    }

    @Test
    fun `an invoice for other metadata, or one that can't be read, isn't paid`() = runTest {
        val matching = FakeSource().invoiceFacts!!
        val refused = listOf(
            matching.copy(descriptionHashHex = sha256("other")),
            matching.copy(amountMsat = 150_999),
            matching.copy(amountMsat = null),
            null,
        )
        for (facts in refused) {
            val source = rangeSource().apply { invoiceFacts = facts }
            val controller = SendController(source, this)
            controller.onPaste(lightningAddress)
            advanceUntilIdle()
            controller.onAmountChange("150")
            controller.onNext()
            advanceUntilIdle()

            assertEquals(SendStrings.LNURL_INVOICE_MISMATCH, controller.state.value.alert?.message)
            assertEquals(null, controller.state.value.confirm)
        }
    }

    @Test
    fun `an invoice with a plain description is paid at the requested amount`() = runTest {
        val source = rangeSource().apply { invoiceFacts = FakeSource().invoiceFacts!!.copy(descriptionHashHex = null) }
        val controller = SendController(source, this)
        controller.onPaste(lightningAddress)
        advanceUntilIdle()
        controller.onAmountChange("150")
        controller.onNext()
        advanceUntilIdle()

        assertEquals(null, controller.state.value.alert)
        assertEquals(150L, controller.state.value.confirm!!.amountSats)
    }

    @Test
    fun `a service without https or with invalid amounts is refused`() = runTest {
        val answers = mapOf(
            payRequest(min = -1_000, max = -1_000) to SendStrings.LNURL_INVALID_AMOUNTS,
            payRequest(min = 2_000, max = 1_000) to SendStrings.LNURL_INVALID_AMOUNTS,
            payRequest(min = 1_000, max = 1_000).replace("https", "http") to SendStrings.LNURL_INSECURE,
            """{"tag":"withdrawRequest","callback":"$callback","k1":"a","minWithdrawable":-1,"maxWithdrawable":-1}""" to
                SendStrings.LNURL_INVALID_AMOUNTS,
            """{"tag":"withdrawRequest","callback":"$callback","k1":"a","minWithdrawable":0,"maxWithdrawable":0}""" to
                SendStrings.LNURL_INVALID_AMOUNTS,
            """{"tag":"withdrawRequest","callback":"http://x.com/cb","k1":"a","minWithdrawable":1000,"maxWithdrawable":2000}""" to
                SendStrings.LNURL_INSECURE,
            """{"tag":"login","callback":"http://x.com/cb","k1":"${"a".repeat(64)}"}""" to SendStrings.LNURL_INSECURE,
        )
        for ((answer, message) in answers) {
            val controller = SendController(FakeSource(responses = mapOf(wellKnown to answer)), this)
            controller.onPaste(lightningAddress)
            advanceUntilIdle()
            assertEquals(answer, message, controller.state.value.alert?.message)
            assertEquals(false, controller.state.value.lnurlLoading)
        }
    }

    @Test
    fun `an LNURL that isn't https is never fetched`() = runTest {
        val source = FakeSource()
        val controller = SendController(source, this)
        controller.onDestination(
            Destination.Lnurl(raw = "lnurl1", target = com.bittr.android.core.common.destination.LnurlTarget.Service("http://x.com/pay")),
        )
        advanceUntilIdle()
        assertEquals(SendStrings.LNURL_INSECURE, controller.state.value.alert?.message)
        assertEquals(emptyList<String>(), source.fetched)
    }

    @Test
    fun `an earlier tap on Available doesn't empty the wallet to a code with its own amount`() = runTest {
        val controller = SendController(FakeSource(), this)
        controller.type(address)
        advanceUntilIdle()
        controller.onAvailableTapped()
        controller.onPaste("bitcoin:$address?amount=0.0001")
        controller.onNext()
        advanceUntilIdle()

        val confirm = controller.state.value.confirm!!
        assertEquals(false, confirm.sendingMaximum)
        assertEquals(10_000L, confirm.amountSats)
    }

    @Test
    fun `an address without an amount keeps the tapped maximum`() = runTest {
        val controller = SendController(FakeSource(), this)
        controller.type(address)
        advanceUntilIdle()
        controller.onAvailableTapped()
        controller.onPaste(address)
        assertEquals("290000", controller.state.value.amountText)
        controller.onNext()
        advanceUntilIdle()
        assertTrue(controller.state.value.confirm!!.sendingMaximum)
    }

    @Test
    fun `an amount above the maximum says how much less to send`() = runTest {
        val controller = SendController(FakeSource(), this)
        controller.type(address)
        controller.onAmountChange("291500")
        controller.onNext()
        advanceUntilIdle()

        assertTrue(controller.state.value.alert!!.message.endsWith("Try sending 1 500 fewer satoshis."))
        assertEquals(null, controller.state.value.confirm)
        assertEquals(false, controller.state.value.nextLoading)
    }

    @Test
    fun `an amount the app filled in goes with its code, a typed one stays`() = runTest {
        val controller = SendController(FakeSource(lightningBalance = 10_000), this)
        controller.onPaste(invoice150Sats)
        assertEquals("150", controller.state.value.amountText)
        controller.onPaste(address)
        assertEquals("", controller.state.value.amountText)

        controller.onAmountChange("777")
        controller.onPaste(address)
        assertEquals("777", controller.state.value.amountText)
        advanceUntilIdle()
    }

    @Test
    fun `a typed amount stays after the confirm page showed it`() = runTest {
        val controller = SendController(rangeSource(), this)
        controller.onPaste(lightningAddress)
        advanceUntilIdle()
        controller.onAmountChange("150")
        controller.onNext()
        advanceUntilIdle()
        assertEquals(invoice150Sats, controller.state.value.confirm?.addressOrInvoice)
        controller.onBack()

        controller.onToChange("", "")
        controller.type(address)
        controller.onToReturn()
        assertEquals("150", controller.state.value.amountText)
        advanceUntilIdle()
    }

    @Test
    fun `a combined QR that falls back to on-chain keeps the link's amount, else the invoice's`() = runTest {
        val controller = SendController(FakeSource(lightningBalance = 0), this)
        controller.onPaste("bitcoin:$address?amount=0.00002&lightning=$invoice150Sats")
        assertEquals("2000", controller.state.value.amountText)
        controller.onPaste("bitcoin:$address?lightning=$invoice150Sats")
        assertEquals("150", controller.state.value.amountText)
        assertEquals(address, controller.state.value.toText)
        advanceUntilIdle()
    }

    @Test
    fun `a combined QR's address is forgotten when the recipient changes`() = runTest {
        val combined = "bitcoin:$address?lightning=$invoice150Sats"
        val controller = SendController(FakeSource(lightningBalance = 1_000), this)
        controller.onPaste(combined)
        controller.onModeSelected(SendMode.Onchain)
        assertEquals(address, controller.state.value.toText)

        for (change in listOf<() -> Unit>(
            { controller.onPaste(invoice150Sats) },
            { controller.type(invoice150Sats) },
            {
                controller.onNext()
                advanceUntilIdle()
                controller.onConfirm()
                advanceUntilIdle()
            },
        )) {
            controller.onPaste(combined)
            change()
            val changed = controller.state.value.toText
            controller.onModeSelected(SendMode.Onchain)
            assertEquals(changed, controller.state.value.toText)
        }
        advanceUntilIdle()
    }

    @Test
    fun `a code pasted into the To field is handled as the Paste button does`() = runTest {
        val controller = SendController(FakeSource(lightningBalance = 1_000), this)
        assertTrue(controller.onToChange(address, address))
        assertEquals(SendMode.Onchain, controller.state.value.mode)

        val combined = "bitcoin:$address?lightning=$invoice150Sats"
        assertTrue(controller.onToChange(combined, combined))
        assertEquals(invoice150Sats, controller.state.value.toText)
        assertEquals("150", controller.state.value.amountText)

        controller.onModeSelected(SendMode.Onchain)
        assertEquals(address, controller.state.value.toText)
        controller.onModeSelected(SendMode.Lightning)
        assertEquals(invoice150Sats, controller.state.value.toText)
        controller.type(address)
        assertEquals(address, controller.state.value.toText)
        assertEquals(SendMode.Onchain, controller.state.value.mode)
        advanceUntilIdle()
    }

    @Test
    fun `a paste over a selection or after typed text is handled as the Paste button does`() = runTest {
        val controller = SendController(FakeSource(lightningBalance = 1_000), this)
        controller.onPaste("bitcoin:$address?lightning=$invoice150Sats")
        assertEquals("150", controller.state.value.amountText)

        assertTrue(controller.onToChange(address, address))
        assertEquals(SendMode.Onchain, controller.state.value.mode)
        assertEquals(address, controller.state.value.toText)
        assertEquals("", controller.state.value.amountText)

        controller.type("to ")
        assertTrue(controller.onToChange("to $invoice150Sats", invoice150Sats))
        assertEquals(invoice150Sats, controller.state.value.toText)
        assertEquals("150", controller.state.value.amountText)
        advanceUntilIdle()
    }

    @Test
    fun `a code pasted in front of one of the same kind replaces it`() = runTest {
        val controller = SendController(FakeSource(), this)
        val earlier = address.dropLast(6)
        controller.type(earlier)

        assertTrue(controller.onToChange(address + earlier, address))
        assertEquals(address, controller.state.value.toText)
    }

    @Test
    fun `text that a keyboard completes in one go stays typed`() = runTest {
        val source = rangeSource()
        val controller = SendController(source, this)
        controller.type(lightningAddress.removeSuffix(".com"))

        assertEquals(false, controller.onToChange(lightningAddress, ".com"))
        advanceUntilIdle()
        assertEquals(lightningAddress, controller.state.value.toText)
        assertEquals(emptyList<String>(), source.fetched)
    }

    @Test
    fun `Return after a pasted combined QR keeps its address for Regular`() = runTest {
        val controller = SendController(FakeSource(lightningBalance = 1_000), this)
        controller.onPaste("bitcoin:$address?lightning=$invoice150Sats")
        controller.onToReturn()
        advanceUntilIdle()
        controller.onBack()

        controller.onModeSelected(SendMode.Onchain)
        assertEquals(address, controller.state.value.toText)
    }

    @Test
    fun `Return keeps the amount of a code that was already handled`() = runTest {
        val controller = SendController(FakeSource(), this)
        controller.onPaste("bitcoin:$address?amount=0.001")
        assertEquals("100000", controller.state.value.amountText)

        assertTrue(controller.onToReturn())
        assertEquals(address, controller.state.value.toText)
        assertEquals("100000", controller.state.value.amountText)
        advanceUntilIdle()
    }

    @Test
    fun `a combined QR entered in the To field keeps its address for Regular`() = runTest {
        val controller = SendController(FakeSource(lightningBalance = 1_000), this)
        controller.type("bitcoin:$address?lightning=$invoice150Sats")
        controller.onToReturn()
        advanceUntilIdle()
        controller.onBack()
        assertEquals(invoice150Sats, controller.state.value.toText)

        controller.onModeSelected(SendMode.Onchain)
        assertEquals(address, controller.state.value.toText)
    }

    @Test
    fun `tapping the type that's already selected keeps what was entered`() = runTest {
        val controller = SendController(FakeSource(lightningBalance = 1_000), this)
        controller.onPaste("bitcoin:$address?lightning=$invoice150Sats")

        controller.onModeSelected(SendMode.Lightning)
        assertEquals(invoice150Sats, controller.state.value.toText)
        assertEquals("150", controller.state.value.amountText)

        controller.onModeSelected(SendMode.Onchain)
        assertEquals(address, controller.state.value.toText)
        controller.onModeSelected(SendMode.Onchain)
        assertEquals(address, controller.state.value.toText)
        assertEquals("150", controller.state.value.amountText)
        advanceUntilIdle()
    }

    @Test
    fun `an invoice's own amount is filled in and can't be changed`() = runTest {
        val controller = SendController(FakeSource(lightningBalance = 1_000), this)
        controller.onAmountChange("5")
        controller.type(invoice150Sats)
        assertEquals("150", controller.state.value.amountText)

        controller.onAmountChange("7")
        assertEquals("150", controller.state.value.amountText)
        controller.onCurrencyButton()
        assertEquals(SendStrings.INVOICE, controller.state.value.alert?.title)
        advanceUntilIdle()
    }

    @Test
    fun `an NFC tag's payment code is handled as Paste, once`() = runTest {
        val controller = SendController(FakeSource(), this)
        controller.onNfcTapped(supported = false, enabled = false)
        assertEquals(SendStrings.NFC_NOT_AVAILABLE, controller.state.value.alert?.message)
        controller.onAlertButton(0)

        controller.onNfcTapped(supported = true, enabled = true)
        assertTrue(controller.state.value.nfcReading)
        controller.onNfcCodes(listOf("https://example.com", address))
        assertEquals(address, controller.state.value.toText)
        assertEquals(null, controller.state.value.alert)
        assertEquals(false, controller.state.value.nfcReading)

        controller.onNfcCodes(listOf(invoice150Sats))
        assertEquals(address, controller.state.value.toText)
        advanceUntilIdle()
    }

    @Test
    fun `a tag without a payment code keeps what was entered`() = runTest {
        val controller = SendController(FakeSource(), this)
        controller.type(address)
        controller.onAmountChange("5000")
        for (codes in listOf(emptyList(), listOf("https://example.com"))) {
            controller.onNfcTapped(supported = true, enabled = true)
            controller.onNfcCodes(codes)
            assertEquals(SendStrings.NFC_NO_CODE, controller.state.value.alert?.message)
            assertEquals(false, controller.state.value.nfcReading)
            assertEquals(address, controller.state.value.toText)
            assertEquals("5000", controller.state.value.amountText)
            controller.onAlertButton(0)
        }
        advanceUntilIdle()
    }

    @Test
    fun `an upper-case address is sent and shown lower-cased`() = runTest {
        val controller = SendController(FakeSource(), this)
        controller.onPaste(address.uppercase())
        assertEquals(address, controller.state.value.toText)

        controller.type(address.uppercase())
        controller.onAmountChange("5000")
        controller.onNext()
        advanceUntilIdle()
        assertEquals(address, controller.state.value.toText)
        assertEquals(address, controller.state.value.confirm!!.addressOrInvoice)
    }

    @Test
    fun `Next on text that isn't a code asks for an address, not the hidden amount`() = runTest {
        val controller = SendController(FakeSource(), this)
        controller.type(address)
        controller.onAmountChange("1,5")
        controller.type(address.dropLast(1))
        assertTrue(!controller.state.value.showsAmount)

        controller.onNext()
        assertEquals(SendStrings.PLEASE_SCAN, controller.state.value.alert?.message)
        advanceUntilIdle()
    }

    @Test
    fun `a typed code that changes onchain or lightning drops send all`() = runTest {
        val source = FakeSource()
        val controller = SendController(source, this)
        controller.type(address)
        advanceUntilIdle()
        controller.onAvailableTapped()
        controller.type(lightningAddress)
        assertEquals(SendMode.Lightning, controller.state.value.mode)
        source.drainSendable = 390_000
        controller.type(address)
        advanceUntilIdle()
        assertEquals("290000", controller.state.value.amountText)

        controller.onNext()
        advanceUntilIdle()
        assertEquals(290_000L, controller.state.value.confirm!!.amountSats)
        assertEquals(false, controller.state.value.confirm!!.sendingMaximum)
    }

    @Test
    fun `Regular and Instant do nothing once the combined QR is gone`() = runTest {
        val controller = SendController(FakeSource(lightningBalance = 1_000), this)
        controller.onPaste("bitcoin:$address?lightning=$invoice150Sats")
        controller.onToChange(controller.state.value.toText.dropLast(1), "")

        val before = controller.state.value
        controller.onModeSelected(if (before.mode == SendMode.Onchain) SendMode.Lightning else SendMode.Onchain)
        assertEquals(before.toText, controller.state.value.toText)
        assertEquals(before.mode, controller.state.value.mode)
        advanceUntilIdle()
    }

    @Test
    fun `a refused link clears the fields and says why`() = runTest {
        val controller = SendController(FakeSource(), this)
        for ((link, message) in mapOf(
            "bitcoin:$address?req-x=1" to SendStrings.UNSUPPORTED_PAYMENT_LINK,
            "bitcoin:$address?amount=50,000" to SendStrings.INVALID_PAYMENT_LINK,
        )) {
            controller.type(address)
            controller.onAmountChange("5")
            controller.onPaste(link)
            assertEquals(message, controller.state.value.alert?.message)
            assertEquals("", controller.state.value.toText + controller.state.value.amountText)
        }
    }

    @Test
    fun `without a conversion rate fiat is taken back, and next explains it`() = runTest {
        val source = FakeSource(lightningBalance = 10_000)
        val controller = SendController(source, this)
        source.price = null
        controller.onCurrencyButton()
        controller.onAlertButton(3)
        advanceUntilIdle()
        assertEquals(AmountCurrency.Satoshis, controller.state.value.currency)
        assertEquals(SendStrings.CONVERSION_FAIL_SEND, controller.state.value.alert?.message)

        source.price = 100_000.0
        controller.onCurrencyButton()
        controller.onAlertButton(3)
        advanceUntilIdle()
        source.price = null
        controller.type(address)
        controller.onAmountChange("5")
        controller.onNext()
        advanceUntilIdle()
        assertEquals(SendStrings.CONVERSION_FAIL_SEND, controller.state.value.alert?.message)
        assertEquals(null, controller.state.value.confirm)
    }
}
