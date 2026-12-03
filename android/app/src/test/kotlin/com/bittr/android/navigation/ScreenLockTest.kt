package com.bittr.android.navigation

import com.bittr.android.core.wallet.WalletState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [needsPin] — which back stacks a Locked wallet may keep on screen. */
class ScreenLockTest {

    private fun locked(vararg routes: String, before: WalletState? = WalletState.Ready) =
        needsPin(WalletState.Locked, routes.toList(), before)

    @Test
    fun `a locked wallet restored after process death goes to the PIN`() {
        assertTrue(locked(Routes.HOME, before = null))
        assertTrue(locked(Routes.SIGNUP_START, before = null))
        assertTrue(locked(Routes.SIGNUP_BITTR, before = null))
        assertTrue(locked(Routes.SIGNUP_BITTR, Routes.PIN_UNLOCK, before = null))
        assertNull(signupToKeep(listOf(Routes.SIGNUP_BITTR, Routes.PIN_UNLOCK), null))
    }

    @Test
    fun `a locked wallet goes to the PIN from a sheet or an article over Home`() {
        assertTrue(locked(Routes.HOME, Routes.SEND))
        assertTrue(locked(Routes.HOME, Routes.ARTICLE))
        assertNull(signupToKeep(listOf(Routes.HOME, Routes.SEND), WalletState.Ready))
    }

    @Test
    fun `onboarding passes through Locked without being sent to the PIN`() {
        assertFalse(locked(Routes.SIGNUP_START, before = WalletState.Uninitialized))
        assertFalse(locked(Routes.SIGNUP_START, Routes.SIGNUP_RESTORE, before = WalletState.Uninitialized))
    }

    @Test
    fun `a re-lock on a signup page asks for the PIN and keeps the page under it`() {
        for (page in listOf(Routes.SIGNUP_START, Routes.SIGNUP_BITTR)) {
            assertTrue(locked(page))
            assertTrue(locked(page, Routes.ARTICLE))
            assertEquals(page, signupToKeep(listOf(page, Routes.ARTICLE), WalletState.Ready))
            assertFalse(locked(page, Routes.PIN_UNLOCK))
            assertFalse(locked(page, Routes.PIN_UNLOCK, Routes.ARTICLE))
            assertFalse(needsPin(WalletState.PinMissing, listOf(page, Routes.PIN_UNLOCK), WalletState.Ready))
        }
    }

    @Test
    fun `the PIN pad and an article over it stay`() {
        assertFalse(locked(Routes.PIN_UNLOCK))
        assertFalse(locked(Routes.PIN_UNLOCK, Routes.ARTICLE, before = null))
    }

    @Test
    fun `a wallet without its PIN shows only the gate and an article over it`() {
        assertTrue(needsPin(WalletState.PinMissing, listOf(Routes.HOME), null))
        assertTrue(needsPin(WalletState.PinMissing, listOf(Routes.SIGNUP_START, Routes.SIGNUP_RESTORE), null))
        assertFalse(needsPin(WalletState.PinMissing, listOf(Routes.PIN_UNLOCK, Routes.ARTICLE), null))
    }

    @Test
    fun `an unlocked wallet or none is never sent to the PIN`() {
        assertFalse(needsPin(WalletState.Ready, listOf(Routes.HOME, Routes.SEND), WalletState.Ready))
        assertFalse(needsPin(WalletState.Uninitialized, listOf(Routes.HOME), WalletState.Uninitialized))
        assertFalse(needsPin(WalletState.Locked, emptyList(), null))
    }
}
