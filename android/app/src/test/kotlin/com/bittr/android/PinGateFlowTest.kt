package com.bittr.android

import kotlinx.coroutines.Dispatchers
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.bittr.android.core.common.TestID
import com.bittr.android.core.designsystem.BittrTheme
import com.bittr.android.core.wallet.Mnemonic
import com.bittr.android.core.wallet.PinLockout
import com.bittr.android.core.wallet.SecureStore
import com.bittr.android.core.wallet.WalletService
import com.bittr.android.core.wallet.WalletState
import com.bittr.android.core.wallet.WalletStorageException
import com.bittr.android.core.wallet.seed.SeedWalletService
import com.bittr.android.feature.signup.SignupStrings
import com.bittr.android.navigation.UnlockAlert
import com.bittr.android.navigation.UnlockScreen
import com.bittr.android.navigation.UnlockStep
import com.bittr.android.navigation.UnlockStrings
import com.bittr.android.navigation.UnlockViewModel
import com.bittr.android.core.wallet.ldk.lightning.ChannelView
import com.bittr.android.core.wallet.ldk.lightning.WalletNodeReading
import com.bittr.android.removal.RemovalFlagStore
import com.bittr.android.removal.RemovalNode
import com.bittr.android.removal.RemovalStrings
import com.bittr.android.removal.WalletLaunchCheck
import com.bittr.android.removal.WalletRemovalCoordinator
import com.bittr.android.removal.WalletRemovalHost
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** In-memory [SecureStore] — the Keystore's behaviour minus the encryption. */
private class GateStore : SecureStore {
    private val values = mutableMapOf<String, ByteArray>()
    var failWrites = false
    var failReads = false
    var failReadsFor = emptySet<String>()
    override fun read(key: String): ByteArray? {
        if (failReads || key in failReadsFor) throw WalletStorageException("Injected failure for $key")
        return values[key]
    }
    override fun write(key: String, value: ByteArray) {
        if (failWrites) throw WalletStorageException("Injected failure for $key")
        values[key] = value
    }
    override fun contains(key: String): Boolean = key in values
    override fun remove(key: String) { values.remove(key) }
}

