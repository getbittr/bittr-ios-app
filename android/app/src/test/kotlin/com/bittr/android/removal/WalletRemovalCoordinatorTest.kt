package com.bittr.android.removal

import com.bittr.android.core.wallet.Mnemonic
import com.bittr.android.core.wallet.PinLockout
import com.bittr.android.core.wallet.SecureStore
import com.bittr.android.core.wallet.WalletRemovalBlockedException
import com.bittr.android.core.wallet.WalletService
import com.bittr.android.core.wallet.WalletState
import com.bittr.android.core.wallet.WalletStorageException
import com.bittr.android.core.wallet.ldk.lightning.BalanceView
import com.bittr.android.core.wallet.ldk.lightning.ChannelView
import com.bittr.android.core.wallet.ldk.lightning.PendingSweepView
import com.bittr.android.core.wallet.ldk.lightning.WalletNodeReading
import com.bittr.android.core.wallet.seed.SeedWalletService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `ResetApp.swift`'s decisions, without a node. The one property every test comes back to:
 * the seed survives until [com.bittr.android.core.wallet.ldk.lightning.WipeSafety] says the
 * channel funds have settled.
 */
class WalletRemovalCoordinatorTest {

    private class MemoryStore(var failRemoves: Boolean = false) : SecureStore {
        val values = mutableMapOf<String, ByteArray>()
        override fun read(key: String): ByteArray? = values[key]
        override fun write(key: String, value: ByteArray) { values[key] = value }
        override fun contains(key: String): Boolean = key in values
        override fun remove(key: String) {
            if (failRemoves) throw WalletStorageException("remove failed")
            values.remove(key)
        }
    }

    private class FakeNode : RemovalNode {
        override var hasNode = true
        var synced = true
        var starts = true
        /** Holds [startAndSync] until completed, for a test that acts while the node starts. */
        var startGate: CompletableDeferred<Unit>? = null
        var peerConnected = true
        var connects = true
        var closeFails = false
        var forceCloseFails = false
        var onClose: () -> Unit = {}
        var reading: WalletNodeReading? = reading()
        var onRead: () -> Unit = {}
        val closed = mutableListOf<String>()
        val forceClosed = mutableListOf<String>()
        var startCalls = 0

        override fun isSynced() = synced
        override suspend fun startAndSync(): Boolean {
            startCalls++
            startGate?.await()
            return starts
        }
        override fun read(): WalletNodeReading? {
            onRead()
            return reading
        }
        override fun isPeerConnected() = peerConnected
        override suspend fun connectPeer(): Boolean {
            if (connects) peerConnected = true
            return connects
        }
        override fun closeChannel(channel: ChannelView) {
            onClose()
            if (closeFails) error("peer refused")
            closed += channel.userChannelId
        }
        override fun forceCloseChannel(channel: ChannelView) {
            if (forceCloseFails) error("force close refused")
            forceClosed += channel.userChannelId
        }
        override fun didCloseChannel() = Unit
    }

    private class Flag : RemovalFlagStore {
        override var inProgress = false
    }

    private val store = MemoryStore()
    private val wallet = SeedWalletService(store, derivation = Dispatchers.Unconfined, hasLightningState = { false })
    private val node = FakeNode()
    private val flag = Flag()
    private val logged = mutableListOf<String>()

    // The erase finds a channel on the stopped node this many times, and runs [onBlocked] each time.
    private var blockedErases = 0
    private var onBlocked: () -> Unit = {}
    private val removingDuringErase = mutableListOf<Boolean>()
    private val removal: WalletRemovalCoordinator = coordinator(
        object : WalletService by wallet {
            override suspend fun removeWallet() {
                removingDuringErase += removal.walletIsBeingRemoved.value
                if (blockedErases > 0) {
                    blockedErases--
                    onBlocked()
                    throw WalletRemovalBlockedException()
                }
                wallet.removeWallet()
            }
        },
    )

    private fun coordinator(wallet: WalletService) = WalletRemovalCoordinator(
        scope = CoroutineScope(Dispatchers.Unconfined),
        wallet = wallet,
        node = node,
        flag = flag,
        io = Dispatchers.Unconfined,
        log = { logged += it },
    )

    init {
        runBlocking {
            wallet.restoreWallet(Mnemonic(WORDS))
            wallet.setPin("1234")
        }
    }

    private val alert get() = removal.uiState.value.alert
    private val seedIsThere get() = store.contains(SeedWalletService.KEY_SEED)

