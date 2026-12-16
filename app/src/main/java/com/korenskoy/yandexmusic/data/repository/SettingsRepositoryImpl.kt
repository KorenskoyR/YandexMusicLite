package com.korenskoy.yandexmusic.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.korenskoy.yandexmusic.domain.model.AnimationMode
import com.korenskoy.yandexmusic.domain.model.AppThemeMode
import com.korenskoy.yandexmusic.domain.model.AutoStartMode
import com.korenskoy.yandexmusic.domain.model.CarLayout
import com.korenskoy.yandexmusic.domain.model.CarSwipeAction
import com.korenskoy.yandexmusic.domain.model.CarUnderCover
import com.korenskoy.yandexmusic.domain.model.MiniOnWave
import com.korenskoy.yandexmusic.domain.model.StartMusic
import com.korenskoy.yandexmusic.domain.model.StartPage
import com.korenskoy.yandexmusic.domain.model.ThemePolicy
import com.korenskoy.yandexmusic.domain.model.ThemeScheduleType
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsRepositoryImpl(
    private val context: Context,
    private val authRepository: AuthRepository? = null
) : SettingsRepository {

    private val migrationMutex = Mutex()
    @Volatile
    private var legacyMigrationChecked = false

    private fun currentUid(): String =
        authRepository?.getActiveAccount()?.uid?.takeIf { it.isNotBlank() } ?: DEFAULT_UID

    private val activeUidFlow: Flow<String> = (authRepository?.activeAccount?.map {
        it?.uid?.takeIf { uid -> uid.isNotBlank() } ?: DEFAULT_UID
    } ?: flowOf(DEFAULT_UID)).distinctUntilChanged()

    private fun profilePrefix(uid: String): String = "u_${uid}__"

    private suspend fun ensureMigrated(uid: String) {
        if (!UserAccount.isRealUid(uid) || legacyMigrationChecked) return
        val prefs = context.dataStore.data.first()
        if (prefs[MIGRATED_KEY] == true) {
            legacyMigrationChecked = true
            return
        }
        migrationMutex.withLock {
            val latest = context.dataStore.data.first()
            if (latest[MIGRATED_KEY] == true) {
                legacyMigrationChecked = true
                return@withLock
            }
            context.dataStore.edit { editable ->
                if (editable[MIGRATED_KEY] == true) return@edit
                val prefix = profilePrefix(uid)
                val legacyDark = editable[booleanPreferencesKey("dark_theme")]
                val legacyAutoStart = editable[booleanPreferencesKey("auto_start_with_device")]
                val themeModeKey = stringPreferencesKey(prefix + "theme_mode")
                val autoStartModeKey = stringPreferencesKey(prefix + "auto_start_mode")
                for (name in PROFILE_BOOL_KEYS) {
                    val legacy = booleanPreferencesKey(name)
                    val value = editable[legacy] ?: continue
                    val target = booleanPreferencesKey(prefix + name)
                    if (editable[target] == null) editable[target] = value
                    editable.remove(legacy)
                }
                for (name in PROFILE_INT_KEYS) {
                    val legacy = intPreferencesKey(name)
                    val value = editable[legacy] ?: continue
                    val target = intPreferencesKey(prefix + name)
                    if (editable[target] == null) editable[target] = value
                    editable.remove(legacy)
                }
                for (name in PROFILE_FLOAT_KEYS) {
                    val legacy = floatPreferencesKey(name)
                    val value = editable[legacy] ?: continue
                    val target = floatPreferencesKey(prefix + name)
                    if (editable[target] == null) editable[target] = value
                    editable.remove(legacy)
                }
                for (name in PROFILE_STRING_KEYS) {
                    val legacy = stringPreferencesKey(name)
                    val value = editable[legacy] ?: continue
                    val target = stringPreferencesKey(prefix + name)
                    if (editable[target] == null) editable[target] = value
                    editable.remove(legacy)
                }
                for (name in PROFILE_STRING_SET_KEYS) {
                    val legacy = stringSetPreferencesKey(name)
                    val value = editable[legacy] ?: continue
                    val target = stringSetPreferencesKey(prefix + name)
                    if (editable[target] == null) editable[target] = value
                    editable.remove(legacy)
                }
                // Preserve legacy light theme preference when theme_mode was never explicitly set (D8-20).
                if (legacyDark == false && editable[themeModeKey] == null) {
                    editable[themeModeKey] = AppThemeMode.LIGHT.name
                }
                if (legacyAutoStart == true && editable[autoStartModeKey] == null) {
                    editable[autoStartModeKey] = AutoStartMode.FOREGROUND.name
                }
                editable[MIGRATED_KEY] = true
            }
            legacyMigrationChecked = true
        }
    }

    private fun <T> profileFlow(reader: (Preferences, String) -> T): Flow<T> =
        activeUidFlow.flatMapLatest { uid ->
            ensureMigrated(uid)
            val prefix = profilePrefix(uid)
            context.dataStore.data.map { prefs -> reader(prefs, prefix) }
        }

    private fun profileBool(name: String, default: Boolean): Pair<Flow<Boolean>, suspend (Boolean) -> Unit> =
        profileFlow { prefs, prefix -> prefs[booleanPreferencesKey(prefix + name)] ?: default } to { value ->
            val uid = currentUid()
            ensureMigrated(uid)
            context.dataStore.edit { it[booleanPreferencesKey(profilePrefix(uid) + name)] = value }
        }

    private fun profileInt(name: String, default: Int, min: Int, max: Int): Pair<Flow<Int>, suspend (Int) -> Unit> =
        profileFlow { prefs, prefix -> (prefs[intPreferencesKey(prefix + name)] ?: default).coerceIn(min, max) } to { value ->
            val uid = currentUid()
            ensureMigrated(uid)
            context.dataStore.edit { it[intPreferencesKey(profilePrefix(uid) + name)] = value.coerceIn(min, max) }
        }

    private inline fun <reified E : Enum<E>> profileChoice(name: String, default: E): Pair<Flow<E>, suspend (E) -> Unit> =
        profileFlow { prefs, prefix ->
            val raw = prefs[stringPreferencesKey(prefix + name)]
            enumValues<E>().firstOrNull { it.name == raw } ?: default
        } to { value ->
            val uid = currentUid()
            ensureMigrated(uid)
            context.dataStore.edit { it[stringPreferencesKey(profilePrefix(uid) + name)] = value.name }
        }

    private fun globalBool(name: String, default: Boolean): Pair<Flow<Boolean>, suspend (Boolean) -> Unit> {
        val key = booleanPreferencesKey(name)
        return context.dataStore.data.map { it[key] ?: default } to { value -> context.dataStore.edit { it[key] = value } }
    }

    // --- Profile-scoped settings ---

    private val darkThemePref = profileBool("dark_theme", true)
    override val isDarkTheme = darkThemePref.first
    override suspend fun setDarkTheme(enabled: Boolean) = darkThemePref.second(enabled)

    private val autoDownloadPref = profileBool("auto_download_liked", false)
    override val autoDownloadLikedTracks = autoDownloadPref.first
    override suspend fun setAutoDownloadLikedTracks(enabled: Boolean) = autoDownloadPref.second(enabled)

    override val roadReserveMb: Flow<Int> = profileFlow { prefs, prefix ->
        prefs[intPreferencesKey(prefix + "road_reserve_mb")] ?: SettingsRepository.DEFAULT_ROAD_RESERVE_MB
    }

    override suspend fun setRoadReserveMb(megabytes: Int) {
        val uid = currentUid()
        ensureMigrated(uid)
        val clamped = megabytes.coerceAtLeast(0)
        context.dataStore.edit { prefs -> prefs[intPreferencesKey(profilePrefix(uid) + "road_reserve_mb")] = clamped }
    }

    private val crossfadePref = profileInt("crossfade_seconds", SettingsRepository.DEFAULT_CROSSFADE_SECONDS, 0, SettingsRepository.MAX_CROSSFADE_SECONDS)
    override val crossfadeSeconds = crossfadePref.first
    override suspend fun setCrossfadeSeconds(seconds: Int) = crossfadePref.second(seconds)

    private val steeringWheelPref = profileBool("steering_wheel_on_left", SettingsRepository.DEFAULT_STEERING_WHEEL_ON_LEFT)
    override val steeringWheelOnLeft = steeringWheelPref.first
    override suspend fun setSteeringWheelOnLeft(onLeft: Boolean) = steeringWheelPref.second(onLeft)

    private val uiScaleAutoPref = profileBool("ui_scale_auto", SettingsRepository.DEFAULT_UI_SCALE_AUTO)
    override val uiScaleAuto = uiScaleAutoPref.first
    override suspend fun setUiScaleAuto(enabled: Boolean) = uiScaleAutoPref.second(enabled)

    override val uiScaleManual: Flow<Float> = profileFlow { prefs, prefix ->
        (prefs[floatPreferencesKey(prefix + "ui_scale_manual")] ?: SettingsRepository.DEFAULT_UI_SCALE)
            .coerceIn(SettingsRepository.MIN_UI_SCALE, SettingsRepository.MAX_UI_SCALE)
    }

    override suspend fun setUiScaleManual(scale: Float) {
        val uid = currentUid()
        ensureMigrated(uid)
        context.dataStore.edit { prefs ->
            prefs[floatPreferencesKey(profilePrefix(uid) + "ui_scale_manual")] =
                scale.coerceIn(SettingsRepository.MIN_UI_SCALE, SettingsRepository.MAX_UI_SCALE)
        }
    }

    override val compatibleSound: Flow<Boolean?> = profileFlow { prefs, prefix ->
        prefs[booleanPreferencesKey(prefix + "compatible_sound")]
    }

    override suspend fun setCompatibleSound(enabled: Boolean) {
        val uid = currentUid()
        ensureMigrated(uid)
        context.dataStore.edit { prefs -> prefs[booleanPreferencesKey(profilePrefix(uid) + "compatible_sound")] = enabled }
    }

    private val startMusicPref = profileChoice("start_music", StartMusic.OFF)
    override val startMusic = startMusicPref.first
    override suspend fun setStartMusic(value: StartMusic) = startMusicPref.second(value)

    private val startPagePref = profileChoice("start_page", StartPage.WAVE)
    override val startPage = startPagePref.first
    override suspend fun setStartPage(value: StartPage) = startPagePref.second(value)

    override val lastTab: Flow<String?> = profileFlow { prefs, prefix ->
        prefs[stringPreferencesKey(prefix + "last_tab")]
    }

    override suspend fun setLastTab(route: String) {
        val uid = currentUid()
        ensureMigrated(uid)
        context.dataStore.edit { it[stringPreferencesKey(profilePrefix(uid) + "last_tab")] = route }
    }

    private val expandPlayerPref = profileBool("expand_player_on_play", false)
    override val expandPlayerOnPlay = expandPlayerPref.first
    override suspend fun setExpandPlayerOnPlay(enabled: Boolean) = expandPlayerPref.second(enabled)

    private val swipeToClosePref = profileBool("swipe_to_close_mini_player", true)
    override val swipeToCloseMiniPlayer = swipeToClosePref.first
    override suspend fun setSwipeToCloseMiniPlayer(enabled: Boolean) = swipeToClosePref.second(enabled)

    private val carClockPref = profileBool("car_clock", true)
    override val carClock = carClockPref.first
    override suspend fun setCarClock(enabled: Boolean) = carClockPref.second(enabled)

    private val carKeepScreenOnPref = profileBool("car_keep_screen_on", true)
    override val carKeepScreenOn = carKeepScreenOnPref.first
    override suspend fun setCarKeepScreenOn(enabled: Boolean) = carKeepScreenOnPref.second(enabled)

    private val carUnderCoverPref = profileChoice("car_under_cover", CarUnderCover.QUEUE)
    override val carUnderCover = carUnderCoverPref.first
    override suspend fun setCarUnderCover(value: CarUnderCover) = carUnderCoverPref.second(value)

    private val carLayoutPref = profileChoice("car_layout", CarLayout.AUTO)
    override val carLayout = carLayoutPref.first
    override suspend fun setCarLayout(value: CarLayout) = carLayoutPref.second(value)

    private val carAutoplayerPref = profileBool("car_autoplayer", false)
    override val carAutoplayer = carAutoplayerPref.first
    override suspend fun setCarAutoplayer(enabled: Boolean) = carAutoplayerPref.second(enabled)

    private val carSwipeActionPref = profileChoice("car_swipe_action", CarSwipeAction.CHANGE_TRACK)
    override val carSwipeAction = carSwipeActionPref.first
    override suspend fun setCarSwipeAction(value: CarSwipeAction) = carSwipeActionPref.second(value)

    private val animationPref = profileChoice("animation_mode", AnimationMode.AUTO)
    override val animationMode = animationPref.first
    override suspend fun setAnimationMode(value: AnimationMode) = animationPref.second(value)

    private val miniOnWavePref = profileChoice("mini_on_wave", MiniOnWave.LANDSCAPE)
    override val miniOnWave = miniOnWavePref.first
    override suspend fun setMiniOnWave(value: MiniOnWave) = miniOnWavePref.second(value)

    private val normalizePref = profileBool("normalize_volume", false)
    override val normalizeVolume = normalizePref.first
    override suspend fun setNormalizeVolume(enabled: Boolean) = normalizePref.second(enabled)

    private val bluetoothPref = profileBool("bluetooth_autoplay", false)
    override val bluetoothAutoplay = bluetoothPref.first
    override suspend fun setBluetoothAutoplay(enabled: Boolean) = bluetoothPref.second(enabled)

    override val autoStartMode: Flow<AutoStartMode> = profileFlow { prefs, prefix ->
        val raw = prefs[stringPreferencesKey(prefix + "auto_start_mode")]
        val parsed = AutoStartMode.entries.firstOrNull { it.name == raw }
        if (parsed != null) return@profileFlow parsed
        val legacy = prefs[booleanPreferencesKey(prefix + "auto_start_with_device")] ?: false
        if (legacy) AutoStartMode.FOREGROUND else AutoStartMode.OFF
    }

    override suspend fun setAutoStartMode(mode: AutoStartMode) {
        val uid = currentUid()
        ensureMigrated(uid)
        val prefix = profilePrefix(uid)
        context.dataStore.edit { editable ->
            editable[stringPreferencesKey(prefix + "auto_start_mode")] = mode.name
            editable[booleanPreferencesKey(prefix + "auto_start_with_device")] = mode != AutoStartMode.OFF
        }
    }

    override val autoStartWithDevice: Flow<Boolean> = autoStartMode.map { it != AutoStartMode.OFF }.distinctUntilChanged()

    override suspend fun setAutoStartWithDevice(enabled: Boolean) {
        val uid = currentUid()
        ensureMigrated(uid)
        val prefix = profilePrefix(uid)
        context.dataStore.edit { editable ->
            editable[booleanPreferencesKey(prefix + "auto_start_with_device")] = enabled
            val modeKey = stringPreferencesKey(prefix + "auto_start_mode")
            if (!enabled) {
                editable[modeKey] = AutoStartMode.OFF.name
            } else {
                val existing = editable[modeKey]?.let { name -> AutoStartMode.entries.firstOrNull { it.name == name } }
                if (existing == null || existing == AutoStartMode.OFF) {
                    editable[modeKey] = AutoStartMode.FOREGROUND.name
                }
            }
        }
    }

    private val explicitPref = profileBool("skip_explicit", false)
    override val skipExplicit = explicitPref.first
    override suspend fun setSkipExplicit(enabled: Boolean) = explicitPref.second(enabled)

    private val aiPref = profileBool("skip_ai", false)
    override val skipAi = aiPref.first
    override suspend fun setSkipAi(enabled: Boolean) = aiPref.second(enabled)

    private val smoothPref = profileBool("smooth_playback", true)
    override val smoothPlayback = smoothPref.first
    override suspend fun setSmoothPlayback(enabled: Boolean) = smoothPref.second(enabled)

    private val themeModePref = profileChoice("theme_mode", AppThemeMode.DARK)
    override val themeMode = themeModePref.first
    override suspend fun setThemeMode(mode: AppThemeMode) = themeModePref.second(mode)

    private val themeSchedulePref = profileChoice("theme_schedule_type", ThemeScheduleType.CUSTOM)
    override val themeScheduleType = themeSchedulePref.first
    override suspend fun setThemeScheduleType(type: ThemeScheduleType) = themeSchedulePref.second(type)

    private val themeLightMinPref = profileInt("theme_light_minutes", ThemePolicy.DEFAULT_LIGHT_MINUTES, 0, 24 * 60 - 1)
    override val themeLightMinutes = themeLightMinPref.first
    override suspend fun setThemeLightMinutes(minutes: Int) = themeLightMinPref.second(minutes)

    private val themeDarkMinPref = profileInt("theme_dark_minutes", ThemePolicy.DEFAULT_DARK_MINUTES, 0, 24 * 60 - 1)
    override val themeDarkMinutes = themeDarkMinPref.first
    override suspend fun setThemeDarkMinutes(minutes: Int) = themeDarkMinPref.second(minutes)

    private val fullscreenPref = profileBool("fullscreen_mode", false)
    override val fullscreenMode = fullscreenPref.first
    override suspend fun setFullscreenMode(enabled: Boolean) = fullscreenPref.second(enabled)

    private val pauseOnHuSleepPref = profileBool("pause_on_hu_sleep", true)
    override val pauseOnHeadUnitSleep = pauseOnHuSleepPref.first
    override suspend fun setPauseOnHeadUnitSleep(enabled: Boolean) = pauseOnHuSleepPref.second(enabled)

    private val shufflePinnedPref = profileBool("shuffle_pinned", false)
    override val shufflePinned = shufflePinnedPref.first
    override suspend fun setShufflePinned(enabled: Boolean) = shufflePinnedPref.second(enabled)

    private val censorBypassPref = profileBool("censor_bypass_enabled", true)
    override val censorBypassEnabled = censorBypassPref.first
    override suspend fun setCensorBypassEnabled(enabled: Boolean) = censorBypassPref.second(enabled)

    private val safeLeftPref = profileInt("safe_inset_left_dp", 0, 0, SettingsRepository.MAX_SAFE_INSET_DP)
    override val safeInsetLeftDp = safeLeftPref.first
    override suspend fun setSafeInsetLeftDp(dp: Int) = safeLeftPref.second(dp)

    private val safeRightPref = profileInt("safe_inset_right_dp", 0, 0, SettingsRepository.MAX_SAFE_INSET_DP)
    override val safeInsetRightDp = safeRightPref.first
    override suspend fun setSafeInsetRightDp(dp: Int) = safeRightPref.second(dp)

    private val safeTopPref = profileInt("safe_inset_top_dp", 0, 0, SettingsRepository.MAX_SAFE_INSET_DP)
    override val safeInsetTopDp = safeTopPref.first
    override suspend fun setSafeInsetTopDp(dp: Int) = safeTopPref.second(dp)

    private val safeBottomPref = profileInt("safe_inset_bottom_dp", 0, 0, SettingsRepository.MAX_SAFE_INSET_DP)
    override val safeInsetBottomDp = safeBottomPref.first
    override suspend fun setSafeInsetBottomDp(dp: Int) = safeBottomPref.second(dp)

    override val preferredGenres: Flow<Set<String>> = profileFlow { prefs, prefix ->
        prefs[stringSetPreferencesKey(prefix + "preferred_genres")] ?: emptySet()
    }

    override suspend fun setPreferredGenres(genres: Set<String>) {
        val uid = currentUid()
        ensureMigrated(uid)
        context.dataStore.edit { it[stringSetPreferencesKey(profilePrefix(uid) + "preferred_genres")] = genres }
    }

    override suspend fun clearProfileSettings(uid: String) {
        if (uid.isBlank()) return
        val prefix = profilePrefix(uid)
        context.dataStore.edit { prefs ->
            val keys = prefs.asMap().keys.filter { it.name.startsWith(prefix) }
            keys.forEach { prefs.remove(it) }
        }
    }

    override suspend fun migrateProfile(oldUid: String, newUid: String) {
        val invalid = oldUid.isBlank() || newUid.isBlank() || oldUid == newUid
        if (invalid || !UserAccount.isRealUid(newUid)) return
        ensureMigrated(newUid)
        val oldPrefix = profilePrefix(oldUid)
        val newPrefix = profilePrefix(newUid)
        context.dataStore.edit { editable ->
            copyAndRemoveProfileKeys(editable, oldPrefix, newPrefix)
        }
    }

    private fun copyAndRemoveProfileKeys(
        editable: androidx.datastore.preferences.core.MutablePreferences,
        oldPrefix: String,
        newPrefix: String
    ) {
        for (name in PROFILE_BOOL_KEYS) moveKey(editable, booleanPreferencesKey(oldPrefix + name), booleanPreferencesKey(newPrefix + name))
        for (name in PROFILE_INT_KEYS) moveKey(editable, intPreferencesKey(oldPrefix + name), intPreferencesKey(newPrefix + name))
        for (name in PROFILE_FLOAT_KEYS) moveKey(editable, floatPreferencesKey(oldPrefix + name), floatPreferencesKey(newPrefix + name))
        for (name in PROFILE_STRING_KEYS) moveKey(editable, stringPreferencesKey(oldPrefix + name), stringPreferencesKey(newPrefix + name))
        for (name in PROFILE_STRING_SET_KEYS) moveKey(editable, stringSetPreferencesKey(oldPrefix + name), stringSetPreferencesKey(newPrefix + name))
    }

    private fun <T> moveKey(
        editable: androidx.datastore.preferences.core.MutablePreferences,
        source: Preferences.Key<T>,
        target: Preferences.Key<T>
    ) {
        val value = editable[source] ?: return
        if (editable[target] == null) editable[target] = value
        editable.remove(source)
    }

    // --- Device-wide (shared) settings: physical SD / USB paths & app updates ---

    private val SKIPPED_UPDATE_KEY = stringPreferencesKey("skipped_update_version")
    override val skippedUpdateVersion: Flow<String?> = context.dataStore.data.map { prefs -> prefs[SKIPPED_UPDATE_KEY] }
    override suspend fun setSkippedUpdateVersion(version: String?) {
        context.dataStore.edit { prefs ->
            if (version == null) prefs.remove(SKIPPED_UPDATE_KEY) else prefs[SKIPPED_UPDATE_KEY] = version
        }
    }

    private val autoCheckUpdatesPref = globalBool("auto_check_updates", SettingsRepository.DEFAULT_AUTO_CHECK_UPDATES)
    override val autoCheckUpdates = autoCheckUpdatesPref.first
    override suspend fun setAutoCheckUpdates(enabled: Boolean) = autoCheckUpdatesPref.second(enabled)

    private val reserveOnDrivePref = globalBool("road_reserve_on_drive", false)
    override val roadReserveOnDrive = reserveOnDrivePref.first
    override suspend fun setRoadReserveOnDrive(onDrive: Boolean) = reserveOnDrivePref.second(onDrive)

    private val sdCardPref = globalBool("downloads_on_sd_card", false)
    override val downloadsOnSdCard = sdCardPref.first
    override suspend fun setDownloadsOnSdCard(enabled: Boolean) = sdCardPref.second(enabled)

    private val usbPref = globalBool("downloads_on_usb", false)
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

    private companion object {
        const val DEFAULT_UID = "default"
        val MIGRATED_KEY = booleanPreferencesKey("profile_migration_done_v1173")

        val PROFILE_BOOL_KEYS = listOf(
            "dark_theme", "auto_download_liked", "steering_wheel_on_left", "ui_scale_auto",
            "compatible_sound", "expand_player_on_play", "swipe_to_close_mini_player", "car_clock",
            "normalize_volume", "bluetooth_autoplay", "auto_start_with_device", "skip_explicit",
            "skip_ai", "smooth_playback", "fullscreen_mode", "pause_on_hu_sleep",
            "shuffle_pinned", "censor_bypass_enabled", "car_autoplayer", "car_keep_screen_on"
        )
        val PROFILE_INT_KEYS = listOf(
            "road_reserve_mb", "crossfade_seconds", "theme_light_minutes", "theme_dark_minutes",
            "safe_inset_left_dp", "safe_inset_right_dp", "safe_inset_top_dp", "safe_inset_bottom_dp"
        )
        val PROFILE_FLOAT_KEYS = listOf("ui_scale_manual")
        val PROFILE_STRING_KEYS = listOf(
            "start_music", "start_page", "last_tab", "car_under_cover", "car_layout",
            "animation_mode", "mini_on_wave", "theme_mode", "theme_schedule_type", "auto_start_mode", "car_swipe_action"
        )
        val PROFILE_STRING_SET_KEYS = listOf("preferred_genres")
    }
}
