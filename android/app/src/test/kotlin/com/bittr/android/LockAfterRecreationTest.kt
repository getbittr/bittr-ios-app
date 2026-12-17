package com.bittr.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.bittr.android.core.wallet.WalletState
import com.bittr.android.core.wallet.stub.StubWalletService
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class LockAfterRecreationTest {

    @Test
    fun `an activity rebuilt after a long background still locks the wallet`() {
        assertEquals(WalletState.Locked, stateAfterAway(Duration.ofMinutes(3)))
    }

    @Test
    fun `an activity rebuilt after a short background does not`() {
        assertEquals(WalletState.Ready, stateAfterAway(Duration.ofMinutes(1)))
    }

    @Test
    fun `an activity started while the app is in use does not lock the wallet`() {
        val wallet = readyWallet()
        val first = Robolectric.buildActivity(MainActivity::class.java).create()
        first.get().wallet = wallet
        first.start().stop()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(30))
        first.restart().start()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(3))

        val second = Robolectric.buildActivity(MainActivity::class.java).create()
        second.get().wallet = wallet
        second.start()

        assertEquals(WalletState.Ready, wallet.state.value)
    }

    private fun readyWallet() = StubWalletService().also {
        runBlocking {
            it.storeWallet(it.newMnemonic(), "1234")
            it.unlock("1234")
        }
    }

    private fun stateAfterAway(away: Duration): WalletState {
        val wallet = readyWallet()
        Robolectric.buildActivity(MainActivity::class.java).create().start().stop()
        ShadowSystemClock.advanceBy(away)

        val rebuilt = Robolectric.buildActivity(MainActivity::class.java).create()
        rebuilt.get().wallet = wallet
        rebuilt.start()

        return wallet.state.value
    }
}
