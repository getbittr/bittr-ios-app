package com.bittr.android.core.wallet.ldk.lightning

import com.bittr.android.core.wallet.SyncStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WalletOverviewPublisherResyncTest {

    private val publisher = WalletOverviewPublisher(hasNode = true)

    private fun publishOnchain(sats: ULong) {
        val reading = reading(balances = balances(totalOnchainBalanceSats = sats))
        publisher.publish(reading, WalletBalanceSnapshot.of(reading.channels, reading.balances, reading.payments))
    }

    @Test
    fun `a refresh hides the synced wallet until the next reading replaces it`() {
        publishOnchain(1_000uL)
        publisher.markResyncing()
        assertFalse(publisher.overview.value.hasSynced)

        publishOnchain(2_000uL)
        publisher.endResync()
        assertTrue(publisher.overview.value.hasSynced)
        assertEquals(2_000L, publisher.overview.value.satoshisOnchain)
    }

    @Test
    fun `a refresh that read nothing puts the previous overview back`() {
        publishOnchain(1_000uL)
        publisher.markResyncing()
        publisher.endResync()
        assertTrue(publisher.overview.value.hasSynced)
        assertEquals(1_000L, publisher.overview.value.satoshisOnchain)
    }

    @Test
    fun `after the wallet is removed the overview is empty and unsynced`() {
        publishOnchain(1_000uL)
        publisher.reset()
        assertFalse(publisher.overview.value.hasSynced)
        assertEquals(0L, publisher.overview.value.totalSatoshis)
        assertTrue(publisher.overview.value.transactions.isEmpty())
        assertTrue(publisher.overview.value.hasNode)
    }

    @Test
    fun `a refresh running when the wallet is removed cannot bring the old overview back`() {
        publishOnchain(1_000uL)
        publisher.markResyncing()
        publisher.reset()
        publisher.endResync()
        assertFalse(publisher.overview.value.hasSynced)
        assertEquals(0L, publisher.overview.value.satoshisOnchain)
    }

    @Test
    fun `a refresh before the first sync changes nothing`() {
        publisher.markResyncing()
        publisher.endResync()
        assertFalse(publisher.overview.value.hasSynced)
    }

    @Test
    fun `a failed node sync survives a reading and a refresh that read nothing`() {
        publisher.beginNodeSync()(false)
        publishOnchain(1_000uL)
        assertTrue(publisher.overview.value.nodeSyncFailed)

        publisher.markResyncing()
        publisher.beginNodeSync()(true)
        publisher.endResync()
        assertFalse(publisher.overview.value.nodeSyncFailed)

        publisher.markResyncing()
        publisher.beginNodeSync()(false)
        publisher.endResync()
        assertTrue(publisher.overview.value.nodeSyncFailed)

        publisher.reset()
        assertFalse(publisher.overview.value.nodeSyncFailed)
    }

    @Test
    fun `the wallet sync step follows the sync it runs`() {
        publisher.trackWalletSync { assertEquals(SyncStep.Running, publisher.overview.value.walletSync) }
        assertEquals(SyncStep.Done, publisher.overview.value.walletSync)

        assertTrue(runCatching { publisher.trackWalletSync { error("offline") } }.isFailure)
        assertEquals(SyncStep.Failed, publisher.overview.value.walletSync)
    }

    @Test
    fun `a sync that outlives its node or wallet changes nothing`() {
        val late = publisher.beginNodeSync()
        publisher.trackWalletSync {
            publisher.reset()
        }
        late(false)
        assertEquals(SyncStep.Waiting, publisher.overview.value.walletSync)
        assertFalse(publisher.overview.value.nodeSyncFailed)

        val stopped = publisher.beginNodeSync()
        publisher.nodeStart(SyncStep.Waiting)
        stopped(false)
        assertFalse(publisher.overview.value.nodeSyncFailed)
    }

    @Test
    fun `a node syncs once, unless it failed or the node is a new one`() {
        assertTrue(publisher.needsWalletSync)
        publisher.trackWalletSync { publisher.beginNodeSync()(true) }
        assertFalse(publisher.needsWalletSync)

        publisher.nodeStart(SyncStep.Running)
        publisher.nodeStart(SyncStep.Done)
        assertFalse("the same node, asked to start again", publisher.needsWalletSync)

        publisher.beginNodeSync()(false)
        assertTrue(publisher.needsWalletSync)
        publisher.beginNodeSync()(true)

        publisher.nodeStart(SyncStep.Waiting)
        assertTrue(publisher.needsWalletSync)
    }

    @Test
    fun `a refresh that read nothing keeps its own wallet sync result`() {
        publishOnchain(1_000uL)
        publisher.markResyncing()
        assertEquals(SyncStep.Running, publisher.overview.value.walletSync)
        runCatching { publisher.trackWalletSync { error("offline") } }
        publisher.endResync()
        assertEquals(SyncStep.Failed, publisher.overview.value.walletSync)
    }
}
