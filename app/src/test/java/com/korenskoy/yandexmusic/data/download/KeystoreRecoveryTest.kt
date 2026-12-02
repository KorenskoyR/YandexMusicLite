package com.korenskoy.yandexmusic.data.download

import android.app.Application
import android.content.Context
import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class KeystoreRecoveryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun corruptWrappedKeyRecoversAndGeneratesValidNewKey() {
        val prefs = context.getSharedPreferences("ks_test_corrupt", Context.MODE_PRIVATE)
        prefs.edit(commit = true) {
            clear()
            putString("wrapped_key", Base64.getEncoder().encodeToString(ByteArray(32) { 0x5A }))
        }
        val ops = FakeKeystoreOps(failFirstDecryptWith = AEADBadTagException("Corrupted GCM tag"))
        val keystoreKey = KeystoreKey({ prefs }, ops)

        val recovered = keystoreKey.key()
        assertNotNull(recovered)
        assertEquals(32, recovered!!.size)
        assertEquals(1, ops.deletedCount)
        assertArrayEquals(recovered, keystoreKey.key())
    }

    @Test
    fun invalidatedOemKeystoreRecoversCleanly() {
        val prefs = context.getSharedPreferences("ks_test_invalidated", Context.MODE_PRIVATE)
        prefs.edit(commit = true) {
            clear()
            putString("wrapped_key", Base64.getEncoder().encodeToString(ByteArray(28) { 0x11 }))
        }
        val ops = FakeKeystoreOps(failFirstDecryptWith = KeyPermanentlyInvalidatedException("Biometric/OS update reset"))
        val keystoreKey = KeystoreKey({ prefs }, ops)

        val recovered = keystoreKey.key()
        assertNotNull(recovered)
        assertEquals(32, recovered!!.size)
        assertEquals(1, ops.deletedCount)
    }

    @Test
    fun completelyBrokenKeystoreFallsBackToAppPrivateKey() {
        val prefs = context.getSharedPreferences("ks_test_broken", Context.MODE_PRIVATE)
        prefs.edit(commit = true) { clear() }
        val ops = FakeKeystoreOps(keystoreUnavailable = true)
        val keystoreKey = KeystoreKey({ prefs }, ops)

        val first = keystoreKey.key()
        val second = keystoreKey.key()
        assertNotNull(first)
        assertEquals(32, first!!.size)
        assertArrayEquals(first, second)
        assertTrue(prefs.contains("fallback_key"))
    }

    private class FakeKeystoreOps(
        private var failFirstDecryptWith: Throwable? = null,
        private val keystoreUnavailable: Boolean = false
    ) : KeystoreOps {
        var deletedCount = 0
        private var hasAlias = true
        private val secret = SecretKeySpec(ByteArray(32) { 7 }, "AES")

        override fun hasWrapper(alias: String): Boolean = !keystoreUnavailable && hasAlias

        override fun getOrCreateWrapper(alias: String): SecretKey? {
            if (keystoreUnavailable) return null
            hasAlias = true
            return secret
        }

        override fun deleteWrapper(alias: String) {
            deletedCount++
            hasAlias = false
        }

        override fun encrypt(wrapper: SecretKey, plain: ByteArray): ByteArray {
            val iv = ByteArray(12) { 3 }
            val ciphered = plain.mapIndexed { idx, b -> (b.toInt() xor (idx + 17)).toByte() }.toByteArray()
            return iv + ciphered
        }

        override fun decrypt(wrapper: SecretKey, wrapped: ByteArray): ByteArray {
            failFirstDecryptWith?.let { err ->
                failFirstDecryptWith = null
                throw err
            }
            return wrapped.copyOfRange(12, wrapped.size).mapIndexed { idx, b -> (b.toInt() xor (idx + 17)).toByte() }.toByteArray()
        }
    }
}
