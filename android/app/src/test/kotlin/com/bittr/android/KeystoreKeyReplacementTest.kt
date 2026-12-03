package com.bittr.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.bittr.android.core.wallet.WalletStorageException
import com.bittr.android.core.wallet.keystore.KeystoreSecureStore
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStore
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.spec.AlgorithmParameterSpec
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class KeystoreKeyReplacementTest {

    @get:Rule val temporaryFolder = TemporaryFolder()

    private val store by lazy { KeystoreSecureStore(temporaryFolder.root.resolve("wallet")) }
    private val seed = "seed".toByteArray()
    private var replaced: Provider? = null

    @Before
    fun setUp() {
        FakeKeystore.reset()
        replaced = Security.getProvider(FakeKeystore.NAME)
        Security.removeProvider(FakeKeystore.NAME)
        Security.addProvider(FakeKeystore())
    }

    @After
    fun tearDown() {
        Security.removeProvider(FakeKeystore.NAME)
        replaced?.let(Security::addProvider)
    }

    @Test
    fun `a failed key lookup does not replace the key of a stored value`() {
        store.write("wallet.seed", seed)

        FakeKeystore.lookupFails = true
        val failure = runCatching { store.write("wallet.pin.attempts", "1".toByteArray()) }.exceptionOrNull()
        assertTrue("$failure", failure is WalletStorageException)

        FakeKeystore.lookupFails = false
        assertEquals(1, FakeKeystore.generated)
        assertArrayEquals(seed, store.read("wallet.seed"))
        store.write("wallet.pin.attempts", "1".toByteArray())
    }

    @Test
    fun `a key is created again once nothing is stored`() {
        store.write("wallet.seed", seed)
        store.remove("wallet.seed")
        FakeKeystore.key = null

        store.write("wallet.seed", seed)

        assertEquals(2, FakeKeystore.generated)
        assertArrayEquals(seed, store.read("wallet.seed"))
    }
}

private class FakeKeystore : Provider(NAME, 1.0, "") {

    init {
        put("KeyStore.AndroidKeyStore", FakeKeyStoreSpi::class.java.name)
        put("KeyGenerator.AES", FakeKeyGeneratorSpi::class.java.name)
    }

    companion object {
        const val NAME = "AndroidKeyStore"
        var key: SecretKey? = null
        var lookupFails = false
        var generated = 0

        fun reset() {
            key = null
            lookupFails = false
            generated = 0
        }
    }
}

class FakeKeyGeneratorSpi : KeyGeneratorSpi() {
    override fun engineInit(random: SecureRandom?) = Unit
    override fun engineInit(params: AlgorithmParameterSpec?, random: SecureRandom?) = Unit
    override fun engineInit(keysize: Int, random: SecureRandom?) = Unit
    override fun engineGenerateKey(): SecretKey {
        FakeKeystore.generated++
        return SecretKeySpec(ByteArray(32).also(SecureRandom()::nextBytes), "AES").also { FakeKeystore.key = it }
    }
}

class FakeKeyStoreSpi : KeyStoreSpi() {
    private val key get() = FakeKeystore.key.takeUnless { FakeKeystore.lookupFails }

    override fun engineGetEntry(alias: String?, protParam: KeyStore.ProtectionParameter?): KeyStore.Entry? =
        key?.let(KeyStore::SecretKeyEntry)

    override fun engineGetKey(alias: String?, password: CharArray?): Key? = key
    override fun engineContainsAlias(alias: String?) = key != null
    override fun engineIsKeyEntry(alias: String?) = key != null
    override fun engineIsCertificateEntry(alias: String?) = false
    override fun engineSize() = if (key == null) 0 else 1
    override fun engineAliases(): Enumeration<String> = Collections.emptyEnumeration()
    override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null
    override fun engineGetCertificate(alias: String?): Certificate? = null
    override fun engineGetCertificateAlias(cert: Certificate?): String? = null
    override fun engineGetCreationDate(alias: String?): Date? = null
    override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<Certificate>?) = Unit
    override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<Certificate>?) = Unit
    override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) = Unit
    override fun engineDeleteEntry(alias: String?) = Unit
    override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit
    override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit
}
