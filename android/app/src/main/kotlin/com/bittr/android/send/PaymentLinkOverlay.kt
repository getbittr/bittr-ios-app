package com.bittr.android.send

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.bittr.android.core.common.TestID
import com.bittr.android.core.designsystem.BittrAlertButton
import com.bittr.android.core.designsystem.BittrInlineAlert
import com.bittr.android.core.designsystem.BittrLoadingCard
import com.bittr.android.push.PushStrings

private const val SEND_BITCOIN = "send bitcoin"
private const val PLEASE_SIGN_IN_TO_SEND = "Please sign in to send this payment."

@Composable
fun PaymentLinkOverlay(links: PaymentLinks, pushLoadingShown: Boolean) {
    val state by links.uiState.collectAsState()
    if (state.syncing && !pushLoadingShown) {
        BittrLoadingCard(message = PushStrings.SYNCING_WALLET_3, testTag = TestID.Loading.syncingWallet)
    }
    if (state.askToSignIn) {
        BittrInlineAlert(
            title = SEND_BITCOIN,
            message = PLEASE_SIGN_IN_TO_SEND,
            buttons = listOf(BittrAlertButton(label = PushStrings.OKAY, dismissesAlert = true) { links.onSignInAlertClosed() }),
        )
    }
}
