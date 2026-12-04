package com.bittr.android.feature.home

import com.bittr.android.core.wallet.InternetConnection
import com.bittr.android.core.wallet.WalletRefresher

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bittr.android.core.wallet.FiatPrice
import com.bittr.android.core.wallet.FiatPriceSource
import com.bittr.android.core.wallet.BittrPurchaseSource
import com.bittr.android.core.wallet.SyncStep
import com.bittr.android.core.wallet.WalletActivity
import com.bittr.android.core.wallet.HomeCache
import com.bittr.android.core.wallet.WalletOverview
import com.bittr.android.core.wallet.WalletOverviewSource
import com.bittr.android.core.wallet.WalletService
import com.bittr.android.core.wallet.WalletState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * What Home knows about the wallet.
 *
 * @property walletHasSynced the port of `CoreViewController.walletHasSynced` — the
 *   single boolean iOS gates Send, Receive, the balance card and the remove-wallet
 *   path on. It becomes true with the wallet's first balance reading, which follows the
 *   node sync, failed or not (`finalizeSync()`), and it is false for ever in a build with no
 *   node, because a wallet with no node genuinely has not synced.
 * @property showSyncSpinner `home.headerSpinner`: a node is running and has not synced
 *   yet. A build with no node shows none — there is nothing to wait for, and a spinner
 *   that never stops would hold every flow that waits for it to disappear.
 * @property balanceSats `setTotalSats()`, once synced; null before, so Home never shows a
 *   zero balance it has not read.
 */
data class HomeUiState(
    val walletState: WalletState = WalletState.Uninitialized,
    val walletHasSynced: Boolean = false,
    val nodeStart: SyncStep = SyncStep.Waiting,
    val walletSync: SyncStep = SyncStep.Waiting,
    val showSyncSpinner: Boolean = false,
    val balanceSats: Long? = null,
    /** `conversionLabel` — the balance in the display currency, e.g. "CHF 190". */
    val balanceFiat: String? = null,
    val history: List<HistoryRow> = emptyList(),
    /** The sync overlay's first row: the conversion-rate fetch. */
    val conversionFetch: SyncStep = SyncStep.Running,
    /**
     * `headerProblemImage`, which [syncFailed] shows too: the wallet has synced but the last conversion-rate fetch failed, so
     * the fiat figures may be out of date. Tapping the sync status then explains it.
     */
    val conversionFailed: Boolean = false,
    val syncFailed: Boolean = false,
    /** A pull-to-refresh resync is running (`ReloadWallet.swift`); the balance and history it started from stay on screen. */
    val refreshing: Boolean = false,
    /** Pulling Home down resyncs the wallet: it has a node, has synced, and no refresh is running. */
    val canRefresh: Boolean = false,
    /**
     * The balance, fiat line and history come from the last launch's cache (`showCachedData()`)
     * while the wallet syncs. [walletHasSynced] stays false meanwhile, as iOS's does.
     */
    val showingCachedData: Boolean = false,
)

/**
 * An alert Home is showing. One button — `alert.button.0`, matching the index iOS
 * assigns the single dismissing button in `AlertManager`.
 */
data class HomeAlert(val title: String, val message: String)

internal fun problemAlert(state: HomeUiState): HomeAlert? {
    val problems = listOfNotNull(
        HomeStrings.CONVERSION_FAIL.takeIf { state.conversionFailed },
        HomeStrings.SYNC_FAIL.takeIf { state.syncFailed },
    )
    if (problems.isEmpty()) return null
    return HomeAlert(title = HomeStrings.OOPS, message = problems.joinToString("\n\n"))
}

internal fun problemLabel(state: HomeUiState): String? = listOfNotNull(
    HomeStrings.CONVERSION_UNAVAILABLE.takeIf { state.conversionFailed },
    HomeStrings.WALLET_SYNC_FAILED.takeIf { state.syncFailed },
).joinToString(", ").ifEmpty { null }

