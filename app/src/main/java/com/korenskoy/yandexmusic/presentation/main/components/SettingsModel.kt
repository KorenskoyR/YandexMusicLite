package com.korenskoy.yandexmusic.presentation.main.components

import android.net.Uri
import androidx.compose.runtime.Immutable
import com.korenskoy.yandexmusic.data.download.StorageStatus
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.player.AppEqualizer
import com.korenskoy.yandexmusic.data.player.PlaybackJournal
import com.korenskoy.yandexmusic.data.player.SoundQuality
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.domain.model.AnimationMode
import com.korenskoy.yandexmusic.domain.model.AppThemeMode
import com.korenskoy.yandexmusic.domain.model.AutoStartMode
import com.korenskoy.yandexmusic.domain.model.CarLayout
import com.korenskoy.yandexmusic.domain.model.CarUnderCover
import com.korenskoy.yandexmusic.domain.model.MiniOnWave
import com.korenskoy.yandexmusic.domain.model.StartMusic
import com.korenskoy.yandexmusic.domain.model.StartPage
import com.korenskoy.yandexmusic.domain.model.ThemePolicy
import com.korenskoy.yandexmusic.domain.model.ThemeScheduleType

/** The pages of the settings: a short root list and one page per section. */
enum class SettingsPage {
    ACCOUNT, PLAYBACK, INTERFACE, ABOUT,

    /** «Поддержать разработчика», opened from [ABOUT]: Back leads there. */
    SUPPORT,

    /** The app's own equalizer, opened from [PLAYBACK]: Back leads there. */
    EQUALIZER,

    /** Musical preferences (genres & liked artists), opened from [PLAYBACK]: Back leads there (#14). */
    TASTES, SOUND, SCALE_INSETS, UI_SCALE, SAFE_ZONE;

    /** The page a sub-page returns to; null — the root list. */
    val parent: SettingsPage?
        get() = when (this) {
            SUPPORT -> ABOUT
            EQUALIZER, TASTES, SOUND -> PLAYBACK
            SCALE_INSETS -> INTERFACE
            UI_SCALE, SAFE_ZONE -> SCALE_INSETS
            else -> null
        }
}

internal val SoundQuality.titleRes: Int
    get() = when (this) {
        SoundQuality.AUTO -> R.string.settings_sound_auto
        SoundQuality.EXCELLENT -> R.string.settings_sound_excellent
        SoundQuality.OPTIMAL -> R.string.settings_sound_optimal
        SoundQuality.ECONOMY -> R.string.settings_sound_economy
    }

@Immutable
data class GenreItem(
    val id: String,
    val title: String
)

@Immutable
data class TastesUiState(
    val loaded: Boolean = false,
    val loading: Boolean = false,
    val saving: Boolean = false,
    val error: Boolean = false,
    val genres: List<GenreItem> = emptyList(),
    val selectedGenres: Set<String> = emptySet(),
    val artists: List<ArtistDto> = emptyList(),
    val selectedArtistIds: Set<String> = emptySet(),
    val artistQuery: String = "",
    val artistSearchResults: List<ArtistDto> = emptyList(),
    val searchingArtists: Boolean = false
)