    private fun tap(index: Int) = alert!!.let { removal.press(it, it.buttons[index]) }

    @Test
    fun `settings with no channel confirms twice, then erases`() {
        removal.removeWalletTapped(RemovalOrigin.Settings)
        assertEquals(RemovalStrings.RESTORE_WALLET_2, alert?.message)
        tap(1)
        assertEquals(RemovalStrings.RESTORE_WALLET_3, alert?.message)
        assertTrue(seedIsThere)
        tap(1)

        assertFalse(seedIsThere)
        assertEquals(WalletState.Uninitialized, wallet.state.value)
        assertTrue(removal.handOff.value)
        assertFalse(removal.uiState.value.busy)
    }

    @Test
    fun `settings shows the spinner while it reads the node`() {
        var busyWhileReading = false
        node.onRead = { busyWhileReading = removal.uiState.value.busy }
        removal.removeWalletTapped(RemovalOrigin.Settings)

        assertTrue(busyWhileReading)
        assertFalse(removal.uiState.value.busy)
    }

    @Test
    fun `cancel on either confirmation erases nothing`() {
        removal.removeWalletTapped(RemovalOrigin.Settings)
        tap(0)
        assertNull(alert)
        removal.removeWalletTapped(RemovalOrigin.Settings)
        tap(1)
        tap(0)
        assertTrue(seedIsThere)
        assertFalse(removal.handOff.value)
    }

    @Test
    fun `a channel opened during the confirmations stops the erase at the last tap`() {
        removal.removeWalletTapped(RemovalOrigin.Settings)
        tap(1)
        node.reading = reading(channels = listOf(openChannel()))
        tap(1)

        assertEquals(RemovalStrings.RESTORE_WALLET_4, alert?.message)
        assertTrue(seedIsThere)
        assertFalse(removal.handOff.value)
        assertFalse(removal.uiState.value.busy)
    }

    @Test
    fun `a channel still opening at the last tap asks for a close, not a resume`() {
        removal.removeWalletTapped(RemovalOrigin.Settings)
        tap(1)
        node.reading = reading(channels = listOf(openChannel().copy(isChannelReady = false)))
        tap(1)

        assertEquals(RemovalStrings.RESTORE_WALLET_4, alert?.message)
        assertFalse(flag.inProgress)
        assertTrue(seedIsThere)
    }

    @Test
    fun `the lockout waits for a channel still opening, without erasing`() {
        node.reading = reading(channels = listOf(openChannel().copy(isChannelReady = false)))
        removal.lockedOut()

        assertEquals(RemovalStrings.CLOSE_RETRY_LATER, alert?.message)
        assertEquals(listOf(RemovalStrings.TRY_AGAIN), alert?.buttons?.map { it.label })
        assertTrue(node.closed.isEmpty())
        assertFalse(removal.uiState.value.busy)
        assertTrue(seedIsThere)
    }

    @Test
    fun `a node that cannot be read at the last tap never erases`() {
        removal.removeWalletTapped(RemovalOrigin.Settings)
        tap(1)
        node.reading = null
        tap(1)

        assertEquals(RemovalStrings.REMOVAL_FAILED, alert?.message)
        assertTrue(seedIsThere)
        assertFalse(removal.handOff.value)
        assertFalse(removal.uiState.value.busy)
    }

    @Test
    fun `funds still settling at the last tap block the erase and resume next launch`() {
        removal.removeWalletTapped(RemovalOrigin.Settings)
        tap(1)
        node.reading = reading(pending = listOf(PendingSweepView.AwaitingThresholdConfirmations(5_000uL, "tx")))
        tap(1)

        assertEquals(RemovalStrings.STILL_CLOSING, alert?.message)
        assertTrue(flag.inProgress)
        assertTrue(seedIsThere)
        assertFalse(removal.uiState.value.busy)
    }

    @Test
    fun `settings before the first sync only says the wallet is syncing`() {
        node.synced = false
        removal.removeWalletTapped(RemovalOrigin.Settings)
        assertEquals(RemovalStrings.SYNCING_WALLET_2, alert?.message)
        assertEquals(1, alert?.buttons?.size)
        assertTrue(seedIsThere)
    }

