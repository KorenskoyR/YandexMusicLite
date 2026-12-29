package com.korenskoy.yandexmusic.data.settings

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.player.AppEqualizer
import com.korenskoy.yandexmusic.data.player.CodecPolicy
import com.korenskoy.yandexmusic.data.player.SoundMode
import com.korenskoy.yandexmusic.data.player.SoundQuality
import com.korenskoy.yandexmusic.data.repository.RadioRepository
import com.korenskoy.yandexmusic.data.repository.SettingsRepositoryImpl
import com.korenskoy.yandexmusic.domain.model.AppThemeMode
import com.korenskoy.yandexmusic.domain.model.CarLayout
import com.korenskoy.yandexmusic.domain.model.StartMusic
import com.korenskoy.yandexmusic.domain.model.StartPage
import com.korenskoy.yandexmusic.domain.repository.ProfileNavigation
import com.korenskoy.yandexmusic.domain.repository.SafeInsets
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
import org.junit.Rule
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
    @get:Rule val preferences = SettingsStoreRule()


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
    fun upgrade1178KeepsTheLegacyStartPageVolumePolicyAndExactSafeInsetsForEachProfile() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val driver = UserAccount(uid = "7101", token = "test")
        val passenger = UserAccount(uid = "7102", token = "test")
        val auth = SwitchableAuth(driver)
        preferences.store.edit { prefs ->
            prefs.clear()
            prefs[booleanPreferencesKey("profile_migration_done_v1173")] = true
            prefs[booleanPreferencesKey("sound_quality_migrated_v1176")] = true
            prefs[booleanPreferencesKey("u_7101__hide_car_tab")] = true
            prefs[booleanPreferencesKey("u_7101__normalize_volume")] = true
            prefs[intPreferencesKey("u_7101__crossfade_seconds")] = 4
            prefs[intPreferencesKey("u_7101__safe_inset_left_dp")] = 974
            prefs[stringPreferencesKey("u_7101__start_page")] = "CAR"
            prefs[stringPreferencesKey("u_7101__start_music")] = "OFF"
            prefs[stringPreferencesKey("u_7101__last_tab")] = "LIBRARY"
            prefs[stringPreferencesKey("u_7101__car_layout")] = "THREE"
            prefs[stringPreferencesKey("u_7102__start_page")] = "LAST"
            prefs[stringPreferencesKey("u_7102__start_music")] = "CONTINUE"
            prefs[intPreferencesKey("u_7102__safe_inset_left_dp")] = 37
            prefs[intPreferencesKey("u_7102__safe_inset_right_dp")] = 93
            prefs[intPreferencesKey("u_7102__safe_inset_bottom_dp")] = 2
        }
        val repo = SettingsRepositoryImpl(preferences.store, auth)
        val classic = ProfileNavigation("7101", carOnly = false, hiddenCarTab = true,
            sourceBar = true, start = StartPage.CAR, last = "LIBRARY")
        assertEquals(classic, repo.navigation.first())
        assertEquals(CarLayout.THREE, repo.carLayout.first())
        assertEquals(SafeInsets.LiAuto, repo.safeInsets.first())
        repo.setCarOnlyMode(true)
        assertTrue("Settings must be written in this test directory", context.preferencesDataStoreFile("settings").isFile)
        repo.setCarSourceBar(false)
        repo.setSafeInsets(SafeInsets(971, 1207, -1, 3))

        auth.setActive(passenger)
        assertEquals(ProfileNavigation("7102", carOnly = false, hiddenCarTab = false,
            sourceBar = true, start = StartPage.LAST, last = null), repo.navigation.first())
        assertEquals(StartMusic.CONTINUE, repo.startMusic.first())
        assertEquals(SafeInsets(37, 93, 0, 2), repo.safeInsets.first())

        auth.setActive(driver)
        preferences.reopen()
        val reopened = SettingsRepositoryImpl(preferences.store, auth)
        assertEquals(classic.copy(carOnly = true, sourceBar = false), reopened.navigation.first())
        assertEquals(StartMusic.OFF, reopened.startMusic.first())
        assertTrue(reopened.normalizeVolume.first())
        assertEquals(4, reopened.crossfadeSeconds.first())
        assertEquals(SafeInsets(971, 1200, 0, 3), reopened.safeInsets.first())
        reopened.setCarOnlyMode(false)
        reopened.setHideCarTab(false)
        assertEquals(classic.copy(hiddenCarTab = false, sourceBar = false), reopened.navigation.first())
    }

    @Test
    fun crossfadeSurvivesColdReadsForTwoProfilesAndChangesToCodecChoices() = runBlocking {
        val driver = UserAccount(uid = "7101", token = "test")
        val passenger = UserAccount(uid = "7102", token = "test")
        val auth = SwitchableAuth(driver)
        for (seconds in listOf(0, 1, 7, 12)) {
            val settings = SettingsRepositoryImpl(preferences.store, auth)
            settings.setCrossfadeSeconds(seconds)
            settings.setCompatibleSound(seconds == 0)
            settings.setExcludeAac(seconds == 12)
            auth.setActive(passenger)
            settings.setCrossfadeSeconds(5)

            preferences.reopen()
            val cold = SettingsRepositoryImpl(preferences.store, auth)
            assertEquals(5, cold.crossfadeSeconds.first())
            auth.setActive(driver)
            assertEquals(seconds, cold.crossfadeSeconds.first())
            assertEquals(seconds == 0, cold.codecPreferences.first().excludeFlac)
            assertEquals(seconds == 12, cold.codecPreferences.first().excludeAac)
        }
    }

    @Test
    fun codecExclusionsAreOneProfileSnapshotAndPreserveExplicitLegacyChoices() = runBlocking {
        val first = UserAccount(uid = "1101", token = "test")
        val second = UserAccount(uid = "2202", token = "test")
        val auth = SwitchableAuth(first)
        preferences.store.edit {
            it.clear()
            it[booleanPreferencesKey("compatible_sound")] = true
            it[booleanPreferencesKey("u_2202__compatible_sound")] = false
        }
        val settings = SettingsRepositoryImpl(preferences.store, auth)
        val mode = SoundMode(settings, preferences.scope)
        assertEquals(CodecPolicy(excludeFlac = true), mode.selectedCodecs())
        settings.setExcludeAac(true)
        assertEquals(CodecPolicy(true, true), mode.selectedCodecs())
        auth.setActive(second)
        assertEquals(CodecPolicy(false, false), mode.selectedCodecs())
        settings.setExcludeAac(true)
        assertEquals(CodecPolicy(false, true), mode.selectedCodecs())
        auth.setActive(first)
        val reopened = SoundMode(SettingsRepositoryImpl(preferences.store, auth), preferences.scope)
        assertEquals(CodecPolicy(true, true), reopened.selectedCodecs())
        settings.setCompatibleSound(false)
        assertEquals(CodecPolicy(false, true), reopened.selectedCodecs())
        auth.setActive(UserAccount(uid = "3303", token = "test"))
        assertEquals(null, settings.codecPreferences.first().excludeFlac)
        assertFalse(settings.codecPreferences.first().excludeAac)
    }

    @Test
    fun profileQualityMigrationIsIdempotentAndCompatibilityIsIndependent() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val old = UserAccount(uid = "1101", token = "test")
        val economy = UserAccount(uid = "2202", token = "test")
        val fresh = UserAccount(uid = "3303", token = "test")
        val auth = SwitchableAuth(old)
        preferences.store.edit {
            it.clear()
            it[booleanPreferencesKey("profile_migration_done_v1173")] = true
            it[booleanPreferencesKey("u_2202__economy_sound")] = true
            it[booleanPreferencesKey("u_2202__compatible_sound")] = true
        }
        val settings = SettingsRepositoryImpl(preferences.store, auth)
        assertEquals(SoundQuality.EXCELLENT, settings.soundQuality.first())
        assertEquals(null, settings.compatibleSound.first())
        val mode = SoundMode(settings, preferences.scope)
        auth.setActive(economy)
        assertEquals(SoundQuality.ECONOMY, mode.selectedQuality())
        assertTrue(mode.isCompatible())
        assertTrue(withTimeout(2_000) { mode.economy.first { it } })
        auth.setActive(fresh)
        settings.setCrossfadeSeconds(5)
        assertTrue("Settings must be written in this test directory", context.preferencesDataStoreFile("settings").isFile)
        assertEquals(SoundQuality.AUTO, settings.soundQuality.first())
        assertEquals(null, settings.compatibleSound.first())
        for (quality in SoundQuality.entries) {
            settings.setSoundQuality(quality)
            for (compatible in listOf(true, false)) {
                settings.setCompatibleSound(compatible)
                assertEquals(quality, mode.selectedQuality())
                assertEquals(compatible, mode.isCompatible())
                assertEquals(quality == SoundQuality.ECONOMY, settings.economySound.first())
            }
        }
        auth.setActive(economy)
        settings.setSoundQuality(SoundQuality.OPTIMAL)
        settings.setEconomySound(false)
        val reopened = SettingsRepositoryImpl(preferences.store, auth)
        assertEquals(SoundQuality.OPTIMAL, reopened.soundQuality.first())
        assertEquals(SoundQuality.OPTIMAL, withTimeout(2_000) { mode.quality.first { it == SoundQuality.OPTIMAL } })
        assertEquals(true, reopened.compatibleSound.first())
        auth.setActive(old)
        assertEquals(SoundQuality.EXCELLENT, reopened.soundQuality.first())
        auth.setActive(fresh)
        assertEquals(SoundQuality.ECONOMY, reopened.soundQuality.first())
        assertEquals(false, reopened.compatibleSound.first())
    }

    @Test
    fun provisionalQualityFollowsUidAndAnExistingDestinationWins() = runBlocking {
        preferences.store.edit { it.clear() }
        val provisional = UserAccount(uid = "me", token = "test")
        val actual = UserAccount(uid = "4123", token = "test")
        val auth = SwitchableAuth(provisional)
        val settings = SettingsRepositoryImpl(preferences.store, auth)
        assertEquals(SoundQuality.AUTO, settings.soundQuality.first())
        settings.setSoundQuality(SoundQuality.OPTIMAL)
        settings.migrateProfile(provisional.uid, actual.uid)
        auth.setActive(actual)
        assertEquals(SoundQuality.OPTIMAL, settings.soundQuality.first())
        auth.setActive(provisional)
        assertEquals(SoundQuality.AUTO, settings.soundQuality.first())
        settings.setSoundQuality(SoundQuality.ECONOMY)
        settings.migrateProfile(provisional.uid, actual.uid)
        auth.setActive(actual)
        assertEquals(SoundQuality.OPTIMAL, settings.soundQuality.first())
        settings.clearProfileSettings(actual.uid)
        assertEquals(SoundQuality.AUTO, settings.soundQuality.first())
    }

    @Test
    fun legacySettingsMigrateOnceAndProfilesStayIsolatedWhileStoragePathsStayShared() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        preferences.store.edit {
            it.clear()
            it[intPreferencesKey("crossfade_seconds")] = 9
            it[stringPreferencesKey("theme_mode")] = AppThemeMode.LIGHT.name
            it[booleanPreferencesKey("downloads_on_usb")] = true
            it[stringPreferencesKey("usb_folder")] = "content://usb/tree/1"
            it[booleanPreferencesKey("auto_check_updates")] = false
        }

        val accA = UserAccount(uid = "1001", login = "alice", token = "t1", hasPlus = true, plusCheckedAt = 1L)
        val accB = UserAccount(uid = "2002", login = "bob", token = "t2", hasPlus = true, plusCheckedAt = 1L)
        val auth = SwitchableAuth(accA)

        val settings = SettingsRepositoryImpl(preferences.store, auth)
        val eq = AppEqualizer(context, auth)
        val radio = RadioRepository(context, auth)

        // Legacy values migrated seamlessly to first active account (1001)
        assertEquals(9, settings.crossfadeSeconds.first())
        assertEquals(SoundQuality.EXCELLENT, settings.soundQuality.first())
        assertEquals(AppThemeMode.LIGHT, settings.themeMode.first())
        assertEquals(true, settings.downloadsOnUsb.first())
        assertEquals("content://usb/tree/1", settings.usbFolder.first())

        eq.setEnabled(true)
        eq.setGain(0, 4.5f)
        radio.addFavorite("frisky")
        radio.setLastStation("frisky")

        // Switch to account B: profile settings revert to defaults, device paths stay shared
        auth.setActive(accB)
        assertEquals(3, settings.crossfadeSeconds.first())
        assertEquals(SoundQuality.AUTO, settings.soundQuality.first())
        assertEquals(AppThemeMode.DARK, settings.themeMode.first())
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
