package com.bittr.android.navigation

import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.bittr.android.MainActivity
import com.bittr.android.core.wallet.WalletState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class KeptSignupBackTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun `Back on the PIN does not reach the signup page under it`() {
        lateinit var controller: NavHostController
        composeRule.runOnUiThread {
            composeRule.activity.setContent {
                controller = rememberNavController()
                NavHost(controller, startDestination = Routes.SIGNUP_BITTR) {
                    composable(Routes.SIGNUP_BITTR) {}
                    composable(Routes.PIN_UNLOCK) { KeptSignupBackHandler(controller) }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.runOnUiThread { controller.showPin(WalletState.Ready) }
        composeRule.waitForIdle()

        composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.waitForIdle()

        assertEquals(listOf(Routes.SIGNUP_BITTR, Routes.PIN_UNLOCK), controller.screenRoutes())
    }
}
