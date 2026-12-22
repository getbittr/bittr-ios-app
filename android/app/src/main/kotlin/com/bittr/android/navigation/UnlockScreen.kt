package com.bittr.android.navigation

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.bittr.android.core.common.TestID
import com.bittr.android.core.designsystem.BittrAlert
import com.bittr.android.core.designsystem.BittrAlertButton
import com.bittr.android.core.designsystem.pageSlide
import com.bittr.android.core.designsystem.stackSlideIn
import com.bittr.android.core.designsystem.stackSlideOut
import com.bittr.android.feature.signup.PinScreen
import com.bittr.android.feature.signup.RestoreScreen
import com.bittr.android.feature.signup.SignupStrings

/**
 * The PIN gate on an existing wallet — iOS `PinViewController` in its unlock role,
 * plus the forgot-PIN reset arc that hangs off it.
 *
 * Four Maestro flows run through this one composable: `helpers/unlock.yaml`,
 * `features/wrong_pin.yaml`, `features/pin_warning.yaml` and
 * `features/forgot_pin.yaml`. They are one composable rather than four destinations
 * because on iOS they are one screen and one piece of `CoreViewController` state
 * (`resettingPin`), and because the reset must not survive a back-stack entry: a
 * half-finished PIN reset that the user can press Back into is a screen asking for a
 * recovery phrase with nothing behind it.
 *
 * **The wipe is not drawn here.** The lockout and the phrase screen's "Remove wallet from
 * device" hand over to `WalletRemovalCoordinator`, whose alerts and cover
 * `WalletRemovalHost` draws over the whole app — the erase swaps the graph to signup, so
 * this screen is gone before a removal finishes (`wrong_pin_with_channel.yaml`,
 * `forgot_pin_remove_wallet.yaml`).
 *
 * @param onUnlocked the PIN was right.
 */
@Composable
fun UnlockScreen(
    onUnlocked: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenArticle: ((String) -> Unit)? = null,
    onPinReset: () -> Unit = onUnlocked,
    viewModel: UnlockViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsState()

    // CoreViewController.checkWalletRemoval — a wipe already earned is finished here
    // even if nobody types anything.
    LaunchedEffect(Unit) { viewModel.checkLockout() }

    state.alert?.let { alert ->
        BittrAlert(
            title = alert.title,
            message = alert.message,
            buttons = listOfNotNull(
                alert.dismissLabel?.let { label ->
                    if (alert is UnlockAlert.WalletUnreadable) {
                        BittrAlertButton(label, onClick = viewModel::restoreUnreadableWallet)
                    } else {
                        BittrAlertButton(label, dismissesAlert = true, onClick = viewModel::dismissAlert)
                    }
                },
                when (alert) {
                    is UnlockAlert.Warning, UnlockAlert.ConfirmReset, UnlockAlert.PinMissing ->
                        BittrAlertButton(alert.confirmLabel, onClick = viewModel::startPinReset)
                    is UnlockAlert.WalletUnreadable ->
                        BittrAlertButton(alert.confirmLabel) { viewModel.retry(onUnlocked) }
                    is UnlockAlert.IncorrectPin, is UnlockAlert.Message ->
                        BittrAlertButton(alert.confirmLabel, dismissesAlert = true, onClick = viewModel::dismissAlert)
                },
            ),
            identity = alert,
        )
    }

    // `startPinReset` → `showSignup` and Cancel → `showPin`: the PIN and the restore page move as
    // iOS's stacked containers do, vertically — the PIN rising away with Restore coming up from
    // below, and back down again. Within the reset, the signup strip's sideways page slide.
    AnimatedContent(
        targetState = state.step,
        transitionSpec = {
            val from = initialState
            val to = targetState
            if (from == UnlockStep.Pin || to == UnlockStep.Pin) {
                val fromLevel = if (from == UnlockStep.Pin) 0 else 1
                val toLevel = if (to == UnlockStep.Pin) 0 else 1
                stackSlideIn(fromLevel, toLevel) togetherWith stackSlideOut(fromLevel, toLevel)
            } else {
                pageSlide(from.ordinal, to.ordinal)
            }
        },
        label = "unlockSteps",
        modifier = modifier,
    ) { step ->
        UnlockStepContent(step, state, viewModel, onUnlocked, onPinReset, onOpenArticle)
    }
}

@Composable
private fun UnlockStepContent(
    step: UnlockStep,
    state: UnlockUiState,
    viewModel: UnlockViewModel,
    onUnlocked: () -> Unit,
    onPinReset: () -> Unit,
    onOpenArticle: ((String) -> Unit)?,
) {
    when (step) {
        UnlockStep.Pin -> PinScreen(
            title = UnlockStrings.ENTER_YOUR_PIN,
            titleTestTag = TestID.Unlock.topLabel,
            onSubmit = { pin -> viewModel.submitPin(pin, onUnlocked) },
            // iOS's `restoreWalletButton` in the `.core` embedding. Same button, same
            // `pin.restoreButton` id as Back on the signup steps — see PinScreen.
            onBack = viewModel::forgotPin,
            backLabel = UnlockStrings.FORGOT_PIN,
            // `clearPinField()` on every confirm that is refused — and only then, so a PIN
            // that unlocks stays on the pad as it slides away, and one that could not be
            // read stays for the retry. This is the one embedding where the screen stays put after a
            // rejection, so it is the one that has to empty the cells.
            clearKey = state.rejections,
        )

        UnlockStep.ResetPhrase -> key(state.restarts) {
            RestoreScreen(
                onSubmit = viewModel::submitResetPhrase,
                onCancel = if (viewModel.pinIsMissing) null else viewModel::cancelPinReset,
                busy = state.busy,
                submitLabel = UnlockStrings.RESET_PIN,
                onRemoveWallet = viewModel::removeWalletTapped,
                // "How to recover my wallet?", as on iOS — the one route to recovery help from the
                // screen a user who forgot their PIN is stuck on (review, `forgot_pin/03`).
                onOpenArticle = onOpenArticle,
            )
        }

        // Restore2 / Restore3, and they carry the `signup.restore.pin*` ids because on
        // iOS they are literally those view controllers — `startPinReset` opens the
        // signup container at the restore page. The flows select by those ids on both
        // the restore arc and this one.
        UnlockStep.ResetPinSet -> PinScreen(
            title = SignupStrings.SET_A_PIN,
            confirmLabel = SignupStrings.NEXT,
            titleTestTag = TestID.Signup.Restore.PinSet.topLabel,
            onSubmit = viewModel::submitFirstPin,
        )

        UnlockStep.ResetPinConfirm -> PinScreen(
            title = SignupStrings.CONFIRM_YOUR_PIN,
            titleTestTag = TestID.Signup.Restore.PinConfirm.topLabel,
            onSubmit = { pin -> viewModel.submitConfirmationPin(pin, onPinReset) },
            onBack = viewModel::backToPinSet,
        )
    }
}
