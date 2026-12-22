package com.bittr.android.push

import com.bittr.android.core.common.TestID
import com.bittr.android.core.network.BittrEnvironment
import com.bittr.android.core.network.BittrRequestSigner
import com.bittr.android.core.network.HttpClient
import com.bittr.android.core.network.HttpRequest
import com.bittr.android.core.network.HttpResponse
import com.bittr.android.core.network.PendingPayouts
import com.bittr.android.core.push.PushEnvelope
import com.bittr.android.core.wallet.SyncStep
import com.bittr.android.core.wallet.WalletOverview
import com.bittr.android.core.wallet.WalletState
import com.bittr.android.core.wallet.ldk.lightning.BittrPeerConnection
import com.bittr.android.core.wallet.ldk.lightning.LightningNodePort
import com.bittr.android.core.wallet.ldk.lightning.PeerView
import java.lang.reflect.Proxy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

private val BITTR_NODE = "02".padEnd(66, 'a')

class PushCoordinatorTest {

    private val walletState = MutableStateFlow(WalletState.Locked)
    private val overview = MutableStateFlow(WalletOverview(hasNode = true))
    private val removalIsUnderWay = MutableStateFlow(false)
    private var httpThrows = false
    private var onPause: suspend () -> Unit = {}
    private var now = 1_000_000L
    private var depositCode: String? = null
    private var connected = true
    /** Connect calls to the bittr node that fail before one succeeds. */
    private var connectFailures = 0
    private var connectCalls = 0
    private val loadingWhileConnecting = mutableListOf<PushLoading?>()
    private val requests = mutableListOf<HttpRequest>()
    private val swapsStarted = mutableListOf<String>()
    private var reply = HttpResponse(200, """{"success":false,"error":"no_held_htlc"}""")
    private var replyHeld: CompletableDeferred<Unit>? = null
    private var signingThrows = false
    private var pubkey: String? = "02pub"

    private val signer = object : BittrRequestSigner {
        override suspend fun pubkey(): String? = pubkey
        override suspend fun sign(message: String): String? {
            check(!signingThrows) { "keystore unavailable" }
            return "sig:$message"
        }
    }

    /** The node's peer calls; everything else a payout doesn't touch. */
    private val lightning: LightningNodePort = Proxy.newProxyInstance(
        LightningNodePort::class.java.classLoader,
        arrayOf(LightningNodePort::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "listPeers" -> if (connected) listOf(PeerView(BITTR_NODE, "bittr:9735", isPersisted = true, isConnected = true)) else emptyList()
            "connect" -> {
                connectCalls++
                loadingWhileConnecting += coordinator.uiState.value.loading
                if (connectFailures-- > 0) throw IllegalStateException("refused")
                connected = true
                Unit
            }
            "disconnect" -> Unit
            else -> throw AssertionError("${method.name} was called")
        }
    } as LightningNodePort

    /** The real connector, so the retries are the ones the app runs; no waiting between them. */
    private val bittrPeer: BittrPeerConnection = BittrPeerConnection(
        lightning = lightning,
        nodeId = BITTR_NODE,
        address = "bittr:9735",
        scope = CoroutineScope(Dispatchers.Unconfined),
        io = Dispatchers.Unconfined,
        sleep = {},
    )

    private val node: PushNode = object : PushNode {
        override suspend fun ensureConnectedToBittr() = bittrPeer.ensureConnected()
        override fun invoice(amountMsat: Long, description: String, expirySecs: Int) = "lnbcrt$amountMsat"
        override fun paymentSucceeded(paymentHash: String) = paymentHash in paidHashes
    }

    private val paidHashes = mutableSetOf<String>()

    private val http = object : HttpClient {
        override suspend fun execute(request: HttpRequest): HttpResponse {
            requests += request
            replyHeld?.await()
            if (httpThrows) throw java.io.IOException("connection reset")
            return reply
        }
    }

    private val finishedPayouts = mutableListOf<String>()
    private val store = PushStore()
    private val payoutInvoices = mutableListOf<Pair<String, String>>()

    @Test
    fun `a payout bittr already processed is recorded as finished, and a paid one too`() {
        unlockAndSync()
        reply = HttpResponse(200, """{"success":false,"error":"This payment has already been processed."}""")
        coordinator.handlePendingPayout("n1", 1_000)
        assertEquals(listOf("n1"), finishedPayouts)
        closeAlert()

        reply = HttpResponse(500, "")
        coordinator.handlePendingPayout("n2", 1_000)
        assertEquals("a failure that isn't \"already processed\" is not recorded", listOf("n1"), finishedPayouts)
        closeAlert()

        reply = HttpResponse(200, """{"success":true,"pre_image":"pre"}""")
        coordinator.handlePendingPayout("n3", 1_000)
        assertEquals(listOf("n1", "n3"), finishedPayouts)
    }

    private val answered = mutableListOf<PushEnvelope.LightningAddress>()
    private val cardsWhileAnswering = mutableListOf<String?>()
    private var answerSucceeds = true

    private var swapScreenOpen = false
    private var anotherSwapMessage: String? = null
    private val swapPushesOpened = mutableListOf<PushEnvelope.Swap>()
    private val swapHandler = object : SwapPushHandler {
        override fun swapScreenOpen() = swapScreenOpen
        override suspend fun anotherSwapUpdate(push: PushEnvelope.Swap) = anotherSwapMessage
        override suspend fun onSwapPush(push: PushEnvelope.Swap) {
            swapPushesOpened += push
        }
    }

    @Test
    fun `a swap push while locked asks to sign in, then opens the swap status after the first sync`() {
        coordinator.receive(PushEnvelope.Swap("hashed-id", "transaction.claimed"))
        val signIn = state.alert!!
        assertEquals(PushStrings.SWAP_STATUS_UPDATE, signIn.title)
        assertEquals(PushStrings.PLEASE_SIGN_IN, signIn.message)
        coordinator.onAlertButton(signIn.buttons.single())
        assertTrue(swapPushesOpened.isEmpty())

        walletState.value = WalletState.Ready
        assertEquals(TestID.Loading.syncingWallet, state.loading?.testTag)
        overview.value = overview.value.copy(hasSynced = true)
        assertEquals(1, swapPushesOpened.size)
        assertNull(state.loading)
    }

    @Test
    fun `a push about the swap on screen leaves it as it is`() {
        unlockAndSync()
        swapScreenOpen = true
        coordinator.receive(PushEnvelope.Swap("hashed-id", "invoice.settled"))
        assertTrue(swapPushesOpened.isEmpty())
        assertEquals(PushUiState(), state)
    }

