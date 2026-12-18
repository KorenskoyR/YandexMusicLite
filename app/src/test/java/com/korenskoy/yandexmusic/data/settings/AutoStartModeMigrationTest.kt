package com.korenskoy.yandexmusic.data.settings

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.repository.SettingsRepositoryImpl
import com.korenskoy.yandexmusic.data.repository.dataStore
import com.korenskoy.yandexmusic.domain.model.AutoStartMode
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AutoStartModeMigrationTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private class FakeAuth(initial: UserAccount?) : AuthRepository {
        private val active = MutableStateFlow(initial)
        override val activeAccount: StateFlow<UserAccount?> = active.asStateFlow()
        override val allAccounts: StateFlow<List<UserAccount>> = MutableStateFlow(listOfNotNull(initial))
        override val defaultAccountUid: StateFlow<String?> = MutableStateFlow(null)

        fun setActive(account: UserAccount?) {
            active.value = account
        }

        override fun getToken(): String? = active.value?.token
        override fun saveToken(token: String) {}
        override fun isAuthorized(): Flow<Boolean> = MutableStateFlow(active.value != null)
        override fun clearToken() { active.value = null }
        override fun getActiveAccount(): UserAccount? = active.value
        override fun getAllAccounts(): List<UserAccount> = listOfNotNull(active.value)
        override fun saveOrUpdateAccount(account: UserAccount) { active.value = account }
        override fun switchAccount(uid: String): Boolean = false
        override fun removeAccount(uid: String): UserAccount? = null
        override fun clearAllAccounts() { active.value = null }
        override fun getDefaultAccountUid(): String? = null
        override fun setDefaultAccountUid(uid: String?) {}
    }

    @Before
    fun clearStore() = runBlocking {
        context.dataStore.edit { it.clear() }
        Unit
    }

    @Test
    fun legacyPrefixedTrueMigratesToForegroundAndFalseToOff() = runBlocking {
        val accTrue = UserAccount(uid = "101", token = "t1", hasPlus = true, plusCheckedAt = 1L)
        val accFalse = UserAccount(uid = "202", token = "t2", hasPlus = true, plusCheckedAt = 1L)
        context.dataStore.edit {
            it[booleanPreferencesKey("profile_migration_done_v1173")] = true
            it[booleanPreferencesKey("u_101__auto_start_with_device")] = true
            it[booleanPreferencesKey("u_202__auto_start_with_device")] = false
        }
        val auth = FakeAuth(accTrue)
        val repo = SettingsRepositoryImpl(context, auth)

        assertEquals(AutoStartMode.FOREGROUND, repo.autoStartMode.first())
        assertTrue(repo.autoStartWithDevice.first())

        auth.setActive(accFalse)
        assertEquals(AutoStartMode.OFF, repo.autoStartMode.first())
        assertFalse(repo.autoStartWithDevice.first())
    }

    @Test
    fun unprefixedLegacyBooleanMigratesOnceIntoFirstProfile() = runBlocking {
        context.dataStore.edit {
            it[booleanPreferencesKey("auto_start_with_device")] = true
        }
        val acc = UserAccount(uid = "303", token = "t3", hasPlus = true, plusCheckedAt = 1L)
        val repo = SettingsRepositoryImpl(context, FakeAuth(acc))

        assertEquals(AutoStartMode.FOREGROUND, repo.autoStartMode.first())
        assertTrue(repo.autoStartWithDevice.first())
        val stored = context.dataStore.data.first()
        assertEquals(AutoStartMode.FOREGROUND.name, stored[stringPreferencesKey("u_303__auto_start_mode")])
    }

    @Test
    fun setAutoStartModeAndLegacyBooleanStaySynchronized() = runBlocking {
        val acc = UserAccount(uid = "404", token = "t4", hasPlus = true, plusCheckedAt = 1L)
        val repo = SettingsRepositoryImpl(context, FakeAuth(acc))

        assertEquals(AutoStartMode.OFF, repo.autoStartMode.first())
        assertFalse(repo.autoStartWithDevice.first())

        repo.setAutoStartMode(AutoStartMode.BACKGROUND_PLAY)
        assertEquals(AutoStartMode.BACKGROUND_PLAY, repo.autoStartMode.first())
        assertTrue(repo.autoStartWithDevice.first())

        // Re-enabling legacy boolean must not downgrade an already chosen background mode.
        repo.setAutoStartWithDevice(true)
        assertEquals(AutoStartMode.BACKGROUND_PLAY, repo.autoStartMode.first())

        repo.setAutoStartWithDevice(false)
        assertEquals(AutoStartMode.OFF, repo.autoStartMode.first())
        assertFalse(repo.autoStartWithDevice.first())

        repo.setAutoStartWithDevice(true)
        assertEquals(AutoStartMode.FOREGROUND, repo.autoStartMode.first())
        assertTrue(repo.autoStartWithDevice.first())

        repo.setAutoStartMode(AutoStartMode.BACKGROUND_IDLE)
        assertEquals(AutoStartMode.BACKGROUND_IDLE, repo.autoStartMode.first())
        assertTrue(repo.autoStartWithDevice.first())
    }

    @Test
    fun migrateProfileMovesAutoStartModeToResolvedUid() = runBlocking {
        val temp = UserAccount(uid = "temp_1", token = "t5", hasPlus = true, plusCheckedAt = 1L)
        val real = UserAccount(uid = "505", token = "t5", hasPlus = true, plusCheckedAt = 1L)
        val auth = FakeAuth(temp)
        val repo = SettingsRepositoryImpl(context, auth)

        repo.setAutoStartMode(AutoStartMode.BACKGROUND_IDLE)
        repo.migrateProfile("temp_1", "505")
        auth.setActive(real)

        assertEquals(AutoStartMode.BACKGROUND_IDLE, repo.autoStartMode.first())
        assertTrue(repo.autoStartWithDevice.first())
    }

    @Test
    fun unknownStoredValueFallsBackToLegacyFlag() = runBlocking {
        val acc = UserAccount(uid = "606", token = "t6", hasPlus = true, plusCheckedAt = 1L)
        context.dataStore.edit {
            it[booleanPreferencesKey("profile_migration_done_v1173")] = true
            it[stringPreferencesKey("u_606__auto_start_mode")] = "NON_EXISTENT"
            it[booleanPreferencesKey("u_606__auto_start_with_device")] = true
        }
        val repo = SettingsRepositoryImpl(context, FakeAuth(acc))
        assertEquals(AutoStartMode.FOREGROUND, repo.autoStartMode.first())
    }
}
