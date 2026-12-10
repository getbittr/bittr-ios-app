package com.bittr.android.navigation

import com.bittr.android.AppForeground
import com.bittr.android.core.wallet.WalletState
import com.bittr.android.core.wallet.stub.StubWalletService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WalletGateViewModelTest {

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `onboarding's pass through Locked is told apart from a re-lock`() = runTest {
        val wallet = StubWalletService()
        val gate = WalletGateViewModel(wallet, AppForeground())

        wallet.storeWallet(wallet.newMnemonic(), "1234")
        assertEquals(WalletState.Locked, wallet.state.value)
        assertEquals(WalletState.Uninitialized, gate.stateBeforeLock)

        wallet.unlock("1234")
        wallet.lock()
        assertEquals(WalletState.Locked, wallet.state.value)
        assertEquals(WalletState.Ready, gate.stateBeforeLock)

        wallet.removeWallet()
        assertEquals(WalletState.Uninitialized, gate.stateBeforeLock)
    }

    @Test
    fun `a wallet found locked has no state before it`() = runTest {
        val wallet = StubWalletService().apply { storeWallet(newMnemonic(), "1234") }

        assertNull(WalletGateViewModel(wallet, AppForeground()).stateBeforeLock)
    }
}
