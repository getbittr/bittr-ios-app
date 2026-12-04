package com.bittr.android.swap

import com.bittr.android.AppForeground
import com.bittr.android.core.push.PushEnvelope
import com.bittr.android.core.swaps.FileSwapStore
import com.bittr.android.core.swaps.Swap
import com.bittr.android.core.swaps.SwapCopy
import com.bittr.android.core.swaps.SwapDirection
import com.bittr.android.push.PushStrings
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SwapPushHooksTest {

    private val store = FileSwapStore(Files.createTempDirectory("swaps").toFile()).apply {
        save(Swap(dateId = "a", direction = SwapDirection.LightningToOnchain, satoshisAmount = 50_000, boltzId = "rev-shown"))
        save(Swap(dateId = "b", direction = SwapDirection.LightningToOnchain, satoshisAmount = 50_000, boltzId = "rev-other"))
        save(Swap(dateId = "c", direction = SwapDirection.OnchainToLightning, satoshisAmount = 75_000, boltzId = "sub-other"))
    }
    private val launches = SwapLaunchRequests().apply { swapScreenOpened("first") { "rev-shown" } }
    private val hook = SwapPushHooksModule.provideSwapPushHook(store, launches, AppForeground())

    private fun update(boltzId: String, status: String) =
        runBlocking { hook.anotherSwapUpdate(PushEnvelope.Swap(Swap.hashedId(boltzId), status)) }

    @Test
    fun `no alert about the swap on screen`() {
        assertNull(update("rev-shown", "transaction.confirmed"))
    }

    @Test
    fun `another swap that needs a claim asks to be opened from its transaction`() {
        assertEquals(
            "Your swap of <b>50 000 sats</b> has a new status: <b>${SwapCopy.STATUS_CLAIMING}</b>. ${PushStrings.EARLIER_SWAP_ACTION}",
            update("rev-other", "transaction.confirmed"),
        )
    }

    @Test
    fun `another swap that needs a refund asks the same, and one that needs nothing only tells`() {
        assertEquals(true, update("sub-other", "invoice.failedToPay")?.endsWith(PushStrings.EARLIER_SWAP_ACTION))
        assertEquals(
            "Your swap of <b>50 000 sats</b> has a new status: <b>${SwapCopy.STATUS_COMPLETE}</b>.",
            update("rev-other", "invoice.settled"),
        )
    }

    @Test
    fun `a swap screen over another leaves the one below counted when it closes`() {
        launches.swapScreenOpened("second") { "rev-other" }
        assertNull(update("rev-shown", "transaction.confirmed"))
        assertNull(update("rev-other", "transaction.confirmed"))

        launches.swapScreenClosed("second")
        assertTrue(launches.swapScreenOpen.value)
        assertNull(update("rev-shown", "transaction.confirmed"))

        launches.swapScreenClosed("first")
        assertFalse(launches.swapScreenOpen.value)
    }
}
