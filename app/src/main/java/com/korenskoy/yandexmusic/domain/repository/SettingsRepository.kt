package com.korenskoy.yandexmusic.domain.repository

import com.korenskoy.yandexmusic.data.player.SoundQuality

import com.korenskoy.yandexmusic.domain.model.CarLayout
import com.korenskoy.yandexmusic.domain.model.MiniOnWave
import com.korenskoy.yandexmusic.domain.model.CarUnderCover
import com.korenskoy.yandexmusic.domain.model.StartPage
import com.korenskoy.yandexmusic.domain.model.StartMusic
import com.korenskoy.yandexmusic.domain.model.AnimationMode
import com.korenskoy.yandexmusic.domain.model.AppThemeMode
import com.korenskoy.yandexmusic.domain.model.AutoStartMode
import com.korenskoy.yandexmusic.domain.model.ThemePolicy
import com.korenskoy.yandexmusic.domain.model.ThemeScheduleType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

data class ProfileNavigation(
    val uid: String,
    val carOnly: Boolean,
    val hiddenCarTab: Boolean,
    val sourceBar: Boolean,
    val start: StartPage,
    val last: String?
)

/** A single profile snapshot. A missing FLAC choice still uses device decoder detection. */
data class CodecPreferences(val excludeFlac: Boolean?, val excludeAac: Boolean = false)

interface SettingsRepository {
    val isDarkTheme: Flow<Boolean>
    val autoDownloadLikedTracks: Flow<Boolean>
    /** Crossfade between tracks in seconds; 0 turns it off. */
    val crossfadeSeconds: Flow<Int>
    /**
     * Steering wheel side, for the car-mode landscape layout. True (left-hand drive) puts the
     * controls on the left (near the driver) and the cover on the right; false mirrors it.
     */
    val steeringWheelOnLeft: Flow<Boolean>
    /** Auto UI scale: the app picks the scale from the screen metrics instead of [uiScaleManual]. */
    val uiScaleAuto: Flow<Boolean>
    /** Manual UI-scale multiplier used when [uiScaleAuto] is off ([MIN_UI_SCALE]…[MAX_UI_SCALE]). */
    val uiScaleManual: Flow<Float>
    /** The update the user chose to skip ("1.9.3"); the launch check does not offer it again. */
    val skippedUpdateVersion: Flow<String?>
    /** Automatic update checks on launch, resume, reconnect and in background; manual check stays available. */
    val autoCheckUpdates: Flow<Boolean>
    /** The road reserve in megabytes, one of [ROAD_RESERVE_SIZES_MB]; 0 turns it off. */
    val roadReserveMb: Flow<Int>

    suspend fun setDarkTheme(enabled: Boolean)
    suspend fun setAutoDownloadLikedTracks(enabled: Boolean)
    suspend fun setCrossfadeSeconds(seconds: Int)
    suspend fun setSteeringWheelOnLeft(onLeft: Boolean)
    suspend fun setUiScaleAuto(enabled: Boolean)
    suspend fun setUiScaleManual(scale: Float)
    suspend fun setSkippedUpdateVersion(version: String?)
    suspend fun setAutoCheckUpdates(enabled: Boolean)
    suspend fun setRoadReserveMb(megabytes: Int)

    val soundQuality: Flow<SoundQuality>
        get() = economySound.map { if (it) SoundQuality.ECONOMY else SoundQuality.EXCELLENT }
    suspend fun setSoundQuality(quality: SoundQuality) = setEconomySound(quality == SoundQuality.ECONOMY)
    val economySound: Flow<Boolean>
    suspend fun setEconomySound(enabled: Boolean)
    val carOnlyMode: Flow<Boolean> get() = kotlinx.coroutines.flow.flowOf(false)
    val carSourceBar: Flow<Boolean> get() = kotlinx.coroutines.flow.flowOf(true)
    suspend fun setCarOnlyMode(enabled: Boolean) = Unit
    suspend fun setCarSourceBar(enabled: Boolean) = Unit
    val navigation: Flow<ProfileNavigation> get() = kotlinx.coroutines.flow.combine(
        carOnlyMode, hideCarTab, carSourceBar, startPage, lastTab
    ) { car, hidden, bar, start, last -> ProfileNavigation("", car, hidden, bar, start, last) }

