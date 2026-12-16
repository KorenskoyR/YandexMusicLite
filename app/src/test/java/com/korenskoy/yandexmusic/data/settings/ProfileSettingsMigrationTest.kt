package com.korenskoy.yandexmusic.data.settings

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.player.AppEqualizer
import com.korenskoy.yandexmusic.data.repository.RadioRepository
import com.korenskoy.yandexmusic.data.repository.SettingsRepositoryImpl
import com.korenskoy.yandexmusic.data.repository.dataStore
import com.korenskoy.yandexmusic.domain.model.AppThemeMode
import com.korenskoy.yandexmusic.domain.model.CarSwipeAction
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TDD reproduction for per-account profile isolation (#22):
 * - UI, playback, EQ, and radio favorites/last station are isolated per uid;
 * - physical USB/SD storage paths and update flags remain global for the whole device;
 * - legacy unprefixed settings migrate once into the first active profile;
 * - removing a profile deletes only that profile's settings.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProfileSettingsMigrationTest {

    private class SwitchableAuth(initial: UserAccount?) : AuthRepository {
        private val _active = MutableStateFlow(initial)
        override val activeAccount: StateFlow<UserAccount?> = _active.asStateFlow()
        override val allAccounts: StateFlow<List<UserAccount>> = MutableStateFlow(listOfNotNull(initial))
        override val defaultAccountUid: StateFlow<String?> = MutableStateFlow(null)

        fun setActive(account: UserAccount?) {
            _active.value = account
        }

        override fun getToken(): String? = _active.value?.token
        override fun saveToken(token: String) {}
        override fun isAuthorized(): Flow<Boolean> = MutableStateFlow(_active.value != null)
        override fun clearToken() { _active.value = null }
        override fun getActiveAccount(): UserAccount? = _active.value
        override fun getAllAccounts(): List<UserAccount> = listOfNotNull(_active.value)
        override fun saveOrUpdateAccount(account: UserAccount) { _active.value = account }
        override fun switchAccount(uid: String): Boolean = false
        override fun removeAccount(uid: String): UserAccount? = null
        override fun clearAllAccounts() { _active.value = null }
        override fun getDefaultAccountUid(): String? = null
        override fun setDefaultAccountUid(uid: String?) {}
    }

    @Test
    fun legacySettingsMigrateOnceAndProfilesStayIsolatedWhileStoragePathsStayShared() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        context.dataStore.edit {
            it.clear()
            it[intPreferencesKey("crossfade_seconds")] = 9
            it[stringPreferencesKey("theme_mode")] = AppThemeMode.LIGHT.name
            it[booleanPreferencesKey("car_autoplayer")] = true
            it[booleanPreferencesKey("car_keep_screen_on")] = false
            it[stringPreferencesKey("car_swipe_action")] = CarSwipeAction.SEEK.name
            it[booleanPreferencesKey("downloads_on_usb")] = true
            it[stringPreferencesKey("usb_folder")] = "content://usb/tree/1"
            it[booleanPreferencesKey("auto_check_updates")] = false
        }

        val accA = UserAccount(uid = "1001", login = "alice", token = "t1", hasPlus = true, plusCheckedAt = 1L)
        val accB = UserAccount(uid = "2002", login = "bob", token = "t2", hasPlus = true, plusCheckedAt = 1L)
        val auth = SwitchableAuth(accA)

        val settings = SettingsRepositoryImpl(context, auth)
        val eq = AppEqualizer(context, auth)
        val radio = RadioRepository(context, auth)

        // Legacy values migrated seamlessly to first active account (1001)
        assertEquals(9, settings.crossfadeSeconds.first())
        assertEquals(AppThemeMode.LIGHT, settings.themeMode.first())
        assertTrue(settings.carAutoplayer.first())
        assertFalse(settings.carKeepScreenOn.first())
        assertEquals(CarSwipeAction.SEEK, settings.carSwipeAction.first())
        assertEquals(true, settings.downloadsOnUsb.first())
        assertEquals("content://usb/tree/1", settings.usbFolder.first())

        eq.setEnabled(true)
        eq.setGain(0, 4.5f)
        radio.addFavorite("frisky")
        radio.setLastStation("frisky")

        // Switch to account B: profile settings revert to defaults, device paths stay shared
        auth.setActive(accB)
        assertEquals(3, settings.crossfadeSeconds.first())
        assertEquals(AppThemeMode.DARK, settings.themeMode.first())
        assertFalse(settings.carAutoplayer.first())
        assertTrue(settings.carKeepScreenOn.first())
        assertEquals(CarSwipeAction.CHANGE_TRACK, settings.carSwipeAction.first())
        assertFalse(withTimeout(2_000L) { eq.state.first { !it.settings.enabled } }.settings.enabled)
        assertEquals(emptySet<String>(), radio.favoriteStationIds.first())
        assertEquals(null, radio.lastStationId.first())

        // Shared storage & update keys must NOT change per profile
        assertEquals(true, settings.downloadsOnUsb.first())
        assertEquals("content://usb/tree/1", settings.usbFolder.first())
        assertEquals(false, settings.autoCheckUpdates.first())

        // Configure B independently
        settings.setCrossfadeSeconds(0)
        settings.setPreferredGenres(setOf("rock", "electronics"))
        eq.setEnabled(true)
        eq.setGain(0, -3.0f)
        radio.addFavorite("radius_fm")

        // Clear profile B and verify A is untouched and shared keys remain
        settings.clearProfileSettings(accB.uid)
        eq.clearProfile(accB.uid)
        radio.clearProfile(accB.uid)

        auth.setActive(accA)
        assertEquals(9, settings.crossfadeSeconds.first())
        assertEquals(AppThemeMode.LIGHT, settings.themeMode.first())
        val restoredGain = withTimeout(2_000L) { eq.state.first { it.settings.enabled } }.settings.gains[0]
        assertEquals(4.5f, restoredGain, 0.01f)
        assertTrue("frisky" in radio.favoriteStationIds.first())
        assertEquals("content://usb/tree/1", settings.usbFolder.first())
    }
}