    @Test
    fun `a push about another swap over a swap screen only alerts`() {
        unlockAndSync()
        swapScreenOpen = true
        anotherSwapMessage = "Your swap of 50 000 sats has a new status: Claiming."
        coordinator.receive(PushEnvelope.Swap("hashed-id", "transaction.confirmed"))
        assertTrue(swapPushesOpened.isEmpty())
        val alert = state.alert!!
        assertEquals(PushStrings.EARLIER_SWAP_UPDATE, alert.title)
        assertEquals(anotherSwapMessage, alert.message)
        assertEquals(listOf(PushStrings.OKAY), alert.buttons.map { it.label })
    }

    @Test
    fun `a push about another swap while locked waits for the PIN even over a swap screen`() {
        unlockAndSync()
        swapScreenOpen = true
        anotherSwapMessage = "Your swap of 50 000 sats has a new status: Claiming."
        walletState.value = WalletState.Locked
        coordinator.receive(PushEnvelope.Swap("hashed-id", "transaction.confirmed"))
        assertEquals(PushStrings.SWAP_STATUS_UPDATE, state.alert?.title)
        assertEquals(PushStrings.PLEASE_SIGN_IN, state.alert?.message)
    }

    @Test
    fun `a swap push without a swap id does nothing`() {
        unlockAndSync()
        coordinator.receive(PushEnvelope.Swap("", "invoice.settled"))
        assertTrue(swapPushesOpened.isEmpty())
    }

    private var swapStarts = false

    // Unconfined and no pauses: each push is handled inside `receive`.
    private fun makeCoordinator(store: PushStore) = PushCoordinator(
        scope = CoroutineScope(Dispatchers.Unconfined),
        io = Dispatchers.Unconfined,
        walletState = walletState,
        overview = overview,
        removalIsUnderWay = removalIsUnderWay,
        signer = signer,
        node = node,
        http = http,
        environment = BittrEnvironment.DEVELOPMENT,
        depositCodes = DepositCodeSource { depositCode },
        swapHandler = swapHandler,
        lnurlHandler = LnurlPushHandler { push ->
            answered += push
            cardsWhileAnswering += coordinator.uiState.value.loading?.message
            answerSucceeds
        },
        payoutSwap = PayoutSwapLauncher { notificationId, _ -> swapsStarted += notificationId; swapStarts },
        store = store,
        onPayoutFinished = { finishedPayouts += it },
        onPayoutInvoice = { invoice, notificationId ->
            payoutInvoices += invoice to notificationId
            "HASH-$invoice"
        },
        clockMillis = { now },
        pause = { onPause() },
        log = {},
    )

    private val coordinator: PushCoordinator = makeCoordinator(store)

    private val addressPush = PushEnvelope.LightningAddress(
        amountMsats = 21_000_000,
        metadata = "[[\"text/plain\",\"Pay to e2ebittr\"]]",
        timeSent = "1",
        username = "e2ebittr",
        endpoint = "https://pay.example.com/answer",
    )

    @Test
    fun `a lightning-address push while locked asks to sign in, and is answered after the first sync`() {
        coordinator.receive(addressPush)
        val signIn = state.alert!!
        assertEquals(TestID.Alert.paymentRequest, signIn.testTag)
        // The amount keeps its `<b>`: the alert renders it bold, as iOS does.
        assertEquals("Someone wants to pay you <b>21 000 satoshis</b>! Please sign in to accept the payment.", signIn.message)
        coordinator.onAlertButton(signIn.buttons.single())
        assertTrue(answered.isEmpty())

        unlockAndSync()
        assertEquals(listOf(addressPush), answered)
        assertEquals("the sign-in alert announced it", listOf(PushStrings.GENERATING_INVOICE), cardsWhileAnswering)
        assertEquals(PushUiState(), state)
    }

    @Test
    fun `a lightning-address push held for the sync is answered with its card`() {
        walletState.value = WalletState.Ready
        coordinator.receive(addressPush)
        assertEquals(TestID.Loading.syncingWallet, state.loading?.testTag)
        assertTrue(answered.isEmpty())

        overview.value = overview.value.copy(hasSynced = true)
        assertEquals(listOf(addressPush), answered)
        assertEquals(listOf(PushStrings.GENERATING_INVOICE), cardsWhileAnswering)
        assertEquals(PushUiState(), state)
    }

    @Test
    fun `a lightning-address push is answered once the node runs, before the sync`() {
        walletState.value = WalletState.Ready
        coordinator.receive(addressPush)
        assertEquals(TestID.Loading.syncingWallet, state.loading?.testTag)

        overview.value = overview.value.copy(nodeStart = SyncStep.Done)
        assertEquals(listOf(addressPush), answered)
        assertEquals(listOf(PushStrings.GENERATING_INVOICE), cardsWhileAnswering)
        assertEquals(PushUiState(), state)

        overview.value = overview.value.copy(hasSynced = true)
        assertEquals("answered once", listOf(addressPush), answered)
    }

    @Test
    fun `a lightning-address push behind the PIN is answered after it when the node runs`() {
        overview.value = overview.value.copy(nodeStart = SyncStep.Done)
        coordinator.receive(addressPush)
        closeAlert()
        assertTrue(answered.isEmpty())

        walletState.value = WalletState.Ready
        assertEquals(listOf(addressPush), answered)
        assertEquals(listOf(PushStrings.GENERATING_INVOICE), cardsWhileAnswering)
        assertEquals(PushUiState(), state)
    }

    @Test
    fun `a lightning-address push while open is answered without asking or a card`() {
        unlockAndSync()
        coordinator.receive(addressPush)
        assertEquals(listOf(addressPush), answered)
        assertEquals(listOf<String?>(null), cardsWhileAnswering)
        assertEquals(PushUiState(), state)

        walletState.value = WalletState.Locked
        unlockAndSync()
        assertEquals("answered once", listOf(addressPush), answered)
    }

    @Test
    fun `a failed answer to a lightning-address push says so`() {
        unlockAndSync()
        answerSucceeds = false
        coordinator.receive(addressPush)
        assertEquals(listOf(addressPush), answered)
        assertEquals(TestID.Alert.paymentRequestFailed, state.alert?.testTag)
        assertNull(state.loading)
    }

    private val state: PushUiState get() = coordinator.uiState.value

    private fun closeAlert() = coordinator.onAlertButton(state.alert!!.buttons[0])

    private fun unlockAndSync() {
        walletState.value = WalletState.Ready
        overview.value = overview.value.copy(hasSynced = true)
    }

    @Test
    fun `an information push opens the Question card with a lowercased title`() {
        coordinator.receive(PushEnvelope.Information("Bittr update", "This is a test."))
        assertEquals(PushQuestion("bittr update", "This is a test."), state.question)

        coordinator.closeQuestion()
        now += 11_000
        coordinator.receive(PushEnvelope.Unknown(PushEnvelope.Unknown.Reason.NO_DISCRIMINATOR))
        assertEquals(PushQuestion("oops!", PushStrings.BITTR_NOTIFICATION_FAIL), state.question)

        coordinator.closeQuestion()
        now += 11_000
        coordinator.receive(PushEnvelope.HtlcExpired(null, null, null))
        assertEquals(PushQuestion("payment expired", PushStrings.HTLC_EXPIRED_BODY), state.question)
    }

