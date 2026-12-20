package com.korenskoy.yandexmusic.presentation.main

import android.provider.Settings
import com.korenskoy.yandexmusic.data.download.AutoDownloadBaseline
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.repository.LibraryRepository
import com.korenskoy.yandexmusic.data.repository.LikedArtistsRepository
import com.korenskoy.yandexmusic.data.repository.SearchRepository
import com.korenskoy.yandexmusic.presentation.main.components.EqualizerActions
import com.korenskoy.yandexmusic.presentation.main.components.GenreItem
import com.korenskoy.yandexmusic.presentation.main.components.TastesUiState
import com.korenskoy.yandexmusic.data.player.AppEqualizer
import com.korenskoy.yandexmusic.data.player.PlaybackEnvironment
import com.korenskoy.yandexmusic.domain.model.MiniOnWave
import dagger.hilt.android.qualifiers.ApplicationContext
import android.util.Log
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.Context
import androidx.core.content.FileProvider
import java.io.File
import kotlinx.coroutines.withContext
import com.korenskoy.yandexmusic.data.player.PlaybackJournal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import android.net.Uri
import androidx.core.net.toUri
import com.korenskoy.yandexmusic.data.download.DownloadStorage
import com.korenskoy.yandexmusic.data.player.SystemEqualizer
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.korenskoy.yandexmusic.data.censor.CensorBypassRepository
import com.korenskoy.yandexmusic.data.download.DownloadScheduler
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.player.PlaybackController
import com.korenskoy.yandexmusic.data.player.SoundMode
import com.korenskoy.yandexmusic.data.reserve.RoadReserve
import com.korenskoy.yandexmusic.domain.model.AnimationMode
import com.korenskoy.yandexmusic.domain.model.AppThemeMode
import com.korenskoy.yandexmusic.domain.model.StartMusic
import com.korenskoy.yandexmusic.domain.model.StartPage
import com.korenskoy.yandexmusic.domain.model.ThemePolicy
import com.korenskoy.yandexmusic.domain.model.ThemeScheduleType
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import com.korenskoy.yandexmusic.presentation.main.components.SettingsUiState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The settings: one [state] for the sheet and one function per change. The account, update and crash
 * lines come from their own view models and are added where the sheet is shown.
 */
