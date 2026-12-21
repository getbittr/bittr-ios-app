package com.bittr.android.feature.signup

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.bittr.android.core.common.TestID
import com.bittr.android.core.designsystem.BittrAlertDialog
import com.bittr.android.core.designsystem.pageSlide

/**
 * The whole restore arc, as one destination — the twin of [CreateWalletScreen].
 *
 * One destination for the same reason: see that file for why twelve words must not
 * travel as navigation arguments.
 *
 * The step is named per iOS view controller in [RestoreWalletStep], so the port stays
 * greppable against `shared/docs/screens.md`.
 *
 * @param onFinished the PIN is set and the seed is stored — go to Home. This is
 *   `Restore3.nextButtonTapped` calling `hideSignup`; there is no Ready screen on
 *   this path.
 * @param onCancelled the user backed out of the arc without restoring anything.
 */
@Composable
fun RestoreWalletScreen(
    onFinished: () -> Unit,
    onCancelled: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: RestoreWalletViewModel = hiltViewModel(),
    // RestoreViewController's article card; opens on top of this destination, so the typed
    // words' screen state is kept.
    onOpenArticle: ((String) -> Unit)? = null,
    // Goes up each time the app comes back after two minutes or more away.
    timeAwayExpiries: Int = 0,
) {
    val state by viewModel.uiState.collectAsState()

    LaunchedEffect(timeAwayExpiries) { viewModel.noteTimeAway(timeAwayExpiries) }

    state.alert?.let { alert ->
        BittrAlertDialog(
            title = alert.title,
            message = alert.message,
            confirmLabel = if (alert.retry != null) SignupStrings.TRY_AGAIN else SignupStrings.OKAY,
            onConfirm = viewModel::dismissAlert,
            confirmTestTag = TestID.Alert.buttonAt(0),
            // The alert's own id goes on the card, as iOS's `showAlert(id:)` does —
            // BittrAlertDialog publishes it through exposeTestTags.
            modifier = if (alert.tag != null) Modifier.testTag(alert.tag) else Modifier,
            identity = alert,
        )
    }

    // "Set a PIN" has no Back button, but the system's Back leaves the arc from it.
    BackHandler(enabled = state.step == RestoreWalletStep.PinSet) { viewModel.leave(onCancelled) }

    // iOS slides between these pages (`moveToPage`), leftwards: Restore, Restore2, Restore3 are
    // pages 2, 1, 0. See pageSlide.
    AnimatedContent(
        targetState = state.step,
        transitionSpec = { pageSlide(initialState.page, targetState.page) },
        label = "restoreWalletPages",
    ) { step ->
        when (step) {
            RestoreWalletStep.Phrase -> key(state.restarts) {
                RestoreScreen(
                    onSubmit = viewModel::submitPhrase,
                    onCancel = { viewModel.leave(onCancelled) },
                    busy = state.busy,
                    modifier = modifier,
                    onOpenArticle = onOpenArticle,
                )
            }

            RestoreWalletStep.PinSet -> PinScreen(
                title = SignupStrings.SET_A_PIN,
                confirmLabel = SignupStrings.NEXT,
                titleTestTag = TestID.Signup.Restore.PinSet.topLabel,
                onSubmit = viewModel::submitFirstPin,
                modifier = modifier,
            )

            RestoreWalletStep.PinConfirm -> PinScreen(
                title = SignupStrings.CONFIRM_YOUR_PIN,
                titleTestTag = TestID.Signup.Restore.PinConfirm.topLabel,
                onSubmit = { pin -> viewModel.submitConfirmationPin(pin, onFinished) },
                onBack = viewModel::backToPinSet,
                modifier = modifier,
            )
        }
    }
}