/**
 * Walks the four PIN-gate Maestro flows on the JVM, selecting on the ids Maestro uses.
 *
 * `helpers/unlock.yaml`, `features/wrong_pin.yaml`, `features/pin_warning.yaml` and
 * `features/forgot_pin.yaml` — one test each, with the flow's `tapOn` / `assertVisible`
 * steps in the flow's order. This is what closes BIT-97's "all four reachable on
 * Android" without an emulator: the Android Maestro runner is not stood up yet, so the
 * alternative is claiming reachability from reading the source.
 *
 * Sibling of `RestoreArcTestIdsTest`, and it has the same blind spot: Robolectric reads
 * the Compose semantics tree directly, so these pass whether or not
 * `testTagsAsResourceId` bridges the tags onto the accessibility tree Maestro actually
 * queries. `TestTagsAsResourceIdGuardTest` guards that line; only the emulator proves
 * the two together.
 *
 * **The channel-close branches are not here**, because they are not built:
 * `wrong_pin_with_channel.yaml` and `remove_wallet.yaml` need a node to close channels
 * against and belong to BIT-6's wave. The no-channel branches below are the whole of
 * BIT-97.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class PinGateFlowTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    /**
     * The fixed phrase `restore_wallet.yaml` and `pin_warning.yaml` bake in, so the
     * wallet under test is the one those flows produce.
     */
    private val flowWords = listOf(
        "attack", "urge", "across", "cupboard", "year", "armor",
        "list", "vital", "outer", "leader", "anxiety", "endorse",
    )

    private val store = GateStore()
    private val wallet = SeedWalletService(store, derivation = Dispatchers.Unconfined)

    /** The wallet the flows start from: restored, PIN 1234, no failed attempts. */
    private fun aWalletWithPin1234() = runBlocking {
        wallet.storeWallet(Mnemonic(flowWords), CORRECT_PIN)
    }

    /**
     * The unlock screen, composed over the real activity.
     *
     * It goes through [MainActivity] rather than `createComposeRule()` so the test
     * passes on the release unit-test variant too — the bare `ComponentActivity`
     * that `createComposeRule()` launches reaches the manifest only through
     * `debugImplementation(ui-test-manifest)`, and Robolectric reads the main
     * variant's manifest. That is BIT-106; `ComposeRuleVariantGuardTest` is what
     * keeps it from coming back. The activity has already set its content by the
     * time the rule hands it over, so this replaces that content rather than adding
     * to it — the same shape [SettingsFlowTest] uses.
     */
    private fun gate(
        onUnlocked: () -> Unit = {},
        onWalletWiped: () -> Unit = {},
        over: WalletService = wallet,
        foreground: AppForeground = AppForeground(),
    ): UnlockViewModel {
        // No node in this build: the channel branches are WalletRemovalCoordinatorTest's.
        val removal = WalletRemovalCoordinator(
            scope = CoroutineScope(Dispatchers.Main.immediate),
            wallet = over,
            node = NoNode,
            flag = object : RemovalFlagStore { override var inProgress = false },
            io = Dispatchers.Unconfined,
        )
        val viewModel = UnlockViewModel(over, removal, foreground)
        composeRule.runOnUiThread {
            composeRule.activity.setContent {
                BittrTheme {
                    WalletRemovalHost(coordinator = removal, onWalletRemoved = onWalletWiped) {
                        UnlockScreen(onUnlocked = onUnlocked, viewModel = viewModel)
                    }
                }
            }
        }
        return viewModel
    }

    private object NoNode : RemovalNode {
        override val hasNode = false
        override fun isSynced() = true
        override suspend fun startAndSync() = true
        override fun read(): WalletNodeReading? = null
        override fun isPeerConnected() = false
        override suspend fun connectPeer() = false
        override fun closeChannel(channel: ChannelView) = error("no channels without a node")
        override fun forceCloseChannel(channel: ChannelView) = error("no channels without a node")
        override fun didCloseChannel() = Unit
    }

    // -----------------------------------------------------------------------
    // helpers/unlock.yaml
    // -----------------------------------------------------------------------

    @Test
    fun `the unlock helper opens the wallet`() {
        aWalletWithPin1234()
        var unlocked = false
        gate(onUnlocked = { unlocked = true })

        // - assertVisible: id: "unlock.topLabel"
        composeRule.onNodeWithTag(TestID.Unlock.topLabel).assertIsDisplayed()
        // - tapOn: pin.button1 .. pin.button4, then pin.confirmButton
        enterPin(CORRECT_PIN)

        composeRule.waitUntil(TIMEOUT_MS) { unlocked }
        assertEquals(WalletState.Ready, wallet.state.value)
    }

    /**
     * `PinViewController` lowers the PIN view and calls `startWallet()` in the same
     * breath; Home shows cached figures under the sync spinner until the node is up.
     * Awaiting the start before `onUnlocked` held the pad for the seconds a node start
     * takes (Ruben, 2026-09-17). The start still has to be asked for — a pad that
     * opened Home and never started the node would pass a weaker version of this.
     */
    @Test
    fun `a correct PIN opens Home before the node is up`() {
        aWalletWithPin1234()
        val nodeUp = CompletableDeferred<Unit>()
        val slow = SlowStartWallet(wallet, nodeUp)
        var unlocked = false
        gate(onUnlocked = { unlocked = true }, over = slow)

        enterPin(CORRECT_PIN)

        composeRule.waitUntil(TIMEOUT_MS) { unlocked }
        composeRule.waitUntil(TIMEOUT_MS) { slow.startRequested }
        assertFalse("Home opened before the node start finished", nodeUp.isCompleted)
        nodeUp.complete(Unit)
    }

    /**
     * The accepted PIN stays on the pad while it slides away, so Confirm is still there to tap. A
     * second tap must not unlock again behind the slide: that pushed a second Home and started the
     * node twice. Here the pad stays put after unlocking, as it does for the length of the slide.
     */
    @Test
    fun `a second Confirm on an accepted PIN does not unlock again`() {
        aWalletWithPin1234()
        var unlocks = 0
        gate(onUnlocked = { unlocks += 1 })

        enterPin(CORRECT_PIN)
        composeRule.waitUntil(TIMEOUT_MS) { unlocks == 1 }
        composeRule.onNodeWithTag(TestID.Pin.confirmButton).performClick()
        composeRule.waitForIdle()

        assertEquals(1, unlocks)
    }

    // -----------------------------------------------------------------------
    // features/pin_warning.yaml
    // -----------------------------------------------------------------------

    /**
     * The distinguishing assertion of the whole flow is `alert.button.1`: the plain
     * incorrect-PIN alert has one button, the warning has two, so a second button
     * existing *is* how the flow knows which alert it got. Getting the two indices the
     * wrong way round would make `wrong_pin_until_lockout.yaml` — which taps
     * `alert.button.0` on every attempt including the third — walk into the reset arc
     * instead of retrying, so the order is asserted rather than assumed.
     */
    @Test
    fun `three wrong PINs raise the warning, and its second button resets the PIN`() {
        aWalletWithPin1234()
        var unlocked = false
        gate(onUnlocked = { unlocked = true })

        // Wrong attempts 1..2: the one-button incorrect-PIN alert.
        repeat(2) {
            enterPin(WRONG_PIN)
            awaitTag(TestID.Alert.buttonAt(0))
            composeRule.onNodeWithTag(TestID.Alert.buttonAt(1)).assertDoesNotExist()
            composeRule.onNodeWithTag(TestID.Alert.buttonAt(0)).performClick()
        }

        // Wrong attempt 3: the warning. Two buttons, and the second says Forgot PIN.
        enterPin(WRONG_PIN)
        awaitTag(TestID.Alert.buttonAt(1))
        composeRule.onNodeWithTag(TestID.Alert.buttonAt(0)).assertIsDisplayed()
        // - assertVisible: "Forgot PIN" — on the alert button and on the pad's own
        // button underneath it, hence onAllNodesWithText.
        assertTrue(
            "The warning's second button must read \"Forgot PIN\"",
            composeRule.onAllNodesWithText(FORGOT_PIN).fetchSemanticsNodes().isNotEmpty(),
        )

        // - tapOn: alert.button.1 — straight into the phrase fields, with no second
        // confirmation. That asymmetry with forgot_pin.yaml is the flow's point.
        composeRule.onNodeWithTag(TestID.Alert.buttonAt(1)).performClick()
        awaitTag(TestID.Signup.Restore.topLabel)

        resetPinWithThePhrase()

        composeRule.waitUntil(TIMEOUT_MS) { unlocked }
        // Non-destructive: same wallet, new PIN, and the failures are cleared.
        assertEquals(WalletState.Ready, wallet.state.value)
        assertTrue(runBlocking { wallet.holdsSeed(Mnemonic(flowWords)) })
        assertEquals(0, runBlocking { wallet.failedUnlockAttempts() })
    }

    // -----------------------------------------------------------------------
    // features/forgot_pin.yaml
    // -----------------------------------------------------------------------

    @Test
    fun `forgot PIN confirms first, then resets against the phrase`() {
        aWalletWithPin1234()
        var unlocked = false
        val slow = SlowStartWallet(wallet)
        gate(onUnlocked = { unlocked = true }, over = slow)

        composeRule.onNodeWithTag(TestID.Unlock.topLabel).assertIsDisplayed()
        // - tapOn: id: "pin.restoreButton"
        composeRule.onNodeWithTag(TestID.Pin.restoreButton).performClick()

        // - assertVisible / tapOn: id: "alert.button.1" — [Cancel, Reset].
        awaitTag(TestID.Alert.buttonAt(1))
        composeRule.onNodeWithTag(TestID.Alert.buttonAt(0)).assertIsDisplayed()
        composeRule.onNodeWithTag(TestID.Alert.buttonAt(1)).performClick()

        awaitTag(TestID.Signup.Restore.topLabel)
        resetPinWithThePhrase()

        composeRule.waitUntil(TIMEOUT_MS) { unlocked }
        composeRule.waitUntil(TIMEOUT_MS) { slow.startRequested }
        assertEquals(WalletState.Ready, wallet.state.value)
        assertTrue(
            "The reset must keep the same wallet",
            runBlocking { wallet.holdsSeed(Mnemonic(flowWords)) },
        )
    }

    @Test
    fun `a new PIN that cannot be saved stays on the confirm page for another try`() {
        aWalletWithPin1234()
        var unlocked = false
        val viewModel = gate(onUnlocked = { unlocked = true })
        composeRule.runOnUiThread { viewModel.startPinReset() }
        awaitTag(TestID.Signup.Restore.topLabel)
        store.failWrites = true
        resetPinWithThePhrase()

        awaitTag(TestID.Alert.buttonAt(0))
        composeRule.onNodeWithText(SignupStrings.PIN_SAVE_FAIL).assertIsDisplayed()
        composeRule.onNodeWithTag(TestID.Alert.buttonAt(0)).performClick()
        assertFalse(unlocked)

        store.failWrites = false
        composeRule.onNodeWithTag(TestID.Signup.Restore.PinConfirm.topLabel).assertIsDisplayed()
        composeRule.onNodeWithTag(TestID.Pin.confirmButton).performClick()
        composeRule.waitUntil(TIMEOUT_MS) { unlocked }
    }

    @Test
    fun `a wallet without its PIN opens on the phrase, without Cancel, and gets a new PIN`() {
        aWalletWithPin1234()
        store.remove(SeedWalletService.KEY_PIN)
        val relaunched = SeedWalletService(store, derivation = Dispatchers.Unconfined)
        var unlocked = false
        gate(onUnlocked = { unlocked = true }, over = relaunched)

        awaitTag(TestID.Alert.buttonAt(0))
        composeRule.onNodeWithTag(TestID.Alert.buttonAt(0)).performClick()
        awaitTag(TestID.Signup.Restore.topLabel)
        assertTrue(composeRule.onAllNodesWithText("Cancel").fetchSemanticsNodes().isEmpty())
        resetPinWithThePhrase()

        composeRule.waitUntil(TIMEOUT_MS) { unlocked }
        assertEquals(WalletState.Ready, relaunched.state.value)
        assertTrue(runBlocking { relaunched.holdsSeed(Mnemonic(flowWords)) })
    }

    @Test
    fun `a phrase checked against a seed that cannot be read explains it instead of crashing`() {
        aWalletWithPin1234()
        store.remove(SeedWalletService.KEY_PIN)
        store.failReadsFor = setOf(SeedWalletService.KEY_SEED)
        val relaunched = SeedWalletService(store, derivation = Dispatchers.Unconfined)
        assertEquals(WalletState.PinMissing, relaunched.state.value)
        gate(over = relaunched)

        awaitTag(TestID.Alert.buttonAt(0))
        composeRule.onNodeWithTag(TestID.Alert.buttonAt(0)).performClick()
        awaitTag(TestID.Signup.Restore.topLabel)
        typePhrase(flowWords)
        composeRule.onNodeWithTag(TestID.Signup.Restore.nextButton).performScrollTo().performClick()

        composeRule.waitUntil(TIMEOUT_MS) {
            composeRule.onAllNodesWithText(UnlockStrings.WALLET_UNREADABLE_2).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(composeRule.onAllNodesWithTag(TestID.Signup.Restore.PinSet.topLabel).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `a PIN that cannot be read is tried again, and not counted`() {
        aWalletWithPin1234()
        var unlocked = false
        gate(onUnlocked = { unlocked = true })

        store.failReads = true
        enterPin(CORRECT_PIN)
        awaitTag(TestID.Alert.buttonAt(0))
        composeRule.onNodeWithText(UnlockStrings.WALLET_UNREADABLE_2).assertIsDisplayed()
        composeRule.onNodeWithTag(TestID.Pin.pinTextField).assertContentDescriptionEquals("4 digits entered")
        assertNoCloseButton()

        composeRule.onNodeWithTag(TestID.Alert.buttonAt(0)).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(UnlockStrings.WALLET_UNREADABLE_2).assertIsDisplayed()
        assertFalse(unlocked)

        store.failReads = false
        assertEquals(0, runBlocking { wallet.failedUnlockAttempts() })
        composeRule.onNodeWithTag(TestID.Alert.buttonAt(0)).performClick()
        composeRule.waitUntil(TIMEOUT_MS) { unlocked }
    }

    @Test
    fun `a phrase proven in Forgot PIN expires after two minutes away`() {
        aWalletWithPin1234()
        val foreground = AppForeground()
        var unlocked = false
        val viewModel = gate(onUnlocked = { unlocked = true }, foreground = foreground)
        composeRule.runOnUiThread { viewModel.startPinReset() }
        awaitTag(TestID.Signup.Restore.topLabel)
        typePhrase(flowWords)
        composeRule.onNodeWithTag(TestID.Signup.Restore.nextButton).performScrollTo().performClick()
        awaitTag(TestID.Signup.Restore.PinSet.topLabel)
        enterPin(CORRECT_PIN)
        awaitTag(TestID.Signup.Restore.PinConfirm.topLabel)

        composeRule.runOnUiThread { foreground.expireTimeAway() }

        awaitTag(TestID.Signup.Restore.topLabel)
        composeRule.onNodeWithTag(TestID.Signup.Restore.PinConfirm.topLabel).assertDoesNotExist()
        assertEquals("", typedText(fieldTags.first()))

        // A Next, Back or Confirm that lands as the page leaves goes back to the phrase, not to Set a PIN.
        composeRule.runOnUiThread { viewModel.submitFirstPin(CORRECT_PIN) }
        assertEquals(UnlockStep.ResetPhrase, viewModel.uiState.value.step)
        composeRule.runOnUiThread { viewModel.backToPinSet() }
        assertEquals(UnlockStep.ResetPhrase, viewModel.uiState.value.step)
        composeRule.runOnUiThread { viewModel.submitConfirmationPin(CORRECT_PIN) { unlocked = true } }
        composeRule.waitForIdle()
        assertEquals(UnlockStep.ResetPhrase, viewModel.uiState.value.step)
        assertFalse(unlocked)
        resetPinWithThePhrase()
        composeRule.waitUntil(TIMEOUT_MS) { unlocked }
    }

    @Test
    fun `a phrase still being checked when two minutes away end is dropped once the check ends`() {
        aWalletWithPin1234()
        val foreground = AppForeground()
        val checked = CompletableDeferred<Unit>()
        val held = object : WalletService by wallet {
            override suspend fun holdsSeed(mnemonic: Mnemonic): Boolean {
                checked.await()
                return wallet.holdsSeed(mnemonic)
            }
        }
        val viewModel = gate(over = held, foreground = foreground)
        composeRule.runOnUiThread { viewModel.startPinReset() }
        awaitTag(TestID.Signup.Restore.topLabel)
        typePhrase(flowWords)
        composeRule.onNodeWithTag(TestID.Signup.Restore.nextButton).performScrollTo().performClick()
        composeRule.waitUntil(TIMEOUT_MS) { viewModel.uiState.value.busy }
        val restarts = viewModel.uiState.value.restarts

        composeRule.runOnUiThread { foreground.expireTimeAway() }
        checked.complete(Unit)
        composeRule.waitForIdle()

        assertEquals(UnlockStep.ResetPhrase, viewModel.uiState.value.step)
        assertEquals(restarts + 1, viewModel.uiState.value.restarts)
        composeRule.onNodeWithTag(TestID.Signup.Restore.PinSet.topLabel).assertDoesNotExist()
    }

    @Test
    fun `typed words on the Forgot PIN phrase page are cleared after two minutes away`() {
        aWalletWithPin1234()
        val foreground = AppForeground()
        val viewModel = gate(foreground = foreground)
        composeRule.runOnUiThread { viewModel.startPinReset() }
        awaitTag(TestID.Signup.Restore.topLabel)
        typePhrase(flowWords)

        composeRule.runOnUiThread { foreground.expireTimeAway() }
        composeRule.waitForIdle()

        assertEquals("", typedText(fieldTags.first()))
    }

    @Test
    fun `a PIN waiting for Try again is dropped after two minutes away`() {
        aWalletWithPin1234()
        val foreground = AppForeground()
        var unlocked = false
        gate(onUnlocked = { unlocked = true }, foreground = foreground)
        store.failReads = true
        enterPin(CORRECT_PIN)
        awaitTag(TestID.Alert.buttonAt(0))

        composeRule.runOnUiThread { foreground.expireTimeAway() }
        composeRule.waitForIdle()

        assertTrue(composeRule.onAllNodesWithText(UnlockStrings.WALLET_UNREADABLE_2).fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithTag(TestID.Pin.pinTextField).assertContentDescriptionEquals("0 digits entered")
        store.failReads = false
        assertFalse(unlocked)
        assertEquals(0, runBlocking { wallet.failedUnlockAttempts() })
    }

    @Test
    fun `a retried PIN that turns out wrong counts once`() {
        aWalletWithPin1234()
        gate()

        store.failReads = true
        enterPin(WRONG_PIN)
        awaitTag(TestID.Alert.buttonAt(0))
        store.failReads = false
        composeRule.onNodeWithTag(TestID.Alert.buttonAt(0)).performClick()

        composeRule.waitUntil(TIMEOUT_MS) {
            composeRule.onAllNodesWithText(UnlockStrings.INCORRECT_PIN_2, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(1, runBlocking { wallet.failedUnlockAttempts() })
        composeRule.onNodeWithTag(TestID.Pin.pinTextField).assertContentDescriptionEquals("0 digits entered")
    }

    @Test
    fun `a PIN that is gone at the pad leads to the phrase, without Cancel`() {
        aWalletWithPin1234()
        var unlocked = false
        gate(onUnlocked = { unlocked = true })
        store.remove(SeedWalletService.KEY_PIN)

        enterPin(CORRECT_PIN)
        awaitTag(TestID.Alert.buttonAt(0))
        composeRule.onNodeWithText(RemovalStrings.PIN_MISSING_2).assertIsDisplayed()
        composeRule.onNodeWithTag(TestID.Pin.pinTextField).assertContentDescriptionEquals("0 digits entered")
        assertNoCloseButton()
        composeRule.onNodeWithTag(TestID.Alert.buttonAt(0)).performClick()

        awaitTag(TestID.Signup.Restore.topLabel)
        assertTrue(composeRule.onAllNodesWithText("Cancel").fetchSemanticsNodes().isEmpty())
        resetPinWithThePhrase()
        composeRule.waitUntil(TIMEOUT_MS) { unlocked }
        assertEquals(WalletState.Ready, wallet.state.value)
    }

    @Test
    fun `a rotation does not repeat the missing PIN, reopening the app does`() {
        aWalletWithPin1234()
        store.remove(SeedWalletService.KEY_PIN)
        val removal = WalletRemovalCoordinator(
            scope = CoroutineScope(Dispatchers.Main.immediate),
            wallet = SeedWalletService(store, derivation = Dispatchers.Unconfined),
            node = NoNode,
            flag = object : RemovalFlagStore { override var inProgress = false },
            io = Dispatchers.Unconfined,
        )
        var registry by mutableStateOf(SaveableStateRegistry(null) { true })
        var shown by mutableStateOf(true)
        composeRule.runOnUiThread {
            composeRule.activity.setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    if (shown) WalletLaunchCheck(removal)
                }
            }
        }
        fun dismiss() = composeRule.runOnIdle {
            val alert = removal.uiState.value.alert!!
            removal.press(alert, alert.buttons[0])
        }
        fun recreate(saved: Map<String, List<Any?>>?) {
            composeRule.runOnIdle { shown = false }
            composeRule.runOnIdle {
                registry = SaveableStateRegistry(saved) { true }
                shown = true
            }
            composeRule.waitForIdle()
        }
        dismiss()

        recreate(saved = composeRule.runOnIdle { registry.performSave() })
        assertEquals(null, removal.uiState.value.alert)

        recreate(saved = null)
        dismiss()
    }

    /** Cancel on that alert is Cancel: nothing is reset and nothing is erased. */
    @Test
    fun `cancelling the forgot-PIN confirmation leaves the wallet alone`() {
        aWalletWithPin1234()
        gate()

        composeRule.onNodeWithTag(TestID.Pin.restoreButton).performClick()
        awaitTag(TestID.Alert.buttonAt(0))
        composeRule.onNodeWithTag(TestID.Alert.buttonAt(0)).performClick()

        composeRule.onNodeWithTag(TestID.Unlock.topLabel).assertIsDisplayed()
        composeRule.onNodeWithTag(TestID.Signup.Restore.topLabel).assertDoesNotExist()
        assertEquals(WalletState.Locked, wallet.state.value)
    }

    /** `forgotpin3`: a valid phrase that is not this wallet's does not get you in. */
    @Test
    fun `someone else's recovery phrase cannot reset the PIN`() {
        aWalletWithPin1234()
        gate()

        composeRule.onNodeWithTag(TestID.Pin.restoreButton).performClick()
        awaitTag(TestID.Alert.buttonAt(1))
        composeRule.onNodeWithTag(TestID.Alert.buttonAt(1)).performClick()
        awaitTag(TestID.Signup.Restore.topLabel)

        typePhrase(OTHER_PHRASE)
        composeRule.onNodeWithTag(TestID.Signup.Restore.nextButton)
            .performScrollTo().performClick()

        awaitTag(TestID.Alert.buttonAt(0))
        composeRule.onNodeWithText(SignupStrings.OOPS.lowercase()).assertIsDisplayed()
        composeRule.onNodeWithText(UnlockStrings.FORGOT_PIN_3).assertIsDisplayed()
        composeRule.onNodeWithTag(TestID.Alert.buttonAt(0)).performClick()
        // Still on the fields, and the old PIN still works.
        composeRule.onNodeWithTag(TestID.Signup.Restore.topLabel).assertExists()
        composeRule.onNodeWithTag(TestID.Signup.Restore.PinSet.topLabel).assertDoesNotExist()
        val relaunched = SeedWalletService(store, derivation = Dispatchers.Unconfined)
        assertTrue(runBlocking { relaunched.unlock(CORRECT_PIN) })
    }

    @Test
    fun `a phrase that cannot be checked is not called incorrect`() {
        aWalletWithPin1234()
        val viewModel = gate()
        composeRule.runOnUiThread { viewModel.startPinReset() }

        store.failReads = true
        assertEquals(UnlockStrings.WALLET_UNREADABLE_2, resetPhraseError(viewModel))
        assertTrue(viewModel.uiState.value.alert is UnlockAlert.WalletUnreadable)
        store.failReads = false
        composeRule.runOnUiThread { viewModel.retry {} }

        composeRule.waitUntil(TIMEOUT_MS) { viewModel.uiState.value.step == UnlockStep.ResetPinSet }
    }

    @Test
    fun `a seed that is gone is told apart from a wrong phrase`() {
        aWalletWithPin1234()
        val viewModel = gate()
        composeRule.runOnUiThread { viewModel.startPinReset() }
        store.remove(SeedWalletService.KEY_SEED)

        assertEquals(UnlockStrings.NO_WALLET_ON_DEVICE, resetPhraseError(viewModel))
    }

    @Test
    fun `the confirm page tells a missing seed and a read error apart`() {
        aWalletWithPin1234()
        val viewModel = gate()
        composeRule.runOnUiThread { viewModel.startPinReset() }
        provePhraseAndTypePin(viewModel)

        store.failReads = true
        confirmPin(viewModel)
        assertEquals(SignupStrings.PIN_SAVE_FAIL, viewModel.uiState.value.alert?.message)
        assertEquals(UnlockStep.ResetPinConfirm, viewModel.uiState.value.step)

        store.failReads = false
        store.remove(SeedWalletService.KEY_SEED)
        composeRule.runOnUiThread { viewModel.dismissAlert() }
        confirmPin(viewModel)
        assertEquals(UnlockStrings.NO_WALLET_ON_DEVICE, viewModel.uiState.value.alert?.message)
        assertEquals(UnlockStep.ResetPhrase, viewModel.uiState.value.step)
    }

    @Test
    fun `Back does nothing while the new PIN is being saved`() {
        aWalletWithPin1234()
        val save = CompletableDeferred<Unit>()
        val slow = object : WalletService by wallet {
            override suspend fun resetPin(mnemonic: Mnemonic, pin: String) {
                save.await()
                wallet.resetPin(mnemonic, pin)
            }
        }
        var unlocked = false
        val viewModel = gate(over = slow)
        composeRule.runOnUiThread { viewModel.startPinReset() }
        provePhraseAndTypePin(viewModel)

        composeRule.runOnUiThread {
            viewModel.submitConfirmationPin("5678") { unlocked = true }
            viewModel.backToPinSet()
        }

        assertEquals(UnlockStep.ResetPinConfirm, viewModel.uiState.value.step)
        save.complete(Unit)
        composeRule.waitUntil(TIMEOUT_MS) { unlocked }
    }

    private fun provePhraseAndTypePin(viewModel: UnlockViewModel) {
        composeRule.runOnUiThread { viewModel.submitResetPhrase(flowWords) }
        composeRule.waitUntil(TIMEOUT_MS) { viewModel.uiState.value.step == UnlockStep.ResetPinSet }
        composeRule.runOnUiThread { viewModel.submitFirstPin("5678") }
    }

    private fun confirmPin(viewModel: UnlockViewModel) {
        composeRule.runOnUiThread { viewModel.submitConfirmationPin("5678") {} }
        composeRule.waitUntil(TIMEOUT_MS) { viewModel.uiState.value.alert != null }
    }

    @Test
    fun `a mistyped word is an incorrect phrase, unless the seed cannot be checked`() {
        aWalletWithPin1234()
        val viewModel = gate()
        composeRule.runOnUiThread { viewModel.startPinReset() }
        val mistyped = flowWords.dropLast(1) + "endorsee"

        assertEquals(UnlockStrings.FORGOT_PIN_3, resetPhraseError(viewModel, mistyped))

        composeRule.runOnUiThread { viewModel.dismissAlert() }
        store.failReads = true
        assertEquals(UnlockStrings.WALLET_UNREADABLE_2, resetPhraseError(viewModel, mistyped))
        assertTrue(viewModel.uiState.value.alert is UnlockAlert.WalletUnreadable)
    }

    private fun resetPhraseError(viewModel: UnlockViewModel, words: List<String> = flowWords): String? {
        composeRule.runOnUiThread { viewModel.submitResetPhrase(words) }
        composeRule.waitUntil(TIMEOUT_MS) { viewModel.uiState.value.alert != null }
        assertFalse(viewModel.uiState.value.busy)
        return viewModel.uiState.value.alert?.message
    }

    // -----------------------------------------------------------------------
    // features/wrong_pin.yaml — via helpers/wrong_pin_until_lockout.yaml
    // -----------------------------------------------------------------------

    /**
     * Ten wrong entries and the wallet is off the device.
     *
     * The helper flow taps `alert.button.0` after every one of the first nine — which
     * includes the third, where that button is the warning's Okay rather than the
     * incorrect-PIN alert's. Driving it the same way here is what proves the two
     * alerts are interchangeable from the helper's point of view.
     */
    @Test
    fun `ten wrong PINs erase the wallet and hand off to signup`() {
        aWalletWithPin1234()
        var wiped = false
        gate(onWalletWiped = { wiped = true })

        composeRule.onNodeWithTag(TestID.Unlock.topLabel).assertIsDisplayed()

        repeat(PinLockout.WIPE_AT - 1) { attempt ->
            enterPin(WRONG_PIN)
            awaitTag(TestID.Alert.buttonAt(0))
            composeRule.onNodeWithTag(TestID.Alert.buttonAt(0)).performClick()
            assertEquals(
                "after wrong attempt ${attempt + 1}",
                attempt + 1,
                runBlocking { wallet.failedUnlockAttempts() },
            )
        }

        // The tenth. The flow stops here and waits for an alert — `pinlock`.
        enterPin(WRONG_PIN)
        awaitTag(TestID.Alert.buttonAt(0))

        // With no channel the erase finishes behind the alert.
        composeRule.waitUntil(TIMEOUT_MS) { wallet.state.value == WalletState.Uninitialized }
        assertFalse(store.contains(SeedWalletService.KEY_SEED))
        composeRule.waitUntil(TIMEOUT_MS) { wiped }
        assertTrue("The gate must hand off to signup once the wallet is gone", wiped)

        // wrong_pin.yaml: tap Okay, then Signup1 is reachable.
        composeRule.onNodeWithTag(TestID.Alert.buttonAt(0)).performClick()
    }

    // -----------------------------------------------------------------------
    // features/forgot_pin_remove_wallet.yaml — the no-channel tail
    // -----------------------------------------------------------------------

    @Test
    fun `forgot PIN without the phrase removes the wallet after one confirmation`() {
        aWalletWithPin1234()
        var wiped = false
        gate(onWalletWiped = { wiped = true })

        composeRule.onNodeWithTag(TestID.Pin.restoreButton).performClick()
        awaitTag(TestID.Alert.buttonAt(1))
        composeRule.onNodeWithTag(TestID.Alert.buttonAt(1)).performClick()
        awaitTag(TestID.Signup.Restore.topLabel)

        // - tapOn: signup.restore.removeWalletButton
        composeRule.onNodeWithTag(TestID.Signup.Restore.removeWalletButton)
            .performScrollTo().performClick()
        // [Cancel, Remove wallet]
        awaitTag(TestID.Alert.buttonAt(1))
        assertTrue(store.contains(SeedWalletService.KEY_SEED))
        composeRule.onNodeWithTag(TestID.Alert.buttonAt(1)).performClick()

        composeRule.waitUntil(TIMEOUT_MS) { wiped }
        assertEquals(WalletState.Uninitialized, wallet.state.value)
    }

    /**
     * `clearPinField()` — the rejected digits go away.
     *
     * This is not cosmetic and it is not implied by the alert appearing. The pad caps
     * at eight digits, so a pad that kept the four refused ones would accept four more
     * and then silently ignore every tap after that: `wrong_pin_until_lockout.yaml`
     * would enter `11111111` on attempt two and the *same* `11111111` on every attempt
     * after it, and a correct PIN typed at attempt ten would never reach the service.
     * The flow still reaches the wipe, so only asserting the wipe hides this.
     */
    @Test
    fun `a rejected PIN empties the pad`() {
        aWalletWithPin1234()
        gate()

        enterPin(WRONG_PIN)
        awaitTag(TestID.Alert.buttonAt(0))
        composeRule.onNodeWithTag(TestID.Alert.buttonAt(0)).performClick()

        composeRule.onNodeWithTag(TestID.Pin.pinTextField)
            .assertContentDescriptionEquals("0 digits entered")
    }

    /**
     * The guard above the wrong-PIN branch, not above the method: nine failures and
     * then the right PIN is a user who remembered, not a lockout.
     */
    @Test
    fun `a correct tenth entry still unlocks`() {
        aWalletWithPin1234()
        var unlocked = false
        var wiped = false
        gate(onUnlocked = { unlocked = true }, onWalletWiped = { wiped = true })

        repeat(PinLockout.WIPE_AT - 1) {
            enterPin(WRONG_PIN)
            awaitTag(TestID.Alert.buttonAt(0))
            composeRule.onNodeWithTag(TestID.Alert.buttonAt(0)).performClick()
        }
        enterPin(CORRECT_PIN)

        composeRule.waitUntil(TIMEOUT_MS) { unlocked }
        assertFalse("A correct PIN must not erase the wallet", wiped)
        assertEquals(WalletState.Ready, wallet.state.value)
        assertEquals(0, runBlocking { wallet.failedUnlockAttempts() })
    }

    /**
     * `CoreViewController.checkWalletRemoval` — a wipe already earned completes on the
     * next launch without a PIN being typed.
     *
     * This is the branch that makes force-quitting on the tenth wrong entry useless.
     * Killing the app between the increment and the erase would otherwise be a way to
     * keep a wallet that is already forfeit.
     */
    @Test
    fun `a lockout survives the app being killed and finishes on the next launch`() {
        aWalletWithPin1234()
        runBlocking { repeat(PinLockout.WIPE_AT) { wallet.unlock(WRONG_PIN) } }
        // A fresh service over the same storage is the relaunch.
        val afterRelaunch = SeedWalletService(store, derivation = Dispatchers.Unconfined)
        assertEquals(WalletState.Locked, afterRelaunch.state.value)

        var wiped = false
        gate(onWalletWiped = { wiped = true }, over = afterRelaunch)

        awaitTag(TestID.Alert.buttonAt(0))
        composeRule.waitUntil(TIMEOUT_MS) { wiped }
        assertEquals(WalletState.Uninitialized, afterRelaunch.state.value)
        composeRule.onNodeWithTag(TestID.Alert.buttonAt(0)).performClick()
    }

    // -----------------------------------------------------------------------
    // Steps shared between the flows
    // -----------------------------------------------------------------------

    /**
     * The digit taps plus `pin.confirmButton`, as every flow spells them out.
     *
     * No `performScrollTo` here, unlike the phrase fields: the pad is a fixed layout
     * that fits the screen, and asking a non-scrollable parent to scroll is an error
     * rather than a no-op.
     */
    private fun enterPin(pin: String) {
        pin.forEach { digit -> composeRule.onNodeWithTag(digitTag(digit)).performClick() }
        composeRule.onNodeWithTag(TestID.Pin.confirmButton).performClick()
    }

    /**
     * The tail both reset flows share: type the phrase, then 1234 twice.
     *
     * Both end on PIN 1234 so the wallet is left exactly as `helpers/unlock.yaml`
     * expects it — which is what makes `pin_warning.yaml` repeatable.
     */
    private fun resetPinWithThePhrase() {
        typePhrase(flowWords)
        composeRule.onNodeWithTag(TestID.Signup.Restore.nextButton)
            .performScrollTo().performClick()

        awaitTag(TestID.Signup.Restore.PinSet.topLabel)
        enterPin(CORRECT_PIN)

        awaitTag(TestID.Signup.Restore.PinConfirm.topLabel)
        enterPin(CORRECT_PIN)
    }

    private fun assertNoCloseButton() =
        assertTrue(composeRule.onAllNodesWithContentDescription("Close").fetchSemanticsNodes().isEmpty())

    private fun typePhrase(words: List<String>) {
        fieldTags.forEachIndexed { index, tag ->
            composeRule.onNodeWithTag(tag).performScrollTo().performTextInput(words[index])
        }
    }

    private fun typedText(tag: String): String =
        composeRule.onNodeWithTag(tag).fetchSemanticsNode().config
            .getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    private fun awaitTag(tag: String) = composeRule.waitUntil(TIMEOUT_MS) {
        composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    }

    private fun digitTag(digit: Char): String = when (digit) {
        '0' -> TestID.Pin.button0
        '1' -> TestID.Pin.button1
        '2' -> TestID.Pin.button2
        '3' -> TestID.Pin.button3
        '4' -> TestID.Pin.button4
        '5' -> TestID.Pin.button5
        '6' -> TestID.Pin.button6
        '7' -> TestID.Pin.button7
        '8' -> TestID.Pin.button8
        '9' -> TestID.Pin.button9
        else -> error("Not a digit: $digit")
    }

    private val fieldTags = listOf(
        TestID.Signup.Restore.field1,
        TestID.Signup.Restore.field2,
        TestID.Signup.Restore.field3,
        TestID.Signup.Restore.field4,
        TestID.Signup.Restore.field5,
        TestID.Signup.Restore.field6,
        TestID.Signup.Restore.field7,
        TestID.Signup.Restore.field8,
        TestID.Signup.Restore.field9,
        TestID.Signup.Restore.field10,
        TestID.Signup.Restore.field11,
        TestID.Signup.Restore.field12,
    )

    private companion object {
        /** `helpers/unlock.yaml` and every onboarding flow set this one. */
        const val CORRECT_PIN = "1234"

        /** `helpers/wrong_pin_until_lockout.yaml` taps 1 four times. */
        const val WRONG_PIN = "1111"

        const val FORGOT_PIN = "Forgot PIN"
        const val TIMEOUT_MS = 10_000L

        /** The BIP-39 all-zero-entropy vector: valid, and not this wallet's. */
        val OTHER_PHRASE = listOf(
            "abandon", "abandon", "abandon", "abandon", "abandon", "abandon",
            "abandon", "abandon", "abandon", "abandon", "abandon", "about",
        )
    }
}