    @Test
    fun `settings with an open channel closes it cooperatively and keeps the wallet`() {
        node.reading = reading(channels = listOf(openChannel()))
        removal.removeWalletTapped(RemovalOrigin.Settings)
        assertEquals(RemovalStrings.RESTORE_WALLET_4, alert?.message)
        tap(1)
        assertEquals(RemovalStrings.CLOSE_CHANNEL_2, alert?.message)
        tap(1)

        assertEquals(listOf("user-1"), node.closed)
        assertEquals(RemovalStrings.STILL_CLOSING, alert?.message)
        assertTrue("A committed manual removal resumes on the next launch", flag.inProgress)
        assertTrue(seedIsThere)
        assertFalse(removal.handOff.value)
    }

    @Test
    fun `funds still settling after a close block the erase`() {
        node.reading = reading(pending = listOf(PendingSweepView.AwaitingThresholdConfirmations(5_000uL, "tx")))
        removal.removeWalletTapped(RemovalOrigin.Settings)
        assertEquals(RemovalStrings.STILL_CLOSING, alert?.message)
        assertTrue(seedIsThere)
        assertTrue(flag.inProgress)
    }

    @Test
    fun `a node that cannot be read never erases`() {
        node.reading = null
        removal.lockedOut()
        assertEquals(RemovalStrings.REMOVAL_FAILED, alert?.message)
        assertEquals(RemovalStrings.TRY_AGAIN, alert?.buttons?.single()?.label)
        assertTrue(seedIsThere)
    }

    @Test
    fun `a node that does not start never erases`() {
        node.starts = false
        removal.removeWalletTapped(RemovalOrigin.ForgotPin)
        tap(1)
        assertEquals(RemovalStrings.REMOVAL_FAILED, alert?.message)
        assertTrue(seedIsThere)
    }

    @Test
    fun `the lockout closes the channel unasked, then erases once the funds have landed`() {
        node.reading = reading(channels = listOf(openChannel()))
        removal.lockedOut()

        assertEquals(listOf("user-1"), node.closed)
        assertEquals(RemovalStrings.STILL_CLOSING, alert?.message)
        assertEquals(listOf(RemovalStrings.TRY_AGAIN), alert?.buttons?.map { it.label })
        assertTrue(seedIsThere)
        assertFalse("The lockout has its own resume path", flag.inProgress)

        // Blocks mined, funds swept.
        node.reading = reading()
        tap(0)
        assertFalse(seedIsThere)
        assertTrue(removal.handOff.value)
    }

    @Test
    fun `the lockout's Okay, landing after the still-closing alert, leaves that alert up`() {
        node.reading = reading(channels = listOf(openChannel()))
        val gate = CompletableDeferred<Unit>()
        node.startGate = gate
        removal.lockedOut()
        val lockoutAlert = alert!!
        assertEquals(RemovalStrings.PIN_LOCK, lockoutAlert.message)

        // The close lands while the lockout's card is still sliding away from its Okay.
        gate.complete(Unit)
        assertEquals(RemovalStrings.STILL_CLOSING, alert?.message)
        removal.press(lockoutAlert, lockoutAlert.buttons[0])

        assertEquals(RemovalStrings.STILL_CLOSING, alert?.message)
        assertEquals(listOf(RemovalStrings.TRY_AGAIN), alert?.buttons?.map { it.label })
        assertTrue(seedIsThere)
    }

    @Test
    fun `the lockout never force closes`() {
        node.reading = reading(channels = listOf(openChannel()))
        node.peerConnected = false
        node.connects = false
        removal.lockedOut()

        assertEquals(RemovalStrings.CLOSE_RETRY_LATER, alert?.message)
        assertTrue(node.forceClosed.isEmpty())
        assertTrue(seedIsThere)
    }

    @Test
    fun `an unreachable bittr node asks before a force close on a manual removal`() {
        node.reading = reading(channels = listOf(openChannel()))
        node.peerConnected = false
        node.connects = false
        removal.removeWalletTapped(RemovalOrigin.Settings)
        tap(1)
        tap(1)

        assertEquals(RemovalStrings.CLOSE_CHANNEL_7, alert?.message)
        assertFalse(removal.uiState.value.busy)
        assertTrue(node.forceClosed.isEmpty())

        tap(1)
        assertTrue(node.closed.isEmpty())
        assertEquals(listOf("user-1"), node.forceClosed)
        assertEquals(RemovalStrings.FORCE_CLOSE_4, alert?.message)
        assertTrue(flag.inProgress)
        assertTrue(seedIsThere)
    }

