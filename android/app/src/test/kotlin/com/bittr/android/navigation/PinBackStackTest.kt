package com.bittr.android.navigation

import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.DialogNavigator
import androidx.navigation.compose.composable
import androidx.navigation.compose.dialog
import androidx.navigation.createGraph
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.bittr.android.core.wallet.WalletState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class PinBackStackTest {

    private fun controller(start: String) = NavHostController(ApplicationProvider.getApplicationContext()).apply {
        navigatorProvider.addNavigator(ComposeNavigator())
        navigatorProvider.addNavigator(DialogNavigator())
        graph = createGraph(startDestination = start) {
            listOf(Routes.SIGNUP_START, Routes.SIGNUP_BITTR, Routes.PIN_UNLOCK, Routes.HOME).forEach { composable(it) {} }
            dialog(Routes.ARTICLE) {}
        }
    }

    @Test
    fun `the PIN returns to the signup page a re-lock interrupted, without its article`() {
        for (page in listOf(Routes.SIGNUP_START, Routes.SIGNUP_BITTR)) {
            val controller = controller(page)
            controller.navigate(Routes.article("a"))

            controller.showPin(WalletState.Ready)
            assertEquals(listOf(page, Routes.PIN_UNLOCK), controller.screenRoutes())
            assertTrue(controller.holdsSignup())

            controller.leavePin()
            assertEquals(listOf(page), controller.screenRoutes())
        }
    }

    @Test
    fun `a PIN reset over a kept signup page goes Home`() {
        val controller = controller(Routes.SIGNUP_BITTR)
        controller.showPin(WalletState.Ready)

        controller.leavePinForHome()

        assertEquals(listOf(Routes.HOME), controller.screenRoutes())
    }

    @Test
    fun `a signup page restored after process death is not kept`() {
        val controller = controller(Routes.SIGNUP_BITTR)

        controller.showPin(null)

        assertEquals(listOf(Routes.PIN_UNLOCK), controller.screenRoutes())
    }

    @Test
    fun `an article over the PIN is not taken for a signup page`() {
        val controller = controller(Routes.PIN_UNLOCK)
        controller.navigate(Routes.article("a"))
        assertFalse(controller.holdsSignup())
        controller.popBackStack()

        controller.leavePin()

        assertEquals(listOf(Routes.HOME), controller.screenRoutes())
    }
}