    @Test
    fun `a push already received by its id, or by its content within ten seconds, is not shown again`() {
        coordinator.receive(PushEnvelope.Information("one", "1"), id = "a")
        coordinator.closeQuestion()
        now += 9_000
        coordinator.receive(PushEnvelope.Information("one", "1"), id = "b")
        assertNull(state.question)

        now += 2_000
        coordinator.receive(PushEnvelope.Information("one", "1"), id = "c")
        assertEquals("one", state.question?.title)

        coordinator.closeQuestion()
        coordinator.receive(PushEnvelope.Information("two", "2"), id = "c")
        assertNull("the same id is never handled twice", state.question)

        coordinator.receive(PushEnvelope.Information("two", "2"), id = "d")
        assertEquals("other content is shown at once", "two", state.question?.title)
    }

    @Test
    fun `a payout is offered once the node runs, before the sync, and the sync leaves its alert alone`() {
        walletState.value = WalletState.Ready
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        assertEquals(TestID.Loading.syncingWallet, state.loading?.testTag)
        assertNull(state.alert)

        overview.value = overview.value.copy(nodeStart = SyncStep.Done)
        assertNull(state.loading)
        val offer = state.alert!!
        assertEquals(TestID.Alert.payout, offer.testTag)

        overview.value = overview.value.copy(hasSynced = true)
        assertSame(offer, state.alert)
    }

    @Test
    fun `a payout taken before the sync is requested once, also when the sync finishes`() {
        walletState.value = WalletState.Ready
        overview.value = overview.value.copy(nodeStart = SyncStep.Done)
        val held = CompletableDeferred<Unit>()
        replyHeld = held
        reply = HttpResponse(200, """{"success":true,"pre_image":"pre"}""")
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        coordinator.onAlertButton(state.alert!!.buttons.single())
        assertEquals(1, requests.size)

        overview.value = overview.value.copy(hasSynced = true)
        assertEquals(1, requests.size)
        assertNull(state.alert)

        held.complete(Unit)
        assertEquals(1, requests.size)
    }

    @Test
    fun `a swap push still waits for the sync when the node runs`() {
        overview.value = overview.value.copy(nodeStart = SyncStep.Done)
        coordinator.receive(PushEnvelope.Swap("hashed-id", "transaction.claimed"))
        closeAlert()

        walletState.value = WalletState.Ready
        assertEquals(TestID.Loading.syncingWallet, state.loading?.testTag)
        assertTrue(swapPushesOpened.isEmpty())

        overview.value = overview.value.copy(hasSynced = true)
        assertEquals(1, swapPushesOpened.size)
        assertNull(state.loading)
    }