    @Test
    fun `a channel found on the stopped node erases nothing, says so and brings the node back`() {
        blockedErases = 1
        removal.removeWalletTapped(RemovalOrigin.Settings)
        tap(1)
        tap(1)

        assertEquals(RemovalStrings.REMOVAL_FAILED, alert?.message)
        assertEquals(listOf(RemovalStrings.OKAY), alert?.buttons?.map { it.label })
        assertFalse(removal.uiState.value.busy)
        assertEquals(1, node.startCalls)
        assertTrue(seedIsThere)
        assertFalse(removal.handOff.value)
    }

    @Test
    fun `payouts are held off during the erase, and again once it ends either way`() {
        blockedErases = 1
        removal.removeWalletTapped(RemovalOrigin.ForgotPin)
        tap(1)

        assertEquals(listOf(true, true), removingDuringErase)
        assertFalse(removal.walletIsBeingRemoved.value)
        assertFalse(seedIsThere)
    }

    @Test
    fun `cancelling the forgot-PIN removal leaves no removal under way`() {
        removal.removeWalletTapped(RemovalOrigin.ForgotPin)
        assertFalse(removal.removalIsUnderWay.value)
        tap(0)
        assertFalse(removal.removalIsUnderWay.value)
        assertTrue(seedIsThere)
    }

    @Test
    fun `a forgot-PIN removal stopped at the channel alert no longer counts once the PIN reset is left`() {
        node.reading = reading(channels = listOf(openChannel()))
        removal.removeWalletTapped(RemovalOrigin.ForgotPin)
        tap(1)
        tap(0)
        assertTrue(removal.removalIsUnderWay.value)

        removal.pinResetLeft()
        assertFalse(removal.removalIsUnderWay.value)
        assertTrue(seedIsThere)
    }

    @Test
    fun `a node that does not come back after a blocked removal is logged`() {
        blockedErases = 1
        onBlocked = { node.starts = false }
        removal.removeWalletTapped(RemovalOrigin.Settings)
        tap(1)
        tap(1)

        assertEquals(RemovalStrings.REMOVAL_FAILED, alert?.message)
        assertTrue(logged.any { "did not come back" in it })
        assertTrue(seedIsThere)
    }

    @Test
    fun `a blocked lockout removal carries on behind the spinner once the wallet has synced`() {
        blockedErases = 1
        onBlocked = { node.reading = reading(channels = listOf(openChannel())) }
        removal.lockedOut()

        assertEquals("started at the lockout, then again after the blocked erase", 2, node.startCalls)
        assertEquals(listOf("user-1"), node.closed)
        assertEquals(RemovalStrings.STILL_CLOSING, alert?.message)
        assertTrue(removal.isLockoutRemoval)
        assertTrue(seedIsThere)
    }

    @Test
    fun `a lockout removal blocked twice in a row stops with try again rather than looping`() {
        blockedErases = 10
        removal.lockedOut()

        assertEquals("started at the lockout, after the first block, and brought back after the second", 3, node.startCalls)
        assertEquals(RemovalStrings.REMOVAL_FAILED, alert?.message)
        assertEquals(RemovalStrings.TRY_AGAIN, alert?.buttons?.last()?.label)
        assertTrue(seedIsThere)
    }

    @Test
    fun `a blocked forgot-PIN removal carries on and erases once the stopped node is clear`() {
        blockedErases = 1
        removal.removeWalletTapped(RemovalOrigin.ForgotPin)
        tap(1)

        assertEquals(2, node.startCalls)
        assertNull(alert)
        assertFalse(seedIsThere)
        assertTrue(removal.handOff.value)
    }

    @Test
    fun `a failed close offers a force close, which also keeps the wallet`() {
        node.reading = reading(channels = listOf(openChannel()))
        node.closeFails = true
        removal.removeWalletTapped(RemovalOrigin.Settings)
        tap(1)
        tap(1)
        assertEquals(RemovalStrings.CLOSE_CHANNEL_7, alert?.message)
        assertTrue(node.forceClosed.isEmpty())

        tap(1)
        assertEquals(listOf("user-1"), node.forceClosed)
        assertEquals(RemovalStrings.FORCE_CLOSE_4, alert?.message)
        assertTrue(seedIsThere)
    }

    @Test
    fun `cancelling after a failed close leaves no removal under way`() {
        node.reading = reading(channels = listOf(openChannel()))
        node.closeFails = true
        removal.removeWalletTapped(RemovalOrigin.Settings)
        tap(1)
        tap(1)
        assertEquals(RemovalStrings.CLOSE_CHANNEL_7, alert?.message)
        assertTrue(removal.removalIsUnderWay.value)

        tap(0)
        assertFalse(removal.removalIsUnderWay.value)
        assertFalse(flag.inProgress)
        assertTrue(seedIsThere)
    }

