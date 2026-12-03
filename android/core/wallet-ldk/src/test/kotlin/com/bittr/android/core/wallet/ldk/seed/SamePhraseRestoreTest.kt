package com.bittr.android.core.wallet.ldk.seed

import com.bittr.android.core.wallet.Mnemonic
import com.bittr.android.core.wallet.SecureStore
import com.bittr.android.core.wallet.ldk.Mnemonics
import com.bittr.android.core.wallet.ldk.host.ForegroundPresence
import com.bittr.android.core.wallet.ldk.host.NodeBackedWalletService
import com.bittr.android.core.wallet.ldk.host.WalletNodeHost
import com.bittr.android.core.wallet.ldk.node.NodeLifecycle
import com.bittr.android.core.wallet.ldk.node.NodeStartErrorClassifier
import com.bittr.android.core.wallet.ldk.seedStateDirectory
import com.bittr.android.core.wallet.ldk.state.DiscriminatorRecord
import com.bittr.android.core.wallet.seed.SeedWalletService
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SamePhraseRestoreTest {

    @get:Rule val temporaryFolder = TemporaryFolder()

    private lateinit var fixture: WalletFixture

    private val mnemonic = Mnemonic(Mnemonics.IOS_VECTOR.split(" "))

    private class MemoryStore : SecureStore {
        private val values = mutableMapOf<String, ByteArray>()
        override fun read(key: String): ByteArray? = values[key]
        override fun write(key: String, value: ByteArray) { values[key] = value }
        override fun contains(key: String): Boolean = key in values
        override fun remove(key: String) { values.remove(key) }
    }

    @Before
    fun setUp() {
        fixture = WalletFixture(temporaryFolder.root)
        fixture.importer.import(Mnemonics.IOS_VECTOR)
        seedStateDirectory(fixture.paths.ldkStateDir, marker = "own-state")
    }

    @Test
    fun `entering the same phrase again keeps its state, also without a discriminator`() =
        runTest(UnconfinedTestDispatcher()) {
            val seed = SeedWalletService(MemoryStore(), hasLightningState = fixture.stateStore::hasLightningState)
            val wallet = NodeBackedWalletService(
                seed = seed,
                host = WalletNodeHost(
                    scope = this,
                    lifecycle = NodeLifecycle(
                        scope = this,
                        factory = { error("No node is started here") },
                        classifier = NodeStartErrorClassifier { false },
                        elapsedRealtimeMillis = { 0L },
                        wait = {},
                    ),
                    presence = ForegroundPresence.None,
                ),
                prepareNodeState = {
                    val decision = fixture.guard.prepareStateFor(it.phrase, seedIsStored = seed.holdsSeed(it))
                    decision.discriminator?.let(fixture.guard::recordDiscriminator)
                },
            )
            wallet.restoreWallet(mnemonic)
            fixture.paths.discriminatorFile.writeText("")

            wallet.restoreWallet(mnemonic)

            assertTrue(fixture.stateStore.hasLightningState())
            assertTrue(fixture.stateStore.quarantines().isEmpty())
            assertTrue(fixture.discriminatorStore.read() is DiscriminatorRecord.Present)
            assertTrue(wallet.holdsSeed(mnemonic))
        }

    @Test
    fun `a discriminator that already matches is not written again`() {
        val file = fixture.paths.discriminatorFile
        file.setLastModified(1_000_000L)

        val decision = fixture.guard.prepareStateFor(Mnemonics.IOS_VECTOR)

        assertTrue(fixture.guard.recordDiscriminator(decision.discriminator!!))
        assertEquals(1_000_000L, file.lastModified())
    }
}
