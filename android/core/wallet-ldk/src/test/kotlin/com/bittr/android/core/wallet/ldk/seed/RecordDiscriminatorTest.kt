package com.bittr.android.core.wallet.ldk.seed

import com.bittr.android.core.wallet.ldk.Mnemonics
import com.bittr.android.core.wallet.ldk.seedStateDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecordDiscriminatorTest {

    @get:Rule val temporaryFolder = TemporaryFolder()

    private lateinit var fixture: WalletFixture

    @Before
    fun setUp() {
        fixture = WalletFixture(temporaryFolder.root)
        fixture.importer.import(Mnemonics.IOS_VECTOR)
        seedStateDirectory(fixture.paths.ldkStateDir, marker = "own-state")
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
