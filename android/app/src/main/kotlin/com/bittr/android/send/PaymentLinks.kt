package com.bittr.android.send

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import com.bittr.android.core.wallet.WalletOverview
import com.bittr.android.core.wallet.WalletOverviewSource
import com.bittr.android.core.wallet.WalletService
import com.bittr.android.core.wallet.WalletState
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class PaymentLinkUiState(val askToSignIn: Boolean = false, val syncing: Boolean = false)

// Not a data class, so the same link received twice opens Send twice.
class PaymentLinkRequest(val link: String)

// A bitcoin: or lightning: link from another app, held until the PIN and the sync are done, as iOS's pendingPaymentURI.
class PaymentLinks(
    scope: CoroutineScope,
    private val walletState: StateFlow<WalletState>,
    private val overview: StateFlow<WalletOverview>,
    private val clockMillis: () -> Long = SystemClock::elapsedRealtime,
) {

    private val _uiState = MutableStateFlow(PaymentLinkUiState())
    val uiState: StateFlow<PaymentLinkUiState> = _uiState.asStateFlow()

    private val _forSend = MutableStateFlow<PaymentLinkRequest?>(null)
    val forSend: StateFlow<PaymentLinkRequest?> = _forSend.asStateFlow()

    private var held: String? = null
    private var heldAt = 0L

    init {
        scope.launch {
            var wasSignedIn = walletState.value == WalletState.Ready
            var wasSynced = overview.value.hasSynced
            combine(walletState, overview) { state, wallet -> (state == WalletState.Ready) to wallet.hasSynced }
                .distinctUntilChanged()
                .collect { (signedIn, synced) ->
                    when {
                        !signedIn -> _uiState.update { it.copy(syncing = false) }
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
        if (walletState.value == WalletState.Ready) return openSend(link)
        held = link
        heldAt = clockMillis()
        _uiState.update { it.copy(askToSignIn = true) }
    }

    fun onSignInAlertClosed() = _uiState.update { it.copy(askToSignIn = false) }

    fun takeForSend(): String? = _forSend.getAndUpdate { null }?.link

    private fun heldLink(): String? {
        if (clockMillis() - heldAt >= HELD_LINK_LIFETIME_MS) held = null
        return held
    }

    private fun openSend(link: String) {
        held = null
        _forSend.value = PaymentLinkRequest(link)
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
    fun providePaymentLinks(wallet: WalletService, overview: WalletOverviewSource): PaymentLinks = PaymentLinks(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        walletState = wallet.state,
        overview = overview.overview,
    )
}