    @Test
    fun `unlocking with a result alert up and the node running shows no syncing card, and offers the payout once it closes`() {
        unlockAndSync()
        overview.value = overview.value.copy(hasSynced = false, nodeStart = SyncStep.Done)
        answerSucceeds = false
        coordinator.receive(addressPush)
        assertEquals(TestID.Alert.paymentRequestFailed, state.alert?.testTag)
        walletState.value = WalletState.Locked
        now += 11_000
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))

        walletState.value = WalletState.Ready
        assertEquals(TestID.Alert.paymentRequestFailed, state.alert?.testTag)
        assertNull(state.loading)

        closeAlert()
        assertEquals(TestID.Alert.payout, state.alert?.testTag)
    }

    @Test
    fun `a payout behind the PIN is offered after it when the node runs, without the syncing card`() {
        overview.value = overview.value.copy(nodeStart = SyncStep.Done)
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        assertEquals(PushUiState(), state)

        walletState.value = WalletState.Ready
        assertNull(state.loading)
        assertEquals(TestID.Alert.payout, state.alert?.testTag)
    }

    @Test
    fun `an HTLC push is handled once the node runs, before the sync`() {
        walletState.value = WalletState.Ready
        coordinator.receive(PushEnvelope.HtlcIncoming)
        assertEquals(TestID.Loading.syncingWallet, state.loading?.testTag)

        overview.value = overview.value.copy(nodeStart = SyncStep.Done)
        // No bittr account on this wallet: the deferred path ends on the failure alert.
        assertNull(state.loading)
        assertEquals(TestID.Alert.incomingPayment, state.alert?.testTag)
    }

    @Test
    fun `an HTLC push while locked waits silently, syncs after unlock, then completes without the alert`() {
        coordinator.receive(PushEnvelope.HtlcIncoming)
        assertEquals(PushUiState(), state)

        walletState.value = WalletState.Ready
        assertEquals(TestID.Loading.syncingWallet, state.loading?.testTag)
        assertNull(state.alert)

        overview.value = overview.value.copy(hasSynced = true)
        // No bittr account on this wallet: the deferred path ends on the failure alert.
        assertNull(state.loading)
        val alert = state.alert!!
        assertEquals(TestID.Alert.incomingPayment, alert.testTag)
        assertEquals(PushStrings.BITTR_PAYOUT_FAIL, alert.message)
        assertEquals(listOf(PushStrings.CLOSE), alert.buttons.map { it.label })
        assertTrue(requests.isEmpty())

        coordinator.onAlertButton(alert.buttons[0])
        assertEquals(PushUiState(), state)
    }

    @Test
    fun `unlocking while a payout's request runs neither repeats it nor loses its card`() {
        unlockAndSync()
        val held = CompletableDeferred<Unit>()
        replyHeld = held
        reply = HttpResponse(200, """{"success":true,"pre_image":"pre"}""")
        coordinator.handlePendingPayout("n1", 1_000)
        assertEquals(1, requests.size)

        walletState.value = WalletState.Locked
        assertNull(state.loading)

        walletState.value = WalletState.Ready
        assertEquals(TestID.Loading.receivingPayment, state.loading?.testTag)

        held.complete(Unit)
        assertEquals(1, requests.size)
        assertEquals(PushUiState(), state)
    }

    @Test
    fun `locking hides the Question card, which comes back after the next sync`() {
        unlockAndSync()
        coordinator.receive(PushEnvelope.Information(headerText = "Hello", bodyText = "World"))
        assertEquals("hello", state.question?.title)

        walletState.value = WalletState.Locked
        assertNull(state.question)
        unlockAndSync()
        assertEquals("hello", state.question?.title)
    }

    @Test
    fun `a second Question card waits until the first one closes`() {
        coordinator.receive(PushEnvelope.Information("One", "First"), id = "i1")
        coordinator.receive(PushEnvelope.Information("Two", "Second"), id = "i2")
        assertEquals("one", state.question?.title)
        assertEquals(listOf("i1", "i2"), store.waitingPushes().map { it.id })

        coordinator.closeQuestion()
        assertEquals("two", state.question?.title)
        coordinator.closeQuestion()
        assertNull(state.question)
        assertTrue(store.waitingPushes().isEmpty())
    }

    /** The card swallows taps and Back, so it is only drawn while unlocked. */
    @Test
    fun `locking takes the loading card down, and unlocking with a push pending puts it back`() {
        walletState.value = WalletState.Ready
        coordinator.receive(PushEnvelope.HtlcIncoming)
        assertEquals(TestID.Loading.syncingWallet, state.loading?.testTag)

        walletState.value = WalletState.Locked
        assertNull("the PIN pad must be reachable", state.loading)

        walletState.value = WalletState.Ready
        assertEquals(TestID.Loading.syncingWallet, state.loading?.testTag)
    }

    @Test
    fun `an HTLC push while open signs and posts htlc ready without asking`() {
        unlockAndSync()
        depositCode = "DEP1"
        coordinator.receive(PushEnvelope.HtlcIncoming)

        val request = requests.single()
        assertTrue(request.url.endsWith("/htlc-interceptor/ready"))
        val timestamp = now / 1_000
        assertTrue(request.jsonBody!!, "\"signature\":\"sig:htlc_ready:DEP1:$timestamp\"" in request.jsonBody!!)
        assertEquals(PushStrings.HTLC_NO_HELD, state.alert?.message)
        assertNull(state.loading)
    }

    @Test
    fun `an HTLC that cannot reach bittr stops with a retry that goes through the checks again`() {
        unlockAndSync()
        depositCode = "DEP1"
        connected = false
        connectFailures = BittrPeerConnection.ATTEMPTS
        reply = HttpResponse(200, """{"success":true,"action":"resumed"}""")
        coordinator.receive(PushEnvelope.HtlcIncoming)

        val offline = state.alert!!
        assertEquals(PushStrings.INCOMING_PAYMENT, offline.title)
        assertEquals(PushStrings.COULDNT_CONNECT, offline.message)
        assertEquals(listOf(PushStrings.CLOSE, PushStrings.TRY_AGAIN), offline.buttons.map { it.label })
        assertNull(state.loading)
        assertTrue(requests.isEmpty())

        coordinator.onAlertButton(offline.buttons[1])
        assertEquals(1, requests.count { it.url.endsWith("/htlc-interceptor/ready") })
        assertEquals(PushUiState(), state)
    }

    @Test
    fun `an HTLC that could not reach bittr tries again after the lock took its alert away, unless closed`() {
        unlockAndSync()
        depositCode = "DEP1"
        connected = false
        connectFailures = BittrPeerConnection.ATTEMPTS
        reply = HttpResponse(200, """{"success":true,"action":"resumed"}""")
        coordinator.receive(PushEnvelope.HtlcIncoming)
        assertEquals(PushStrings.COULDNT_CONNECT, state.alert?.message)

        walletState.value = WalletState.Locked
        assertNull(state.alert)
        walletState.value = WalletState.Ready
        assertEquals(1, requests.count { it.url.endsWith("/htlc-interceptor/ready") })

        connectFailures = BittrPeerConnection.ATTEMPTS
        connected = false
        now += 11_000
        coordinator.receive(PushEnvelope.HtlcIncoming)
        coordinator.onAlertButton(state.alert!!.buttons.first())
        walletState.value = WalletState.Locked
        walletState.value = WalletState.Ready
        assertEquals("Close gives the payment up.", 1, requests.count { it.url.endsWith("/htlc-interceptor/ready") })
    }

    @Test
    fun `an HTLC that throws before the post clears the card and lets the next one through`() {
        unlockAndSync()
        depositCode = "DEP1"
        signingThrows = true
        coordinator.receive(PushEnvelope.HtlcIncoming, id = "h1")

        assertNull(state.loading)
        assertEquals(PushStrings.BITTR_PAYOUT_FAIL_2, state.alert?.message)

        signingThrows = false
        now += 11_000
        coordinator.receive(PushEnvelope.HtlcIncoming, id = "h2")
        assertEquals(1, requests.count { it.url.endsWith("/htlc-interceptor/ready") })
    }

    @Test
    fun `a resumed HTLC shows nothing`() {
        unlockAndSync()
        depositCode = "DEP1"
        reply = HttpResponse(200, """{"success":true,"action":"resumed"}""")
        coordinator.receive(PushEnvelope.HtlcIncoming)
        assertEquals(PushUiState(), state)
    }

    @Test
    fun `an HTLC push over another push's alert still posts, and so does the next one`() {
        unlockAndSync()
        depositCode = "DEP1"
        reply = HttpResponse(200, """{"success":true,"action":"resumed"}""")
        coordinator.receive(PushEnvelope.LightningPayout("n1", 5_000_000), id = "p1")
        assertEquals(PushStrings.BITTR_PAYOUT, state.alert?.title)

        now += 11_000
        coordinator.receive(PushEnvelope.HtlcIncoming, id = "h1")
        now += 11_000
        coordinator.receive(PushEnvelope.HtlcIncoming, id = "h2")

        assertEquals(2, requests.count { it.url.endsWith("/htlc-interceptor/ready") })
        // The payout's alert is still up, and Okay still pays it out.
        assertEquals(PushStrings.BITTR_PAYOUT, state.alert?.title)
        coordinator.onAlertButton(state.alert!!.buttons.single())
        assertTrue(requests.any { "payout/lightning?notification_id=n1&" in it.url })
    }

    @Test
    fun `a duplicate HTLC push while one is handled is not replayed after the next unlock`() {
        unlockAndSync()
        depositCode = "DEP1"
        reply = HttpResponse(200, """{"success":true,"action":"resumed"}""")
        val held = CompletableDeferred<Unit>()
        replyHeld = held
        coordinator.receive(PushEnvelope.HtlcIncoming, id = "h1")
        now += 11_000
        coordinator.receive(PushEnvelope.HtlcIncoming, id = "h2")
        held.complete(Unit)

        walletState.value = WalletState.Locked
        walletState.value = WalletState.Ready

        assertEquals(1, requests.count { it.url.endsWith("/htlc-interceptor/ready") })
    }

    @Test
    fun `a payout and an HTLC that both arrived while locked are both handled after the sync`() {
        depositCode = "DEP1"
        reply = HttpResponse(200, """{"success":true,"action":"resumed"}""")
        coordinator.receive(PushEnvelope.LightningPayout("n1", 5_000_000), id = "p1")
        now += 11_000
        coordinator.receive(PushEnvelope.HtlcIncoming, id = "h1")

        unlockAndSync()

        assertEquals(1, requests.count { it.url.endsWith("/htlc-interceptor/ready") })
        assertEquals(TestID.Alert.payout, state.alert?.testTag)
        coordinator.onAlertButton(state.alert!!.buttons.single())
        assertTrue(requests.any { "payout/lightning?notification_id=n1&" in it.url })
    }

    @Test
    fun `a payout while open asks, pays out, and clears`() {
        unlockAndSync()
        reply = HttpResponse(200, """{"success":true,"pre_image":"pre"}""")
        coordinator.receive(PushEnvelope.LightningPayout("n1", 5_000_000))
        assertEquals(PushStrings.BITTR_PAYOUT, state.alert?.title)
        assertEquals(TestID.Alert.payout, state.alert?.testTag)

        coordinator.onAlertButton(state.alert!!.buttons.single())
        assertEquals(
            BittrEnvironment.DEVELOPMENT.url("payout/lightning") +
                "?notification_id=n1&invoice=lnbcrt5000000&signature=sig%3An1&pubkey=02pub",
            requests.single().url,
        )
        assertEquals(PushUiState(), state)
        // The payout's payment gets the notification id as its description (buy_more.yaml).
        assertEquals(listOf("lnbcrt5000000" to "n1"), payoutInvoices)
    }

    @Test
    fun `a swap push leaves a payout waiting for its tap`() {
        unlockAndSync()
        reply = HttpResponse(200, """{"success":true,"pre_image":"pre"}""")
        coordinator.receive(PushEnvelope.LightningPayout("n1", 5_000_000))
        now += 11_000
        coordinator.receive(PushEnvelope.Swap("hashed-id", "transaction.confirmed"))
        assertEquals(PushStrings.BITTR_PAYOUT, state.alert?.title)

        coordinator.onAlertButton(state.alert!!.buttons.single())
        assertEquals(1, requests.size)
    }

    @Test
    fun `a payout without its data fails with the data message`() {
        unlockAndSync()
        coordinator.receive(PushEnvelope.LightningPayout(null, 0))
        coordinator.onAlertButton(state.alert!!.buttons.single())
        assertEquals(PushStrings.BITTR_PAYOUT_FAIL, state.alert?.message)
    }

    @Test
    fun `a payout that cannot reach bittr offers a retry that reconnects`() {
        unlockAndSync()
        connected = false
        connectFailures = BittrPeerConnection.ATTEMPTS
        reply = HttpResponse(200, """{"success":true,"pre_image":"pre"}""")
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        coordinator.onAlertButton(state.alert!!.buttons.single())
        val offline = state.alert!!
        assertEquals(PushStrings.COULDNT_CONNECT, offline.message)
        assertEquals(listOf(PushStrings.CLOSE, PushStrings.TRY_AGAIN), offline.buttons.map { it.label })
        assertEquals("Every attempt was made before the alert.", BittrPeerConnection.ATTEMPTS, connectCalls)
        assertTrue(requests.isEmpty())

        coordinator.onAlertButton(offline.buttons[1])
        assertEquals(1, requests.size)
        assertNull(state.alert)
    }

    @Test
    fun `a payout whose peer connects on the second attempt pays out without an alert`() {
        unlockAndSync()
        connected = false
        connectFailures = 1
        reply = HttpResponse(200, """{"success":true,"pre_image":"pre"}""")
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        coordinator.onAlertButton(state.alert!!.buttons.single())

        assertEquals(2, connectCalls)
        assertEquals(
            "The receiving card stays up while connecting.",
            listOf(TestID.Loading.receivingPayment, TestID.Loading.receivingPayment),
            loadingWhileConnecting.map { it?.testTag },
        )
        assertEquals(1, requests.size)
        assertEquals(listOf("n1"), finishedPayouts)
        assertEquals(PushUiState(), state)
    }

    @Test
    fun `an error status keeps the payout and offers try again`() {
        unlockAndSync()
        reply = HttpResponse(502, "")
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        coordinator.onAlertButton(state.alert!!.buttons.single())
        assertEquals(PushStrings.BITTR_PAYOUT_RETRY, state.alert!!.message)
        assertEquals(listOf(PushStrings.CLOSE, PushStrings.TRY_AGAIN), state.alert!!.buttons.map { it.label })

        reply = HttpResponse(200, """{"success":true,"pre_image":"pre"}""")
        coordinator.onAlertButton(state.alert!!.buttons[1])
        assertEquals(2, requests.size)
        assertNull(state.alert)
    }

    @Test
    fun `an error from bittr that says try again keeps the payout, and any other drops it`() {
        unlockAndSync()
        reply = HttpResponse(200, """{"success":false,"error":"Busy. Please try again."}""")
        coordinator.handlePendingPayout("n1", 1_000)
        assertEquals("Busy. Please try again.", state.alert!!.message)
        assertEquals(listOf(PushStrings.CLOSE, PushStrings.TRY_AGAIN), state.alert!!.buttons.map { it.label })
        assertEquals("n1", coordinator.waitingPayout())

        reply = HttpResponse(200, """{"success":false,"error":"Unknown deposit."}""")
        coordinator.onAlertButton(state.alert!!.buttons[1])
        assertEquals("Unknown deposit.", state.alert!!.message)
        assertEquals(listOf(PushStrings.CLOSE), state.alert!!.buttons.map { it.label })
        assertNull(coordinator.waitingPayout())
        assertEquals(2, requests.size)
    }

    @Test
    fun `a lost connection or an unreadable answer offers try again too`() {
        unlockAndSync()
        httpThrows = true
        coordinator.handlePendingPayout("n1", 1_000)
        assertEquals(PushStrings.BITTR_PAYOUT_RETRY, state.alert!!.message)

        httpThrows = false
        reply = HttpResponse(200, "<html>")
        coordinator.onAlertButton(state.alert!!.buttons[1])
        assertEquals(PushStrings.BITTR_PAYOUT_RETRY, state.alert!!.message)
        assertEquals(2, requests.size)
    }

    @Test
    fun `an unclear answer once the payout has arrived shows nothing`() {
        unlockAndSync()
        reply = HttpResponse(502, "")
        val held = CompletableDeferred<Unit>()
        replyHeld = held
        coordinator.handlePendingPayout("n1", 1_000)
        coordinator.payoutConfirmed("n1")
        held.complete(Unit)

        assertEquals(PushUiState(), state)
    }

    @Test
    fun `a payout confirmed during the okay's delay is not requested`() {
        unlockAndSync()
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        val delay = CompletableDeferred<Unit>()
        onPause = { delay.await() }
        coordinator.onAlertButton(state.alert!!.buttons.single())
        coordinator.payoutConfirmed("n1")
        delay.complete(Unit)

        assertTrue(requests.isEmpty())
        assertEquals(PushUiState(), state)
    }

    @Test
    fun `no payout starts while the wallet is being removed`() {
        unlockAndSync()
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        val okay = state.alert!!.buttons.single()

        removalIsUnderWay.value = true
        coordinator.onAlertButton(okay)
        now += 11_000
        coordinator.receive(PushEnvelope.LightningPayout("n2", 2_000))
        coordinator.handlePendingPayout("n3", 3_000)

        assertTrue(requests.isEmpty())
        assertEquals(PushUiState(), state)
    }

    @Test
    fun `the lock closes an alert, and its payout asks again after the unlock`() {
        unlockAndSync()
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        assertEquals(PushStrings.BITTR_PAYOUT, state.alert?.title)

        walletState.value = WalletState.Locked
        assertNull(state.alert)
        assertTrue(requests.isEmpty())

        walletState.value = WalletState.Ready
        assertEquals(PushStrings.BITTR_PAYOUT, state.alert?.title)
    }

    @Test
    fun `a channel-full choice made over the PIN pad waits for the unlock`() {
        unlockAndSync()
        reply = HttpResponse(
            200,
            """{"success":false,"error":"Channel full.","error_code":"CHANNEL_FULL","suggested_swap_amount":"60000"}""",
        )
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        val held = CompletableDeferred<Unit>()
        replyHeld = held
        coordinator.onAlertButton(state.alert!!.buttons.single())
        walletState.value = WalletState.Locked
        replyHeld = null
        held.complete(Unit)
        val full = state.alert!!
        assertEquals(PushStrings.INSUFFICIENT_FUNDS, full.title)

        coordinator.onAlertButton(full.buttons[1])
        assertNull("no swap screen and no other alert over the PIN pad", state.alert)
        coordinator.onAlertButton(full.buttons[0])
        assertEquals(0, requests.count { "/payout/onchain" in it.url })

        reply = HttpResponse(200, """{"success":true}""")
        walletState.value = WalletState.Ready
        assertEquals(1, requests.count { "/payout/onchain" in it.url })
        assertEquals(PushStrings.ONCHAIN_PAYOUT_SCHEDULED, state.alert?.title)
    }

    @Test
    fun `a result alert up at the lock is shown again after the unlock`() {
        unlockAndSync()
        reply = HttpResponse(200, """{"success":false,"error":"Unknown deposit."}""")
        coordinator.handlePendingPayout("n1", 1_000)
        assertEquals("Unknown deposit.", state.alert?.message)

        walletState.value = WalletState.Locked
        assertNull(state.alert)
        walletState.value = WalletState.Ready
        assertEquals("Unknown deposit.", state.alert?.message)
    }

    @Test
    fun `a swap chosen over the PIN pad opens at the unlock without the payout coming back`() {
        unlockAndSync()
        swapStarts = true
        reply = HttpResponse(
            200,
            """{"success":false,"error":"Channel full.","error_code":"CHANNEL_FULL","suggested_swap_amount":"60000"}""",
        )
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        val held = CompletableDeferred<Unit>()
        replyHeld = held
        coordinator.onAlertButton(state.alert!!.buttons.single())
        walletState.value = WalletState.Locked
        replyHeld = null
        held.complete(Unit)
        coordinator.onAlertButton(state.alert!!.buttons[1])
        assertTrue(swapsStarted.isEmpty())

        walletState.value = WalletState.Ready
        assertEquals(listOf("n1"), swapsStarted)
        assertEquals("The payout is not requested again.", 1, requests.size)
        assertNull(state.alert)
    }

    @Test
    fun `a full channel offers on-chain or a swap, and on-chain schedules the payout`() {
        unlockAndSync()
        reply = HttpResponse(
            200,
            """{"success":false,"error":"Channel full.","error_code":"CHANNEL_FULL","suggested_swap_amount":"60000"}""",
        )
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        coordinator.onAlertButton(state.alert!!.buttons.single())
        val full = state.alert!!
        assertEquals(PushStrings.INSUFFICIENT_FUNDS, full.title)
        assertTrue(full.message.startsWith("Channel full.\n\nBittr recommends you to swap 60000 satoshis."))
        assertEquals(listOf(PushStrings.RECEIVE_ONCHAIN, PushStrings.SWAP_AND_RECEIVE_INSTANTLY), full.buttons.map { it.label })

        coordinator.onAlertButton(full.buttons[1])
        assertEquals(PushStrings.SWAP_UNAVAILABLE, state.alert?.message)

        reply = HttpResponse(200, """{"success":true}""")
        coordinator.onAlertButton(state.alert!!.buttons.single())
        assertTrue(requests.last().url.contains("/payout/onchain?notification_id=n1&signature=sig%3An1&pubkey=02pub"))
        assertEquals(PushStrings.ONCHAIN_PAYOUT_SCHEDULED, state.alert?.title)
    }

    @Test
    fun `a payout pushed while locked waits silently, then asks after the first sync`() {
        reply = HttpResponse(200, """{"success":true,"pre_image":"pre"}""")
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        assertEquals(PushUiState(), state)
        unlockAndSync()
        assertTrue(requests.isEmpty())
        coordinator.onAlertButton(state.alert!!.buttons.single())
        assertEquals(1, requests.size)
        assertEquals(PushUiState(), state)
    }

    @Test
    fun `a confirmed pending payout skips its alert only for its first attempt`() {
        unlockAndSync()
        reply = HttpResponse(502, "")
        coordinator.handlePendingPayout("n1", 1_000)
        assertEquals(1, requests.size)
        assertEquals(PushStrings.BITTR_PAYOUT_RETRY, state.alert?.message)

        walletState.value = WalletState.Locked
        walletState.value = WalletState.Ready
        assertEquals(TestID.Alert.payout, state.alert?.testTag)
        assertEquals(1, requests.size)
    }

    @Test
    fun `a second payout waits until the first is done, and closing a retry alert gives the first up`() {
        unlockAndSync()
        reply = HttpResponse(502, "")
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        coordinator.onAlertButton(state.alert!!.buttons.single())
        coordinator.receive(PushEnvelope.LightningPayout("n2", 2_000))
        assertEquals(PushStrings.BITTR_PAYOUT_RETRY, state.alert?.message)

        closeAlert()
        assertEquals("n2", coordinator.waitingPayout())
        assertEquals(TestID.Alert.payout, state.alert?.testTag)
        reply = HttpResponse(200, """{"success":true,"pre_image":"pre"}""")
        coordinator.onAlertButton(state.alert!!.buttons.single())
        assertEquals(2, requests.size)
        assertTrue(requests.last().url.contains("notification_id=n2"))
        assertTrue(store.waitingPushes().isEmpty())
    }

    @Test
    fun `a payout whose invoice has been paid is not requested again`() {
        unlockAndSync()
        reply = HttpResponse(502, "")
        coordinator.handlePendingPayout("n1", 1_000)
        val tryAgain = state.alert!!.buttons[1]

        paidHashes += "hash-lnbcrt1000"
        coordinator.onAlertButton(tryAgain)
        assertEquals(1, requests.size)
        coordinator.handlePendingPayout("n1", 1_000)
        assertEquals(1, requests.size)
    }

    @Test
    fun `a payout bittr is still processing is not resent by itself, but bittr can ask for it again`() {
        unlockAndSync()
        reply = HttpResponse(200, """{"success":false,"error":"Still processing.","error_code":"PAYMENT_PROCESSING"}""")
        coordinator.handlePendingPayout("n1", 1_000)
        assertEquals(1, requests.size)
        assertEquals(listOf(PushStrings.CLOSE), state.alert!!.buttons.map { it.label })
        coordinator.onAlertButton(state.alert!!.buttons.single())

        walletState.value = WalletState.Locked
        unlockAndSync()
        assertEquals(1, requests.size)

        coordinator.handlePendingPayout("n1", 1_000)
        assertEquals(2, requests.size)
    }

    @Test
    fun `an old Okay for a payout bittr has paid does nothing`() {
        unlockAndSync()
        reply = HttpResponse(200, """{"success":true,"pre_image":"pre"}""")
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        val okay = state.alert!!.buttons.single()
        coordinator.payoutConfirmed("n1")

        coordinator.onAlertButton(okay)
        assertTrue(requests.isEmpty())
        assertEquals(PushUiState(), state)
    }

    @Test
    fun `an old Try again does nothing once its payout was given up`() {
        unlockAndSync()
        reply = HttpResponse(502, "")
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        coordinator.onAlertButton(state.alert!!.buttons.single())
        val oldTryAgain = state.alert!!.buttons[1]

        closeAlert()
        coordinator.onAlertButton(oldTryAgain)
        assertEquals(1, requests.size)
        assertNull(state.loading)
    }

    @Test
    fun `try again shows the receiving card, and ignores a second tap while it runs`() {
        unlockAndSync()
        reply = HttpResponse(502, "")
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        coordinator.onAlertButton(state.alert!!.buttons.single())
        val tryAgain = state.alert!!.buttons[1]

        val held = CompletableDeferred<Unit>()
        replyHeld = held
        coordinator.onAlertButton(tryAgain)
        assertEquals(TestID.Loading.receivingPayment, state.loading?.testTag)
        coordinator.onAlertButton(tryAgain)
        assertEquals(2, requests.size)
        held.complete(Unit)
    }

    @Test
    fun `receive on-chain does nothing while a payout runs, and a scheduled one is not requested again`() {
        unlockAndSync()
        reply = HttpResponse(
            200,
            """{"success":false,"error":"Channel full.","error_code":"CHANNEL_FULL","suggested_swap_amount":"60000"}""",
        )
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        coordinator.onAlertButton(state.alert!!.buttons.single())
        val onchain = state.alert!!.buttons[0]

        val held = CompletableDeferred<Unit>()
        replyHeld = held
        reply = HttpResponse(200, """{"success":true}""")
        coordinator.onAlertButton(onchain)
        coordinator.onAlertButton(onchain)
        held.complete(Unit)
        assertEquals(1, requests.count { "/payout/onchain" in it.url })

        coordinator.onAlertButton(onchain)
        coordinator.handlePendingPayout("n1", 1_000)
        assertEquals(1, requests.count { "/payout/onchain" in it.url })
        assertEquals(1, requests.count { "/payout/lightning" in it.url })
    }

    @Test
    fun `the lock drops the syncing card, so it can't stay up once nothing waits for the sync`() {
        walletState.value = WalletState.Ready
        coordinator.receive(PushEnvelope.HtlcIncoming)
        now += 11_000
        coordinator.receive(PushEnvelope.HtlcExpired(null, null, null))
        coordinator.closeQuestion()
        assertEquals(TestID.Loading.syncingWallet, state.loading?.testTag)

        walletState.value = WalletState.Locked
        walletState.value = WalletState.Ready
        assertNull(state.loading)
    }

    @Test
    fun `a wallet reset forgets a payout waiting for the unlock`() {
        reply = HttpResponse(200, """{"success":true,"pre_image":"pre"}""")
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        coordinator.reset()
        unlockAndSync()
        assertTrue(requests.isEmpty())
        assertEquals(PushUiState(), state)
    }

    @Test
    fun `a payout's invoice is remembered by its payment hash`() {
        unlockAndSync()
        reply = HttpResponse(200, """{"success":false,"error":"Still processing.","error_code":"PAYMENT_PROCESSING"}""")
        coordinator.handlePendingPayout("n1", 1_000)
        assertEquals("n1", store.payoutFor("hash-lnbcrt1000"))
    }

    @Test
    fun `a payout whose payment bittr confirmed is not requested again at the next sync`() {
        unlockAndSync()
        reply = HttpResponse(502, "")
        coordinator.handlePendingPayout("n1", 1_000)
        val tryAgain = state.alert!!.buttons[1]

        coordinator.payoutConfirmed("n1")
        overview.value = overview.value.copy(hasSynced = false)
        overview.value = overview.value.copy(hasSynced = true)
        coordinator.onAlertButton(tryAgain)
        assertEquals(1, requests.size)
    }

    @Test
    fun `the channel-full buttons do nothing once the wallet is reset`() {
        unlockAndSync()
        reply = HttpResponse(
            200,
            """{"success":false,"error":"Channel full.","error_code":"CHANNEL_FULL","suggested_swap_amount":"60000"}""",
        )
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        coordinator.onAlertButton(state.alert!!.buttons.single())
        val (onchain, swap) = state.alert!!.buttons

        coordinator.reset()
        reply = HttpResponse(200, """{"success":true}""")
        coordinator.onAlertButton(swap)
        assertNull("no swap, and no swap-unavailable alert", state.alert)
        coordinator.onAlertButton(onchain)
        assertTrue(requests.none { "/payout/onchain" in it.url })
        assertEquals(PushUiState(), state)
    }

    @Test
    fun `a wallet reset drops a held card, and the next payout is handled as new`() {
        reply = HttpResponse(200, """{"success":true,"pre_image":"pre"}""")
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        val held = CompletableDeferred<Unit>()
        replyHeld = held
        unlockAndSync()
        coordinator.onAlertButton(state.alert!!.buttons.single())
        assertEquals(TestID.Loading.receivingPayment, state.loading?.testTag)

        walletState.value = WalletState.Locked
        coordinator.reset()
        unlockAndSync()
        assertNull(state.loading)
        held.complete(Unit)

        coordinator.receive(PushEnvelope.LightningPayout("n2", 1_000))
        assertEquals("the new wallet asks before paying out", PushStrings.NEW_BITTR_PAYMENT, state.alert?.message)
        assertEquals(1, requests.size)
    }

    @Test
    fun `try again after a missing public key requests the payout with the receiving card`() {
        unlockAndSync()
        pubkey = null
        coordinator.handlePendingPayout("n1", 1_000)
        val failed = state.alert!!
        assertEquals(PushStrings.BITTR_PAYOUT_FAIL_2, failed.message)
        assertNull(state.loading)

        pubkey = "02pub"
        val held = CompletableDeferred<Unit>()
        replyHeld = held
        coordinator.onAlertButton(failed.buttons[1])
        assertEquals(TestID.Loading.receivingPayment, state.loading?.testTag)
        held.complete(Unit)
        assertEquals(1, requests.size)
    }

    private val pendingPayoutList = """{"data":[{"id":"n9","status":"sent","notification_type":"payout","inserted_at":"t","sent_at":"t","last_attempt_at":"t","attempts_count":1,"transaction":{"bitcoin_amount":"0.00001"}}]}"""

    @Test
    fun `after the sync a payout bittr still holds is offered, and Confirm requests it`() {
        depositCode = "DEP1"
        reply = HttpResponse(200, pendingPayoutList)
        unlockAndSync()
        assertEquals(TestID.Alert.pendingPayout, state.alert?.testTag)
        assertEquals(listOf(PushStrings.CANCEL, PushStrings.CONFIRM), state.alert!!.buttons.map { it.label })

        reply = HttpResponse(200, """{"success":true,"pre_image":"pre"}""")
        coordinator.onAlertButton(state.alert!!.buttons[1])
        assertTrue(requests.last().url.contains("payout/lightning?notification_id=n9&"))
    }

    @Test
    fun `a payout whose invoice has been paid is not offered, on Device details either`() {
        store.rememberPayoutInvoice("hash-n9", "n9")
        paidHashes += "hash-n9"
        reply = HttpResponse(200, pendingPayoutList)
        assertEquals(PendingPayouts.Outcome.None, runBlocking { coordinator.pendingPayout() })
    }

    @Test
    fun `no pending payout is looked up while a payout push is held, nor without a bittr account`() {
        reply = HttpResponse(200, pendingPayoutList)
        unlockAndSync()
        assertTrue("no bittr account", requests.isEmpty())

        walletState.value = WalletState.Locked
        depositCode = "DEP1"
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        walletState.value = WalletState.Ready
        assertEquals(TestID.Alert.payout, state.alert?.testTag)
        assertTrue(requests.none { "/notifications" in it.url })
    }

    @Test
    fun `pushes stored before a relaunch are handled, an old incoming payment dropped and a payout asked after the sync`() {
        val stored = PushStore()
        stored.storeWaitingPush(WaitingPush("h1", now - 3_600_001, PushEnvelope.HtlcIncoming))
        stored.storeWaitingPush(WaitingPush("p1", now, PushEnvelope.LightningPayout("n1", 1_000)))
        depositCode = "DEP1"
        val relaunched = makeCoordinator(stored)
        assertEquals(PushUiState(), relaunched.uiState.value)
        assertEquals(listOf("p1"), stored.waitingPushes().map { it.id })

        unlockAndSync()
        assertEquals(TestID.Alert.payout, relaunched.uiState.value.alert?.testTag)
        assertTrue(requests.none { it.url.endsWith("/htlc-interceptor/ready") })
    }

    @Test
    fun `an expired push clears only the incoming payments that arrived before it`() {
        coordinator.receive(PushEnvelope.HtlcIncoming, id = "h1")
        now += 1
        coordinator.receive(PushEnvelope.HtlcExpired(null, null, "1"), id = "e1")
        now += 1
        coordinator.receive(PushEnvelope.HtlcIncoming, id = "h2")
        assertEquals(listOf("e1", "h2"), store.waitingPushes().map { it.id })
    }

    @Test
    fun `an information push stays stored until its card closes`() {
        val handling = CompletableDeferred<Unit>()
        onPause = { handling.await() }
        coordinator.receive(PushEnvelope.Information("Hi", "There"), id = "i1")
        assertEquals("stored before it is handled", listOf("i1"), store.waitingPushes().map { it.id })

        handling.complete(Unit)
        assertEquals("hi", state.question?.title)
        assertEquals(listOf("i1"), store.waitingPushes().map { it.id })
        coordinator.closeQuestion()
        assertTrue(store.waitingPushes().isEmpty())
    }

    @Test
    fun `a held payout whose alert another alert replaced is shown again once that one closes`() {
        unlockAndSync()
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        coordinator.receive(PushEnvelope.HtlcIncoming)
        assertEquals(TestID.Alert.incomingPayment, state.alert?.testTag)

        closeAlert()
        assertEquals(TestID.Alert.payout, state.alert?.testTag)
    }

    @Test
    fun `an incoming payment's failure alert is not replaced by a payout that waited for it`() {
        unlockAndSync()
        depositCode = "DEP1"
        val held = CompletableDeferred<Unit>()
        replyHeld = held
        coordinator.receive(PushEnvelope.HtlcIncoming)
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        assertEquals(TestID.Loading.receivingPayment, state.loading?.testTag)

        held.complete(Unit)
        assertEquals(TestID.Alert.incomingPayment, state.alert?.testTag)
        closeAlert()
        assertEquals(TestID.Alert.payout, state.alert?.testTag)
    }

    @Test
    fun `swapping after a full channel gives the payout up, and the next payout push starts`() {
        unlockAndSync()
        reply = HttpResponse(
            200,
            """{"success":false,"error":"Channel full.","error_code":"CHANNEL_FULL","suggested_swap_amount":"60000"}""",
        )
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        coordinator.onAlertButton(state.alert!!.buttons.single())
        coordinator.receive(PushEnvelope.LightningPayout("n2", 2_000))
        assertEquals(PushStrings.INSUFFICIENT_FUNDS, state.alert?.title)

        swapStarts = true
        coordinator.onAlertButton(state.alert!!.buttons[1])
        assertEquals("n2", coordinator.waitingPayout())
        assertEquals(TestID.Alert.payout, state.alert?.testTag)
    }

    @Test
    fun `nothing starts while a removal is under way, and waiting pushes go once it ends`() {
        unlockAndSync()
        removalIsUnderWay.value = true
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        assertEquals(PushUiState(), state)

        removalIsUnderWay.value = false
        assertEquals(TestID.Alert.payout, state.alert?.testTag)
    }

    @Test
    fun `a held swap push is let go when a swap screen is open, so payouts are not kept waiting`() {
        coordinator.receive(PushEnvelope.Swap("hashed-id", "transaction.claimed"))
        closeAlert()
        swapScreenOpen = true
        unlockAndSync()
        assertTrue(swapPushesOpened.isEmpty())

        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        assertEquals(TestID.Alert.payout, state.alert?.testTag)
    }

    @Test
    fun `a Lightning address request answered after the sync takes the syncing card down`() {
        coordinator.receive(addressPush)
        closeAlert()
        walletState.value = WalletState.Ready
        assertEquals(TestID.Loading.syncingWallet, state.loading?.testTag)

        overview.value = overview.value.copy(hasSynced = true)
        assertNull(state.loading)
        coordinator.receive(PushEnvelope.LightningPayout("n1", 1_000))
        assertEquals(TestID.Alert.payout, state.alert?.testTag)
    }
}
