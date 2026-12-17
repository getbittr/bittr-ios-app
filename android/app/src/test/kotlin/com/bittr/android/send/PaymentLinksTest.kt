package com.bittr.android.send

import com.bittr.android.core.wallet.WalletOverview
import com.bittr.android.core.wallet.WalletState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PaymentLinksTest {

    private val link = "bitcoin:bcrt1qz2d3feqzlr3ggslt3ugs768utz8kmweah95qgv?amount=0.001"
    private val walletState = MutableStateFlow(WalletState.Locked)
    private val overview = MutableStateFlow(WalletOverview(hasNode = true))
    private var now = 1_000_000L
    private val links = PaymentLinks(CoroutineScope(UnconfinedTestDispatcher()), walletState, overview) { now }

    @Test
    fun `a link opens send at once when signed in`() {
        walletState.value = WalletState.Ready
        links.receive(link)

        assertFalse(links.uiState.value.askToSignIn)
        assertEquals(link, links.takeForSend())
        assertNull(links.takeForSend())
    }

    @Test
    fun `a link waits for the PIN and the sync`() {
        links.receive(link)
        assertTrue(links.uiState.value.askToSignIn)
        assertNull(links.forSend.value)

        walletState.value = WalletState.Ready
        assertTrue(links.uiState.value.syncing)
        assertNull(links.forSend.value)

        overview.value = overview.value.copy(hasSynced = true)
        assertFalse(links.uiState.value.syncing)
        assertEquals(link, links.takeForSend())
    }

    @Test
    fun `a link opens send right after the PIN when the wallet had synced`() {
        overview.value = overview.value.copy(hasSynced = true)
        links.receive(link)
        walletState.value = WalletState.Ready

        assertFalse(links.uiState.value.syncing)
        assertEquals(link, links.takeForSend())
    }

    @Test
    fun `a link is forgotten after ten minutes`() {
        links.receive(link)
        now += PaymentLinks.HELD_LINK_LIFETIME_MS
        walletState.value = WalletState.Ready
        assertFalse(links.uiState.value.syncing)

        overview.value = overview.value.copy(hasSynced = true)
        assertNull(links.forSend.value)
    }
}