@HiltViewModel
class HomeViewModel @Inject constructor(
    walletService: WalletService,
    private val overview: WalletOverviewSource,
    private val refresher: WalletRefresher = WalletRefresher.None,
    private val internet: InternetConnection = InternetConnection.Always,
    private val cache: HomeCache = HomeCache.None,
    private val purchases: BittrPurchaseSource = BittrPurchaseSource.None,
    // Last, so callers can pass it as a trailing lambda.
    private val prices: FiatPriceSource,
) : ViewModel() {

    private val alert = MutableStateFlow<HomeAlert?>(null)

    /** The last synced overview, shown while a pull-to-refresh runs. */
    @Volatile
    private var lastSynced: WalletOverview? = null

    /**
     * Re-fetched whenever the history changes, which is when a row needs converting. Starts from the
     * cached rate for the chosen currency (`cachedEurValue` / `cachedChfValue`) until the live one lands.
     */
    private val price = MutableStateFlow(cache.cached.value?.price(prices.currentSymbol()))

    /** A live conversion rate: shown, and kept for the next launch. */
    private fun applyPrice(live: FiatPrice) {
        if (live == price.value) return
        price.value = live
        cache.savePrice(live)
    }

    /**
     * iOS's `couldNotFetchConversion`, set by a failed fetch. iOS clears it only at a reset or the Value
     * screen's load; here any later successful fetch clears it too, as Home refetches far more often.
     * Null until the fetch at the start or a pull to refresh answers.
     */
    private val conversionFailed = MutableStateFlow<Boolean?>(null)

    /** One fetch at a time, so the warning follows the latest request rather than the slowest. */
    private val fetching = Mutex()

    /** `didFetchConversionRates()`: fetch the rate, and remember whether it failed. */
    private suspend fun fetchPrice() {
        fetching.withLock {
            val live = prices.current()
            conversionFailed.value = live == null
            live?.let(::applyPrice)
        }
    }

    /**
     * One bitcoin in each bittr purchase's own currency (`EUR` / `CHF`), for the rows' gain: iOS values
     * a purchase in its currency even when Home shows another. The cached rate stands in until the
     * live one lands.
     */
    private val purchasePrices = MutableStateFlow<Map<String, Double>>(emptyMap())

    init {
        viewModelScope.launch {
            merge(
                purchases.purchases.map { bought -> bought.values.mapNotNull { it.currency }.toSet() }.distinctUntilChanged(),
                price.map { purchases.purchases.value.values.mapNotNull { it.currency }.toSet() },
            ).collect { codes ->
                // Known rates stay until the live ones land, so a tick never steps back to the cache.
                val known = codes.mapNotNull { code ->
                    (purchasePrices.value[code] ?: cache.cached.value?.priceForCode(code)?.pricePerBitcoin)?.let { code to it }
                }.toMap()
                purchasePrices.value = known
                purchasePrices.value = codes.mapNotNull { code ->
                    (purchases.pricePerBitcoin(code) ?: known[code])?.let { code to it }
                }.toMap()
            }
        }
        // iOS fetches conversion rates first thing at start (`SyncType.conversion`), before the
        // wallet has synced; the sync overlay's first row reports it.
        viewModelScope.launch { fetchPrice() }
        // Refetched when the history changes and when Settings switches the currency —
        // Home stays on the back stack under Settings, so without the second trigger it
        // would keep showing the old currency until the next transaction.
        viewModelScope.launch {
            merge(
                overview.overview.map { it.hasSynced to it.transactions }.distinctUntilChanged(),
                prices.currencyChanges,
            ).collect {
                if (overview.overview.value.hasSynced) fetchPrice()
            }
        }
        // A price fetched elsewhere clears a failed fetch's warning, as iOS's Value screen clears `couldNotFetchConversion`.
        viewModelScope.launch {
            prices.latest.filterNotNull().collect { live ->
                conversionFailed.value = false
                applyPrice(live)
            }
        }
    }

    val uiState: StateFlow<HomeUiState> = combine(
        walletService.state,
        overview.overview,
        combine(price, conversionFailed) { price, failed -> price to failed },
        refresher.isRefreshing,
        combine(cache.cached, purchases.purchases, purchasePrices) { cached, bought, rates -> Triple(cached, bought, rates) },
    ) { state, wallet, (price, failed), refreshing, (cached, bought, rates) ->
        if (state == WalletState.Uninitialized) lastSynced = null
        if (wallet.hasSynced) lastSynced = wallet
        // A pull-to-refresh keeps the figures it started from on screen until the new reading
        // lands (Ruben, 2026-09-17). iOS's `resetWallet()` blanks them instead.
        val beforeRefresh = lastSynced?.takeIf { refreshing && !wallet.hasSynced }
        // `showCachedData()`: what the last launch showed, until this launch's first reading.
        // Never without a wallet.
        val fromCache = cached?.takeIf {
            beforeRefresh == null && it.hasReading && !wallet.hasSynced && state != WalletState.Uninitialized
        }
        // `showBittrStack`: a bittr purchase's row carries its gain since it was bought.
        val gainFor = { activity: WalletActivity ->
            bought[activity.id]?.let { purchase ->
                purchaseGainPercent(activity.netSats, purchase.fiatNetAmount, purchase.currency?.let { rates[it] })
            }
        }
        val balance = when {
            wallet.hasSynced -> wallet.totalSatoshis
            beforeRefresh != null -> beforeRefresh.totalSatoshis
            fromCache != null -> fromCache.totalSatoshis
            else -> null
        }
        HomeUiState(
            walletState = state,
            walletHasSynced = wallet.hasSynced,
            nodeStart = wallet.nodeStart,
            walletSync = wallet.walletSync,
            showSyncSpinner = wallet.hasNode && !wallet.hasSynced,
            balanceSats = balance,
            // `updateConversionLabel`: the chosen currency and the balance in it, "€ 0" before a
            // reading or a rate — iOS never leaves the line out.
            balanceFiat = balanceFiat(balance ?: 0L, price) ?: "${prices.currentSymbol() ?: DEFAULT_SYMBOL} 0",
            history = when {
                wallet.hasSynced -> historyRows(wallet.transactions, price, wallet.currentHeight, gainFor = gainFor)
                beforeRefresh != null -> historyRows(beforeRefresh.transactions, price, beforeRefresh.currentHeight, gainFor = gainFor)
                fromCache != null -> historyRows(fromCache.transactions, price, fromCache.currentHeight, gainFor = gainFor)
                else -> emptyList()
            },
            conversionFetch = when (failed) {
                null -> SyncStep.Running
                true -> SyncStep.Failed
                false -> SyncStep.Done
            },
            // `showLabels()` shows it once synced, and `hideLabels()` hides it while a sync runs.
            conversionFailed = failed == true && wallet.hasSynced,
            syncFailed = wallet.nodeSyncFailed && wallet.hasSynced,
            refreshing = refreshing,
            canRefresh = wallet.hasNode && wallet.hasSynced && !refreshing,
            showingCachedData = fromCache != null,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
        initialValue = HomeUiState(),
    )

    /**
     * The alert currently on screen, kept separate from [uiState] so that raising or
     * dismissing one does not have to re-derive wallet state.
     */
    val currentAlert: StateFlow<HomeAlert?> = alert.asStateFlow()

    fun showAlert(alert: HomeAlert) {
        this.alert.value = alert
    }

    fun dismissAlert() {
        alert.value = null
    }

    /**
     * Home was pulled down — `scrollViewDidScroll`'s `contentOffset.y < -200`. Ignored until the
     * wallet has synced and while a refresh is running, as iOS ignores it while `headerSpinner`
     * spins.
     */
    fun refresh() {
        if (!overview.overview.value.hasSynced || refresher.isRefreshing.value) return
        // `guard self.coreVC!.checkInternetConnection() else { return }`.
        if (!internet.isConnected()) {
            alert.value = HomeAlert(HomeStrings.CHECK_YOUR_CONNECTION, HomeStrings.TRY_TO_CONNECT)
            return
        }
        if (!refresher.refresh()) return
        // `resetWallet()` forgets the failure, and the rates are fetched again at once.
        conversionFailed.value = null
        viewModelScope.launch { fetchPrice() }
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}

/**
 * The display currency when the source cannot say which one the user chose. CHF: this app serves
 * Switzerland only, and `CurrencyDefaultGuardTest` holds every path to it.
 */
private const val DEFAULT_SYMBOL = "CHF"
