package com.bittr.android.send

import com.bittr.android.core.wallet.SyncStep
import com.bittr.android.core.wallet.WalletOverview
import com.bittr.android.core.wallet.WalletState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestCoroutineScheduler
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
    private val receivingPayment = MutableStateFlow(false)
    private var now = 1_000_000L
    private val scheduler = TestCoroutineScheduler()
    private val removalIsBusy = MutableStateFlow(false)
    private val links = PaymentLinks(CoroutineScope(UnconfinedTestDispatcher(scheduler)), walletState, overview, receivingPayment, removalIsBusy) { now }

    init {
        links.setHomeShown(true)
    }

    private fun openedLink(): String? {
        val request = links.forSend.value ?: return null
        return if (links.open(request)) links.takeToFill() else null
    }

    @Test
    fun `a link opens send at once when signed in`() {
        walletState.value = WalletState.Ready
        links.receive(link)

        assertFalse(links.uiState.value.askToSignIn)
        assertEquals(link, openedLink())
        assertNull(links.forSend.value)
        assertNull(links.takeToFill())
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
        assertEquals(link, openedLink())
    }

    @Test
    fun `a second link tapped during the sync takes the first one's place and waits too`() {
        val second = link.replace("0.001", "0.002")
        links.receive(link)
        walletState.value = WalletState.Ready

        links.receive(second)
        assertTrue(links.uiState.value.syncing)
        assertNull(links.forSend.value)

        overview.value = overview.value.copy(hasSynced = true)
        assertEquals(second, openedLink())
        assertNull(links.forSend.value)
    }

    @Test
    fun `the syncing card goes when the node fails to start, and the link still opens if it recovers`() {
        links.receive(link)
        walletState.value = WalletState.Ready
        assertTrue(links.uiState.value.syncing)

        overview.value = overview.value.copy(nodeStart = SyncStep.Failed)
        assertFalse(links.uiState.value.syncing)

        overview.value = overview.value.copy(nodeStart = SyncStep.Done, hasSynced = true)
        assertEquals(link, openedLink())
    }

    @Test
    fun `the syncing card goes when the link it waits for expires`() {
        links.receive(link)
        walletState.value = WalletState.Ready
        assertTrue(links.uiState.value.syncing)

        now += PaymentLinks.HELD_LINK_LIFETIME_MS
        scheduler.advanceTimeBy(PaymentLinks.HELD_LINK_LIFETIME_MS + 1)
        assertFalse(links.uiState.value.syncing)

        overview.value = overview.value.copy(hasSynced = true)
        assertNull(links.forSend.value)
    }

    @Test
    fun `a link opens send right after the PIN when the wallet had synced`() {
        overview.value = overview.value.copy(hasSynced = true)
        links.receive(link)
        walletState.value = WalletState.Ready

        assertFalse(links.uiState.value.syncing)
        assertEquals(link, openedLink())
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

    @Test
    fun `a link that waits ten minutes for Home opens nothing`() {
        walletState.value = WalletState.Ready
        links.receive(link)
        now += PaymentLinks.HELD_LINK_LIFETIME_MS

        assertNull(openedLink())
        assertNull(links.forSend.value)
    }

    @Test
    fun `a link waits for an incoming payment`() {
        walletState.value = WalletState.Ready
        receivingPayment.value = true
        links.receive(link)
        assertNull(links.forSend.value)

        receivingPayment.value = false
        assertEquals(link, openedLink())
    }

    @Test
    fun `a link that is waiting when the wallet locks opens after the PIN`() {
        walletState.value = WalletState.Ready
        overview.value = overview.value.copy(hasSynced = true)
        receivingPayment.value = true
        links.receive(link)

        walletState.value = WalletState.Locked
        receivingPayment.value = false
        assertNull(links.forSend.value)

        walletState.value = WalletState.Ready
        assertEquals(link, openedLink())
    }

    @Test
    fun `a link handed over as the wallet locks is kept for after the PIN`() {
        walletState.value = WalletState.Ready
        overview.value = overview.value.copy(hasSynced = true)
        links.receive(link)
        val request = links.forSend.value!!

        walletState.value = WalletState.Locked
        assertFalse(links.open(request))
        assertNull(links.takeToFill())

        walletState.value = WalletState.Ready
        assertEquals(link, openedLink())
    }

    @Test
    fun `a link waits for a wallet removal that is busy`() {
        walletState.value = WalletState.Ready
        removalIsBusy.value = true
        links.receive(link)
        assertNull(links.forSend.value)

        removalIsBusy.value = false
        assertEquals(link, openedLink())
    }

    @Test
    fun `a link waits for a payment being sent`() {
        walletState.value = WalletState.Ready
        links.setSendInFlight(true)
        links.receive(link)
        assertNull(links.forSend.value)

        links.setSendInFlight(false)
        assertEquals(link, openedLink())
    }

    @Test
    fun `a link tapped before onboarding waits for Home without covering onboarding`() {
        links.setHomeShown(false)
        walletState.value = WalletState.Uninitialized
        links.receive(link)

        walletState.value = WalletState.Ready
        assertFalse(links.uiState.value.syncing)
        overview.value = overview.value.copy(hasSynced = true)
        assertNull(links.forSend.value)

        links.setHomeShown(true)
        assertEquals(link, openedLink())
    }

    @Test
    fun `the syncing card shows once Home does`() {
        links.setHomeShown(false)
        links.receive(link)
        walletState.value = WalletState.Ready
        assertFalse(links.uiState.value.syncing)

        links.setHomeShown(true)
        assertTrue(links.uiState.value.syncing)
    }
}