    val hideCarTab: Flow<Boolean>
    suspend fun setHideCarTab(enabled: Boolean)
    /** Independent of bitrate. Null means use the device's decoder capabilities. */
    val compatibleSound: Flow<Boolean?>
    suspend fun setCompatibleSound(enabled: Boolean)
    val codecPreferences: Flow<CodecPreferences> get() = compatibleSound.map { CodecPreferences(it) }
    suspend fun setExcludeAac(enabled: Boolean) = Unit

    /** What plays by itself when the app starts. */
    val startMusic: Flow<StartMusic>
    suspend fun setStartMusic(value: StartMusic)

    /** Which page the app opens on; [lastTab] is remembered for [StartPage.LAST]. */
    val startPage: Flow<StartPage>
    suspend fun setStartPage(value: StartPage)
    val lastTab: Flow<String?>
    suspend fun setLastTab(route: String)

    /** Open the full player when the user starts music from a list. */
    val expandPlayerOnPlay: Flow<Boolean>
    suspend fun setExpandPlayerOnPlay(enabled: Boolean)

    /** Swiping the mini-player away stops the music. */
    val swipeToCloseMiniPlayer: Flow<Boolean>
    suspend fun setSwipeToCloseMiniPlayer(enabled: Boolean)

    /** The clock and date in the car mode. */
    val carClock: Flow<Boolean>
    suspend fun setCarClock(enabled: Boolean)

    /** «В авто»: under the cover the "Очередь" button (the biggest cover) or the "Далее" row. */
    val carUnderCover: Flow<CarUnderCover>
    suspend fun setCarUnderCover(value: CarUnderCover)

    /** «В авто» lying on a wide head unit: three columns, two, or by the room. */
    val carLayout: Flow<CarLayout>
    suspend fun setCarLayout(value: CarLayout)

    val animationMode: Flow<AnimationMode>
    suspend fun setAnimationMode(value: AnimationMode)

    /** "Моя волна": in which orientation the mini-player shows under the playing wave. */
    val miniOnWave: Flow<MiniOnWave>
    suspend fun setMiniOnWave(value: MiniOnWave)

    /** Quiet the tracks louder than the target so all of them sound alike. */
    val normalizeVolume: Flow<Boolean>
    suspend fun setNormalizeVolume(enabled: Boolean)

    /** Start the music when the phone connects to a Bluetooth audio device (the car). */
    val bluetoothAutoplay: Flow<Boolean>
    suspend fun setBluetoothAutoplay(enabled: Boolean)

    /** The road reserve on the downloads' SD card or flash drive (encrypted) instead of the phone's memory. */
    val roadReserveOnDrive: Flow<Boolean>
    suspend fun setRoadReserveOnDrive(onDrive: Boolean)

    /** Open the app when the device (the head unit) starts. Off unless switched on. */
    val autoStartWithDevice: Flow<Boolean>
    suspend fun setAutoStartWithDevice(enabled: Boolean)

    /** How the app launches when the device (the head unit) boots or wakes from sleep. */
    val autoStartMode: Flow<AutoStartMode>
        get() = autoStartWithDevice.map { if (it) AutoStartMode.FOREGROUND else AutoStartMode.OFF }
    suspend fun setAutoStartMode(mode: AutoStartMode) {
        setAutoStartWithDevice(mode != AutoStartMode.OFF)
    }

    /** Skip tracks the service marks as explicit in the wave and when moving on by itself. */
    val skipExplicit: Flow<Boolean>
    suspend fun setSkipExplicit(enabled: Boolean)

    /** Tracks Yandex marks as made (wholly or partly) with AI do not play by themselves. Off by default. */
    val skipAi: Flow<Boolean>
    suspend fun setSkipAi(enabled: Boolean)

    /** "Не прерывать музыку": on an uneven link, copies from the cache and a light stream instead of stops. */
    val smoothPlayback: Flow<Boolean>
    suspend fun setSmoothPlayback(enabled: Boolean)

    /** Downloads on the removable SD card (encrypted) instead of the internal storage. */
    val downloadsOnSdCard: Flow<Boolean>
    suspend fun setDownloadsOnSdCard(enabled: Boolean)

    /** New downloads go to the folder picked on a USB flash drive (wins over the SD card). */
    val downloadsOnUsb: Flow<Boolean>
    suspend fun setDownloadsOnUsb(enabled: Boolean)

