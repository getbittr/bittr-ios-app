package com.bittr.android.device

import com.bittr.android.core.network.PendingPayouts
import com.bittr.android.core.wallet.ldk.lightning.BittrPeerConnection
import com.bittr.android.core.wallet.ldk.lightning.LightningNodePort
import com.bittr.android.feature.settings.DeviceNode
import com.bittr.android.feature.settings.PendingPayoutCheck
import com.bittr.android.push.PushCoordinator
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton
import com.bittr.android.core.network.DeviceTokenSource
import kotlinx.coroutines.withTimeoutOrNull

@Module
@InstallIn(SingletonComponent::class)
object DeviceNodeModule {

    @Provides
    @Singleton
    fun provideDeviceNode(
        lightning: LightningNodePort,
        bittrPeer: BittrPeerConnection,
        payouts: PushCoordinator,
        tokens: DeviceTokenSource,
    ): DeviceNode = AppDeviceNode(lightning, bittrPeer, payouts, tokens)
}

/**
 * Device details over the one wallet composition: the node's key, the bittr peer (the one
 * [BittrPeerConnection] the payout push uses too), and the pending-payout lookup, whose payout is
 * handed to [PushCoordinator] so its alerts are the push's.
 */
internal class AppDeviceNode(
    private val lightning: LightningNodePort,
    private val bittrPeer: BittrPeerConnection,
    private val payouts: PushCoordinator,
    private val tokens: DeviceTokenSource,
) : DeviceNode {

    override fun publicKey(): String? = runCatching { lightning.nodeId() }.getOrNull()

    /** The same read, and the same wait, the Buy signup makes before it posts a customer. */
    override suspend fun deviceToken(): String? =
        withTimeoutOrNull(TOKEN_WAIT_MS) { runCatching { tokens.current() }.getOrNull() }

    override suspend fun isConnectedToBittr(): Boolean = bittrPeer.isConnected()

    // The Connect button: retried as the payout push is, before Device details says it isn't.
    override suspend fun reconnectToBittr() {
        bittrPeer.ensureConnected()
    }

    override suspend fun pendingPayout(): PendingPayoutCheck = when (val outcome = payouts.pendingPayout()) {
        null -> PendingPayoutCheck.NoNode
        PendingPayouts.Outcome.None -> PendingPayoutCheck.NoneAvailable
        is PendingPayouts.Outcome.Available -> PendingPayoutCheck.Available(outcome.notificationId, outcome.amountMsats)
    }

    override fun handlePendingPayout(payout: PendingPayoutCheck.Available) {
        payouts.handlePendingPayout(payout.notificationId, payout.amountMsats)
    }
}

/** `AppBuySource`'s wait, for the same reason: a cold FCM token can take seconds. */
private const val TOKEN_WAIT_MS = 15_000L
