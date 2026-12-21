package com.bittr.android.send

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import com.bittr.android.core.common.TestID
import com.bittr.android.core.wallet.WalletOverview
import com.bittr.android.core.wallet.WalletOverviewSource
import com.bittr.android.core.wallet.WalletService
import com.bittr.android.core.wallet.WalletState
import com.bittr.android.push.PushCoordinator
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class PaymentLinkUiState(val askToSignIn: Boolean = false, val syncing: Boolean = false)

// Not a data class, so the same link received twice opens Send twice.
class PaymentLinkRequest(val link: String, val receivedAt: Long)

// A bitcoin: or lightning: link from another app, held until the PIN and the sync are done, as iOS's pendingPaymentURI.
class PaymentLinks(
    scope: CoroutineScope,
    private val walletState: StateFlow<WalletState>,
    private val overview: StateFlow<WalletOverview>,
    incomingPaymentUnderWay: Flow<Boolean> = flowOf(false),
    private val clockMillis: () -> Long = SystemClock::elapsedRealtime,
) {

    private val homeShown = MutableStateFlow(false)
    private val sendInFlight = MutableStateFlow(false)

    private val _uiState = MutableStateFlow(PaymentLinkUiState())

    // The syncing card never covers onboarding, which unlocks the wallet before its first sync.
    val uiState: StateFlow<PaymentLinkUiState> = combine(_uiState, homeShown) { state, home ->
        state.copy(syncing = state.syncing && home)
    }.stateIn(scope, SharingStarted.Eagerly, PaymentLinkUiState())

    private val ready = MutableStateFlow<PaymentLinkRequest?>(null)

    // Nothing opens over an incoming payment or a payment being sent, as iOS's handlePendingWork waits for an incoming one.
    val forSend: StateFlow<PaymentLinkRequest?> = combine(ready, homeShown, incomingPaymentUnderWay, sendInFlight, walletState) { request, home, receiving, sending, state ->
        request.takeIf { home && !receiving && !sending && state == WalletState.Ready }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    private var held: PaymentLinkRequest? = null
    private var toFill: String? = null

    init {
        scope.launch {
            var wasSignedIn = walletState.value == WalletState.Ready
            var wasSynced = overview.value.hasSynced
            combine(walletState, overview) { state, wallet -> (state == WalletState.Ready) to wallet.hasSynced }
                .distinctUntilChanged()
                .collect { (signedIn, synced) ->
                    when {
                        !signedIn -> {
                            _uiState.update { it.copy(syncing = false) }
                            // A link still waiting to open waits for the PIN again.
                            ready.value?.let { waiting ->
                                held = waiting
                                ready.value = null
                            }
                        }
                        synced -> {
                            _uiState.update { it.copy(syncing = false) }
                            if (!(wasSignedIn && wasSynced)) heldLink()?.let(::openSend)
                        }
                        !wasSignedIn && heldLink() != null -> _uiState.update { it.copy(syncing = true) }
                    }
                    wasSignedIn = signedIn
                    wasSynced = synced
                }
        }
    }

    fun receive(link: String) {
        val request = PaymentLinkRequest(link, clockMillis())
        val signedIn = walletState.value == WalletState.Ready
        // A newer link takes the place of one still waiting for the sync.
        if (signedIn && heldLink() == null) return openSend(request)
        held = request
        if (!signedIn) _uiState.update { it.copy(askToSignIn = true) }
    }

    fun onSignInAlertClosed() = _uiState.update { it.copy(askToSignIn = false) }

    fun setHomeShown(shown: Boolean) {
        homeShown.value = shown
    }

    fun setSendInFlight(sending: Boolean) {
        sendInFlight.value = sending
    }

    // Whether Send should open for [request] now; Send then takes its link with [takeToFill].
    fun open(request: PaymentLinkRequest): Boolean {
        if (walletState.value != WalletState.Ready) return false
        ready.compareAndSet(request, null)
        if (!isFresh(request)) return false
        toFill = request.link
        return true
    }

    fun takeToFill(): String? = toFill.also { toFill = null }

    private fun heldLink(): PaymentLinkRequest? {
        if (held?.let(::isFresh) == false) held = null
        return held
    }

    private fun isFresh(request: PaymentLinkRequest) = clockMillis() - request.receivedAt < HELD_LINK_LIFETIME_MS

    private fun openSend(request: PaymentLinkRequest) {
        held = null
        ready.value = request
    }

    companion object {
        const val HELD_LINK_LIFETIME_MS = 10 * 60 * 1000L
    }
}

@HiltViewModel
class PaymentLinksViewModel @Inject constructor(val links: PaymentLinks) : ViewModel()

@Module
@InstallIn(SingletonComponent::class)
object PaymentLinksModule {

    @Provides
    @Singleton
    fun providePaymentLinks(wallet: WalletService, overview: WalletOverviewSource, push: PushCoordinator): PaymentLinks = PaymentLinks(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        walletState = wallet.state,
        overview = overview.overview,
        incomingPaymentUnderWay = push.uiState.map { it.loading?.testTag == TestID.Loading.receivingPayment },
    )
}
