package com.bittr.android.core.wallet.ldk.lightning

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncReportingNodePortTest {

    private val outcomes = mutableListOf<Boolean>()

    private fun port(sync: () -> Unit): LightningNodePort {
        val node = object : LightningNodePort by ReadingOnlyPort(null) {
            override fun syncWallets() = sync()
        }
        return SyncReportingNodePort(node) { { outcomes += it } }
    }

    @Test
    fun `a sync reports its outcome, and a failure still reaches the caller`() {
        port { }.syncWallets()
        assertTrue(runCatching { port { error("offline") }.syncWallets() }.isFailure)
        assertEquals(listOf(true, false), outcomes)
    }

    @Test
    fun `a sync without a node reports nothing`() {
        assertTrue(runCatching { port { throw NodeUnavailableException() }.syncWallets() }.isFailure)
        assertEquals(emptyList<Boolean>(), outcomes)
    }
}