/** Everything the settings show, in one value: the sheet draws it and calls [SettingsActions]. */
@Immutable
data class SettingsUiState(
    val accountName: String = "",
    val avatarUrl: String? = null,
    val hasPlus: Boolean = false,
    val defaultAccountName: String? = null,
    val updateStatus: String? = null,
    val crashReports: Int = 0,
    /** "Не прерывать музыку". */
    val smoothPlayback: Boolean = true,
    /** The last hour of music, for "Журнал воспроизведения". */
    val journal: PlaybackJournal.Snapshot = PlaybackJournal.Snapshot(),
    val soundQuality: SoundQuality = SoundQuality.AUTO,
    val hideCarTab: Boolean = false,
    val compatibleSound: Boolean = false,
    val excludeAac: Boolean = false,
    val crossfadeSeconds: Int = 3,
    val normalizeVolume: Boolean = false,
    val equalizerAvailable: Boolean = false,
    /** The device's equalizer is an app of its own (a head unit's): its name. */
    val equalizerApp: String? = null,
    /** The app's own equalizer, for a device with none to open. */
    val appEqualizer: AppEqualizer.State = AppEqualizer.State(),
    val startMusic: StartMusic = StartMusic.OFF,
    val bluetoothAutoplay: Boolean = false,
    /** «Запуск с устройством». */
    val autoStart: Boolean = false,
    val autoStartMode: AutoStartMode = AutoStartMode.OFF,
    val skipExplicit: Boolean = false,
    val skipAi: Boolean = false,
    val reserveMb: Int = 100,
    val reserveUsedBytes: Long = 0L,
    val reserveCount: Int = 0,
    /** The cache is kept on the downloads' SD card or flash drive, encrypted. */
    val reserveOnDrive: Boolean = false,
    val autoDownload: Boolean = false,
    val cacheSizeBytes: Long = 0L,
    val storage: StorageStatus = StorageStatus(),
    val startPage: StartPage = StartPage.WAVE,
    val expandPlayerOnPlay: Boolean = false,
    val swipeToCloseMiniPlayer: Boolean = true,
    val steeringWheelOnLeft: Boolean = true,
    val carClock: Boolean = true,
    val carUnderCover: CarUnderCover = CarUnderCover.QUEUE,
    val miniOnWave: MiniOnWave = MiniOnWave.LANDSCAPE,
    val carLayout: CarLayout = CarLayout.AUTO,
    val uiScaleAuto: Boolean = true,
    val uiScaleManual: Float = 1f,
    val animationMode: AnimationMode = AnimationMode.AUTO,
    val autoCheckUpdates: Boolean = com.korenskoy.yandexmusic.domain.repository.SettingsRepository.DEFAULT_AUTO_CHECK_UPDATES,
    val themeMode: AppThemeMode = AppThemeMode.DARK,
    val themeScheduleType: ThemeScheduleType = ThemeScheduleType.CUSTOM,
    val themeLightMinutes: Int = ThemePolicy.DEFAULT_LIGHT_MINUTES,
    val themeDarkMinutes: Int = ThemePolicy.DEFAULT_DARK_MINUTES,
    val fullscreenMode: Boolean = false,
    val pauseOnHeadUnitSleep: Boolean = true,
    val censorBypassEnabled: Boolean = true,
    val censorBypassTrackCount: Int = 0,
    val censorBypassRefreshing: Boolean = false,
    val safeInsetLeftDp: Int = 0,
    val safeInsetRightDp: Int = 0,
    val safeInsetTopDp: Int = 0,
    val safeInsetBottomDp: Int = 0,
    val tastes: TastesUiState = TastesUiState(),
    val carOnlyMode: Boolean = false,
    val carSourceBar: Boolean = true,
    val profileKey: String = ""
) {
    val allowedSoundFormats: String
        get() = listOfNotNull("FLAC".takeUnless { compatibleSound }, "AAC".takeUnless { excludeAac }, "MP3").joinToString(", ")
}