    @Test
    fun `a failed force close leaves no removal under way once acknowledged`() {
        node.reading = reading(channels = listOf(openChannel()))
        node.closeFails = true
        node.forceCloseFails = true
        removal.removeWalletTapped(RemovalOrigin.Settings)
        tap(1)
        tap(1)
        tap(1)
        assertEquals(RemovalStrings.FORCE_CLOSE_3, alert?.message)

        tap(0)
        assertFalse(removal.removalIsUnderWay.value)
        assertFalse(flag.inProgress)
        assertTrue(seedIsThere)
    }

    @Test
    fun `a close still settling keeps the removal under way`() {
        node.reading = reading(channels = listOf(openChannel()))
        node.closeFails = true
        removal.removeWalletTapped(RemovalOrigin.Settings)
        tap(1)
        tap(1)
        tap(1)
        assertEquals(RemovalStrings.FORCE_CLOSE_4, alert?.message)

        tap(0)
        assertTrue(removal.removalIsUnderWay.value)
        assertTrue(flag.inProgress)
    }

    @Test
    fun `the lock closes a settings removal alert, so it can't be tapped past the PIN pad`() {
        runBlocking { wallet.unlock("1234") }
        removal.removeWalletTapped(RemovalOrigin.Settings)
        assertEquals(RemovalStrings.REMOVE_WALLET, alert?.title)

        wallet.lock()
        assertNull(alert)
        assertTrue(seedIsThere)
    }

    @Test
    fun `a settings removal alert that comes up after the lock waits for the unlock`() {
        runBlocking { wallet.unlock("1234") }
        node.reading = reading(channels = listOf(openChannel()))
        node.closeFails = true
        node.onClose = { wallet.lock() }
        removal.removeWalletTapped(RemovalOrigin.Settings)
        tap(1)
        tap(1)
        assertNull("no force close offered past the PIN pad", alert)

        runBlocking { wallet.unlock("1234") }
        assertEquals(RemovalStrings.CLOSE_CHANNEL_7, alert?.message)
        assertTrue(node.forceClosed.isEmpty())
    }

    @Test
    fun `forgot PIN at the PIN pad drops a settings removal alert held for the unlock`() {
        runBlocking { wallet.unlock("1234") }
        removal.removeWalletTapped(RemovalOrigin.Settings)
        wallet.lock()
        removal.removeWalletTapped(RemovalOrigin.ForgotPin)
        assertEquals(RemovalStrings.REMOVE_WALLET_1, alert?.message)
        tap(0)

        runBlocking { wallet.unlock("1234") }
        assertNull(alert)
    }

    @Test
    fun `forgot PIN with no channel asks once and erases`() {
        removal.removeWalletTapped(RemovalOrigin.ForgotPin)
        assertEquals(RemovalStrings.REMOVE_WALLET_1, alert?.message)
        tap(1)
        assertFalse(seedIsThere)
        assertTrue(removal.handOff.value)
    }

    @Test
    fun `a build with no node erases without a reading`() {
        node.hasNode = false
        node.reading = null
        removal.removeWalletTapped(RemovalOrigin.ForgotPin)
        tap(1)
        assertFalse(seedIsThere)
    }

    @Test
    fun `a failed erase says so and can be retried`() {
        store.failRemoves = true
        removal.lockedOut()
        assertEquals(RemovalStrings.REMOVAL_FAILED, alert?.message)
        assertFalse(removal.handOff.value)

        store.failRemoves = false
        tap(0)
        assertFalse(seedIsThere)
    }

    @Test
    fun `launch resumes an earned lockout without a PIN`() {
        runBlocking { repeat(PinLockout.WIPE_AT) { wallet.unlock("1111") } }
        removal.checkOnLaunch()
        assertFalse(seedIsThere)
    }

    @Test
    fun `launch offers to finish a removal, and cancel forgets it`() {
        flag.inProgress = true
        removal.checkOnLaunch()
        assertEquals(RemovalStrings.REMOVAL_IN_PROGRESS, alert?.message)
        tap(0)
        assertFalse(flag.inProgress)
        assertTrue(seedIsThere)
    }

    private fun relaunchedWithoutPin(): WalletRemovalCoordinator {
        store.values.remove(SeedWalletService.KEY_PIN)
        return coordinator(SeedWalletService(store, derivation = Dispatchers.Unconfined, hasLightningState = { false }))
    }

