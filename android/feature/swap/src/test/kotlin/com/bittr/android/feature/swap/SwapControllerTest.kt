package com.bittr.android.feature.swap

import com.bittr.android.core.network.HttpClient
import com.bittr.android.core.network.HttpRequest
import com.bittr.android.core.network.HttpResponse
import com.bittr.android.core.swaps.BoltzApi
import com.bittr.android.core.swaps.BoltzEndpoints
import com.bittr.android.core.swaps.DrainPreview
import com.bittr.android.core.swaps.FileSwapStore
import com.bittr.android.core.swaps.InvoiceInspector
import com.bittr.android.core.swaps.SwapChannel
import com.bittr.android.core.swaps.SwapCoordinator
import com.bittr.android.core.swaps.SwapCopy
import com.bittr.android.core.swaps.SwapKey
import com.bittr.android.core.swaps.SwapPayment
import com.bittr.android.core.swaps.SwapPushGate
import com.bittr.android.core.swaps.SwapWallet
import java.nio.file.Files
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SwapControllerTest {

    private class FakeWallet : SwapWallet {
        var ready = false
        var waits = 0
        var channel: SwapChannel? = SwapChannel(1_000_000, 400_000, 1_000, 1_000, inboundHtlcMaximumMsat = 990_000_000)
        override fun onchainReady() = ready
        override suspend fun awaitOnchainReady(): Boolean {
            waits++
            return ready
        }
        override fun activeChannel() = channel
        override fun onchainBalanceSats() = 200_000L
        override fun onchainSpendableSats() = 190_000L
        override suspend fun fastestFeeRate(): Double? = 2.5
        override fun lastKnownFeeRate(): Long? = null
        override suspend fun drainPreview(address: String?, satPerVb: Long) = DrainPreview(199_000, 1_000)
        override suspend fun transactionVsize(address: String, amountSats: Long, satPerVb: Long) = Result.success(141L)
        override fun isInsufficientFunds(failure: Throwable) = false
        override suspend fun createInvoice(amountMsat: Long, description: String, expirySecs: Int): String? = null
        override suspend fun sendOnchain(address: String, amountSats: Long, satPerVb: Long) = Result.success("txid")
        override suspend fun sendAllOnchain(address: String, satPerVb: Long) = Result.success("txid")
        override suspend fun startPayment(invoice: String) = Result.success("payment")
        override suspend fun payment(paymentId: String): SwapPayment? = null
        override suspend fun nextUnusedAddress(): String? = null
        override suspend fun swapKey(index: Int): SwapKey = error("unused")
        override fun recordDescription(key: String, description: String) = Unit
        override fun recordPaymentFees(key: String, feesSats: Long) = Unit
        override suspend fun sync() = Unit
        override suspend fun transactionIdForPayment(paymentHash: String, sync: Boolean): String? = null
    }

    private val wallet = FakeWallet()

    private fun TestScope.controller(): SwapController {
        val http = object : HttpClient {
            override suspend fun execute(request: HttpRequest) = HttpResponse(404, "")
        }
        val coordinator = SwapCoordinator(
            api = BoltzApi(http, BoltzEndpoints.DEVELOPMENT, pause = {}),
            wallet = wallet,
            store = FileSwapStore(Files.createTempDirectory("swaps").toFile()),
            pushGate = object : SwapPushGate {
                override suspend fun deviceToken(): String? = null
                override suspend fun webhookUrl(): String? = null
            },
            feed = { emptyFlow() },
            invoices = InvoiceInspector { null },
            scope = backgroundScope,
        )
        val fiat = object : SwapFiat {
            override fun currencyCode() = "CHF"
            override suspend fun pricePerBitcoin(): Double? = null
        }
        return SwapController(coordinator, fiat, backgroundScope)
    }

    private fun SwapController.pickOnchainToLightning() {
        onDirectionTapped()
        state.value.alert!!.buttons.single { it.label == SwapCopy.ONCHAIN_TO_LIGHTNING }.onClick()
    }

    @Test
    fun `the limit follows a wallet that recovers after its sync failed`() = runTest {
        val controller = controller()
        controller.pickOnchainToLightning()
        runCurrent()
        assertEquals(SwapCopy.ONCHAIN_SYNC_FAILED_TITLE, controller.state.value.alert?.title)
        assertFalse(controller.state.value.availableLoading)
        assertEquals(movable(0), controller.state.value.available)

        wallet.ready = true
        advanceTimeBy(1_000)
        runCurrent()
        assertNotEquals(movable(0), controller.state.value.available)
    }

    @Test
    fun `Next asks for the sync again, with or without a channel`() = runTest {
        val controller = controller()
        controller.pickOnchainToLightning()
        runCurrent()
        controller.dismissAlert()
        assertEquals(1, wallet.waits)

        controller.onNext()
        runCurrent()
        assertEquals(2, wallet.waits)
        assertEquals(SwapCopy.ONCHAIN_SYNC_FAILED_TITLE, controller.state.value.alert?.title)

        wallet.channel = null
        controller.onNext()
        runCurrent()
        assertEquals(3, wallet.waits)
    }
}
