package com.korenskoy.yandexmusic

import android.content.Context
import android.content.SharedPreferences
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.repository.AuthRepositoryImpl
import com.korenskoy.yandexmusic.data.security.KeystoreStringPreferences
import com.korenskoy.yandexmusic.domain.model.UserAccount
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore

/**
 * Users updating from 1.4.1 have their accounts in the deprecated EncryptedSharedPreferences file.
 * The new Keystore storage must take them over without signing anyone out.
 * The legacy and current files contain only test accounts in a separate directory.
 */
@RunWith(AndroidJUnit4::class)
class AuthStorageMigrationInstrumentedTest {

    private val context = AuthTestStorage.create()
    private val restart = InstrumentationRegistry.getArguments().getString("qaAccountRestart")
    private var preparedForRestart = false

    @Before
    fun setUp() {
        if (restart != "verify") context.reset()
    }

    @After
    fun tearDown() {
        if (!preparedForRestart) context.reset()
        removeTestKey()
    }

    private fun removeTestKey() {
        // Keystore aliases belong to the UID, even when the XML directory is isolated.
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(TEST_KEY)
    }

    @Suppress("DEPRECATION")
    private fun legacyPreferences(): SharedPreferences {
        val masterKey = androidx.security.crypto.MasterKey.Builder(context)
            .setKeyScheme(androidx.security.crypto.MasterKey.KeyScheme.AES256_GCM)
            .build()
        return androidx.security.crypto.EncryptedSharedPreferences.create(
            context, "auth_prefs", masterKey,
            androidx.security.crypto.EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            androidx.security.crypto.EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    @Test
    fun accountsAreMigratedFromEncryptedSharedPreferences() {
        assertTrue(legacyPreferences().edit().putString("yandex_token", "y0_legacy_token").commit())

        val repo = AuthRepositoryImpl(context)

        assertEquals("y0_legacy_token", repo.getToken())
        assertEquals(listOf("me"), repo.getAllAccounts().map { it.uid })
        assertFalse("legacy file is removed after migration",
            File(context.applicationInfo.dataDir, "shared_prefs/auth_prefs.xml").exists())
        // A second start reads from the new storage only
        assertEquals("y0_legacy_token", AuthRepositoryImpl(context).getToken())
    }

    /**
     * Run normally for a repository reopen, or run this method twice with -e qaAccountRestart
     * prepare / verify and force-stop the app between calls to exercise actual process death.
     */
    @Test
    fun twoAccountsSurviveMigrationAndSwitch() {
        val marker = context.getSharedPreferences("qa_auth_restart", Context.MODE_PRIVATE)
        if (restart == "verify") {
            val previousPid = marker.getInt("pid", -1)
            assertTrue("Missing prepared two-account store", previousPid > 0)
            assertNotEquals("Expected a new process", previousPid, Process.myPid())
        } else {
            check(restart == null || restart == "prepare")
            migrateTwoAccounts()
            if (restart == "prepare") {
                assertTrue(marker.edit().putInt("pid", Process.myPid()).commit())
                preparedForRestart = true
                return
            }
        }

        val reopened = AuthRepositoryImpl(context)
        assertEquals(listOf("1", "2"), reopened.getAllAccounts().map { it.uid }.sorted())
        assertEquals("2", reopened.getActiveAccount()?.uid)
        assertTrue(reopened.getToken() == "y0_second")
        assertTrue(reopened.switchAccount("1"))
        assertTrue(reopened.getToken() == "y0_first")
    }

    private fun migrateTwoAccounts() {
        val accounts = listOf(
            UserAccount(uid = "1", login = "first", token = "y0_first"),
            UserAccount(uid = "2", login = "second", token = "y0_second")
        )
        val saved = legacyPreferences().edit()
            .putString("accounts_list_json", Json.encodeToString(accounts))
            .putString("yandex_token", "y0_second")
            .putString("active_account_uid", "2")
            .putString("default_account_uid", "1")
            .commit()
        assertTrue(saved)
        val auth = AuthRepositoryImpl(context)
        assertFalse(File(context.dataDir, "shared_prefs/auth_prefs.xml").exists())
        assertEquals(listOf("1", "2"), auth.getAllAccounts().map { it.uid }.sorted())
        assertEquals("1", auth.getDefaultAccountUid())
        assertEquals("1", auth.getActiveAccount()?.uid)
        assertTrue(auth.getToken() == "y0_first")
        auth.setDefaultAccountUid(null)
        assertTrue(auth.switchAccount("2"))
        assertTrue(context.getSharedPreferences("auth_secure", Context.MODE_PRIVATE).edit().commit())
    }

    @Test
    fun savingWorksAfterTheKeystoreKeyIsLost() {
        val prefs = KeystoreStringPreferences(context, "auth_secure", TEST_KEY)
        removeTestKey()

        // Used to throw KeyPermanentlyInvalidatedException, which broke signing in
        prefs.edit().putString("yandex_token", "y0_after_reset").commit()
        assertEquals("y0_after_reset", prefs.getString("yandex_token", null))
    }

    @Test
    fun valuesAreEncryptedAtRest() {
        val prefs = KeystoreStringPreferences(context, "auth_secure", TEST_KEY)
        prefs.edit().putString("yandex_token", "y0_secret").commit()
        val raw = context.getSharedPreferences("auth_secure", android.content.Context.MODE_PRIVATE).getString("yandex_token", null)
        assertNotEquals("y0_secret", raw)
        assertFalse(raw!!.contains("y0_secret"))
        assertEquals("y0_secret", prefs.getString("yandex_token", null))
    }

    private companion object {
        const val TEST_KEY = "qa_auth_migration_test_key"
    }
}
