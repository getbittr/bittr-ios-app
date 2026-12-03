package com.bittr.android.feature.home

import com.bittr.android.core.wallet.SyncStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SyncProblemsTest {

    @Test
    fun `every problem is in one alert`() {
        assertNull(problemAlert(HomeUiState()))
        assertEquals(HomeStrings.SYNC_FAIL, problemAlert(HomeUiState(syncFailed = true))?.message)
        assertEquals(
            HomeStrings.CONVERSION_FAIL + "\n\n" + HomeStrings.SYNC_FAIL,
            problemAlert(HomeUiState(conversionFailed = true, syncFailed = true))?.message,
        )
    }

    @Test
    fun `final calculations start once the wallet sync has ended, failed or not`() {
        fun final(step: SyncStep) = syncProgress(HomeUiState(walletSync = step)).final
        assertEquals(SyncStep.Waiting, final(SyncStep.Waiting))
        assertEquals(SyncStep.Waiting, final(SyncStep.Running))
        assertEquals(SyncStep.Running, final(SyncStep.Done))
        assertEquals(SyncStep.Running, final(SyncStep.Failed))
        assertEquals(SyncStep.Done, syncProgress(HomeUiState(walletHasSynced = true, walletSync = SyncStep.Failed)).final)
    }
}