    @Test
    fun `launch explains a missing PIN`() {
        val relaunched = relaunchedWithoutPin()
        relaunched.checkOnLaunch()
        assertEquals(RemovalStrings.PIN_MISSING_2, relaunched.uiState.value.alert?.message)
        assertTrue(seedIsThere)
    }

    @Test
    fun `a missing PIN is explained again when the app reopens`() {
        val relaunched = relaunchedWithoutPin()
        relaunched.checkOnLaunch()
        relaunched.appOpened()
        val first = relaunched.uiState.value.alert!!
        relaunched.press(first, first.buttons[0])
        assertNull(relaunched.uiState.value.alert)

        relaunched.checkOnLaunch()
        assertNull(relaunched.uiState.value.alert)
        relaunched.appOpened()
        assertEquals(RemovalStrings.PIN_MISSING_2, relaunched.uiState.value.alert?.message)
    }

    @Test
    fun `reopening offers to finish a removal before it explains the missing PIN`() {
        val relaunched = relaunchedWithoutPin()
        relaunched.checkOnLaunch()
        val explained = relaunched.uiState.value.alert!!
        relaunched.press(explained, explained.buttons[0])
        flag.inProgress = true

        relaunched.appOpened()
        assertEquals(RemovalStrings.REMOVAL_IN_PROGRESS, relaunched.uiState.value.alert?.message)
    }

    @Test
    fun `opening the app does not replace a removal alert with the missing PIN`() {
        flag.inProgress = true
        val relaunched = relaunchedWithoutPin()
        relaunched.checkOnLaunch()
        relaunched.appOpened()
        assertEquals(RemovalStrings.REMOVAL_IN_PROGRESS, relaunched.uiState.value.alert?.message)
    }

    @Test
    fun `a locked-out wallet without its PIN is removed, not asked for a new PIN`() {
        runBlocking { repeat(PinLockout.WIPE_AT) { wallet.unlock("1111") } }
        val relaunched = relaunchedWithoutPin()
        val stored = SeedWalletService(store, derivation = Dispatchers.Unconfined, hasLightningState = { false })
        assertEquals(WalletState.Locked, stored.state.value)
        relaunched.checkOnLaunch()
        assertEquals(RemovalStrings.PIN_LOCK, relaunched.uiState.value.alert?.message)
        assertFalse(seedIsThere)
    }

    @Test
    fun `a missing PIN is explained after cancelling the removal, not in place of it`() {
        flag.inProgress = true
        val relaunched = relaunchedWithoutPin()
        relaunched.checkOnLaunch()
        val resume = relaunched.uiState.value.alert!!
        assertEquals(RemovalStrings.REMOVAL_IN_PROGRESS, resume.message)
        relaunched.press(resume, resume.buttons[0])
        assertEquals(RemovalStrings.PIN_MISSING_2, relaunched.uiState.value.alert?.message)
        assertFalse(flag.inProgress)
    }

    @Test
    fun `launch resume finishes once the channel has settled`() {
        flag.inProgress = true
        removal.checkOnLaunch()
        tap(1)
        assertFalse(seedIsThere)
        assertFalse(flag.inProgress)
    }

    private companion object {
        val WORDS = listOf(
            "attack", "urge", "across", "cupboard", "year", "armor",
            "list", "vital", "outer", "leader", "anxiety", "endorse",
        )

        fun openChannel() = ChannelView(
            channelId = "channel-1",
            userChannelId = "user-1",
            counterpartyNodeId = "02".padEnd(66, 'a'),
            fundingTxo = null,
            channelValueSats = 100_000uL,
            outboundCapacityMsat = 50_000_000uL,
            inboundCapacityMsat = 0uL,
            unspendablePunishmentReserveSats = null,
            counterpartyUnspendablePunishmentReserveSats = 0uL,
            isChannelReady = true,
            isUsable = true,
        )

        fun reading(
            channels: List<ChannelView> = emptyList(),
            pending: List<PendingSweepView> = emptyList(),
        ) = WalletNodeReading(
            channels = channels,
            balances = BalanceView(
                totalOnchainBalanceSats = 0uL,
                spendableOnchainBalanceSats = 0uL,
                totalAnchorChannelsReserveSats = 0uL,
                totalLightningBalanceSats = if (channels.isEmpty()) 0uL else 50_000uL,
                lightningBalances = emptyList(),
                pendingBalancesFromChannelClosures = pending,
            ),
            payments = emptyList(),
        )
    }
}
