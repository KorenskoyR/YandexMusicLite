package com.korenskoy.yandexmusic.data.repository

import com.korenskoy.yandexmusic.domain.model.CarLayout
import com.korenskoy.yandexmusic.domain.model.MiniOnWave
import com.korenskoy.yandexmusic.domain.model.CarUnderCover
import com.korenskoy.yandexmusic.domain.model.StartPage
import com.korenskoy.yandexmusic.domain.model.StartMusic
import com.korenskoy.yandexmusic.domain.model.AnimationMode
import com.korenskoy.yandexmusic.domain.model.AppThemeMode
import com.korenskoy.yandexmusic.domain.model.ThemePolicy
import com.korenskoy.yandexmusic.domain.model.ThemeScheduleType
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject

val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

class SettingsRepositoryImpl @Inject constructor(
    private val context: Context
) : SettingsRepository {

    private val DARK_THEME_KEY = booleanPreferencesKey("dark_theme")
    private val AUTO_DOWNLOAD_KEY = booleanPreferencesKey("auto_download_liked")
    private val ROAD_RESERVE_MB_KEY = androidx.datastore.preferences.core.intPreferencesKey("road_reserve_mb")
    private val CROSSFADE_SECONDS_KEY = androidx.datastore.preferences.core.intPreferencesKey("crossfade_seconds")

    override val isDarkTheme: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[DARK_THEME_KEY] ?: true
    }

    override val roadReserveMb: Flow<Int> = context.dataStore.data.map { prefs ->
        prefs[ROAD_RESERVE_MB_KEY] ?: SettingsRepository.DEFAULT_ROAD_RESERVE_MB
    }

    override val autoDownloadLikedTracks: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[AUTO_DOWNLOAD_KEY] ?: false
    }

    override val crossfadeSeconds: Flow<Int> = context.dataStore.data.map { prefs ->
        prefs[CROSSFADE_SECONDS_KEY] ?: SettingsRepository.DEFAULT_CROSSFADE_SECONDS
    }

    private val STEERING_WHEEL_ON_LEFT_KEY = booleanPreferencesKey("steering_wheel_on_left")
    override val steeringWheelOnLeft: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[STEERING_WHEEL_ON_LEFT_KEY] ?: SettingsRepository.DEFAULT_STEERING_WHEEL_ON_LEFT
    }

    override suspend fun setSteeringWheelOnLeft(onLeft: Boolean) {
        context.dataStore.edit { prefs -> prefs[STEERING_WHEEL_ON_LEFT_KEY] = onLeft }
    }

    private val UI_SCALE_AUTO_KEY = booleanPreferencesKey("ui_scale_auto")
    override val uiScaleAuto: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[UI_SCALE_AUTO_KEY] ?: SettingsRepository.DEFAULT_UI_SCALE_AUTO
    }

    override suspend fun setUiScaleAuto(enabled: Boolean) {
        context.dataStore.edit { prefs -> prefs[UI_SCALE_AUTO_KEY] = enabled }
    }

    private val UI_SCALE_MANUAL_KEY = floatPreferencesKey("ui_scale_manual")
    override val uiScaleManual: Flow<Float> = context.dataStore.data.map { prefs ->
        (prefs[UI_SCALE_MANUAL_KEY] ?: SettingsRepository.DEFAULT_UI_SCALE)
            .coerceIn(SettingsRepository.MIN_UI_SCALE, SettingsRepository.MAX_UI_SCALE)
    }

    override suspend fun setUiScaleManual(scale: Float) {
        context.dataStore.edit { prefs ->
            prefs[UI_SCALE_MANUAL_KEY] = scale.coerceIn(SettingsRepository.MIN_UI_SCALE, SettingsRepository.MAX_UI_SCALE)
        }
    }

    private val SKIPPED_UPDATE_KEY = stringPreferencesKey("skipped_update_version")
    override val skippedUpdateVersion: Flow<String?> = context.dataStore.data.map { prefs -> prefs[SKIPPED_UPDATE_KEY] }

    override suspend fun setSkippedUpdateVersion(version: String?) {
        context.dataStore.edit { prefs ->
            if (version == null) prefs.remove(SKIPPED_UPDATE_KEY) else prefs[SKIPPED_UPDATE_KEY] = version
        }
    }

    override suspend fun setCrossfadeSeconds(seconds: Int) {
        context.dataStore.edit { prefs ->
            prefs[CROSSFADE_SECONDS_KEY] = seconds.coerceIn(0, SettingsRepository.MAX_CROSSFADE_SECONDS)
        }
    }

    override suspend fun setDarkTheme(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[DARK_THEME_KEY] = enabled
        }
    }

    private val COMPATIBLE_SOUND_KEY = booleanPreferencesKey("compatible_sound")
    override val compatibleSound: Flow<Boolean?> = context.dataStore.data.map { prefs -> prefs[COMPATIBLE_SOUND_KEY] }

    override suspend fun setCompatibleSound(enabled: Boolean) {
        context.dataStore.edit { prefs -> prefs[COMPATIBLE_SOUND_KEY] = enabled }
    }

    override suspend fun setRoadReserveMb(megabytes: Int) {
        context.dataStore.edit { prefs ->
            prefs[ROAD_RESERVE_MB_KEY] = megabytes
        }
    }

    override suspend fun setAutoDownloadLikedTracks(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[AUTO_DOWNLOAD_KEY] = enabled
        }
    }

    private fun bool(name: String, default: Boolean): Pair<Flow<Boolean>, suspend (Boolean) -> Unit> {
        val key = booleanPreferencesKey(name)
        return context.dataStore.data.map { it[key] ?: default } to { value -> context.dataStore.edit { it[key] = value } }
    }

    private inline fun <reified E : Enum<E>> choice(name: String, default: E): Pair<Flow<E>, suspend (E) -> Unit> {
        val key = stringPreferencesKey(name)
        return context.dataStore.data.map { prefs -> enumValues<E>().firstOrNull { it.name == prefs[key] } ?: default } to
            { value -> context.dataStore.edit { it[key] = value.name } }
    }

    private val startMusicPref = choice("start_music", StartMusic.OFF)
    override val startMusic = startMusicPref.first
    override suspend fun setStartMusic(value: StartMusic) = startMusicPref.second(value)

    private val startPagePref = choice("start_page", StartPage.WAVE)
    override val startPage = startPagePref.first
    override suspend fun setStartPage(value: StartPage) = startPagePref.second(value)

    private val LAST_TAB_KEY = stringPreferencesKey("last_tab")
    override val lastTab: Flow<String?> = context.dataStore.data.map { it[LAST_TAB_KEY] }
    override suspend fun setLastTab(route: String) {
        context.dataStore.edit { it[LAST_TAB_KEY] = route }
    }

    private val expandPlayerPref = bool("expand_player_on_play", false)
    override val expandPlayerOnPlay = expandPlayerPref.first
    override suspend fun setExpandPlayerOnPlay(enabled: Boolean) = expandPlayerPref.second(enabled)

    private val swipeToClosePref = bool("swipe_to_close_mini_player", true)
    override val swipeToCloseMiniPlayer = swipeToClosePref.first
    override suspend fun setSwipeToCloseMiniPlayer(enabled: Boolean) = swipeToClosePref.second(enabled)

    private val carClockPref = bool("car_clock", true)
    override val carClock = carClockPref.first
    override suspend fun setCarClock(enabled: Boolean) = carClockPref.second(enabled)

    private val carUnderCoverPref = choice("car_under_cover", CarUnderCover.QUEUE)
    override val carUnderCover = carUnderCoverPref.first
    override suspend fun setCarUnderCover(value: CarUnderCover) = carUnderCoverPref.second(value)

    private val carLayoutPref = choice("car_layout", CarLayout.AUTO)
    override val carLayout = carLayoutPref.first
    override suspend fun setCarLayout(value: CarLayout) = carLayoutPref.second(value)

    private val animationPref = choice("animation_mode", AnimationMode.AUTO)
    override val animationMode = animationPref.first
    override suspend fun setAnimationMode(value: AnimationMode) = animationPref.second(value)

    private val miniOnWavePref = choice("mini_on_wave", MiniOnWave.LANDSCAPE)
    override val miniOnWave = miniOnWavePref.first
    override suspend fun setMiniOnWave(value: MiniOnWave) = miniOnWavePref.second(value)

    private val normalizePref = bool("normalize_volume", false)
    override val normalizeVolume = normalizePref.first
    override suspend fun setNormalizeVolume(enabled: Boolean) = normalizePref.second(enabled)

    private val bluetoothPref = bool("bluetooth_autoplay", false)
    override val bluetoothAutoplay = bluetoothPref.first
    override suspend fun setBluetoothAutoplay(enabled: Boolean) = bluetoothPref.second(enabled)

    private val reserveOnDrivePref = bool("road_reserve_on_drive", false)
    override val roadReserveOnDrive = reserveOnDrivePref.first
    override suspend fun setRoadReserveOnDrive(onDrive: Boolean) = reserveOnDrivePref.second(onDrive)

    private val autoStartPref = bool("auto_start_with_device", false)
    override val autoStartWithDevice = autoStartPref.first
    override suspend fun setAutoStartWithDevice(enabled: Boolean) = autoStartPref.second(enabled)

    private val explicitPref = bool("skip_explicit", false)
    override val skipExplicit = explicitPref.first
    override suspend fun setSkipExplicit(enabled: Boolean) = explicitPref.second(enabled)

    private val aiPref = bool("skip_ai", false)
    override val skipAi = aiPref.first
    override suspend fun setSkipAi(enabled: Boolean) = aiPref.second(enabled)

    private val smoothPref = bool("smooth_playback", true)
    override val smoothPlayback = smoothPref.first
    override suspend fun setSmoothPlayback(enabled: Boolean) = smoothPref.second(enabled)

    private val sdCardPref = bool("downloads_on_sd_card", false)
    override val downloadsOnSdCard = sdCardPref.first
    override suspend fun setDownloadsOnSdCard(enabled: Boolean) = sdCardPref.second(enabled)

    private val usbPref = bool("downloads_on_usb", false)
    override val downloadsOnUsb = usbPref.first
    override suspend fun setDownloadsOnUsb(enabled: Boolean) = usbPref.second(enabled)

    private val USB_FOLDER_KEY = stringPreferencesKey("usb_folder")
    override val usbFolder: Flow<String?> = context.dataStore.data.map { it[USB_FOLDER_KEY] }
    override suspend fun setUsbFolder(uri: String?) {
        context.dataStore.edit { if (uri == null) it.remove(USB_FOLDER_KEY) else it[USB_FOLDER_KEY] = uri }
    }

    private val CARD_ROOT_KEY = stringPreferencesKey("card_root")
    override val cardRoot: Flow<String?> = context.dataStore.data.map { it[CARD_ROOT_KEY] }
    override suspend fun setCardRoot(path: String?) {
        context.dataStore.edit { if (path == null) it.remove(CARD_ROOT_KEY) else it[CARD_ROOT_KEY] = path }
    }

    private val autoCheckUpdatesPref = bool("auto_check_updates", SettingsRepository.DEFAULT_AUTO_CHECK_UPDATES)
    override val autoCheckUpdates = autoCheckUpdatesPref.first
    override suspend fun setAutoCheckUpdates(enabled: Boolean) = autoCheckUpdatesPref.second(enabled)

    private val themeModePref = choice("theme_mode", AppThemeMode.DARK)
    override val themeMode = themeModePref.first
    override suspend fun setThemeMode(mode: AppThemeMode) = themeModePref.second(mode)

    private val themeSchedulePref = choice("theme_schedule_type", ThemeScheduleType.CUSTOM)
    override val themeScheduleType = themeSchedulePref.first
    override suspend fun setThemeScheduleType(type: ThemeScheduleType) = themeSchedulePref.second(type)

    private val THEME_LIGHT_MIN_KEY = intPreferencesKey("theme_light_minutes")
    override val themeLightMinutes: Flow<Int> = context.dataStore.data.map {
        (it[THEME_LIGHT_MIN_KEY] ?: ThemePolicy.DEFAULT_LIGHT_MINUTES).coerceIn(0, 24 * 60 - 1)
    }
    override suspend fun setThemeLightMinutes(minutes: Int) {
        context.dataStore.edit { it[THEME_LIGHT_MIN_KEY] = minutes.coerceIn(0, 24 * 60 - 1) }
    }

    private val THEME_DARK_MIN_KEY = intPreferencesKey("theme_dark_minutes")
    override val themeDarkMinutes: Flow<Int> = context.dataStore.data.map {
        (it[THEME_DARK_MIN_KEY] ?: ThemePolicy.DEFAULT_DARK_MINUTES).coerceIn(0, 24 * 60 - 1)
    }
    override suspend fun setThemeDarkMinutes(minutes: Int) {
        context.dataStore.edit { it[THEME_DARK_MIN_KEY] = minutes.coerceIn(0, 24 * 60 - 1) }
    }

    private fun intPref(name: String, default: Int, min: Int, max: Int): Pair<Flow<Int>, suspend (Int) -> Unit> {
        val key = intPreferencesKey(name)
        return context.dataStore.data.map { (it[key] ?: default).coerceIn(min, max) } to
            { value -> context.dataStore.edit { it[key] = value.coerceIn(min, max) } }
    }

    private val fullscreenPref = bool("fullscreen_mode", false)
    override val fullscreenMode = fullscreenPref.first
    override suspend fun setFullscreenMode(enabled: Boolean) = fullscreenPref.second(enabled)

    private val pauseOnHuSleepPref = bool("pause_on_hu_sleep", true)
    override val pauseOnHeadUnitSleep = pauseOnHuSleepPref.first
    override suspend fun setPauseOnHeadUnitSleep(enabled: Boolean) = pauseOnHuSleepPref.second(enabled)

    private val shufflePinnedPref = bool("shuffle_pinned", false)
    override val shufflePinned = shufflePinnedPref.first
    override suspend fun setShufflePinned(enabled: Boolean) = shufflePinnedPref.second(enabled)

    private val censorBypassPref = bool("censor_bypass_enabled", true)
    override val censorBypassEnabled = censorBypassPref.first
    override suspend fun setCensorBypassEnabled(enabled: Boolean) = censorBypassPref.second(enabled)

    private val safeLeftPref = intPref("safe_inset_left_dp", 0, 0, SettingsRepository.MAX_SAFE_INSET_DP)
    override val safeInsetLeftDp = safeLeftPref.first
    override suspend fun setSafeInsetLeftDp(dp: Int) = safeLeftPref.second(dp)

    private val safeRightPref = intPref("safe_inset_right_dp", 0, 0, SettingsRepository.MAX_SAFE_INSET_DP)
    override val safeInsetRightDp = safeRightPref.first
    override suspend fun setSafeInsetRightDp(dp: Int) = safeRightPref.second(dp)

    private val safeTopPref = intPref("safe_inset_top_dp", 0, 0, SettingsRepository.MAX_SAFE_INSET_DP)
    override val safeInsetTopDp = safeTopPref.first
    override suspend fun setSafeInsetTopDp(dp: Int) = safeTopPref.second(dp)

    private val safeBottomPref = intPref("safe_inset_bottom_dp", 0, 0, SettingsRepository.MAX_SAFE_INSET_DP)
    override val safeInsetBottomDp = safeBottomPref.first
    override suspend fun setSafeInsetBottomDp(dp: Int) = safeBottomPref.second(dp)
}
