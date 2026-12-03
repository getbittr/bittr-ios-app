package com.bittr.android.core.wallet.ldk.lightning

// iOS's `syncWallets()` wrapper: every caller's outcome counts, except a sync without a node.
class SyncReportingNodePort(
    private val node: LightningNodePort,
    private val beginSync: () -> (succeeded: Boolean) -> Unit,
) : LightningNodePort by node {

    override fun syncWallets() {
        val onSynced = beginSync()
        try {
            node.syncWallets()
        } catch (missing: NodeUnavailableException) {
            throw missing
        } catch (failure: Exception) {
            onSynced(false)
            throw failure
        }
        onSynced(true)
    }
}