    /** The folder on the flash drive picked in the system window (a tree uri); null until one was. */
    val usbFolder: Flow<String?>
    suspend fun setUsbFolder(uri: String?)

    /**
     * The removable drive's folder chosen without the system window (from the drives found, or typed); null —
     * the first removable drive, as before.
     */
    val cardRoot: Flow<String?>
    suspend fun setCardRoot(path: String?)

    val themeMode: Flow<AppThemeMode>
    suspend fun setThemeMode(mode: AppThemeMode)

    val themeScheduleType: Flow<ThemeScheduleType>
    suspend fun setThemeScheduleType(type: ThemeScheduleType)

    val themeLightMinutes: Flow<Int>
    suspend fun setThemeLightMinutes(minutes: Int)

    val themeDarkMinutes: Flow<Int>
    suspend fun setThemeDarkMinutes(minutes: Int)

    val fullscreenMode: Flow<Boolean>
    suspend fun setFullscreenMode(enabled: Boolean)

    /** Pause playback when head unit screen turns off or sends ACCOFF (battery-less devices only). */
    val pauseOnHeadUnitSleep: Flow<Boolean> get() = flowOf(true)
    suspend fun setPauseOnHeadUnitSleep(enabled: Boolean) {}

    /** Pinned shuffle mode preserved across albums, playlists and search queues. */
    val shufflePinned: Flow<Boolean> get() = flowOf(false)
    suspend fun setShufflePinned(enabled: Boolean) {}

    /** Play uncensored original versions of tracks when available (default on). */
    val censorBypassEnabled: Flow<Boolean> get() = flowOf(true)
    suspend fun setCensorBypassEnabled(enabled: Boolean) {}

    /** Manual extra screen safe-zone insets in dp (compensates OEM panels like Li Auto QUICK_BAR). */
    val safeInsetLeftDp: Flow<Int> get() = flowOf(0)
    suspend fun setSafeInsetLeftDp(dp: Int) {}
    val safeInsetRightDp: Flow<Int> get() = flowOf(0)
    suspend fun setSafeInsetRightDp(dp: Int) {}
    val safeInsetTopDp: Flow<Int> get() = flowOf(0)
    suspend fun setSafeInsetTopDp(dp: Int) {}
    val safeInsetBottomDp: Flow<Int> get() = flowOf(0)
    suspend fun setSafeInsetBottomDp(dp: Int) {}

    /** Production stores and observes all four edges in one profile transaction. */
    val safeInsets: Flow<SafeInsets>
        get() = combine(safeInsetLeftDp, safeInsetRightDp, safeInsetTopDp, safeInsetBottomDp, ::SafeInsets)

    suspend fun setSafeInsets(value: SafeInsets) {
        setSafeInsetLeftDp(value.left)
        setSafeInsetRightDp(value.right)
        setSafeInsetTopDp(value.top)
        setSafeInsetBottomDp(value.bottom)
    }

    /** Preferred genre ids selected in taste refinement settings. */
    val preferredGenres: Flow<Set<String>> get() = flowOf(emptySet())
    suspend fun setPreferredGenres(genres: Set<String>) {}

    /** Removes all per-profile settings belonging to [uid] without touching device-wide storage paths. */
    suspend fun clearProfileSettings(uid: String) {}

    /** Copies any per-profile settings saved under provisional [oldUid] to resolved [newUid] and clears [oldUid]. */
    suspend fun migrateProfile(oldUid: String, newUid: String) {}

    companion object {
        const val MAX_SAFE_INSET_DP = 1200
        const val DEFAULT_CROSSFADE_SECONDS = 3
        const val MAX_CROSSFADE_SECONDS = 12
        /** Left-hand drive is the global majority, so it is the default. */
        const val DEFAULT_STEERING_WHEEL_ON_LEFT = true
        /** UI scale defaults to automatic so misreported head-unit screens are corrected out of the box. */
        const val DEFAULT_UI_SCALE_AUTO = true
        const val DEFAULT_UI_SCALE = 1.0f
        const val MIN_UI_SCALE = 0.5f
        const val MAX_UI_SCALE = 2.0f
        const val DEFAULT_AUTO_CHECK_UPDATES = true
        const val DEFAULT_ROAD_RESERVE_MB = 100
        val ROAD_RESERVE_SIZES_MB = listOf(0, 30, 100, 300, 500, 1024)
    }
}