/** What the settings can do. Every action has a harmless default, so previews and tests pass only what they need. */
data class SettingsActions(
    val onAccountManagement: () -> Unit = {},
    val onAddAccount: () -> Unit = {},
    val onLogout: () -> Unit = {},
    val onCheckForUpdates: () -> Unit = {},
    val onOpenCrashLog: () -> Unit = {},
    val onSmoothPlaybackChange: (Boolean) -> Unit = {},
    val onShareJournal: (String) -> Unit = {},
    val onClearJournal: () -> Unit = {},
    val onSoundQualityChange: (SoundQuality) -> Unit = {},
    val onHideCarTabChange: (Boolean) -> Unit = {},
    val onCompatibleSoundChange: (Boolean) -> Unit = {},
    val onExcludeAacChange: (Boolean) -> Unit = {},
    val onCrossfadeChange: (Int) -> Unit = {},
    val onNormalizeVolumeChange: (Boolean) -> Unit = {},
    val onOpenEqualizer: () -> Unit = {},
    /** The app's own equalizer. */
    val equalizer: EqualizerActions = EqualizerActions(),
    /** The sound settings opened: look for an equalizer again. */
    val onRefreshEqualizer: () -> Unit = {},
    val onStartMusicChange: (StartMusic) -> Unit = {},
    val onBluetoothAutoplayChange: (Boolean) -> Unit = {},
    val onAutoStartChange: (Boolean) -> Unit = {},
    val onAutoStartModeChange: (AutoStartMode) -> Unit = {},
    val onSkipExplicitChange: (Boolean) -> Unit = {},
    val onSkipAiChange: (Boolean) -> Unit = {},
    val onReserveChange: (Int) -> Unit = {},
    val onClearReserve: () -> Unit = {},
    val onReservePlaceChange: (onDrive: Boolean) -> Unit = {},
    val onAutoDownloadChange: (Boolean) -> Unit = {},
    val onDownloadAll: () -> Unit = {},
    val onUpgradeDownloads: () -> Unit = {},
    val onDownloadsOnCardChange: (Boolean) -> Unit = {},
    val onClearDownloads: () -> Unit = {},
    val onStartPageChange: (StartPage) -> Unit = {},
    val onExpandPlayerChange: (Boolean) -> Unit = {},
    val onSwipeToCloseChange: (Boolean) -> Unit = {},
    val onSteeringWheelChange: (Boolean) -> Unit = {},
    val onCarClockChange: (Boolean) -> Unit = {},
    val onCarUnderCoverChange: (CarUnderCover) -> Unit = {},
    val onMiniOnWaveChange: (MiniOnWave) -> Unit = {},
    val onCarLayoutChange: (CarLayout) -> Unit = {},
    val onStoragePlaceChange: (TrackDownloadManager.Place) -> Unit = {},
    val onUsbFolderChosen: (Uri) -> Unit = {},
    /** A removable drive's folder the app writes to by itself (found, or a typed path that passed). */
    val onDriveChosen: (String) -> Unit = {},
    val onCheckPath: (String) -> Unit = {},
    val onUiScaleAutoChange: (Boolean) -> Unit = {},
    val onUiScaleManualChange: (Float) -> Unit = {},
    val onAnimationModeChange: (AnimationMode) -> Unit = {},
    val onAutoCheckUpdatesChange: (Boolean) -> Unit = {},
    val onThemeModeChange: (AppThemeMode) -> Unit = {},
    val onThemeScheduleTypeChange: (ThemeScheduleType) -> Unit = {},
    val onThemeLightMinutesChange: (Int) -> Unit = {},
    val onThemeDarkMinutesChange: (Int) -> Unit = {},
    val onFullscreenModeChange: (Boolean) -> Unit = {},
    val onPauseOnHeadUnitSleepChange: (Boolean) -> Unit = {},
    val onCensorBypassChange: (Boolean) -> Unit = {},
    val onRefreshCensorBypass: () -> Unit = {},
    val onSafeInsetsChange: (left: Int, right: Int, top: Int, bottom: Int) -> Unit = { _, _, _, _ -> },
    val onClearStorageError: () -> Unit = {},
    val onOpenTastes: () -> Unit = {},
    val onToggleTasteGenre: (String) -> Unit = {},
    val onToggleTasteArtist: (ArtistDto) -> Unit = {},
    val onTasteArtistQueryChange: (String) -> Unit = {},
    val onSaveTastes: (onDone: () -> Unit) -> Unit = { it() },
    val onCarOnlyModeChange: (Boolean) -> Unit = {},
    val onCarSourceBarChange: (Boolean) -> Unit = {}
)