@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val settings: SettingsRepository,
    private val soundMode: SoundMode,
    private val playbackController: PlaybackController,
    private val roadReserve: RoadReserve,
    private val downloadManager: TrackDownloadManager,
    private val downloadScheduler: DownloadScheduler,
    private val storage: DownloadStorage,
    private val equalizer: SystemEqualizer,
    private val appEqualizer: AppEqualizer,
    private val journal: PlaybackJournal,
    private val libraryRepository: LibraryRepository,
    private val autoDownloadBaseline: AutoDownloadBaseline,
    private val censorBypass: CensorBypassRepository,
    private val likedArtistsRepository: LikedArtistsRepository,
    private val searchRepository: SearchRepository,
    @param:ApplicationContext private val context: Context
) : ViewModel() {

    private data class Sound(
        val compatible: Boolean,
        val crossfade: Int,
        val normalize: Boolean,
        val startMusic: StartMusic,
        val bluetooth: Boolean,
        val explicit: Boolean,
        val equalizer: SystemEqualizer.Target?,
        val ai: Boolean = false,
        val appEqualizer: AppEqualizer.State = AppEqualizer.State(),
        val censorEnabled: Boolean = true,
        val censorTrackCount: Int = 0,
        val censorRefreshing: Boolean = false
    )

    /** Whether an equalizer is on the device; asked again each time the sound settings open. */
    private val equalizerFound = MutableStateFlow<SystemEqualizer.Target?>(null)
    private val censorRefreshing = MutableStateFlow(false)
    private val tastesState = MutableStateFlow(TastesUiState())
    private var tasteSearchJob: Job? = null
    private data class SafeInsets(val left: Int = 0, val right: Int = 0, val top: Int = 0, val bottom: Int = 0)
    private data class Look(
        val startPage: StartPage,
        val expand: Boolean,
        val swipe: Boolean,
        val mini: MiniOnWave = MiniOnWave.LANDSCAPE,
        val safeInsets: SafeInsets = SafeInsets()
    )
    private data class ThemePref(
        val mode: AppThemeMode = AppThemeMode.DARK,
        val scheduleType: ThemeScheduleType = ThemeScheduleType.CUSTOM,
        val lightMinutes: Int = ThemePolicy.DEFAULT_LIGHT_MINUTES,
        val darkMinutes: Int = ThemePolicy.DEFAULT_DARK_MINUTES,
        val fullscreen: Boolean = false
    )
    private data class Scale(
        val auto: Boolean,
        val manual: Float,
        val animations: AnimationMode,
        val autoCheckUpdates: Boolean = SettingsRepository.DEFAULT_AUTO_CHECK_UPDATES,
        val theme: ThemePref = ThemePref()
    )
    private data class Library(
        val reserveMb: Int,
        val reserveUsed: Long,
        val autoDownload: Boolean,
        val cacheBytes: Long,
        val smooth: Boolean = true,
        val journal: PlaybackJournal.Snapshot = PlaybackJournal.Snapshot(),
        val reserveOnDrive: Boolean = false
    )

    private val censorUi: Flow<Triple<Boolean, Int, Boolean>> = combine(
        settings.censorBypassEnabled,
        censorBypass.trackCount,
        censorRefreshing,
        ::Triple
    )

    private val sound: Flow<Sound> = combine(
        combine(
            combine(soundMode.compatible, settings.crossfadeSeconds, settings.normalizeVolume, ::Triple),
            combine(settings.startMusic, settings.bluetoothAutoplay, settings.skipExplicit, ::Triple),
            equalizerFound,
            settings.skipAi,
            appEqualizer.state
        ) { (compatible, crossfade, normalize), (start, bluetooth, explicit), eq, ai, appEq ->
            Sound(compatible, crossfade, normalize, start, bluetooth, explicit, eq, ai, appEq)
        },
        censorUi
    ) { s, (censorEnabled, censorCount, refreshing) ->
        s.copy(censorEnabled = censorEnabled, censorTrackCount = censorCount, censorRefreshing = refreshing)
    }

    private val safeInsetsFlow: Flow<SafeInsets> = combine(
        settings.safeInsetLeftDp,
        settings.safeInsetRightDp,
        settings.safeInsetTopDp,
        settings.safeInsetBottomDp,
        ::SafeInsets
    )

    private val look: Flow<Look> = combine(
        combine(settings.startPage, settings.expandPlayerOnPlay, settings.swipeToCloseMiniPlayer) { page, expand, swipe -> Look(page, expand, swipe) },
        settings.miniOnWave,
        safeInsetsFlow
    ) { look, mini, safe -> look.copy(mini = mini, safeInsets = safe) }

    private val themePref: Flow<ThemePref> = combine(
        settings.themeMode,
        settings.themeScheduleType,
        settings.themeLightMinutes,
        settings.themeDarkMinutes,
        settings.fullscreenMode,
        ::ThemePref
    )

    private val scale: Flow<Scale> = combine(
        settings.uiScaleAuto,
        settings.uiScaleManual,
        settings.animationMode,
        settings.autoCheckUpdates,
        themePref,
        ::Scale
    )

    private val library: Flow<Library> = combine(
        combine(settings.roadReserveMb, roadReserve.usedBytes, settings.autoDownloadLikedTracks, downloadManager.cacheSizeBytes) { mb, used, auto, cache ->
            Library(mb, used, auto, cache)
        },
        combine(settings.smoothPlayback, settings.roadReserveOnDrive, ::Pair),
        journal.state
    ) { lib, (smooth, onDrive), journalState -> lib.copy(smooth = smooth, journal = journalState, reserveOnDrive = onDrive) }

    private val baseState = combine(sound, look, scale, library, storage.state) { s, l, sc, lib, card ->
        SettingsUiState(
            compatibleSound = s.compatible,
            crossfadeSeconds = s.crossfade,
            normalizeVolume = s.normalize,
            equalizerAvailable = s.equalizer != null,
            equalizerApp = (s.equalizer as? SystemEqualizer.Target.App)?.label,
            appEqualizer = s.appEqualizer,
            startMusic = s.startMusic,
            bluetoothAutoplay = s.bluetooth,
            skipExplicit = s.explicit,
            skipAi = s.ai,
            reserveMb = lib.reserveMb,
            reserveUsedBytes = lib.reserveUsed,
            reserveOnDrive = lib.reserveOnDrive,
            autoDownload = lib.autoDownload,
            cacheSizeBytes = lib.cacheBytes,
            smoothPlayback = lib.smooth,
            journal = lib.journal,
            storage = card,
            startPage = l.startPage,
            expandPlayerOnPlay = l.expand,
            swipeToCloseMiniPlayer = l.swipe,
            miniOnWave = l.mini,
            uiScaleAuto = sc.auto,
            uiScaleManual = sc.manual,
            animationMode = sc.animations,
            autoCheckUpdates = sc.autoCheckUpdates,
            themeMode = sc.theme.mode,
            themeScheduleType = sc.theme.scheduleType,
            themeLightMinutes = sc.theme.lightMinutes,
            themeDarkMinutes = sc.theme.darkMinutes,
            fullscreenMode = sc.theme.fullscreen,
            censorBypassEnabled = s.censorEnabled,
            censorBypassTrackCount = s.censorTrackCount,
            censorBypassRefreshing = s.censorRefreshing,
            safeInsetLeftDp = l.safeInsets.left,
            safeInsetRightDp = l.safeInsets.right,
            safeInsetTopDp = l.safeInsets.top,
            safeInsetBottomDp = l.safeInsets.bottom
        )
    }

    val state: StateFlow<SettingsUiState> = combine(baseState, tastesState) { ui, tastes ->
        ui.copy(tastes = tastes)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState())

    private fun save(block: suspend SettingsRepository.() -> Unit) {
        viewModelScope.launch { settings.block() }
    }

    fun setCompatibleSound(enabled: Boolean) {
        viewModelScope.launch {
            val changed = soundMode.isCompatible() != enabled
            soundMode.choose(enabled)
            if (changed) playbackController.onSoundModeChanged(enabled)
        }
    }

    fun setCrossfade(seconds: Int) = save { setCrossfadeSeconds(seconds) }
    fun setNormalizeVolume(enabled: Boolean) = save { setNormalizeVolume(enabled) }
    fun openEqualizer(activity: Activity? = null) = equalizer.open(activity)

    /**
     * The app's own equalizer: each change goes straight to it, in the order made (a drag sends many; on a pool of
     * threads they could arrive out of order). The work is a few numbers and a write in the background.
     */
    val equalizerActions = EqualizerActions(
        onEnabled = appEqualizer::setEnabled,
        onGain = appEqualizer::setGain,
        onBass = appEqualizer::setBass,
        onTreble = appEqualizer::setTreble,
        onPreamp = appEqualizer::setPreamp,
        onNoClipping = appEqualizer::setNoClipping,
        onPreset = appEqualizer::usePreset,
        onSaveCustom = appEqualizer::saveCustom,
        onRenameCustom = appEqualizer::renameCustom,
        onDeleteCustom = appEqualizer::deleteCustom,
        onReset = appEqualizer::reset,
        onComparing = appEqualizer::setComparing,
        onOpenSystem = { openEqualizer() }
    )

    fun setSmoothPlayback(enabled: Boolean) = save { setSmoothPlayback(enabled) }

    fun clearJournal() = journal.clear()

    /** The journal as a file attachment + short summary (avoids Binder TransactionTooLarge), to a messenger or mail. */
    fun shareJournal(text: String) {
        viewModelScope.launch {
            val s = state.value
            val eq = s.appEqualizer
            val audioMode = runCatching {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                com.korenskoy.yandexmusic.data.player.CallAndAssistantWatch.audioModeName(am?.mode ?: android.media.AudioManager.MODE_NORMAL)
            }.getOrDefault("UNKNOWN")
            val plusStatus = if (playbackController.plusBlocked.value) "не подтверждена / истекла" else "активна"
            val sound = listOf(
                "Эквалайзер: " + if (eq.settings.enabled) "включён (" + (eq.preset?.name ?: "своя настройка") + ")" else "выключен",
                "Кроссфейд: " + if (s.crossfadeSeconds == 0) "выкл" else "${s.crossfadeSeconds} с",
                "Выравнивание громкости: " + if (s.normalizeVolume) "вкл" else "выкл",
                "Качество: " + if (s.compatibleSound) "совместимое" else "максимальное",
                "Режим аудио: $audioMode · Подписка Плюс: $plusStatus",
                storage.diagnosticSummary()
            )
            val full = (text + "\n\n" + runCatching { PlaybackEnvironment.describe(context, sound) }.getOrDefault("")).trimEnd()
            val summary = full.take(3_500)
            val streamUri = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(context.cacheDir, "updates").apply { mkdirs() }
                    val file = File(dir, "playback_journal.txt")
                    file.writeText(full)
                    FileProvider.getUriForFile(context, "${context.packageName}.update_provider", file)
                }.getOrNull()
            }
            val send = Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, summary)
            if (streamUri != null) {
                send.putExtra(Intent.EXTRA_STREAM, streamUri)
                send.clipData = ClipData.newRawUri("Playback journal", streamUri)
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching {
                context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure { err ->
                Log.w("SettingsViewModel", "Journal not shared", err)
                runCatching {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("Playback journal", summary))
                }
            }
        }
    }

    fun refreshEqualizer() {
        viewModelScope.launch(Dispatchers.Default) {
            equalizerFound.value = equalizer.find()
        }
    }

    init {
        refreshEqualizer()
    }
    fun setStartMusic(value: StartMusic) = save { setStartMusic(value) }
    fun setBluetoothAutoplay(enabled: Boolean) = save { setBluetoothAutoplay(enabled) }

    fun setSkipExplicit(enabled: Boolean) = save { setSkipExplicit(enabled) }
    fun setSkipAi(enabled: Boolean) = save { setSkipAi(enabled) }
    fun setReserveMb(megabytes: Int) = save { setRoadReserveMb(megabytes) }

    /** The cache moves between the phone's memory and the drive: it fills afresh at the new place. */
    fun setReserveOnDrive(onDrive: Boolean) = save { setRoadReserveOnDrive(onDrive) }
    fun clearReserve() {
        viewModelScope.launch { roadReserve.clear() }
    }

    fun setAutoDownload(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            // From now on: the likes made from here are downloaded; the collection so far — «Скачать всю коллекцию»
            if (enabled) {
                libraryRepository.loadCached()
                val liked = libraryRepository.likedTracks.value
                if (liked.isNotEmpty()) autoDownloadBaseline.set(liked.map { it.idString }) else autoDownloadBaseline.clear()
            } else {
                autoDownloadBaseline.clear()
            }
            settings.setAutoDownloadLikedTracks(enabled)
        }
    }

    fun upgradeDownloads() {
        viewModelScope.launch { downloadScheduler.upgradeDownloadedQuality() }
    }

    fun setDownloadsOnCard(onCard: Boolean) = storage.moveTo(onCard)
    fun setStoragePlace(place: TrackDownloadManager.Place) = storage.moveTo(place)
    fun useUsbFolder(tree: Uri) = storage.useUsbFolder(tree)
    fun useDrive(path: String) = storage.useDrive(path)
    fun clearStorageError() = storage.clearError()
    fun setStartPage(value: StartPage) = save { setStartPage(value) }
    fun setExpandPlayer(enabled: Boolean) = save { setExpandPlayerOnPlay(enabled) }
    fun setSwipeToClose(enabled: Boolean) = save { setSwipeToCloseMiniPlayer(enabled) }
    fun setMiniOnWave(value: MiniOnWave) = save { setMiniOnWave(value) }
    fun setUiScaleAuto(enabled: Boolean) = save { setUiScaleAuto(enabled) }
    fun setUiScaleManual(scale: Float) = save { setUiScaleManual(scale) }
    fun setAnimationMode(value: AnimationMode) = save { setAnimationMode(value) }
    fun setAutoCheckUpdates(enabled: Boolean) = save { setAutoCheckUpdates(enabled) }
    fun setThemeMode(mode: AppThemeMode) = save { setThemeMode(mode) }
    fun setThemeScheduleType(type: ThemeScheduleType) = save { setThemeScheduleType(type) }
    fun setThemeLightMinutes(minutes: Int) = save { setThemeLightMinutes(minutes) }
    fun setThemeDarkMinutes(minutes: Int) = save { setThemeDarkMinutes(minutes) }
    fun setFullscreenMode(enabled: Boolean) = save { setFullscreenMode(enabled) }
    fun setCensorBypassEnabled(enabled: Boolean) = save { setCensorBypassEnabled(enabled) }

    fun refreshCensorBypass() {
        if (censorRefreshing.value) return
        viewModelScope.launch {
            censorRefreshing.value = true
            try {
                censorBypass.refreshNow()
            } finally {
                censorRefreshing.value = false
            }
        }
    }

    fun setSafeInsets(left: Int, right: Int, top: Int, bottom: Int) = save {
        setSafeInsetLeftDp(left)
        setSafeInsetRightDp(right)
        setSafeInsetTopDp(top)
        setSafeInsetBottomDp(bottom)
    }

    /** Loads genres, currently liked artists, and similar artists for «Уточнить музыкальные предпочтения» (#14). */
    fun openTastes() {
        tastesState.update { it.copy(loading = true, error = false, artistQuery = "", artistSearchResults = emptyList()) }
        viewModelScope.launch {
            try {
                val savedGenres = settings.preferredGenres.first()
                likedArtistsRepository.loadCached()
                val rawGenres = coroutineScope {
                    val genresJob = async { likedArtistsRepository.getGenres() }
                    val likedJob = async { runCatching { likedArtistsRepository.refresh() }.getOrDefault(false) }
                    likedJob.await()
                    genresJob.await()
                }
                val genres = rawGenres
                    .flatMap { top -> listOf(top) + top.subGenres.take(2) }
                    .mapNotNull { dto ->
                        val id = dto.id.trim()
                        val title = dto.localizedTitle().trim()
                        if (id.isNotEmpty() && title.isNotEmpty()) GenreItem(id, title) else null
                    }
                    .distinctBy { it.id }
                    .take(28)

                val likedArtists = likedArtistsRepository.artists.value
                val likedIds = likedArtists.mapNotNullTo(mutableSetOf()) { it.idString }
                val similar = mutableListOf<ArtistDto>()
                for (seed in likedArtists.take(2)) {
                    val sid = seed.idString ?: continue
                    val list = likedArtistsRepository.getSimilarArtists(sid)
                    similar += list
                }
                val mergedArtists = (likedArtists + similar)
                    .filter { !it.idString.isNullOrBlank() && !it.name.isNullOrBlank() }
                    .distinctBy { it.idString }
                    .take(40)

                tastesState.update {
                    it.copy(
                        loading = false,
                        error = genres.isEmpty() && mergedArtists.isEmpty(),
                        genres = genres,
                        selectedGenres = savedGenres,
                        artists = mergedArtists,
                        selectedArtistIds = likedIds
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: java.io.IOException) {
                Log.w("SettingsViewModel", "Failed to load tastes", e)
                tastesState.update { it.copy(loading = false, error = true) }
            } catch (e: retrofit2.HttpException) {
                Log.w("SettingsViewModel", "Failed to load tastes", e)
                tastesState.update { it.copy(loading = false, error = true) }
            } catch (e: IllegalStateException) {
                Log.w("SettingsViewModel", "Failed to load tastes", e)
                tastesState.update { it.copy(loading = false, error = true) }
            }
        }
    }

    fun toggleTasteGenre(id: String) {
        tastesState.update { state ->
            val next = if (id in state.selectedGenres) state.selectedGenres - id else state.selectedGenres + id
            state.copy(selectedGenres = next)
        }
    }

    fun toggleTasteArtist(artist: ArtistDto) {
        val id = artist.idString ?: return
        var newlyAdded = false
        tastesState.update { state ->
            val nextIds = if (id in state.selectedArtistIds) {
                state.selectedArtistIds - id
            } else {
                newlyAdded = true
                state.selectedArtistIds + id
            }
            val nextPool = (listOf(artist) + state.artists).filter { it.idString != null }.distinctBy { it.idString }
            state.copy(selectedArtistIds = nextIds, artists = nextPool)
        }
        if (newlyAdded) {
            viewModelScope.launch {
                val more = likedArtistsRepository.getSimilarArtists(id)
                if (more.isEmpty()) return@launch
                tastesState.update { state ->
                    val expanded = (state.artists + more)
                        .filter { !it.idString.isNullOrBlank() && !it.name.isNullOrBlank() }
                        .distinctBy { it.idString }
                        .take(50)
                    state.copy(artists = expanded)
                }
            }
        }
    }

    fun onTasteArtistQueryChange(query: String) {
        tastesState.update { it.copy(artistQuery = query) }
        tasteSearchJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.length < 2) {
            tastesState.update { it.copy(artistSearchResults = emptyList(), searchingArtists = false) }
            return
        }
        tasteSearchJob = viewModelScope.launch {
            try {
                delay(300L)
                tastesState.update { it.copy(searchingArtists = true) }
                val artists = searchRepository.search(trimmed).artists
                tastesState.update { it.copy(artistSearchResults = artists, searchingArtists = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                tastesState.update { it.copy(searchingArtists = false) }
            }
        }
    }

    fun saveTastes(onDone: () -> Unit) {
        val snapshot = tastesState.value
        if (snapshot.saving) return
        tastesState.update { it.copy(saving = true) }
        viewModelScope.launch {
            try {
                val initialIds = likedArtistsRepository.artists.value.mapNotNullTo(mutableSetOf()) { it.idString }
                val selectedIds = snapshot.selectedArtistIds
                val pool = (snapshot.artists + snapshot.artistSearchResults + likedArtistsRepository.artists.value)
                    .filter { it.idString != null }
                    .associateBy { it.idString!! }
                val toAdd = (selectedIds - initialIds).mapNotNull { pool[it] }
                val toRemove = initialIds - selectedIds
                settings.setPreferredGenres(snapshot.selectedGenres)
                likedArtistsRepository.syncBatch(toAdd, toRemove)
                playbackController.restartWaveAfterCurrent()
                onDone()
            } catch (e: CancellationException) {
                throw e
            } catch (e: java.io.IOException) {
                Log.w("SettingsViewModel", "Failed to save tastes", e)
            } catch (e: retrofit2.HttpException) {
                Log.w("SettingsViewModel", "Failed to save tastes", e)
            } catch (e: IllegalStateException) {
                Log.w("SettingsViewModel", "Failed to save tastes", e)
            } finally {
                tastesState.update { it.copy(saving = false) }
            }
        }
    }
}
