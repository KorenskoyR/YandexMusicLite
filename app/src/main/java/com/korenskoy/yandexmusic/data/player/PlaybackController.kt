package com.korenskoy.yandexmusic.data.player

import android.provider.MediaStore
import com.korenskoy.yandexmusic.data.dto.R128Dto
import kotlinx.coroutines.channels.Channel
import com.korenskoy.yandexmusic.data.repository.RadioRules
import android.os.SystemClock
import com.korenskoy.yandexmusic.data.network.TimeSync
import com.korenskoy.yandexmusic.data.network.NetworkMonitor
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.withContext
import com.korenskoy.yandexmusic.data.wave.WaveHistoryStore
import com.korenskoy.yandexmusic.data.wave.WaveTuningStore
import com.korenskoy.yandexmusic.domain.model.WaveStyle
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import kotlinx.coroutines.flow.distinctUntilChanged
import com.korenskoy.yandexmusic.data.download.OfflineArtworkMode
import com.korenskoy.yandexmusic.utils.toOfflineCoverUri
import com.korenskoy.yandexmusic.utils.prefetchCovers
import com.korenskoy.yandexmusic.utils.CoverSize
import com.korenskoy.yandexmusic.data.ai.AiMarks
import com.korenskoy.yandexmusic.data.censor.CensorBypassRepository
import com.korenskoy.yandexmusic.data.local.LocalArtProvider
import com.korenskoy.yandexmusic.data.local.LocalMusicRepository
import com.korenskoy.yandexmusic.data.reserve.RoadReserve
import com.korenskoy.yandexmusic.data.reserve.ProtectedCacheWindow
import com.korenskoy.yandexmusic.data.reserve.ReserveKeeper
import com.korenskoy.yandexmusic.data.reserve.AheadBudget
import com.korenskoy.yandexmusic.data.reserve.LookAhead
import com.korenskoy.yandexmusic.data.security.AppIntegrity
import com.korenskoy.yandexmusic.utils.toCoverUrl
import com.korenskoy.yandexmusic.R
import androidx.core.net.toUri
import android.content.Context
import android.util.Log
import android.widget.Toast
import com.korenskoy.yandexmusic.BuildConfig
import com.korenskoy.yandexmusic.data.cache.PlaybackSnapshot
import com.korenskoy.yandexmusic.data.cache.PlaybackStateStore
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.data.repository.LibraryRepository
import com.korenskoy.yandexmusic.data.repository.withSpokenParent
import com.korenskoy.yandexmusic.data.repository.LikedArtistsRepository
import com.korenskoy.yandexmusic.data.repository.RadioRepository
import com.korenskoy.yandexmusic.domain.model.RadioCategory
import com.korenskoy.yandexmusic.domain.model.RadioStation
import com.korenskoy.yandexmusic.domain.repository.TrackBoost
import com.korenskoy.yandexmusic.domain.model.RepeatMode
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import com.korenskoy.yandexmusic.domain.repository.PlaybackFailure
import com.korenskoy.yandexmusic.domain.repository.PlayerRepository
import com.korenskoy.yandexmusic.domain.repository.TrackEndSignal
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import com.korenskoy.yandexmusic.data.history.SpokenSelection
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import retrofit2.HttpException
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Owns the play queue and every playback decision (next/previous, My Wave refill, error recovery,
 * session persistence). It is a process-wide singleton, so notification, headset and track-end events
 * keep working after the Activity and its ViewModel are destroyed (e.g. the task is swiped away).
 */
@Singleton
class PlaybackController @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val api: YandexMusicApi,
    private val authRepository: AuthRepository,
    private val playerRepository: PlayerRepository,
    private val downloadManager: TrackDownloadManager,
    private val preloadManager: TrackPreloadManager,
    private val cacheManager: PlaylistCacheManager,
    private val radioRepository: RadioRepository,
    private val stateStore: PlaybackStateStore,
    private val settingsRepository: SettingsRepository,
    private val networkMonitor: NetworkMonitor,
    private val reserve: RoadReserve,
    private val journal: PlaybackJournal,
    private val localMusic: LocalMusicRepository,
    private val aiMarks: AiMarks,
    private val censorBypass: CensorBypassRepository,
    private val audioFocusBridge: AudioFocusBridge,
    private val waveTuningStore: WaveTuningStore,
    private val waveHistoryStore: WaveHistoryStore,
    private val protectedWindow: ProtectedCacheWindow,
    private val soundMode: SoundMode,
    private val screenInteractive: ScreenInteractiveState,
    private val libraryRepository: LibraryRepository,
    private val likedArtists: LikedArtistsRepository = LikedArtistsRepository(
        api, authRepository, libraryRepository, cacheManager, kotlinx.serialization.json.Json
    ),
    private val spokenSync: com.korenskoy.yandexmusic.data.history.ListeningSync? = null,
    private val offlineCollections: com.korenskoy.yandexmusic.data.download.OfflineCollections? = null
) {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e ->
            Log.e(TAG, "Unhandled playback coroutine error", e)
            com.korenskoy.yandexmusic.data.crash.CrashLog.recordNonFatal("PlaybackController", e)
        }
    )

    private val _currentSource = MutableStateFlow(PlaylistSource.NONE)
    val currentSource: StateFlow<PlaylistSource> = _currentSource.asStateFlow()

    private val downloadsOnly: Boolean get() = _currentSource.value == PlaylistSource.DOWNLOADS
    private val failedQueueIds = mutableSetOf<String>()

    private fun setQueueSource(source: PlaylistSource) {
        if (_currentSource.value != source) failedQueueIds.clear()
        if (downloadsOnly != (source == PlaylistSource.DOWNLOADS)) {
            standbyJob?.cancel()
            playerRepository.dropStandby()
            preparedId = null
            standbyUsesReserve = false
        }
        OfflineArtworkMode.setQueue(source == PlaylistSource.DOWNLOADS)
        _currentSource.value = source
    }

    /** The favourite stations: "next" and "previous" on the radio go round them (see [RadioRules.step]). */
    private val favouriteStations: StateFlow<Set<String>> =
        radioRepository.favoriteStationIds.stateIn(scope, SharingStarted.Eagerly, emptySet())

    private val _currentPlaylist = MutableStateFlow<List<TrackDetailsDto>>(emptyList())
    val currentPlaylist: StateFlow<List<TrackDetailsDto>> = _currentPlaylist.asStateFlow()

    /** "Перемешано": the queue after the current track is in a random order; [orderBeforeShuffle] is the way back. */
    private val _shuffled = MutableStateFlow(false)
    val shuffled: StateFlow<Boolean> = _shuffled.asStateFlow()
    private var orderBeforeShuffle: List<String>? = null
    @Volatile
    private var shufflePinned = false

    private val _isOriginalVersion = MutableStateFlow(false)
    val isOriginalVersion: StateFlow<Boolean> = _isOriginalVersion.asStateFlow()
    private val failedBypassTrackIds = mutableSetOf<String>()
    private val failedBypassUrls = mutableMapOf<String, MutableSet<String>>()
    private val failedStreamUrls = mutableMapOf<String, MutableSet<String>>()
    private val degradedToHqIds = mutableSetOf<String>()
    private val degradedToLightIds = mutableSetOf<String>()
    private var activeBypassTrackId: String? = null
    private var activeBypassUrl: String? = null

    private val _repeatMode = MutableStateFlow(RepeatMode.OFF)
    val repeatMode: StateFlow<RepeatMode> = _repeatMode.asStateFlow()

    private val _currentTrack = MutableStateFlow<TrackDetailsDto?>(null)
    private val _currentIndex = MutableStateFlow(-1)
    val currentIndex: StateFlow<Int> = _currentIndex.asStateFlow()
    val currentTrack: StateFlow<TrackDetailsDto?> = _currentTrack.asStateFlow()

    /** Playback was requested but the stream URL is still being resolved. */
    private val _isStarting = MutableStateFlow(false)
    val isStarting: StateFlow<Boolean> = _isStarting.asStateFlow()

    private var sleepFading = false

    private val sleep = SleepTimer(
        scope = scope,
        fadeOutAndPause = ::finishSleepTimer,
        onFinished = {
            sleepFading = false
            persistSession()
        },
        onCancelFade = {
            sleepFading = false
            playerRepository.cancelFadeAndRestoreVolume()
        }
    )
    val sleepTimer: StateFlow<SleepTimerState?> get() = sleep.state

    private fun finishSleepTimer(fadeMs: Long) {
        cancelReplaySeek()
        startRequestId++
        waitingForConnection = false
        waitingForNext = false
        currentPlayJob?.cancel()
        cancelRadioReconnect()
        standbyJob?.cancel()
        isInitialVibeWaitJob?.cancel()
        _isStarting.value = false
        sleepFading = fadeMs > 0L
        _listenerPauses.tryEmit(Unit)
        playerRepository.fadeOutAndPause(fadeMs)
    }

    private val _seekEvents = MutableSharedFlow<Long>(extraBufferCapacity = 4)
    val seekEvents: SharedFlow<Long> = _seekEvents

    /** Real stream quality of the current track ("MP3 · 320 кбит/с"), null for radio or while unknown. */
    private val _streamQuality = MutableStateFlow<String?>(null)
    val streamQuality: StateFlow<String?> = _streamQuality.asStateFlow()

    /** Position of a restored (not yet loaded) session, shown until the player takes over. */
    private val restoredPositionMs = MutableStateFlow(0L)
    // Only a real end can arm a restart. The listener can still change Repeat while paused.
    private enum class EndPause { NONE, QUEUE_FINISHED, MEDIA_BUTTON }
    private var endPause = EndPause.NONE
    private val restartOnPlay: Boolean
        get() = endPause == EndPause.QUEUE_FINISHED ||
            (endPause == EndPause.MEDIA_BUTTON && _repeatMode.value == RepeatMode.ONE)

    /** Play/Pause icon state: true while playing, buffering, or resolving the next stream. */
    val isPlaying: StateFlow<Boolean> = combine(playerRepository.isPlaying, _isStarting) { playing, starting ->
        playing || starting
    }.stateIn(scope, SharingStarted.Eagerly, false)

    val isBuffering: StateFlow<Boolean> = combine(playerRepository.isBuffering, _isStarting, playerRepository.soundingTrackId) { buffering, starting, sounding ->
        buffering || (starting && sounding == null)
    }.stateIn(scope, SharingStarted.Eagerly, false)

    val progress: StateFlow<Long> = combine(
        playerRepository.progress,
        playerRepository.currentTrackId,
        _currentTrack,
        restoredPositionMs
    ) { position, loadedId, current, restored ->
        if (loadedId == null || loadedId != current?.idString) restored else position
    }.stateIn(scope, SharingStarted.Eagerly, 0L)

    private val recentPlayedTrackIds = RecentlyPlayed(RECENT_LIMIT)

    // Declared before the wave and the init blocks below: both may read them at once
    private val skipExplicit = settingsRepository.skipExplicit.stateIn(scope, SharingStarted.Eagerly, false)
    private val skipAi = settingsRepository.skipAi.stateIn(scope, SharingStarted.Eagerly, false)
    /** The current track was picked by the user, not reached by the queue: a mark never takes it away. */
    private var currentChosen = true
    /** A track already left because its mark came after it started: never left twice. */
    private var leftForMark: String? = null
    private val smoothOn = settingsRepository.smoothPlayback.stateIn(scope, SharingStarted.Eagerly, true)

    /** Whether the link is uneven: the music waited for data mid-track. */
    private val steadiness = LinkSteadiness(SystemClock::elapsedRealtime)
    /** The track that has been heard: only its stops count, not the wait before a track starts. */
    private val heard = HeardTrack()

    /** A pause the device slept through: Play opens the track afresh instead of the stale one. */
    private val afterRest = AfterRest()

    /**
     * The output got stuck once in this run (media3: no sound taken for 10 s, ERROR_CODE_TIMEOUT): from now on the next
     * track is not prepared beside the playing one. With a Bluetooth headset and the screen off (Xiaomi, 1.14.10) the
     * output stood a minute before the end of every track, when the next one was readied beside it; the retry from the
     * same second fell in that minute again and readied it again — the same piece over and over. Such a device keeps
     * doing it, so for the rest of the run the next track starts the usual way when the playing one ends.
     */
    @Volatile
    private var earlyStandbyOff = false
    private var stallLastedJob: Job? = null
    private var stallConfirmJob: Job? = null
    private var stallCountedForCurrentBuffering = false

    /** A track of the network waiting to start sounding: since when, and its title. */
    private var startWait: Pair<Long, String?>? = null
    /** Light streams already asked for while the link is uneven, so a prepared track is not asked twice. */
    private val lightStreams = mutableMapOf<String, Pair<TrackPreloadManager.ResolvedStream, Long>>()

    private val _waveSeed = MutableStateFlow<TrackDetailsDto?>(null)
    /** The track a "wave by track" was started from; null while My Wave (or anything else) plays. */
    val waveSeed: StateFlow<TrackDetailsDto?> = _waveSeed.asStateFlow()

    private val _waveTuning = MutableStateFlow(WaveTuning())
    /** The current station's character, mood and language. */
    // UI follows the latest choice, while the running station uses only committed settings.
    private val pendingTuning = MutableStateFlow<WaveTuning?>(null)
    val waveTuning: StateFlow<WaveTuning> = combine(_waveTuning, pendingTuning) { active, pending ->
        pending ?: active
    }.stateIn(scope, SharingStarted.Eagerly, _waveTuning.value)
    val waveRefreshing: StateFlow<Boolean> = pendingTuning.map { it != null }
        .stateIn(scope, SharingStarted.Eagerly, false)
    private var waveRefreshJob: Job? = null
    private var refreshVersion = 0L
    private val manualWaveIds = linkedSetOf<String>()
    private val dislikedWaveIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var audibleTrackId: String? = null
    private val clearingReserve = MutableStateFlow(false)
    private var clearedQueue = false
    private var waitingForNext = false
    private var standbyUsesReserve = false
    private var preparedId: String? = null
    private val eligibilityVersion = MutableStateFlow(0L)

    private val _trackWaveStarted = MutableSharedFlow<TrackDetailsDto>(extraBufferCapacity = 1)
    /** A wave by a track has just started: the screen offers to undo it. */
    val trackWaveStarted: SharedFlow<TrackDetailsDto> = _trackWaveStarted

    private data class BeforeTrackWave(
        val source: PlaylistSource,
        val playlist: List<TrackDetailsDto>,
        val trackId: String?,
        val positionMs: Long,
        val seed: TrackDetailsDto?
    )

    private var beforeTrackWave: BeforeTrackWave? = null

    /** The server has said the account has no Plus: nothing plays (the app shows how to get it). */
    val plusMissing: StateFlow<Boolean> = authRepository.activeAccount
        .map { it?.plusMissing == true }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, authRepository.getActiveAccount()?.plusMissing == true)

    private val plusCheckTick = MutableStateFlow(0L)

    /** Strict Plus gate (#23): requires active subscription verified online <= 24h ago and not expired. */
    val plusBlocked: StateFlow<Boolean> = combine(authRepository.activeAccount, plusCheckTick) { acc, _ ->
        acc != null && !acc.hasVerifiedActivePlus()
    }.distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, authRepository.getActiveAccount()?.let { !it.hasVerifiedActivePlus() } ?: false)

    // The catalogue can already be blocked when the separate offline grant ends.
    val downloadAccess = combine(authRepository.activeAccount, plusCheckTick) { account, _ ->
        account?.hasDownloadAccess() == true
    }.stateIn(scope, SharingStarted.Eagerly, downloadsAvailable())

    fun downloadsAvailable(): Boolean = authRepository.getActiveAccount()?.hasDownloadAccess() == true

    /** A catalogue-only action (streaming, catalogue download, wave). */
    fun isPlusBlocked(): Boolean = !catalogueAvailable()

    fun catalogueAvailable(): Boolean = authRepository.getActiveAccount()?.hasVerifiedActivePlus() == true
    fun activatedProfile(): Boolean = authRepository.getActiveAccount()?.activated == true
    fun canPlay(track: TrackDetailsDto?): Boolean = canPlayFrom(track, _currentSource.value)

    private fun canPlayFrom(track: TrackDetailsDto?, source: PlaylistSource): Boolean {
        val account = authRepository.getActiveAccount() ?: return false
        if (account.allowsPlayback(
                personal = track?.isLocal == true && track.localUri?.startsWith("content://") == true,
                station = track?.isRadio == true
            )
        ) return true
        // Only this source guarantees a local URI and no fallback to a stream or the road reserve.
        if (source != PlaylistSource.DOWNLOADS || !account.hasDownloadAccess()) return false
        if (track == null || track.available == false) return false
        if (track.isLocal || track.isRadio) return false
        val id = track.idString
        return downloadManager.isKnownDownloaded(id) &&
            (libraryRepository.isLikedInFolder(account.folderName, id) || offlineCollections?.keepsForCurrentProfile(id) == true) &&
            authRepository.getActiveAccount()?.uid == account.uid
    }

    fun currentPlaybackAllowed(): Boolean = canPlay(_currentTrack.value)

    fun stopForMissingPlus() {
        plusCheckTick.value = System.currentTimeMillis()
        if (currentPlaybackAllowed()) return
        recordExplicitPlusStop("missing_plus")
        pauseInternal(StopCause.NO_PLUS, "missing_plus", emitListenerPause = false, silent = false)
        playerRepository.stop()
    }

    private fun recordExplicitPlusStop(reason: String) {
        if (playerRepository.isPlaying.value || _isStarting.value) {
            journal.recordExplicitStop(StopCause.NO_PLUS, _currentTrack.value?.title, detail = reason)
        }
    }

    /** Every way in to the music asks this first. */
    private fun blocked(track: TrackDetailsDto? = null, source: PlaylistSource = _currentSource.value): Boolean {
        if (canPlayFrom(track, source)) return false
        plusCheckTick.value = System.currentTimeMillis()
        if (activatedProfile()) {
            val verify = authRepository.getActiveAccount()?.plusMissing != true && !downloadsAvailable()
            showMessage(context.getString(if (verify) R.string.access_verify_online else R.string.catalogue_requires_plus))
        }
        return true
    }

    internal val mediaMute = MediaMute()
    private var spokenSyncJob: Job? = null
    private val tracker = com.korenskoy.yandexmusic.data.history.ListeningTracker(context, authRepository, scope) {
        spokenSyncJob?.cancel()
        spokenSyncJob = scope.launch {
            delay(1500)
            // Room already holds the dirty bookmark. Do not fetch a remote collection to
            // acknowledge a local seek while the user is listening from Downloads.
            currentSource.first { it != PlaylistSource.DOWNLOADS }
            // Debounce pending seeks, never cancel a transfer that has already started.
            spokenSyncJob = null
            spokenSync?.reconcile()
        }
    }
    internal val listening by lazy { com.korenskoy.yandexmusic.data.history.ListeningStore.get(context) }

    internal suspend fun spokenTracks(album: String): List<TrackDetailsDto> {
        val owner = com.korenskoy.yandexmusic.domain.repository.AccountSession.capture(authRepository) ?: return emptyList()
        val parent = api.getAlbumWithTracks(album, owner).takeIf { it.error == null }?.result ?: return emptyList()
        owner.checkCurrent()
        if (parent.idString != album) return emptyList()
        return parent.tracks.map { it.withSpokenParent(parent) }
    }

    internal suspend fun refreshSpoken(album: String, tracks: List<TrackDetailsDto>) {
        val uid = authRepository.activeAccount.value?.uid ?: return
        spokenSync?.refreshAlbum(uid, album, tracks.filter { it.isSpoken }.map { it.idString })
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal fun resumePosition(tracks: List<TrackDetailsDto>) =
        authRepository.activeAccount.map { it?.uid }.distinctUntilChanged().flatMapLatest { owner ->
            if (owner == null || tracks.none { it.isSpoken }) flowOf(null) else {
                val selection = SpokenSelection(tracks)
                listening.dao.positions(owner).map { points ->
                    selection.start(points)?.position?.takeIf { it > 0L }
                }
            }
        }

    private var spokenStart: Job? = null

    internal suspend fun syncSpokenOutsideDownloads() {
        if (!downloadsOnly) spokenSync?.reconcile()
    }

    /** Retain the queue's source when picking a chapter from the player or Android Auto. */
    internal fun playSelection(trackId: String, playlist: List<TrackDetailsDto>, source: PlaylistSource? = null) {
        val inDownloads = (source ?: currentSource.value) == PlaylistSource.DOWNLOADS
        if (!inDownloads && playlist.firstOrNull { it.idString == trackId }?.isSpoken == true) {
            playSpoken(playlist, trackId)
        } else {
            playTrack(trackId, playlist, source)
        }
    }

    internal suspend fun refreshSpokenForPlayback(uid: String) {
        if (networkMonitor.isCurrentlyConnected()) spokenSync?.beforePlayback(uid)
    }

    internal fun playSpoken(tracks: List<TrackDetailsDto>, part: String? = null) {
        if (tracks.isEmpty() || !catalogueAvailable()) return
        val owner = authRepository.activeAccount.value?.uid ?: return
        val revision = playbackRequestRevision
        val session = authRepository.sessionGeneration
        val selection = SpokenSelection(tracks, part)
        if (!selection.valid) return
        spokenStart?.cancel()
        spokenStart = scope.launch {
            refreshSpokenForPlayback(owner)
            val positions = listening.dao.positions(owner).first()
            val start = selection.start(positions) ?: return@launch
            if (session != authRepository.sessionGeneration || revision != playbackRequestRevision ||
                authRepository.activeAccount.value?.uid != owner) return@launch
            if (audioFocusBridge.headUnitAsleep || audioFocusBridge.isCallActive()) return@launch
            playTrack(start.partId, tracks, PlaylistSource.SEARCH, crossfade = false, startPositionMs = start.position)
        }
    }

    internal fun playFromHistory(track: TrackDetailsDto): Boolean {
        if (!canPlay(track) || track.available == false || mediaMute.muted) return false
        val current = _currentTrack.value
        if (current?.idString == track.idString) return true
        if (current == null || current.isRadio) {
            playTrack(track.idString, listOf(track), PlaylistSource.SEARCH)
        } else {
            val queue = _currentPlaylist.value.toMutableList()
            val index = activeIndex(queue, current.idString) + 1
            queue.add(index, track)
            if (_currentSource.value == PlaylistSource.VIBE) manualWaveIds.add(track.idString)
            playTrack(track.idString, queue, queueIndex = index)
        }
        return true
    }

    init {
        AppIntegrity.probePlayback(context)
        // Observe the download deadline even if catalogue access expired days earlier.
        scope.launch {
            authRepository.activeAccount.collectLatest { account ->
                while (true) {
                    val now = TimeSync.currentTimeMillis()
                    val remaining = account?.downloadDeadlineMs?.minus(now)?.takeIf { it > 0L }
                    delay(minOf(PLUS_CLOCK_TICK_MS, remaining ?: PLUS_CLOCK_TICK_MS))
                    plusCheckTick.value = System.currentTimeMillis()
                }
            }
        }
        // A subscription change never invalidates local files or live radio for an activated profile.
        combine(plusBlocked, downloadAccess) { blocked, downloads -> blocked to downloads }
            .onEach { (blockedNow, _) ->
                if (!blockedNow) return@onEach
                standbyJob?.cancel()
                playerRepository.dropStandby()
                if (currentPlaybackAllowed()) return@onEach
                if (authRepository.getActiveAccount()?.activated != true) {
                    recordExplicitPlusStop("plus_blocked")
                    stopAndClear()
                } else {
                    pauseInternal(StopCause.NO_PLUS, "plus_grace_expired", emitListenerPause = false, silent = false)
                    playerRepository.stop()
                }
            }.launchIn(scope)
        combine(plusBlocked, playerRepository.isPlaying, _currentTrack) { blockedNow, playing, track ->
            blockedNow && playing && !canPlay(track)
        }
            .onEach {
                if (it) {
                    journal.expectPause(StopCause.NO_PLUS)
                    playerRepository.pause()
                }
            }
            .launchIn(scope)
        // Volume normalization & quiet radio compensation: loud masters are attenuated when normalization is on,
        // while quiet news/talk radio stations (< -16 LUFS) always receive safe positive DSP boost + speech AGC.
        var previousGains = emptyMap<String, Float>()
        var previousBoosts = emptyMap<String, TrackBoost>()
        combine(_currentPlaylist, settingsRepository.normalizeVolume) { queue, normalizeOn ->
            normalizeVolumeEnabled = normalizeOn
            val gains = mutableMapOf<String, Float>()
            val boosts = mutableMapOf<String, TrackBoost>()
            for (track in queue) {
                val (g, b) = computeGainAndBoost(track, normalizeOn)
                if (g != null) gains[track.idString] = g
                if (b != null) boosts[track.idString] = b
            }
            gains.toMap() to boosts.toMap()
        }.distinctUntilChanged().onEach { (gains, boosts) ->
            // The previous queue's gains stay one more turn: the track fading out over a crossfade into another
            // queue (the wave into the radio) lost its gain and grew louder for the fade (1.14.11 feedback)
            val mergedGains = if (gains.isEmpty()) gains else previousGains + gains
            val mergedBoosts = if (boosts.isEmpty()) boosts else previousBoosts + boosts
            lastTrackGains = mergedGains
            lastTrackBoosts = mergedBoosts
            playerRepository.setTrackGains(mergedGains)
            playerRepository.setTrackBoosts(mergedBoosts)
            previousGains = gains
            previousBoosts = boosts
        }.launchIn(scope)
    }

    @Volatile
    private var normalizeVolumeEnabled = false
    private var lastTrackGains: Map<String, Float> = emptyMap()
    private var lastTrackBoosts: Map<String, TrackBoost> = emptyMap()

    private fun computeGainAndBoost(track: TrackDetailsDto, normalizeOn: Boolean): Pair<Float?, TrackBoost?> {
        if (track.isRadio) {
            val station = stationFor(track.idString)
            val lufs = track.r128?.integrated ?: station?.loudness
            val talk = station?.category == RadioCategory.TALK
            return when {
                lufs != null && lufs < Loudness.QUIET_RADIO_THRESHOLD_LUFS -> {
                    val split = Loudness.splitFor(lufs, allowBoost = true)
                    null to if (split.boostDb > 0f || talk) TrackBoost(split.boostDb, speechAgc = talk) else null
                }
                normalizeOn && lufs != null -> {
                    Loudness.gainFor(lufs) to if (talk) TrackBoost(0f, speechAgc = true) else null
                }
                talk -> null to TrackBoost(0f, speechAgc = true)
                else -> null to null
            }
        }
        return (if (normalizeOn) track.r128?.integrated?.let { Loudness.gainFor(it) } else null) to null
    }

    private fun ensureGainAndBoostFor(track: TrackDetailsDto) {
        val (g, b) = computeGainAndBoost(track, normalizeVolumeEnabled)
        val id = track.idString
        if (g != null && lastTrackGains[id] != g) {
            val next = lastTrackGains + (id to g)
            lastTrackGains = next
            playerRepository.setTrackGains(next)
        }
        if (b != null && lastTrackBoosts[id] != b) {
            val next = lastTrackBoosts + (id to b)
            lastTrackBoosts = next
            playerRepository.setTrackBoosts(next)
        }
    }

    @Volatile
    private var preferredGenres: Set<String> = emptySet()

    /** "Моя волна": its own list, preview and fetching; new tracks join the queue while the wave plays. */
    private val wave = WaveQueue(
        api = api,
        cacheManager = cacheManager,
        scope = scope,
        recent = recentPlayedTrackIds,
        isOffline = { isOffline() || !catalogueAvailable() },
        userFolder = { activeUserFolder },
        keep = { it.available != false && !it.matchesAny(dislikedWaveIds) && !filteredContent(it) },
        onGathered = { offered, heard -> if (offered > 0) journal.record(PlaybackJournal.Kind.WAVE_BATCH, valueMs = offered.toLong(), count = heard) },
        tuningProvider = { _waveTuning.value },
        historyStore = waveHistoryStore,
        shelfStore = waveTuningStore,
        accountKeyProvider = { waveAccountKey },
        preferredGenresProvider = { preferredGenres },
        favorites = FavoriteArtistSongs(api, likedArtists, libraryRepository, cacheManager),
        favoriteEligible = { it in likedArtists.likedIds.value },
        explicitAllowed = { !skipExplicit.value },
        activeQueue = {
            if (_currentSource.value == PlaylistSource.VIBE) {
                _currentPlaylist.value.drop(_currentIndex.value.coerceAtLeast(0))
            } else emptyList()
        },
        // Appended to the queue as it is now: tracks the user removed or moved stay that way
        onFresh = { fresh ->
            if (_currentSource.value == PlaylistSource.VIBE) {
                // A small artist catalogue can legitimately return an older song after exhaustion.
                // Remove its historic slot only, otherwise distinctBy would swallow the entire next round.
                val old = _currentPlaylist.value
                val incoming = fresh.identitySet()
                val oldIndex = activeIndex(old, _currentTrack.value?.idString)
                val merged = (old.filterIndexed { i, track -> i >= oldIndex || !track.matchesAny(incoming) } +
                    fresh).distinctBy { it.idString }
                val currentId = _currentTrack.value?.idString
                _currentPlaylist.value = trimWavePlaylist(merged, currentId)
                _currentIndex.value = activeIndex(_currentPlaylist.value, currentId)
                launchPersist()
            }
        }
    )

    private fun trimWavePlaylist(list: List<TrackDetailsDto>, currentId: String?): List<TrackDetailsDto> {
        if (list.size <= MAX_WAVE_PLAYLIST_SIZE) return list
        val idx = if (currentId == null) -1 else list.indexOfFirst { it.idString == currentId }
        val from = if (idx >= 0) (idx - WAVE_HISTORY_KEEP_BEHIND).coerceAtLeast(0) else 0
        return list.drop(from).take(MAX_WAVE_PLAYLIST_SIZE)
    }
    val isFetchingMoreQueue: StateFlow<Boolean> get() = wave.isFetching

    private val failedFeedbackQueue = ArrayDeque<RotorFeedback>()

    /** The wave's feedback, sent one after another in the order it happened ("started" before "finished"). */
    private val rotorFeedback = Channel<RotorFeedback>(Channel.UNLIMITED)

    init {
        scope.launch(Dispatchers.IO) {
            for (item in rotorFeedback) deliverFeedback(item)
        }
    }

    /** What the wave will play when it is started; shown on the wave page while the wave is not playing. */
    val wavePreview: StateFlow<List<TrackDetailsDto>> get() = wave.preview
    private var libraryTracks: List<TrackDetailsDto> = emptyList()

    private val link = LinkTracker(SystemClock::elapsedRealtime)
    private val unresolved = UnresolvedTracks(SystemClock::elapsedRealtime)
    private val _linkState = MutableStateFlow(LinkState.GOOD)
    /** How the music gets through right now: the "Слабая связь" and "Нет связи" labels. */
    val linkState: StateFlow<LinkState> = _linkState.asStateFlow()

    /** The track now coming from a stream: only its sound proves the link is good again. */
    private var streamingTrackId: String? = null
    private var playingCopyId: String? = null
    /** Nothing on the device to play: the music continues by itself once the connection is back. */
    private var waitingForConnection = false
    /** What the music left for a mix of what is on the device, to go back to once the connection is good. */
    private val _inOfflineMix = MutableStateFlow(false)
    val inOfflineMix: StateFlow<Boolean> = _inOfflineMix.asStateFlow()
    private var returnPoint: ReturnPoint? = null
        set(value) {
            field = value
            _inOfflineMix.value = value != null
        }

    private class ReturnPoint(
        val source: PlaylistSource,
        val queue: List<TrackDetailsDto>,
        val leftTrackId: String?,
        val waveSeed: TrackDetailsDto? = null
    )

    private val delivery = preloadManager.delivery
    val deliveryLevel: StateFlow<DeliveryLevel> = delivery.level
    private val aheadBudget = AheadBudget()
    private val soundChoice = combine(soundMode.quality, soundMode.codecs) { quality, formats -> quality to formats }
    private val reserveRevision = combine(
        _currentPlaylist, _currentTrack, _repeatMode, soundChoice, networkMonitor.route
    ) { _, track, repeat, choice, route ->
        listOf(track?.idString, repeat, choice, route)
    }.combine(eligibilityVersion) { revision, _ -> revision + upcomingTracks().map { it.idString } }

    private fun reserveDepth(): Int {
        val route = delivery.route
        if (downloadsOnly || !route.validated || _repeatMode.value == RepeatMode.ONE) return 0
        return LookAhead.depth(deliveryLevel.value, soundMode.quality.value, route.restricted)
    }

    private val reserveKeeper = ReserveKeeper(
        scope = scope,
        reserve = reserve,
        limitMb = settingsRepository.roadReserveMb,
        mayFill = combine(
            playerRepository.isPlaying,
            _linkState,
            _currentTrack,
            authRepository.isAuthorized(),
            deliveryLevel
        ) { playing, state, track, signedIn, level ->
            playing && signedIn && state == LinkState.GOOD && level.ahead > 0 &&
                track != null && !track.isRadio && !track.isLocal && !track.isSpoken
        }.combine(clearingReserve) { canFill, clearing -> canFill && !clearing }
            .combine(plusBlocked) { canFill, noPlus -> canFill && !noPlus }
            .combine(currentSource) { canFill, source -> canFill && source != PlaylistSource.DOWNLOADS },
        resolve = { id -> if (downloadsOnly) null else preloadManager.resolveForCache(id) },
        // The playing track comes first: the cache fills only while it has enough in hand
        streamNeedsTheLine = {
            val ahead = playerRepository.bufferedAheadMs
            val settled = if (ahead == Long.MAX_VALUE || playingCopyId != null ||
                playerRepository.currentTrackId.value?.let(preloadManager::hasPlayableCopy) == true
            ) 4_000L else TRACK_SETTLE_MS
            isBuffering.value || !playerRepository.isPlaying.value || playerRepository.inTransition ||
                playerRepository.soundingTrackId.value != _currentTrack.value?.idString ||
                progress.value < settled || (ahead < RESERVE_HEADROOM_MS && settled == TRACK_SETTLE_MS)
        },
        upcoming = { upcomingTracks() },
        moreTracks = { emptyList() },
        isDownloaded = preloadManager::hasPlayableCopy,
        onStored = { track ->
            scope.launch {
                if (upcomingTracks().firstOrNull()?.idString == track.idString && playerRepository.isPlaying.value) {
                    prepareStandby(track)
                }
                if (!downloadsOnly) prefetchCovers(context, listOf(track), listOf(CoverSize.Small))
            }
        },
        resolveTrack = { track -> if (downloadsOnly) null else preloadManager.resolveForCache(track.idString, track) },
        protectedWindow = { protectedWindow.hardKeepIds to protectedWindow.softKeepIds },
        depth = ::reserveDepth,
        waitingForEstimate = { soundMode.quality.value == SoundQuality.AUTO && delivery.waitForEstimate() },
        route = { delivery.route },
        revision = reserveRevision,
        soundChoice = soundChoice,
        budget = aheadBudget,
        sample = delivery::sample,
        compressed = preloadManager::compressedForReserve,
        busy = { id -> _currentTrack.value?.idString == id || downloadManager.isDownloading(id) }
    )

    private var currentPlayJob: Job? = null
    private var replaySeek: Job? = null
    private var resumeAfterSeek = false
    private var bufferingWatchdog: Job? = null
    private var stallWatchdog: Job? = null
    /** Incremented on every explicit start/stop so stale async callbacks can tell they were superseded. */
    private var startRequestId = 0L

    // A buffered item can still fail after Pause. Only a new start or resume may recover it.
    private var playerPausedByController = false

    /** Main thread. A retry is still a playback request even when ExoPlayer is idle. */
    internal fun hasPlaybackIntent(): Boolean =
        playerRepository.isPlaying.value || _isStarting.value || pendingPlaybackJob() != null

    /** A service teardown must also silence an in-flight transition and cancel deferred starts. */
    internal fun onPlaybackServiceStopping() {
        mediaMute.cancelResume()
        playerPausedByController = true
        if (hasPlaybackIntent() || hasPendingStartForFocusLoss() || playerRepository.activePlayerState.value.playWhenReady) {
            pauseForFocus(StopCause.FOCUS_DENIED, "Playback service stopped", silent = true)
        }
    }

    internal fun pauseForHeadUnitSleep(detail: String) {
        mediaMute.cancelResume()
        if (hasPlaybackIntent() || hasPendingStartForFocusLoss()) {
            pause(StopCause.USER_DEVICE, detail)
        } else {
            // The player can report its error just before the retry is scheduled.
            playerPausedByController = true
        }
    }

    internal fun onMediaMute(muted: Boolean, frame: FocusFrame? = null) {
        if (muted != mediaMute.muted) {
            journal.focusTrace.signal(if (muted) FocusEvent.MUTE else FocusEvent.UNMUTE, frame)
        }
        val waitForLink = waitingForConnection
        val advance = waitingForNext
        val active = hasPlaybackIntent() || waitForLink
        // At natural end the player is already silent. Preserve the automatic transition
        // before pause clears playWhenReady and invalidates the queued end notification.
        val end = if (muted && !mediaMute.muted && !active) playerRepository.endBeforePause() else null
        mediaMute.changed(
            value = muted,
            active = active || end != null,
            interrupted = audioFocusBridge.isCallActive() || audioFocusBridge.headUnitAsleep,
            revision = { startRequestId },
            pause = { pause(StopCause.USER_DEVICE, "Mute", silent = true) },
            resume = resume@{
                if (!currentPlaybackAllowed() || _currentTrack.value == null) return@resume
                if (end != null) {
                    onTrackEnded(end)
                } else if (waitForLink) {
                    waitingForConnection = true
                    waitingForNext = advance
                    resumeIfConnected()
                } else play()
            }
        )
    }
    internal val waitingForNetwork: Boolean get() = waitingForConnection
    /** Main thread. Mirrors the natural end offer without treating an ended queue as playing. */
    internal fun hasPendingStartForFocusLoss(): Boolean {
        return waitingForConnection || radioReconnectPending || spokenStart?.isActive == true || hasPendingNaturalEnd()
    }

    // isPlaying is cleared before the queued end is consumed. An explicit pause clears playWhenReady.
    internal fun hasPendingNaturalEnd(): Boolean {
        val player = playerRepository.activePlayerState.value
        return player.playWhenReady && player.playbackState == Player.STATE_ENDED
    }

    internal val playbackRequestRevision: Long get() = startRequestId
    private var retriedTrackId: String? = null
    private var consecutiveFailedTracks = 0
    private var radioRetryCount = 0
    private var radioRetryJob: Job? = null
    private var radioPauseStopJob: Job? = null
    private var smoothSwitchJob: Job? = null
    private var troubleCheckJob: Job? = null
    private var tuningJob: Job? = null
    private var waveSwitchJob: Job? = null
    private var persistJob: Job? = null
    @Volatile
    private var audibleEpoch = 0L
    private var offlineSkipDepth = 0
    private var isInitialVibeWaitJob: Job? = null
    /** Completes once the saved session (if any) has been loaded from disk. */
    private val sessionRestored = CompletableDeferred<Unit>()
    private val offlineIndexWaitOver = MutableStateFlow(false)
    private val _isSessionRestored = MutableStateFlow(false)
    val isSessionRestored: StateFlow<Boolean> = _isSessionRestored.asStateFlow()

    private val activeUserFolder: String
        get() = authRepository.getActiveAccount()?.folderName ?: "default"

    private val waveAccountKey: String
        get() = authRepository.getActiveAccount()?.let { if (it.hasRealUid) it.uid else it.folderName } ?: "default"

    init {
        playerRepository.trackEndedEvent.onEach(::onTrackEnded).launchIn(scope)
        playerRepository.prepareNextTrackEvent.onEach { prepareNextTrackInQueue() }.launchIn(scope)
        playerRepository.skipNextEvent.onEach { playNext() }.launchIn(scope)
        playerRepository.skipPrevEvent.onEach { playPrev() }.launchIn(scope)
        playerRepository.playbackErrorEvent.onEach {
            if (!playerPausedByController && !mediaMute.muted) onPlaybackFailure(it)
        }.launchIn(scope)
        combine(settingsRepository.crossfadeSeconds, currentTrack, PlaybackQueue::crossfadeMs)
            .distinctUntilChanged()
            .onEach { playerRepository.setCrossfadeDuration(it) }
            .launchIn(scope)
        var preferredGenresInitialized = false
        settingsRepository.preferredGenres
            .distinctUntilChanged()
            .onEach { genres ->
                preferredGenres = genres
                if (preferredGenresInitialized && wave.station == WaveQueue.MY_WAVE) {
                    restartWaveAfterCurrent()
                }
                preferredGenresInitialized = true
            }
            .launchIn(scope)
        settingsRepository.shufflePinned
            .onEach { shufflePinned = it }
            .launchIn(scope)
        settingsRepository.roadReserveMb
            .onEach { mb -> protectedWindow.limitBytes = mb * 1024L * 1024L }
            .launchIn(scope)
        combine(_currentPlaylist, _currentTrack) { queue, current -> queue to current }
            .onEach { (queue, current) -> protectedWindow.updateWindow(queue, current, recentPlayedTrackIds.snapshot()) }
            .launchIn(scope)
        censorBypass.trackCount
            .onEach {
                failedBypassTrackIds.clear()
                failedBypassUrls.clear()
            }
            .launchIn(scope)
        playerRepository.detectedAudioFormat
            .onEach { fmt ->
                val current = _currentTrack.value ?: return@onEach
                if (fmt == null || fmt.trackId != current.idString) return@onEach
                if (current.isLocal || playerRepository.currentTrackId.value != fmt.trackId) return@onEach
                val source = current.activeDeliverySource(playerRepository.getPlayer().currentMediaItem, reserve.tempDirPath())
                _streamQuality.value = when {
                    source == DeliverySource.UNKNOWN -> return@onEach
                    fmt.codec.equals("FLAC", ignoreCase = true) -> when (source) {
                        DeliverySource.DOWNLOAD -> "FLAC · ОФЛАЙН"
                        DeliverySource.CACHE -> _streamQuality.value?.takeIf { it.startsWith("FLAC") } ?: "FLAC · LOSSLESS"
                        else -> "FLAC · LOSSLESS"
                    }
                    fmt.bitrateKbps <= 0 -> return@onEach
                    else -> {
                        val label = when (source) {
                            DeliverySource.CACHE -> R.string.quality_from_cache
                            DeliverySource.DOWNLOAD -> R.string.quality_offline_known
                            else -> R.string.quality_stream
                        }
                        val actual = context.getString(label, fmt.codec.uppercase(), fmt.bitrateKbps)
                        _streamQuality.value?.takeIf { it.startsWith("$actual ·") && source == DeliverySource.STREAM } ?: actual
                    }
                }
            }
            .launchIn(scope)

        // Another track in the player: not heard yet, whichever way it started (a crossfade, a source of its own)
        playerRepository.currentTrackId.onEach { heard.onStart() }.launchIn(scope)

        // A track that actually renders audio resets error recovery.
        combine(playerRepository.progress, playerRepository.soundingTrackId, playerRepository.isPlaying,
            playerRepository.isBuffering) { position, sounding, playing, buffering ->
            tracker.tick(sounding, position, _currentSource.value.name, playing && !buffering)
        }.launchIn(scope)

        combine(playerRepository.soundingTrackId, playerRepository.isBuffering, playerRepository.currentTrackId) { sounding, buffering, current ->
            sounding?.takeIf { it == current && !buffering }
        }
            .distinctUntilChanged()
            .onEach { audible ->
                if (audible != null) {
                    // A request, failed resolution or cancelled standby is not a play.
                    val actual = _currentTrack.value
                    if (actual != null && actual.idString == audible && audible != audibleTrackId) {
                        audibleTrackId = audible
                        if (!actual.isLocal && !actual.isRadio) {
                            recordTrackPlayed(actual)
                            reserve.markPlayed(audible)
                            if (_currentSource.value == PlaylistSource.VIBE && _waveTuning.value.favoriteArtistsOnly) {
                                wave.remove(audible)
                            }
                        }
                    }
                    audibleEpoch++
                    _isStarting.value = false
                    consecutiveFailedTracks = 0
                    offlineSkipDepth = 0
                    retriedTrackId = null
                    heard.onAudible(playerRepository.currentTrackId.value)
                    if (streamingTrackId != null && streamingTrackId == _currentTrack.value?.idString) {
                        blockedStreamHost = null
                        blockedStreamHostAtMs = 0L
                        streamReturn.onAudible()
                        updateLink(LinkReason.STREAM_SOUNDS) { onStreamAudible() }
                    }
                }
            }
            .launchIn(scope)

        // The player stopped wanting to play with a track still loaded (focus loss during a call, a Bluetooth
        // unplug, a manual pause): no start is in flight any more. Clearing this flag stops the "loading" spinner
        // from sticking and lets play()/resume() run again afterwards (it early-returns while a start is pending).
        playerRepository.isPlaying
            .onEach { wantsToPlay ->
                if (!wantsToPlay && playerRepository.currentTrackId.value != null) _isStarting.value = false
                if (wantsToPlay) afterRest.onPlaying() else {
                    tracker.flush()
                    afterRest.onPaused()
                }
            }
            .launchIn(scope)

        // Watchdog: a stream that never finishes buffering (a dead link that reports no error) would spin forever.
        // After a timeout, treat it as a failure so the usual retry/skip recovery kicks in instead of a stuck UI.
        isBuffering
            .onEach { buffering ->
                bufferingWatchdog?.cancel()
                stallWatchdog?.cancel()
                if (buffering) {
                    val currentTrackSnap = _currentTrack.value
                    val trackId = currentTrackSnap?.idString
                    val isLiveRadio = currentTrackSnap?.isRadio == true
                    stallWatchdog = scope.launch {
                        delay(LINK_STALL_MS)
                        val stalled = _currentTrack.value?.takeIf { it.idString == trackId && it.isStreamed }
                        if (isBuffering.value && stalled != null) onStreamStalled(stalled)
                    }
                    bufferingWatchdog = scope.launch {
                        delay(if (isLiveRadio) RADIO_BUFFERING_TIMEOUT_MS else BUFFERING_TIMEOUT_MS)
                        if (isBuffering.value && _currentTrack.value?.idString == trackId && trackId != null) {
                            Log.w(TAG, "Buffering watchdog fired for $trackId")
                            onPlaybackFailure(PlaybackFailure(trackId, if (isLiveRadio) 0L else progress.value, "BUFFERING_TIMEOUT"))
                        }
                    }
                }
            }
            .launchIn(scope)

        watchTheSteadiness()
        tellOfAClosedApp()
        watchAiMarks()
        watchEligibility()
        keepWaveShelfFilled()
        watchTheLink()
        var previousChoice: Pair<SoundQuality, CodecPolicy>? = null
        soundChoice.distinctUntilChanged().onEach { choice ->
            previousChoice?.let { before -> onSoundModeChanged(formatsChanged = choice.second != before.second) }
            previousChoice = choice
        }.launchIn(scope)
        reserveKeeper.start()

        // Persist the position while playing so a killed process resumes close to where it stopped.
        // While the screen is off, reduce disk wakeups to every 90s (#10).
        scope.launch {
            while (true) {
                val interval = if (screenInteractive.isScreenOn()) SNAPSHOT_INTERVAL_MS else SNAPSHOT_INTERVAL_SCREEN_OFF_MS
                delay(interval)
                if (playerRepository.isPlaying.value) persistSession()
            }
        }

        scope.launch {
            reserve.awaitInitialScan()
            downloadManager.awaitInitialScan()
            offlineIndexWaitOver.value = true
        }

        scope.launch {
            try {
                loadUserState(activeUserFolder, restoreSession = true)
            } finally {
                _isSessionRestored.value = true
                sessionRestored.complete(Unit)
            }
        }
    }

    // region Public API

    fun updateLibrary(tracks: List<TrackDetailsDto>) {
        libraryTracks = tracks
    }

    private fun likedPool(): List<TrackDetailsDto> = libraryRepository.likedTracks.value.ifEmpty { libraryTracks }.filterNot { it.isSpoken }

    private fun launchPersist() {
        persistJob?.cancel()
        // Capture the current owner, occurrence and position before another UI action can replace them.
        persistJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { persistSession() }
    }

    private fun isSameQueue(a: List<TrackDetailsDto>, b: List<TrackDetailsDto>, trackId: String): Boolean {
        if (a === b) return true
        if (a.size != b.size) return false
        if (a.isEmpty()) return true
        return a.first().idString == b.first().idString &&
            a.last().idString == b.last().idString &&
            b.any { it.idString == trackId }
    }

    internal val radioReconnectPending: Boolean get() = radioRetryJob?.isActive == true

    // Only jobs that can actually start playback. Standby and preload work must not hold focus.
    private fun pendingPlaybackJob(): Job? =
        radioRetryJob?.takeIf { it.isActive } ?: currentPlayJob?.takeIf { it.isActive }

    /** Keep listening for LOSS across radio backoff and stream lookups, including chained retries. */
    internal suspend fun awaitPendingPlayback() {
        while (true) {
            val pending = pendingPlaybackJob() ?: return
            pending.join()
        }
    }

    internal fun cancelRadioReconnect() {
        radioRetryJob?.cancel()
        radioRetryJob = null
    }

    private fun cancelActivePlaybackJobs() {
        currentPlayJob?.cancel()
        standbyJob?.cancel()
        cancelRadioReconnect()
        radioPauseStopJob?.cancel()
        isInitialVibeWaitJob?.cancel()
        smoothSwitchJob?.cancel()
        troubleCheckJob?.cancel()
        tuningJob?.cancel()
        waveSwitchJob?.cancel()
        returnTrial?.cancel()
    }

    private fun activeIndex(queue: List<TrackDetailsDto>, id: String?): Int =
        _currentIndex.value.takeIf { it in queue.indices && queue[it].idString == id }
            ?: queue.indexOfFirst { it.idString == id }

    fun playTrack(
        trackId: String,
        playlist: List<TrackDetailsDto>,
        source: PlaylistSource? = null,
        crossfade: Boolean = true,
        startPositionMs: Long = 0L,
        /** Picked by the user (a row, a search, the voice); false when the queue moves on by itself. */
        chosen: Boolean = true,
        respectShufflePin: Boolean = true,
        queueIndex: Int = -1
    ) {
        val selected = queueIndex.takeIf { playlist.getOrNull(it)?.idString == trackId }
            ?: playlist.indexOfFirst { it.idString == trackId }
        val track = playlist.getOrNull(selected) ?: return
        if (mediaMute.muted) {
            if (chosen) mediaMute.cancelResume()
            return
        }
        if (blocked(track, source ?: _currentSource.value)) {
            if (!chosen) pause(StopCause.NO_PLUS)
            return
        }
        sleepFading = false
        if (_currentTrack.value?.idString != trackId) leftForMark = null
        // Reached by the wave though heard lately (not the same track started again): counted in the journal
        val heardAgain = !chosen && _currentTrack.value?.idString != trackId && trackId in recentPlayedTrackIds
        if (!chosen && skippedOnTheWay(track)) {
            // Reached by the queue though it is to be passed over (its mark came late): the next that is not
            val next = PlaybackQueue.nextMatching(playlist, selected) { !skippedOnTheWay(it) }
            if (next != null && playlist[next].idString != trackId) {
                playTrack(playlist[next].idString, playlist, source, crossfade, 0L, chosen = false, respectShufflePin = respectShufflePin, queueIndex = next)
            } else {
                pauseForFilters()
            }
            return
        }
        currentChosen = chosen
        if (_currentTrack.value?.idString != trackId) {
            _currentTrack.value?.idString?.let(manualWaveIds::remove)
        }
        if (chosen) {
            failedQueueIds.clear()
            offlineSkipDepth = 0
            radioRetryCount = 0
            failedStreamUrls.remove(trackId)
            degradedToHqIds.remove(trackId)
            degradedToLightIds.remove(trackId)
        }
        cancelRadioReconnect()
        radioPauseStopJob?.cancel()
        standbyJob?.cancel()
        preparedId = null
        standbyUsesReserve = false
        isInitialVibeWaitJob?.cancel()
        smoothSwitchJob?.cancel()
        troubleCheckJob?.cancel()
        cancelReplaySeek()
        startRequestId++
        waitingForConnection = false
        waitingForNext = false
        // A context chosen on purpose: preserve pinned shuffle across finite collections unless user switched back to Wave/Radio.
        var effectivePlaylist = playlist
        source?.let {
            val sameQueue = it == _currentSource.value && isSameQueue(playlist, _currentPlaylist.value, trackId)
            if (it != _currentSource.value || (chosen && !sameQueue)) {
                cancelWaveRefresh()
                clearedQueue = false
                if (it != PlaylistSource.VIBE) manualWaveIds.clear()
            }
            setQueueSource(it)
            returnPoint = null
            if (!sameQueue) {
                if (respectShufflePin && PlaybackQueue.applyPinnedShuffle(it, track, shufflePinned)) {
                    orderBeforeShuffle = playlist.map { it.idString }
                    effectivePlaylist = PlaybackQueue.shuffledAround(playlist, trackId, { item -> item.idString }, currentIndex = selected)
                    _shuffled.value = true
                } else {
                    _shuffled.value = false
                    orderBeforeShuffle = null
                }
            }
            if (it != PlaylistSource.RADIO) radioRetryCount = 0
            if (it == PlaylistSource.RADIO || it == PlaylistSource.VIBE) {
                _repeatMode.value = RepeatMode.OFF
            }
        }
        _currentPlaylist.value = effectivePlaylist
        endPause = EndPause.NONE
        tracker.start(track)
        _currentTrack.value = track
        restoredPositionMs.value = startPositionMs

        if (_currentSource.value != PlaylistSource.VIBE) wave.leave()
        if (heardAgain && _currentSource.value == PlaylistSource.VIBE && track.isStreamed) {
            journal.record(PlaybackJournal.Kind.WAVE_REPEAT, track.title)
        }
        val currentIndex = if (effectivePlaylist === playlist) selected else 0
        _currentIndex.value = currentIndex
        // Resolve only the requested track. Reserve and standby share the upcoming queue.

        // Continuous queue auto-refill: fewer than 8 tracks left in My Wave
        if (_currentSource.value == PlaylistSource.VIBE && effectivePlaylist.size - currentIndex <= 8) {
            wave.fetchMore()
        }

        resolveAndPlay(track, crossfade, startPositionMs, emitStarted = true)
        launchPersist()
    }

    /** Starts the wave from a track of its preview (the wave page's "next up" shelf). */
    fun playWaveFrom(trackId: String) {
        if (blocked()) return
        val waveList = wave.tracks.value
        if (waveList.none { it.idString == trackId }) {
            playMyVibe()
            return
        }
        setQueueSource(PlaylistSource.VIBE)
        playTrack(trackId, waveList, PlaylistSource.VIBE)
    }

    /** Returns once the saved session (track, queue, position) is back, so "continue" has something to continue. */
    suspend fun awaitRestoredSession() {
        sessionRestored.await()
        if (!missingOfflineCopy(_currentTrack.value)) return
        val account = authRepository.getActiveAccount()?.takeIf { it.hasVerifiedActivePlus() } ?: return
        // A service button and the subsequent Play share one bounded wait for the initial scan.
        withTimeoutOrNull(OFFLINE_INDEX_TIMEOUT_MS) {
            if (!offlineIndexWaitOver.value) {
                combine(offlineIndexWaitOver, reserve.entries, downloadManager.downloadedTrackIds) { done, _, _ ->
                    done || _currentTrack.value?.let(::isOnDevice) == true
                }.first { it }
            }
            if (_currentTrack.value?.let(::isOnDevice) == true) return@withTimeoutOrNull
            // A service-only start has no MainViewModel to supply the offline mix.
            if (likedPool().isEmpty() && downloadManager.downloadedTrackIds.value.isNotEmpty()) {
                val cached = cacheManager.loadLikedTracks(account.folderName)
                if (account.token == authRepository.getToken() && likedPool().isEmpty()) libraryTracks = cached
            }
        } ?: run { offlineIndexWaitOver.value = true }
    }

    fun playMyVibe() {
        if (blocked()) return
        if (_currentSource.value != PlaylistSource.VIBE) cancelWaveRefresh()
        if (wave.station != WaveQueue.MY_WAVE) {
            _waveSeed.value = null
            beforeTrackWave = null
            waveSwitchJob?.cancel()
            val request = ++startRequestId
            _isStarting.value = true
            waveSwitchJob = scope.launch {
                val saved = cacheManager.loadWaveQueue(activeUserFolder)
                val tuning = waveTuningStore.loadAsync(waveAccountKey)
                if (request != startRequestId) return@launch
                wave.switchTo(WaveQueue.MY_WAVE, saved)
                _waveTuning.value = tuning ?: WaveTuning()
                playMyVibe()
            }
            return
        }
        if (networkMonitor.isCurrentlyConnected() && blockedStreamHost != null) {
            blockedStreamHost = null
            blockedStreamHostAtMs = 0L
        }
        if (isOffline()) {
            isInitialVibeWaitJob?.cancel()
            setQueueSource(PlaylistSource.VIBE)
            _isStarting.value = true
            val request = ++startRequestId
            isInitialVibeWaitJob = scope.launch {
                val recovered = withTimeoutOrNull(INITIAL_VIBE_WAIT_MS) {
                    networkMonitor.isConnectedFlow.first { it }
                    serverAnswersNow()
                } == true
                if (request != startRequestId) return@launch
                if (recovered) {
                    blockedStreamHost = null
                    blockedStreamHostAtMs = 0L
                    updateLink(LinkReason.SERVER_ANSWERED) { onServerReachable() }
                    playMyVibe()
                } else {
                    _isStarting.value = false
                    playOfflineMix(ReturnPoint(PlaylistSource.VIBE, emptyList(), null, _waveSeed.value))
                }
            }
            return
        }
        setQueueSource(PlaylistSource.VIBE)
        val waveList = wave.tracks.value
        val unplayed = wave.firstUnplayed()
        if (unplayed != null) {
            playTrack(unplayed.idString, waveList, PlaylistSource.VIBE, chosen = false)
            if (waveList.size < 30) wave.fetchMore()
            return
        }

        // Nothing cached yet (first launch): show the loading state and start once tracks arrive.
        val request = ++startRequestId
        _isStarting.value = true
        wave.fetchMore { _ ->
            if (request != startRequestId) return@fetchMore
            val next = wave.firstUnplayed()
            when {
                next != null -> playTrack(next.idString, wave.tracks.value, PlaylistSource.VIBE, chosen = false)
                // Tracks there, all heard lately, and nothing new came: not the same ones again
                wave.tracks.value.isNotEmpty() -> onWaveStuck()
                else -> {
                    _isStarting.value = false
                    showMessage(context.getString(R.string.msg_wave_load_failed))
                }
            }
        }
    }

    /** Plays [tracks] in shuffled order while preserving the original order so turning shuffle off restores it. */
    fun playShuffled(tracks: List<TrackDetailsDto>, source: PlaylistSource) {
        if (tracks.isEmpty()) return
        val shuffledList = tracks.shuffled()
        playTrack(shuffledList.first().idString, shuffledList, source, respectShufflePin = false)
        if (PlaybackQueue.supportsRepeatAndShuffle(source, shuffledList.first().isRadio)) {
            orderBeforeShuffle = tracks.map { it.idString }
            _shuffled.value = true
            launchPersist()
        }
    }

    fun playAllLikedTracks(shuffle: Boolean = false) {
        val pool = likedPool()
        val playlist = if (shuffle) pool.shuffled() else pool
        if (playlist.isEmpty()) return
        playTrack(playlist.first().idString, playlist, PlaylistSource.LIBRARY, respectShufflePin = !shuffle)
        // Shuffled from the start: "Перемешано" is on, and turning it off gives the list's own order
        if (shuffle) {
            orderBeforeShuffle = pool.map { it.idString }
            _shuffled.value = true
            launchPersist()
        }
    }

    /**
     * "Перемешать" / back to the order: the current track plays on, what follows it is shuffled — or put back in
     * the order it had, with the current track at its own place there.
     */
    fun toggleShuffle() {
        val current = _currentTrack.value ?: return
        if (!PlaybackQueue.supportsRepeatAndShuffle(_currentSource.value, current.isRadio)) return
        val currentId = current.idString
        if (_shuffled.value) {
            val original = orderBeforeShuffle
            if (original != null) updateQueueKeepingStandby { queue -> PlaybackQueue.restoredByIds(queue, original) { it.idString } }
            orderBeforeShuffle = null
            _shuffled.value = false
        } else {
            orderBeforeShuffle = _currentPlaylist.value.map { it.idString }
            updateQueueKeepingStandby { queue -> PlaybackQueue.shuffledAround(queue, currentId, { it.idString }, currentIndex = _currentIndex.value) }
            _shuffled.value = true
        }
        val pinned = _shuffled.value
        scope.launch { settingsRepository.setShufflePinned(pinned) }
        launchPersist()
    }

    fun cycleRepeatMode() {
        val current = _currentTrack.value
        if (_currentSource.value == PlaylistSource.VIBE && current?.isRadio == false) {
            setRepeatMode(if (_repeatMode.value == RepeatMode.ONE) RepeatMode.OFF else RepeatMode.ONE)
            return
        }
        if (!PlaybackQueue.supportsRepeatAndShuffle(_currentSource.value, current?.isRadio == true)) return
        val next = when (_repeatMode.value) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        setRepeatMode(next)
    }

    fun setRepeatMode(mode: RepeatMode) {
        val current = _currentTrack.value
        val source = _currentSource.value
        val singleWaveTrack = source == PlaylistSource.VIBE && current?.isRadio == false && mode != RepeatMode.ALL
        if (!singleWaveTrack && !PlaybackQueue.supportsRepeatAndShuffle(source, current?.isRadio == true)) return
        val previous = _repeatMode.value
        if (previous == mode) return
        _repeatMode.value = mode
        if (mode == RepeatMode.ONE) {
            standbyJob?.cancel()
            playerRepository.dropStandby()
        } else if (previous == RepeatMode.ONE || mode == RepeatMode.ALL) {
            prepareNextTrackInQueue()
        }
        launchPersist()
    }

    fun playHits(hits: List<TrackDetailsDto>, shuffle: Boolean = true) {
        val hitsList = if (shuffle) hits.shuffled() else hits
        if (hitsList.isEmpty()) return
        val trackToPlay = hitsList.firstOrNull { it.idString !in recentPlayedTrackIds } ?: hitsList.first()
        playTrack(trackToPlay.idString, hitsList, PlaylistSource.TRENDS, respectShufflePin = !shuffle)
        if (shuffle) {
            orderBeforeShuffle = hits.map { it.idString }
            _shuffled.value = true
            launchPersist()
        }
    }

    /** The user's own music ("Музыка с устройства"): the queue is [playlist], nothing of it goes to the network. */
    fun playOnDevice(
        trackId: String,
        playlist: List<TrackDetailsDto>,
        shuffled: Boolean = false,
        originalOrder: List<TrackDetailsDto>? = null
    ) {
        if (playlist.none { it.idString == trackId }) return
        playTrack(trackId, playlist, PlaylistSource.DEVICE, respectShufflePin = !shuffled)
        if (shuffled) {
            orderBeforeShuffle = (originalOrder ?: playlist).map { it.idString }
            _shuffled.value = true
            launchPersist()
        }
    }

    fun playRadioStation(station: RadioStation) {
        val radioTrack = radioTrackFor(station)
        if (blocked(radioTrack)) return
        playTrack(radioTrack.idString, listOf(radioTrack), PlaylistSource.RADIO)
        scope.launch { radioRepository.setLastStation(station.id) }
    }

    fun togglePlayPause() {
        if (isPlaying.value) pause() else play()
    }

    fun play() {
        if (mediaMute.muted) {
            journal.focusTrace.signal(FocusEvent.BLOCK_MUTE)
            return
        }
        if (blocked(_currentTrack.value)) return
        // Follow the normal seek path to reuse the local copy, including asynchronous reserve seeks.
        failedQueueIds.clear()
        if (restartOnPlay) seekTo(0L)
        if (replaySeek?.isActive == true) {
            resumeAfterSeek = true
            return
        }
        sleepFading = false
        radioPauseStopJob?.cancel()
        offlineSkipDepth = 0
        if (networkMonitor.isCurrentlyConnected() && blockedStreamHost != null) {
            blockedStreamHost = null
            blockedStreamHostAtMs = 0L
        }
        val current = _currentTrack.value
        if (current == null) {
            playMyVibe()
            return
        }
        // A start is already in flight (e.g. a second Play from a headset): don't restart it
        if (_isStarting.value) return
        val sameItem = playerRepository.currentTrackId.value == current.idString
        if (current.isRadio && needsRadioReconnect(sameItem)) {
            // A resumed live EOF needs a new connection. resume() on an ended item would select Next.
            cancelRadioReconnect()
            resolveAndPlay(current, crossfade = false, startPositionMs = 0L)
            return
        }
        if (sameItem) {
            if (current.isRadio) {
                val pausedMs = afterRest.pausedFor()
                if (pausedMs != null && pausedMs >= RADIO_RECONNECT_PAUSE_MS) {
                    journal.record(PlaybackJournal.Kind.REOPENED_AFTER_REST, title = current.title, valueMs = pausedMs)
                    resolveAndPlay(current, crossfade = false, startPositionMs = 0L)
                    return
                }
            }
            // The head unit slept with the track paused: its link and sound output are gone, it opens afresh
            val rested = afterRest.staleFor()
            if (rested == null) {
                if (!audioFocusBridge.ensureFocusBeforePlay()) return
                // resume() may synchronously report RESUME_IDLE for a stream lost during pause.
                playerPausedByController = false
                if (playerRepository.resume()) {
                    afterRest.onPlaying()
                    return
                }
            } else {
                preloadManager.evictUrl(current.idString)
                journal.record(PlaybackJournal.Kind.REOPENED_AFTER_REST, title = current.title, valueMs = rested)
                resolveAndPlay(current, crossfade = false, startPositionMs = playerRepository.progress.value)
                return
            }
        }
        if (!offlineIndexWaitOver.value && current.isStreamed && missingOfflineCopy(current)) {
            resumeAfterOfflineScan(current)
            return
        }
        resolveAndPlay(current, crossfade = false, startPositionMs = restoredPositionMs.value)
    }

    private fun missingOfflineCopy(track: TrackDetailsDto?): Boolean =
        !downloadsOnly && isOffline() && track?.let(::isOnDevice) != true

    private fun resumeAfterOfflineScan(track: TrackDetailsDto) {
        val folder = activeUserFolder
        val request = ++startRequestId
        currentPlayJob?.cancel()
        _isStarting.value = true
        currentPlayJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                awaitRestoredSession()
            } finally {
                if (request == startRequestId) _isStarting.value = false
            }
            if (request != startRequestId || activeUserFolder != folder || _currentTrack.value != track) return@launch
            currentPlayJob = null
            resolveAndPlay(track, crossfade = false, startPositionMs = restoredPositionMs.value)
        }
        currentPlayJob?.start()
    }

    internal fun pauseFromMediaButton(detail: String?, silent: Boolean) {
        // Preserve the boundary before pause clears playWhenReady and cancels the queued end.
        if (hasPendingNaturalEnd()) endPause = EndPause.MEDIA_BUTTON
        pause(StopCause.USER_DEVICE, detail, silent)
    }

    /** Pauses for [cause]: the listener in the app, unless said otherwise; the journal keeps it with [detail]. */
    fun pause(cause: StopCause = StopCause.USER_APP, detail: String? = null, silent: Boolean = false) {
        pauseInternal(cause, detail, emitListenerPause = cause.byListener, silent = silent)
    }

    /** Pauses due to transient/denied audio focus without marking a listener pause (so music resumes after call). */
    fun pauseForFocus(cause: StopCause, detail: String? = null, silent: Boolean = false) =
        pauseInternal(cause, detail, emitListenerPause = false, silent = silent)

    private fun pauseInternal(cause: StopCause, detail: String?, emitListenerPause: Boolean, silent: Boolean): PlaybackJournal.PauseTicket {
        playerPausedByController = true
        spokenStart?.cancel()
        tracker.flush()
        waitingForNext = false
        resumeAfterSeek = false
        val ticket = journal.expectPause(cause, detail)
        if (emitListenerPause) _listenerPauses.tryEmit(Unit)
        waitingForConnection = false
        startRequestId++
        cancelActivePlaybackJobs()
        _isStarting.value = false
        sleepFading = false
        if (silent) playerRepository.pauseImmediatelySilent() else playerRepository.pause()
        if (_currentTrack.value?.isRadio == true) {
            // Stop live HTTP/HLS radio socket after a short pause while keeping _currentTrack for seamless resume.
            radioPauseStopJob = scope.launch {
                delay(RADIO_PAUSE_STOP_MS)
                if (!playerRepository.isPlaying.value && !_isStarting.value && _currentTrack.value?.isRadio == true) {
                    playerRepository.stopForRadioPause()
                }
            }
        }
        launchPersist()
        return ticket
    }

    fun lastStopCause(): StopCause? = journal.lastPause()?.cause

    internal val canStartFromOutput: Boolean
        get() = !isPlaying.value && !_isStarting.value && !mediaMute.muted && !audioFocusBridge.headUnitAsleep

    private val _listenerPauses = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** The listener paused: after a call the music stays paused. */
    val listenerPauses: SharedFlow<Unit> = _listenerPauses

    /**
     * The headphones or the Bluetooth came back within [PlaybackJournal.OUTPUT_BLIP_MS] of going away and pausing the music (a
     * car's Bluetooth drops for a second): it plays on. @return true if it does.
     */
    fun resumeAfterOutputBlip(): Boolean {
        if (journal.lastPause()?.isOutputBlip(System.currentTimeMillis()) != true) return false
        if (isPlaying.value || _currentTrack.value == null) return false
        play()
        return true
    }

    fun seekTo(positionMs: Long) {
        tracker.seek(positionMs)
        endPause = EndPause.NONE
        val resume = resumeAfterSeek
        cancelReplaySeek()
        // A pending MediaStore open can fail after the user has already moved the playhead.
        val loaded = playerRepository.currentTrackId.value
        if (loaded == null || _currentTrack.value?.isLocal == true) restoredPositionMs.value = positionMs
        if (loaded == null) {
            launchPersist()
        } else {
            delivery.suspendMeasurement(true)
            if (!seekOnReserve(positionMs)) {
                playerRepository.seekTo(positionMs)
                if (!playerRepository.isPlaying.value) launchPersist()
            }
            if (resume) play()
        }
        _seekEvents.tryEmit(positionMs)
    }

    private fun cancelReplaySeek() {
        replaySeek?.cancel()
        replaySeek = null
        resumeAfterSeek = false
    }

    /** Only replace a finished stream or a rewind to the start. Ordinary buffered seeks stay in Media3. */
    private fun seekOnReserve(positionMs: Long): Boolean {
        val track = _currentTrack.value ?: return false
        val id = track.idString
        if (downloadsOnly || streamingTrackId != id || _isStarting.value) return false
        if (!reserve.has(id)) return false
        val player = playerRepository.getPlayer()
        val item = player.currentMediaItem ?: return false
        if (track.activeDeliverySource(item, reserve.tempDirPath()) != DeliverySource.STREAM) return false
        if (player.playbackState != Player.STATE_ENDED && (positionMs > 1_000 || player.currentPosition <= 3_000)) return false
        val entry = reserve.entries.value[id] ?: return false
        if (entry.original != _isOriginalVersion.value) return false
        val generation = reserve.generation
        val folder = activeUserFolder
        val queue = _currentPlaylist.value
        val playingEntry = queue.getOrNull(activeIndex(queue, id))
        replaySeek = scope.launch {
            val file = withContext(Dispatchers.IO) { reserve.fileOf(id) }
            val resume = resumeAfterSeek
            resumeAfterSeek = false
            replaySeek = null
            if (folder != activeUserFolder || _currentTrack.value?.idString != id) return@launch
            // Adding a neighbour must not discard Play. Compare the playing occurrence, not the list.
            val updated = _currentPlaylist.value
            if (playingEntry !== updated.getOrNull(activeIndex(updated, id))) return@launch
            if (player !== playerRepository.getPlayer() || player.currentMediaItem != item) return@launch
            val quality = reserve.qualityOf(id)
            val usable = quality != null && generation == reserve.generation &&
                entry.fileRevision == reserve.entries.value[id]?.fileRevision &&
                isUsableReserveCopy(id, quality) && meetsSelectedQuality(id, quality)
            if (file != null && usable && playerRepository.seekOnCopy(positionMs, file.toUri().toString())) {
                streamingTrackId = null
                playingCopyId = id
                bufferingWatchdog?.cancel()
                stallWatchdog?.cancel()
                _streamQuality.value = context.getString(R.string.quality_from_cache, entry.codec.uppercase(), entry.bitrateKbps)
            } else {
                playerRepository.seekTo(positionMs)
            }
            if (!playerRepository.isPlaying.value) launchPersist()
            if (resume) play()
        }
        return true
    }

    fun playNext(isAuto: Boolean = false, sendFeedback: Boolean = true) {
        if (blocked(_currentTrack.value)) return
        journal.focusTrace.note(FocusEvent.NEXT)
        val current = _currentTrack.value
        if (current == null) {
            val playlist = _currentPlaylist.value
            if (playlist.isNotEmpty()) playTrack(playlist.first().idString, playlist) else playAllLikedTracks()
            return
        }
        if (current.isRadio) {
            stepRadioStation(current, +1)
            return
        }
        if (returnFromOfflineMix()) return

        val currentId = current.idString
        if (_currentSource.value == PlaylistSource.VIBE && sendFeedback) {
            val playedSeconds = progress.value / 1000.0
            sendRotorFeedback(if (isAuto) RotorFeedback.TRACK_FINISHED else RotorFeedback.SKIP, current, playedSeconds)
        }

        val playlist = _currentPlaylist.value
        val currentIndex = activeIndex(playlist, currentId)
        val repeatCurrent = isAuto && _repeatMode.value == RepeatMode.ONE
        if (awaitingNetworkAfterClear() && !repeatCurrent) {
            val saved = nextSavedTrack(playlist, currentIndex)
            if (saved != null) {
                playTrack(playlist[saved].idString, playlist, queueIndex = saved, chosen = false)
                return
            }
            if (_currentSource.value == PlaylistSource.VIBE || returnPoint != null || currentIndex < playlist.lastIndex) {
                _isStarting.value = false
                waitingForNext = true
                waitingForConnection = true
                journal.expectPause(StopCause.OFFLINE)
                playerRepository.pause()
                showMessage(context.getString(R.string.player_reserved_network_required))
                return
            }
        }
        when (val action = PlaybackQueue.nextActionForRepeat(playlist, currentIndex, _currentSource.value, _repeatMode.value, isAuto, ::skippedOnTheWay)) {
            is NextAction.PlayIndex -> {
                val repeatSameTrack = repeatCurrent && action.index == currentIndex
                if (repeatSameTrack && playerRepository.currentTrackId.value == currentId) {
                    tracker.start(current)
                    seekTo(0L)
                    play()
                    return
                }
                playTrack(
                    trackId = playlist[action.index].idString,
                    playlist = playlist,
                    crossfade = !repeatSameTrack,
                    queueIndex = action.index,
                    chosen = false
                )
            }
            NextAction.Stop -> {
                if (playlist.isNotEmpty() && playlist.all(::skippedOnTheWay)) {
                    pauseForFilters()
                    return
                }
                // A finite queue may have no source tag (for example after restoring an old session).
                endPause = if (current.isSpoken || _currentSource.value == PlaylistSource.RADIO) {
                    EndPause.NONE
                } else EndPause.QUEUE_FINISHED
                journal.expectPause(StopCause.USER_APP, "queue_end")
                playerRepository.pause()
                restoredPositionMs.value = 0L
                _isStarting.value = false
                launchPersist()
            }
            NextAction.FetchMoreWave -> {
                if (isOffline()) {
                    skipToNextOnDevice(current)
                    return
                }
                // End of the wave playlist: fetch more instead of stopping.
                val request = ++startRequestId
                _isStarting.value = true
                wave.fetchMore { _ ->
                    if (request != startRequestId) return@fetchMore
                    val updated = _currentPlaylist.value
                    val newIndex = updated.indexOfFirst { it.idString == currentId }
                    val following = PlaybackQueue.nextMatching(updated, newIndex) { !skippedOnTheWay(it) }
                    // Nothing new came: the wave does not start over from its first track
                    when (val next = PlaybackQueue.afterWaveFetch(following, updated.size)) {
                        is PlaybackQueue.AfterWaveFetch.Play -> playTrack(updated[next.index].idString, updated, chosen = false)
                        PlaybackQueue.AfterWaveFetch.Stuck -> onWaveStuck()
                        PlaybackQueue.AfterWaveFetch.Nothing -> {
                            _isStarting.value = false
                            playAllLikedTracks()
                        }
                    }
                }
            }
            NextAction.FallbackLibrary -> playAllLikedTracks()
        }
    }

    fun playPrev() {
        if (blocked(_currentTrack.value)) return
        journal.focusTrace.note(FocusEvent.PREVIOUS)
        val current = _currentTrack.value ?: return
        if (current.isRadio) {
            stepRadioStation(current, -1)
            return
        }
        val playlist = _currentPlaylist.value
        val currentIndex = activeIndex(playlist, current.idString)
        val prevIndex = PlaybackQueue.previousIndex(currentIndex, progress.value)?.let { previous ->
            (previous downTo 0).firstOrNull { !skippedOnTheWay(playlist[it]) }
        }
        if (prevIndex == null) seekTo(0) else playTrack(playlist[prevIndex].idString, playlist, queueIndex = prevIndex)
    }

    fun loadMoreQueue() {
        if (_currentSource.value == PlaylistSource.VIBE) wave.fetchMore()
    }

    fun reorderQueue(from: Int, to: Int) {
        updateQueueKeepingStandby { before ->
            if (from !in before.indices || to !in before.indices || from == to) before
            else {
                if (_currentSource.value == PlaylistSource.VIBE) manualWaveIds.add(before[from].idString)
                before.toMutableList().apply { add(to, removeAt(from)) }
            }
        }
    }

    /** Puts [track] right after the current one; with nothing (or radio) playing it just starts. */
    fun enqueueNext(track: TrackDetailsDto) {
        val current = _currentTrack.value
        if (current == null || current.isRadio) {
            playTrack(track.idString, listOf(track), PlaylistSource.SEARCH)
            return
        }
        if (current.idString == track.idString) return
        if (_currentSource.value == PlaylistSource.VIBE) manualWaveIds.add(track.idString)
        updateQueueKeepingStandby { before ->
            val queue = before.filterNot { it.idString == track.idString }.toMutableList()
            queue.add(queue.indexOfFirst { it.idString == current.idString } + 1, track)
            queue
        }
    }

    fun removeFromQueue(trackId: String) {
        manualWaveIds.remove(trackId)
        val isCurrent = _currentTrack.value?.idString == trackId
        val before = _currentPlaylist.value
        if (isCurrent) {
            if (before.none { it.idString != trackId }) {
                stopAndClear()
                return
            }
            val currentIndex = before.indexOfFirst { it.idString == trackId }
            val filtered = before.filterNot { it.idString == trackId }
            val nextTrack = filtered.getOrNull(currentIndex.coerceAtLeast(0)) ?: filtered.first()
            playTrack(nextTrack.idString, filtered, chosen = false)
            return
        }
        updateQueueKeepingStandby { queue -> queue.filterNot { it.idString == trackId } }
    }

    /** Drag in the queue: [trackId] takes the place of [targetId]. The current track never moves. */
    fun moveInQueue(trackId: String, targetId: String) {
        val currentId = _currentTrack.value?.idString
        if (trackId == currentId || targetId == currentId) return
        updateQueueKeepingStandby { queue ->
            if (_currentSource.value == PlaylistSource.VIBE && queue.any { it.idString == targetId } &&
                queue.any { it.idString == trackId }) manualWaveIds.add(trackId)
            PlaybackQueue.moved(queue, queue.indexOfFirst { it.idString == trackId }, queue.indexOfFirst { it.idString == targetId })
        }
    }

    /** Changes the queue; when what follows the current track changed, that track is prepared instead. */
    private fun updateQueueKeepingStandby(change: (List<TrackDetailsDto>) -> List<TrackDetailsDto>) {
        val before = _currentPlaylist.value
        val after = change(before)
        if (after === before) return
        _currentPlaylist.value = after
        val currentId = _currentTrack.value?.idString
        if (currentId != null) {
            val oldIndex = activeIndex(before, currentId)
            val previous = before.getOrNull(oldIndex)
            val newIndex = after.indexOfFirst { it === previous }.takeIf { it >= 0 } ?: activeIndex(after, currentId)
            _currentIndex.value = newIndex
            val nextBefore = before.drop(oldIndex + 1).firstOrNull { !skippedOnTheWay(it) }
            val nextAfter = after.drop(newIndex + 1).firstOrNull { !skippedOnTheWay(it) }
            if (nextAfter == null) {
                standbyJob?.cancel()
                playerRepository.dropStandby()
            } else if (nextAfter.idString != nextBefore?.idString) {
                prepareStandby(nextAfter)
            }
        }
        launchPersist()
    }

    /** Tells Rotor when the listener likes a track coming from My Wave. */
    fun onTrackLiked(track: TrackDetailsDto) {
        onDislikeRemoved(track.idString)
        if (_currentSource.value == PlaylistSource.VIBE && track.isStreamed) {
            sendRotorFeedback(RotorFeedback.LIKE, track)
        }
    }

    internal fun onDislikeRemoved(trackId: String) {
        dislikedWaveIds.remove(trackId)
        wave.invalidateDislikes()
    }

    /** Dislike behaves like Yandex Music: the current track is skipped right away without wrapping back. */
    fun onTrackDisliked(trackId: String) {
        dislikedWaveIds.add(trackId)
        val track = _currentTrack.value?.takeIf { it.idString == trackId }
            ?: _currentPlaylist.value.firstOrNull { it.idString == trackId }
        if (track != null && _currentSource.value == PlaylistSource.VIBE && track.isStreamed) {
            sendRotorFeedback(RotorFeedback.DISLIKE, track)
        }
        wave.remove(trackId)
        val playlist = _currentPlaylist.value
        if (_currentTrack.value?.idString == trackId) {
            val remaining = playlist.filterNot { it.idString == trackId }
            if (remaining.isEmpty()) {
                if (_currentSource.value == PlaylistSource.VIBE && !isOffline()) {
                    playNext(sendFeedback = false)
                    updateQueueKeepingStandby { it.filterNot { item -> item.idString == trackId } }
                } else {
                    stopAndClear()
                }
                return
            }
            val currentIndex = playlist.indexOfFirst { it.idString == trackId }.coerceAtLeast(0)
            val nextTrack = remaining.getOrNull(currentIndex) ?: remaining.first()
            playTrack(nextTrack.idString, remaining, chosen = false)
            return
        }
        removeFromQueue(trackId)
    }

    fun stopAndClear() {
        tracker.start(null)
        cancelWaveRefresh()
        clearedQueue = false
        waitingForNext = false
        manualWaveIds.clear()
        audibleTrackId = null
        mediaMute.cancelResume()
        cancelReplaySeek()
        startRequestId++
        cancelActivePlaybackJobs()
        persistJob?.cancel()
        _isStarting.value = false
        sleepFading = false
        playerRepository.stop()
        endPause = EndPause.NONE
        _currentTrack.value = null
        _currentPlaylist.value = emptyList()
        _shuffled.value = false
        orderBeforeShuffle = null
        _repeatMode.value = RepeatMode.OFF
        setQueueSource(PlaylistSource.NONE)
        restoredPositionMs.value = 0L
        waitingForConnection = false
        returnPoint = null
        beforeTrackWave = null
        failedBypassTrackIds.clear()
        failedBypassUrls.clear()
        failedStreamUrls.clear()
        degradedToHqIds.clear()
        degradedToLightIds.clear()
        lightStreams.clear()
        activeBypassTrackId = null
        activeBypassUrl = null
        streamingTrackId = null
        playingCopyId = null
        _currentIndex.value = -1
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { stateStore.clear() }
    }

    /** Account switch/logout: drop the session and load the other user's wave and history. */
    fun resetForAccount(userFolder: String?) {
        sleep.cancel()
        stopAndClear()
        preloadManager.clearCache()
        protectedWindow.clear()
        while (rotorFeedback.tryReceive().isSuccess) {
            // drain queued feedback for the previous account
        }
        synchronized(failedFeedbackQueue) { failedFeedbackQueue.clear() }
        // The reserve was saved under this account's subscription
        scope.launch { reserve.clear() }
        recentPlayedTrackIds.clear()
        dislikedWaveIds.clear()
        wave.resetForAccount()
        _waveSeed.value = null
        _waveTuning.value = WaveTuning()
        libraryTracks = emptyList()
        if (userFolder != null) scope.launch { loadUserState(userFolder, restoreSession = false) }
    }

    /** Clear transient audio, never the source, play intent, queue or recent-song history. */
    fun clearReserve() {
        if (!clearingReserve.compareAndSet(false, true)) return
        val folder = activeUserFolder
        val clearedSource = _currentSource.value
        fun reportFailure(error: Exception) {
            Log.w(TAG, "Cannot clear reserve", error)
            if (folder == activeUserFolder) showMessage(context.getString(R.string.player_reserve_cleanup_failure))
        }
        scope.launch {
            try {
                standbyJob?.cancel()
                while (playerRepository.inTransition && folder == activeUserFolder) delay(50L)
                if (folder != activeUserFolder) return@launch
                if (standbyUsesReserve) {
                    playerRepository.dropStandby()
                    standbyUsesReserve = false
                }
                val held = playingCopyId
                val deleted = reserve.clearForPlayback(held)
                if (held != null) scope.launch {
                    playerRepository.currentTrackId.first { it != held }
                    while (playerRepository.inTransition) delay(50L)
                    if (!reserve.releaseRetired(playerRepository.currentTrackId.value) && folder == activeUserFolder) {
                        showMessage(context.getString(R.string.player_reserve_cleanup_failure))
                    }
                }
                if (folder != activeUserFolder) return@launch
                if (clearedSource == _currentSource.value) clearedQueue = true
                reconcileOfflineMix()
                showMessage(context.getString(if (deleted) R.string.player_reserve_cleanup_done else R.string.player_reserve_cleanup_failure))
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                reportFailure(e)
            } catch (e: SecurityException) {
                reportFailure(e)
            } catch (e: IllegalStateException) {
                reportFailure(e)
            } finally {
                clearingReserve.value = false
                if (folder == activeUserFolder && playerRepository.isPlaying.value) prepareNextTrackInQueue()
            }
        }
    }

    private fun reconcileOfflineMix() {
        if (returnPoint == null) return
        val playing = _currentTrack.value?.idString
        updateQueueKeepingStandby { queue ->
            queue.filter { it.idString == playing || (isOnDevice(it) && canPlay(it)) }
        }
    }

    /** The storage action also removes metadata. Restore the active shelf from memory, preserving its order. */
    fun onDownloadsCleared() {
        standbyJob?.cancel()
        playerRepository.dropStandby()
        reconcileOfflineMix()
        val heard = recentPlayedTrackIds.snapshot()
        val folder = activeUserFolder
        scope.launch {
            if (heard.isNotEmpty()) cacheManager.saveRecentTrackIds(folder, heard)
            if (folder == activeUserFolder) wave.saveCurrent()
        }
        launchPersist()
    }

    fun clearWaveKeepHistory() = onDownloadsCleared()

    /** Silent My Wave refresh on launch: append fresh unplayed tracks only when the shelf is low. */
    fun primeWave() {
        scope.launch {
            sessionRestored.await()
            val accountKey = waveAccountKey
            val station = wave.station
            val localTuning = waveTuningStore.loadAsync(tuningKey(accountKey, station))
            if (waveAccountKey != accountKey || wave.station != station) return@launch
            if (localTuning != null) {
                _waveTuning.value = localTuning
            }
            if (wave.tracks.value.count { it.idString !in recentPlayedTrackIds } < PRIME_WAVE_MIN_UNPLAYED) {
                wave.fetchMore()
            }
            if (localTuning == null) loadWaveTuning()
        }
    }

    // region Wave tuning and a wave by a track

    private fun tuningKey(accountKey: String, station: String): String =
        if (station == WaveQueue.MY_WAVE) accountKey else "${accountKey}__${station.replace(':', '_')}"

    private fun loadWaveTuning() {
        val station = wave.station
        val accountKey = waveAccountKey
        val key = tuningKey(accountKey, station)
        tuningJob?.cancel()
        tuningJob = scope.launch {
            val localSaved = waveTuningStore.loadAsync(key)
            if (waveAccountKey != accountKey || wave.station != station) return@launch
            if (localSaved != null) {
                _waveTuning.value = localSaved
                return@launch
            }
            // Only query server settings2 when no durable local preference exists yet; never overwrite KIDS/Style or fail on offline!
            if (authRepository.getToken().isNullOrEmpty() || isOffline() || !catalogueAvailable()) return@launch
            val settings = withContext(Dispatchers.IO) {
                runCatching { api.getStationInfo(station).result?.firstOrNull()?.settings2 }
                    .onFailure { Log.w(TAG, "Wave settings not loaded", it) }
                    .getOrNull()
            } ?: return@launch
            if (waveAccountKey == accountKey && wave.station == station && waveTuningStore.loadAsync(key) == null) {
                val parsed = WaveTuning.fromWire(settings.diversity, settings.moodEnergy, settings.language)
                _waveTuning.value = parsed
                if (!parsed.isDefault) {
                    waveTuningStore.save(key, parsed)
                }
            }
        }
    }

    /** A proposed tuning becomes durable only when its new recommendations are ready. */
    fun setWaveTuning(tuning: WaveTuning) {
        if (tuning == pendingTuning.value) return
        if (tuning == _waveTuning.value) {
            cancelWaveRefresh()
            return
        }
        refreshWave(tuning, shake = false)
    }

    fun setFavoriteArtistsOnly(enabled: Boolean) {
        setWaveTuning((pendingTuning.value ?: _waveTuning.value).copy(favoriteArtistsOnly = enabled))
    }

    fun shakeWave() {
        if (pendingTuning.value == null) refreshWave(_waveTuning.value, shake = true)
    }

    fun restartWaveAfterCurrent() = refreshWave(pendingTuning.value ?: _waveTuning.value, shake = false)

    private fun cancelWaveRefresh() {
        refreshVersion++
        waveRefreshJob?.cancel()
        waveRefreshJob = null
        pendingTuning.value = null
    }

    private fun refreshWave(tuning: WaveTuning, shake: Boolean) {
        cancelWaveRefresh()
        if (blocked()) return
        if (isOffline()) {
            showMessage(context.getString(R.string.wave_refresh_offline))
            return
        }
        val request = refreshVersion
        val account = waveAccountKey
        val source = _currentSource.value
        val active = source == PlaylistSource.VIBE
        val station = if (active) wave.station else WaveQueue.MY_WAVE
        val original = _waveTuning.value
        val usesHomeSettings = !active && wave.station != station && shake
        val failed = if (tuning.style != original.style) R.string.wave_style_failure else R.string.wave_updated_failure
        fun current() = refreshVersion == request && account == waveAccountKey && _currentSource.value == source
        fun reportFailure(error: Exception) {
            if (!current()) return
            Log.w(TAG, "Could not prepare wave", error)
            showMessage(context.getString(if (tuning.favoriteArtistsOnly) R.string.wave_artists_error else failed))
        }
        pendingTuning.value = tuning
        waveRefreshJob = scope.launch {
            try {
                val target = if (usesHomeSettings) waveTuningStore.loadAsync(account) ?: WaveTuning() else tuning
                val initial = if (active) _currentPlaylist.value else emptyList()
                val index = activeIndex(initial, _currentTrack.value?.idString)
                val retained = WaveSelection.retained(initial, index, manualWaveIds)
                val exclude = retained.identitySet()
                if (shake && !target.favoriteArtistsOnly) exclude += (initial + wave.tracks.value).identitySet()
                val candidate = withTimeoutOrNull(12_000L) { wave.prepare(target, exclude, refresh = true, from = station) }
                if (!current()) return@launch
                if (candidate == null || candidate.gathered.tracks.isEmpty()) {
                    val reason = when (candidate?.problem) {
                        FavoriteArtistSongs.Problem.NO_ARTISTS -> R.string.wave_artists_empty
                        FavoriteArtistSongs.Problem.NO_SONGS -> R.string.wave_artists_unavailable
                        FavoriteArtistSongs.Problem.CHILD_MODE -> R.string.wave_artists_child
                        FavoriteArtistSongs.Problem.NETWORK -> R.string.wave_artists_error
                        null -> failed
                    }
                    showMessage(context.getString(reason))
                    return@launch
                }
                if (!wave.current(candidate)) return@launch
                val songs = candidate.gathered.tracks.filter { song ->
                    eligibleRecommendation(candidate, song) && (!shake || target.favoriteArtistsOnly ||
                        (!recentPlayedTrackIds.containsTrack(song) && !waveHistoryStore.isRecentlyPlayed(account, song)))
                }
                val oldNext = if (active) initial.drop(index + 1).firstOrNull { it.idString !in manualWaveIds }
                    else wave.tracks.value.firstOrNull()
                val ordered = if (target.favoriteArtistsOnly) {
                    if (shake && songs.size > 1 && songs.first().idString == oldNext?.idString) {
                        songs.drop(1) + songs.first()
                    } else songs
                } else {
                    WaveQueue.spreadArtists(songs, retained.lastOrNull()?.let(WaveQueue::primaryArtist))
                }
                val replacement = prepareTail(candidate, ordered, active, ::current)
                if (!current() || !wave.current(candidate) || blocked()) return@launch
                if (replacement == null) {
                    showMessage(context.getString(if (target.favoriteArtistsOnly) R.string.wave_artists_unavailable else failed))
                    return@launch
                }
                val updated = wave.replace(candidate, replacement.next) {
                    _waveTuning.value = target
                    if (!active) {
                        _waveSeed.value = null
                        beforeTrackWave = null
                    } else {
                        standbyJob?.cancel()
                        playerRepository.dropStandby()
                        _currentPlaylist.value = replacement.keep + replacement.next
                        _currentIndex.value = replacement.index
                        prepareNextTrackInQueue()
                    }
                    launchPersist()
                }
                if (updated) {
                    saveWaveSettings(account, station, target, sync = target != original)
                    if (shake) showMessage(context.getString(if (active) R.string.wave_updated_playing else R.string.wave_updated_ready))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                reportFailure(e)
            } catch (e: HttpException) {
                reportFailure(e)
            } catch (e: kotlinx.serialization.SerializationException) {
                reportFailure(e)
            } catch (e: SecurityException) {
                reportFailure(e)
            } catch (e: IllegalStateException) {
                reportFailure(e)
            } finally {
                if (refreshVersion == request) pendingTuning.value = null
            }
        }
    }

    private fun eligibleRecommendation(candidate: WaveQueue.Candidate, song: TrackDetailsDto): Boolean =
        song.available != false && canPlay(song) && !filteredContent(song) && !song.matchesAny(dislikedWaveIds) &&
            !(candidate.tuning.isChildMode && song.isExplicit) &&
            (!candidate.tuning.favoriteArtistsOnly || candidate.artists[song.idString]?.let { it in likedArtists.likedIds.value } == true)

    private data class WaveTail(val keep: List<TrackDetailsDto>, val index: Int, val next: List<TrackDetailsDto>)

    /** A manual insertion or an automatic advance may take the very song being validated. */
    private suspend fun prepareTail(
        candidate: WaveQueue.Candidate,
        tracks: List<TrackDetailsDto>,
        active: Boolean,
        current: () -> Boolean
    ): WaveTail? {
        var choices = tracks
        repeat(3) {
            val song = choices.firstOrNull() ?: return null
            if (!current() || !wave.current(candidate) || isOffline()) return null
            val ready = try {
                withTimeoutOrNull(4_000L) {
                    val local = isOnDevice(song)
                    withContext(Dispatchers.IO) {
                        (local && (song.isLocal || preloadManager.selectedPlayableUri(song.idString) != null ||
                            (isUsableReserveCopy(song.idString, reserve.qualityOf(song.idString)) &&
                                reserve.fileOf(song.idString) != null))) ||
                            preloadManager.resolveForCache(song.idString, song) != null
                    }
                } == true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (!ready) {
                choices = choices.drop(1)
                return@repeat
            }
            // A crossfade already heard belongs to the old queue, including its incoming track.
            while (active && current() && playerRepository.inTransition) delay(50L)
            if (!current() || !wave.current(candidate) || isOffline()) return null
            val live = if (active) _currentPlaylist.value else emptyList()
            val index = activeIndex(live, _currentTrack.value?.idString)
            val retained = WaveSelection.retained(live, index, manualWaveIds)
            val ids = retained.identitySet()
            choices = choices.filter { eligibleRecommendation(candidate, it) && ids.acceptOnce(it) }
            if (choices.firstOrNull() == song) return WaveTail(retained, index, choices)
        }
        return null
    }

    private fun saveWaveSettings(accountKey: String, station: String, tuning: WaveTuning, sync: Boolean) {
        tuningJob?.cancel()
        tuningJob = scope.launch {
            if (waveAccountKey != accountKey) return@launch
            waveTuningStore.save(tuningKey(accountKey, station), tuning)
            wave.saveCurrent()
            if (!sync || waveAccountKey != accountKey || wave.station != station) return@launch
            if (canSyncWaveSettings(tuning)) {
                withContext(Dispatchers.IO) {
                    runCatching {
                        api.setStationSettings(
                            station,
                            kotlinx.serialization.json.buildJsonObject {
                                put("diversity", JsonPrimitive(tuning.diversity.wire))
                                put("moodEnergy", JsonPrimitive(tuning.mood.wire))
                                put("language", JsonPrimitive(tuning.language.wire))
                                put("type", JsonPrimitive("rotor"))
                            }
                        )
                    }.onFailure { Log.w(TAG, "Wave settings not synced to legacy endpoint", it) }
                }
            }
        }
    }

    private fun canSyncWaveSettings(tuning: WaveTuning): Boolean {
        if (isOffline() || authRepository.getToken().isNullOrEmpty()) return false
        return !tuning.isChildMode && !tuning.favoriteArtistsOnly && tuning.style == WaveStyle.ANY
    }

    /**
     * A wave by [track]: the track plays (on, if it already does) and similar ones follow. What played
     * before is kept, so [undoTrackWave] can go back to it.
     */
    fun startTrackWave(track: TrackDetailsDto) = startTrackWave(track, rememberPrevious = true)

    private fun startTrackWave(track: TrackDetailsDto, rememberPrevious: Boolean) {
        if (blocked()) return
        // The user's own file is not in the service: there is no wave by it
        if (track.isLocal) return
        if (track.isRadio || isOffline()) {
            if (isOffline()) showMessage(context.getString(R.string.msg_offline_no_downloads))
            return
        }
        cancelWaveRefresh()
        val account = waveAccountKey
        val revision = startRequestId
        val refresh = refreshVersion
        val station = WaveQueue.trackStation(track.idString)
        waveSwitchJob?.cancel()
        waveSwitchJob = scope.launch {
            // Both branches can request the first page immediately, so restore its filters first.
            val saved = waveTuningStore.loadAsync(tuningKey(account, station))
            if (saved?.favoriteArtistsOnly == true) likedArtists.loadCached()
            if (account != waveAccountKey || revision != startRequestId || refresh != refreshVersion) return@launch
            if (mediaMute.muted || blocked()) return@launch
            val current = _currentTrack.value
            if (rememberPrevious) {
                beforeTrackWave = BeforeTrackWave(
                    _currentSource.value, _currentPlaylist.value, current?.idString, progress.value, _waveSeed.value
                )
            }
            tuningJob?.cancel()
            manualWaveIds.clear()
            _waveTuning.value = saved ?: WaveTuning()
            _waveSeed.value = track
            wave.switchTo(station)
            if (current?.idString == track.idString) {
                setQueueSource(PlaylistSource.VIBE)
                returnPoint = null
                _currentPlaylist.value = listOf(current)
                _currentIndex.value = 0
                playerRepository.dropStandby()
                wave.fetchMore()
                launchPersist()
            } else {
                playTrack(track.idString, listOf(track), PlaylistSource.VIBE)
            }
            if (saved == null) loadWaveTuning()
            _trackWaveStarted.tryEmit(track)
        }
    }

    /** Back to My Wave; the current track plays on. */
    fun returnToMyWave() {
        if (_waveSeed.value == null) return
        cancelWaveRefresh()
        _waveSeed.value = null
        beforeTrackWave = null
        val current = _currentTrack.value?.takeIf { !it.isRadio }
        val accountKey = waveAccountKey
        waveSwitchJob?.cancel()
        waveSwitchJob = scope.launch {
            val saved = cacheManager.loadWaveQueue(activeUserFolder).filterNot { it.idString == current?.idString }
            val tuning = waveTuningStore.loadAsync(accountKey)
            if (waveAccountKey != accountKey) return@launch
            wave.switchTo(WaveQueue.MY_WAVE, saved)
            _waveTuning.value = tuning ?: WaveTuning()
            loadWaveTuning()
            if (_currentSource.value == PlaylistSource.VIBE) {
                _currentPlaylist.value = (listOfNotNull(current) + saved).distinctBy { it.idString }
                _currentIndex.value = if (current == null) -1 else 0
                playerRepository.dropStandby()
                prepareNextTrackInQueue()
            }
            if (saved.size < 10) wave.fetchMore()
            persistSession()
        }
    }

    /** "Undo" right after a wave by a track started: what played before comes back. */
    fun undoTrackWave() {
        val before = beforeTrackWave ?: return
        cancelWaveRefresh()
        beforeTrackWave = null
        if (before.seed != null) {
            // It was a wave by another track: go back to that one
            startTrackWave(before.seed, rememberPrevious = false)
            return
        }
        _waveSeed.value = null
        val current = _currentTrack.value
        val accountKey = waveAccountKey
        waveSwitchJob?.cancel()
        waveSwitchJob = scope.launch {
            val saved = cacheManager.loadWaveQueue(activeUserFolder)
            val tuning = waveTuningStore.loadAsync(accountKey)
            if (waveAccountKey != accountKey) return@launch
            wave.switchTo(WaveQueue.MY_WAVE, saved)
            _waveTuning.value = tuning ?: WaveTuning()
            loadWaveTuning()
            val previous = before.trackId
            if (previous != null && previous != current?.idString && before.playlist.any { it.idString == previous }) {
                // Started from a menu on another track: the track that played before comes back where it was
                playTrack(previous, before.playlist, before.source, startPositionMs = before.positionMs)
            } else {
                setQueueSource(before.source)
                _currentPlaylist.value = before.playlist.ifEmpty { listOfNotNull(current) }
                playerRepository.dropStandby()
                prepareNextTrackInQueue()
                persistSession()
            }
        }
    }

    // endregion

    fun setSleepTimer(minutes: Int) = sleep.start(minutes)

    fun setSleepAtEndOfTrack() = sleep.atEndOfTrack()

    fun cancelSleepTimer() = sleep.cancel()

    /** "Without explicit lyrics": such tracks are passed over on the way; a track the user picks still plays. */
    private fun filteredContent(track: TrackDetailsDto): Boolean =
        (skipExplicit.value && track.isExplicit) || (skipAi.value && aiMarks.isAi(track.idString))

    private fun skippedOnTheWay(track: TrackDetailsDto): Boolean {
        if (filteredContent(track)) return true
        if (_currentSource.value != PlaylistSource.VIBE) return false
        val tuning = _waveTuning.value
        if (tuning.isChildMode && track.isExplicit) return true
        if (track.idString in manualWaveIds) return false
        if (track.matchesAny(dislikedWaveIds)) return true
        return tuning.favoriteArtistsOnly && wave.artistOf(track.idString)?.let { it in likedArtists.likedIds.value } != true
    }

    private fun pauseForFilters() {
        _isStarting.value = false
        journal.expectPause(StopCause.USER_APP, "queue_filtered")
        playerRepository.pause()
        showMessage(context.getString(R.string.wave_filters_no_songs))
        launchPersist()
    }

    /**
     * Marks are asked for what plays and what comes next, and for what the wave will play; when a mark arrives for
     * a track that has started by itself, it is left at once (the queue's own next, no "skip" sent to the wave).
     */
    private fun watchAiMarks() {
        combine(_currentTrack, _currentPlaylist, wave.preview) { track, queue, preview ->
            val index = activeIndex(queue, track?.idString)
            val upcoming = if (index < 0) emptyList() else queue.subList(index + 1, queue.size).take(AI_LOOK_AHEAD)
            // The last wish is asked first: the playing track, then the next ones, then the wave's preview
            (preview.take(AI_LOOK_AHEAD) + upcoming.reversed() + listOfNotNull(track)).filterNot { it.isLocal || it.isRadio }.map { it.idString }
        }.combine(skipAi) { ids, enabled -> ids to enabled }
            .combine(networkMonitor.isConnectedFlow) { request, online -> request.takeIf { online } }
            .combine(currentSource) { request, source -> request.takeUnless { source == PlaylistSource.DOWNLOADS } }
            .distinctUntilChanged().onEach { pending ->
                val (ids, enabled) = pending ?: return@onEach
                if (!enabled && AppPresence.visibleActivities == 0) return@onEach
                aiMarks.want(ids)
            }.launchIn(scope)
        combine(aiMarks.marks, skipAi, _currentTrack) { marks, on, track -> Triple(marks, on, track) }
            .onEach { (marks, on, track) ->
                // Only a track the queue reached by itself, marked while it has just begun, and never twice
                val marked = track?.takeIf { on && marks.containsKey(it.idString) } ?: return@onEach
                if (!playerRepository.isPlaying.value && !_isStarting.value) return@onEach
                if (currentChosen || leftForMark == marked.idString || progress.value > AI_LATE_LEAVE_MS) return@onEach
                leftForMark = marked.idString
                playNext(sendFeedback = false)
            }.launchIn(scope)
    }

    private fun watchEligibility() {
        likedArtists.likedIds.onEach { allowed ->
            if (!_waveTuning.value.favoriteArtistsOnly) return@onEach
            fun unavailable(song: TrackDetailsDto) =
                wave.artistOf(song.idString)?.let { it !in allowed } == true && song.idString !in manualWaveIds
            val removed = wave.tracks.value.filter(::unavailable)
            removed.forEach { wave.remove(it.idString) }
            if (_currentSource.value == PlaylistSource.VIBE) {
                val current = _currentIndex.value
                val queue = _currentPlaylist.value
                if (current in queue.indices && queue.drop(current + 1).any(::unavailable)) {
                    updateQueueKeepingStandby { tracks -> tracks.filterIndexed { i, song -> i <= current || !unavailable(song) } }
                    if (allowed.isNotEmpty()) wave.fetchMore()
                }
            }
            if (removed.isNotEmpty()) wave.saveCurrent()
        }.launchIn(scope)
        combine(skipExplicit, skipAi, aiMarks.marks, likedArtists.likedIds, censorBypass.enabled) {
            explicit, ai, marks, artists, original ->
            listOf(explicit, ai, marks.takeIf { ai }, artists, original)
        }.distinctUntilChanged().onEach {
            wave.revalidate()
            eligibilityVersion.value++
            val prepared = preparedId ?: return@onEach
            val expected = upcomingTracks().firstOrNull()
            val validCopy = !standbyUsesReserve ||
                isUsableReserveCopy(prepared, reserve.qualityOf(prepared))
            if (expected?.idString != prepared || !validCopy) {
                standbyJob?.cancel()
                playerRepository.dropStandby()
                preparedId = null
                standbyUsesReserve = false
                if (expected != null && playerRepository.isPlaying.value) prepareStandby(expected)
            }
        }.launchIn(scope)
    }

    private fun awaitingNetworkAfterClear() = !downloadsOnly && clearedQueue && isOffline()

    private fun nextSavedTrack(queue: List<TrackDetailsDto>, index: Int): Int? =
        PlaybackQueue.nextMatching(queue, index) { !skippedOnTheWay(it) && isOnDevice(it) && canPlay(it) }

    private fun onTrackEnded(signal: TrackEndSignal) {
        if (sleepFading || signal.trackId != _currentTrack.value?.idString) return
        if (signal.remainingMs > 0L && sleepTimer.value?.atEndOfTrack != true) {
            val queue = _currentPlaylist.value
            val index = activeIndex(queue, signal.trackId)
            val action = PlaybackQueue.nextActionForRepeat(
                queue, index, _currentSource.value, _repeatMode.value, isAuto = true, ::skippedOnTheWay
            )
            // Re-evaluate on the next tick if the queue changes. Leave STATE_ENDED armed.
            if (action == NextAction.Stop || action == NextAction.PlayIndex(index)) return
            if (action == NextAction.FetchMoreWave) return
            if (awaitingNetworkAfterClear() && nextSavedTrack(queue, index) == null) return
        }
        if (!signal.accept()) return
        failedQueueIds.clear()
        tracker.flush(finished = true)
        if (sleep.takeEndOfTrack(signal.remainingMs)) {
            val current = _currentTrack.value
            if (current != null && _currentSource.value == PlaylistSource.VIBE && current.isStreamed) {
                sendRotorFeedback(RotorFeedback.TRACK_FINISHED, current, progress.value / 1000.0)
            }
            return
        }
        // A live server can close its stream cleanly. Only an explicit Next should change stations.
        if (_currentTrack.value?.isRadio == true) {
            onPlaybackFailure(PlaybackFailure(signal.trackId, 0L, "RADIO_EOF"))
        } else {
            playNext(isAuto = true)
        }
    }

    fun persistNow() {
        scope.launch { persistSession() }
    }

    /**
     * Playback resumption (headset/Bluetooth Play or the system media card after the process died):
     * waits for the saved session, optionally starts it, and returns its metadata for the system UI.
     */
    suspend fun prepareResumption(startPlayback: Boolean): Pair<MediaItem, Long>? {
        val revision = playbackRequestRevision
        awaitRestoredSession()
        if (startPlayback && (revision != playbackRequestRevision || audioFocusBridge.headUnitAsleep)) return null
        val track = _currentTrack.value ?: return null
        if (!canPlay(track)) return null
        if (startPlayback) {
            play()
            withTimeoutOrNull(RESUMPTION_START_TIMEOUT_MS) { playerRepository.isPlaying.first { it } }
        }
        val cover = coverUrlFor(track)
        val metadata = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artists.firstOrNull()?.name)
            // The cover of the user's own file is this app's alone: never its address to the system
            .apply { if (!LocalArtProvider.isOurs(cover)) setArtworkUri(cover?.toUri()) }
            .build()
        val item = MediaItem.Builder()
            .setMediaId(track.idString)
            .setMediaMetadata(metadata)
            .build()
        return item to progress.value
    }

    // endregion

    private fun startPlayerTrack(
        track: TrackDetailsDto,
        url: String,
        crossfade: Boolean,
        startPositionMs: Long,
        emitStarted: Boolean = false
    ) {
        if (blocked(track)) {
            _isStarting.value = false
            return
        }
        afterRest.onPlaying()
        if (emitStarted && _currentSource.value == PlaylistSource.VIBE && track.isStreamed) {
            sendRotorFeedback(RotorFeedback.TRACK_STARTED, track)
        }
        playerPausedByController = false
        playerRepository.playTrack(
            track.idString,
            url,
            track.title,
            track.artists.firstOrNull()?.name,
            coverUrlFor(track),
            crossfade && !track.isSpoken,
            startPositionMs,
            track.albums.firstOrNull()?.title
        )
    }

    private fun resolveAndPlay(track: TrackDetailsDto, crossfade: Boolean, startPositionMs: Long, emitStarted: Boolean = false) {
        if (blocked(track)) return
        cancelReplaySeek()
        currentPlayJob?.cancel()
        radioPauseStopJob?.cancel()
        val request = startRequestId
        ensureGainAndBoostFor(track)
        // Its first wait for data is its start, not a stop mid-track
        heard.onStart()
        val trackId = track.idString
        _isStarting.value = true
        _streamQuality.value = null
        _isOriginalVersion.value = false

        if (track.isRadio) {
            streamingTrackId = null
            playingCopyId = null
            activeBypassTrackId = null
            activeBypassUrl = null
            val station = stationFor(trackId)
            if (station == null || !audioFocusBridge.ensureFocusBeforePlay()) {
                _isStarting.value = false
                return
            }
            startPlayerTrack(track, station.streamUrl, crossfade, 0L)
            return
        }
        if (track.isLocal) {
            playLocalFile(track, crossfade, startPositionMs)
            return
        }
        activeBypassTrackId = null
        activeBypassUrl = null

        if (downloadsOnly) {
            playDownload(track, crossfade, startPositionMs, request)
            return
        }
        if (preloadManager.hasPlayableCopy(trackId)) {
            startDownloadedTrack(track, "", crossfade, startPositionMs, emitStarted)
            return
        }
        if (reserve.cancelStore(trackId)) {
            journal.record(PlaybackJournal.Kind.DELIVERY, detail = "Приоритет плеера · прервана фоновая загрузка")
        }
        val preferOriginal = preloadManager.targetNow() == StreamTarget.BEST && !isOffline()
        if (preferOriginal && trackId !in failedBypassTrackIds && !reserve.has(trackId)) {
            censorBypass.nextPreferredFallbackUrl(track, failedBypassUrls[trackId].orEmpty())?.let { bypassUrl ->
                activeBypassTrackId = trackId
                activeBypassUrl = bypassUrl
                _isOriginalVersion.value = true
                _streamQuality.value = null
                streamingTrackId = trackId
                playingCopyId = null
                if (!audioFocusBridge.ensureFocusBeforePlay()) {
                    _isStarting.value = false
                    return
                }
                startPlayerTrack(track, bypassUrl, crossfade, startPositionMs, emitStarted)
                return
            }
        }
        val usable = isUsableReserveCopy(trackId, reserve.qualityOf(trackId))
        when (RoadPlan.originFor(currentLink(), link.mayTryStream(), usable)) {
            TrackOrigin.UNAVAILABLE -> {
                _isStarting.value = false
                if (hasExcludedCopy(trackId)) skipUnavailable(track, format = true) else skipToNextOnDevice(track)
                return
            }
            TrackOrigin.COPY -> {
                playCopy(track, crossfade, startPositionMs, emitStarted)
                return
            }
            TrackOrigin.STREAM -> Unit
        }
        when (smoothOrigin(trackId)) {
            SmoothOrigin.COPY -> {
                playCopy(track, crossfade, startPositionMs, emitStarted)
                return
            }
            SmoothOrigin.LIGHT_STREAM -> {
                playLight(track, crossfade, startPositionMs, request, emitStarted)
                return
            }
            SmoothOrigin.CHOSEN_STREAM -> Unit
        }
        playChosenStream(track, crossfade, startPositionMs, request, emitStarted)
    }

    /** A Downloads queue never hands an empty URL to the normal online resolver. */
    private fun playDownload(track: TrackDetailsDto, crossfade: Boolean, position: Long, request: Long) {
        streamingTrackId = null
        playingCopyId = null
        val id = track.idString
        currentPlayJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            downloadManager.awaitInitialScan()
            val uri = downloadUri(id)
            val resumeChapter = currentChosen && position == 0L && track.isSpoken
            val resume = if (uri != null && resumeChapter) {
                val owner = authRepository.activeAccount.value?.uid ?: return@launch
                val points = listening.dao.positions(owner).first()
                if (owner != authRepository.activeAccount.value?.uid) return@launch
                SpokenSelection(listOf(track), id).start(points)?.position ?: 0L
            } else position
            val rejected = !soundMode.selectedCodecs().allowsLocal(downloadManager.downloadedQuality(id)?.codec)
            if (request != startRequestId || !downloadsOnly || _currentTrack.value?.idString != id) return@launch
            if (uri == null || rejected) {
                skipUnavailable(track, rejected)
                return@launch
            }
            startDownloadedTrack(track, uri, crossfade, resume, emitStarted = false)
        }
        currentPlayJob?.start()
    }

    private fun startDownloadedTrack(
        track: TrackDetailsDto, uri: String, crossfade: Boolean, position: Long, emitStarted: Boolean
    ) {
        streamingTrackId = null
        playingCopyId = null
        if (!audioFocusBridge.ensureFocusBeforePlay()) {
            _isStarting.value = false
            return
        }
        publishQuality(track.idString)
        startPlayerTrack(track, uri, crossfade, position, emitStarted)
    }

    private suspend fun downloadUri(id: String): String? = withContext(Dispatchers.IO) {
        try {
            preloadManager.selectedPlayableUri(id)?.takeIf { it.startsWith("file:") || it.startsWith("content:") }
        } catch (_: SecurityException) {
            null
        } catch (_: java.io.IOException) {
            null
        }
    }

    /** Finite pass even with repeat enabled. Missing documents are skipped in memory, without recursion. */
    private fun skipUnavailable(track: TrackDetailsDto, format: Boolean) {
        val first = failedQueueIds.isEmpty()
        failedQueueIds.add(track.idString)
        val queue = _currentPlaylist.value
        val current = activeIndex(queue, track.idString)
        val next = PlaybackQueue.nextAvailable(queue, current, _repeatMode.value, failedQueueIds) {
            !skippedOnTheWay(it) && (!downloadsOnly || preloadManager.hasPlayableCopy(it.idString))
        }
        journal.record(PlaybackJournal.Kind.ERROR, track.title, detail = if (format) "FORMAT_UNAVAILABLE" else "DOWNLOAD_UNAVAILABLE")
        if (next == null) {
            pauseInternal(StopCause.OFFLINE, "queue_unavailable", emitListenerPause = false, silent = true)
            playerRepository.stop()
            showMessage(context.getString(if (format) R.string.player_codec_end else R.string.download_unavailable_end))
            return
        }
        if (first) showMessage(context.getString(if (format) R.string.player_codec_skip else R.string.download_unavailable_skip))
        // A cached failure may be synchronous. Yield between attempts and let Pause or
        // a new selection invalidate the request before advancing again.
        val request = startRequestId
        currentPlayJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            kotlinx.coroutines.yield()
            if (request != startRequestId || _currentTrack.value?.idString != track.idString) return@launch
            val active = _currentPlaylist.value
            val target = queue[next].idString
            if (active.getOrNull(next)?.idString == target) {
                playTrack(target, active, chosen = false, queueIndex = next)
            } else {
                skipUnavailable(track, format)
            }
        }
        currentPlayJob?.start()
    }

    /** A file of the user's own music: straight from the device, no network, no cache. */
    private fun playLocalFile(track: TrackDetailsDto, crossfade: Boolean, startPositionMs: Long) {
        val uri = track.localUri
        if (uri == null) {
            _isStarting.value = false
            skipToNextLocal(track)
            return
        }
        restoredPositionMs.value = startPositionMs
        if (needsMediaAccessCheck(uri)) {
            // A scoped grant or an app-owned recording can still be readable without library access.
            val request = startRequestId
            currentPlayJob = scope.launch {
                val readable = localMusic.isReachable(uri)
                if (request != startRequestId || _currentTrack.value?.idString != track.idString) return@launch
                val position = restoredPositionMs.value
                if (readable) startLocalFile(track, uri, crossfade, position)
                else stopForMissingMediaAccess(position)
            }
            return
        }
        startLocalFile(track, uri, crossfade, startPositionMs)
    }

    private fun needsMediaAccessCheck(uri: String): Boolean =
        uri.toUri().authority == MediaStore.AUTHORITY && !LocalMusicRepository.hasPermission(context)

    private fun stopForMissingMediaAccess(positionMs: Long) {
        // An unreadable library is not a queue of deleted files. Keep the selection for explicit Play.
        restoredPositionMs.value = positionMs
        _isStarting.value = false
        consecutiveFailedTracks = 0
        playerRepository.stop()
        launchPersist()
        showMessage(context.getString(R.string.local_access_denied))
    }

    private fun startLocalFile(track: TrackDetailsDto, uri: String, crossfade: Boolean, startPositionMs: Long) {
        _streamQuality.value = localMusic.qualityOf(track.idString)
        streamingTrackId = null
        playingCopyId = null
        if (!audioFocusBridge.ensureFocusBeforePlay()) {
            _isStarting.value = false
            return
        }
        playerPausedByController = false
        playerRepository.playTrack(track.idString, uri, track.title, track.artists.firstOrNull()?.name, coverUrlFor(track), crossfade, startPositionMs, track.albums.firstOrNull()?.title)
    }

    /**
     * A file of the user's music would not open: the flash drive was taken out, the file deleted. The next one
     * that still opens plays; with none left the music stops and says why.
     */
    private fun skipToNextLocal(from: TrackDetailsDto) {
        val queue = _currentPlaylist.value
        val start = activeIndex(queue, from.idString)
        val request = ++startRequestId
        currentPlayJob?.cancel()
        currentPlayJob = scope.launch {
            val order = (queue.drop(start + 1) + queue.take(start.coerceAtLeast(0))).filter { it.idString != from.idString }
            val next = order.firstOrNull { candidate ->
                val uri = candidate.localUri
                // A track of the service plays from the network or the device as always
                if (!candidate.isLocal) true else uri != null && localMusic.isReachable(uri)
            }
            if (request != startRequestId) return@launch
            if (next != null) {
                playTrack(next.idString, queue, chosen = false)
            } else {
                _isStarting.value = false
                playerRepository.stop()
                restoredPositionMs.value = 0L
                showMessage(context.getString(R.string.msg_local_unavailable))
            }
        }
    }

    /** The uneven link: a light stream, or the chosen one when no light one is offered. */
    private fun playLight(
        track: TrackDetailsDto,
        crossfade: Boolean,
        startPositionMs: Long,
        request: Long,
        emitStarted: Boolean
    ) {
        val trackId = track.idString
        currentPlayJob = scope.launch {
            val light = lightStream(trackId)
            if (request != startRequestId || _currentTrack.value?.idString != trackId) return@launch
            if (light == null) {
                playChosenStream(track, crossfade, startPositionMs, request, emitStarted)
                return@launch
            }
            _streamQuality.value = context.getString(R.string.quality_light, light.quality.codec.uppercase(), light.quality.bitrateKbps)
            streamingTrackId = trackId
            playingCopyId = null
            journal.record(PlaybackJournal.Kind.LIGHT, track.title)
            if (!audioFocusBridge.ensureFocusBeforePlay()) {
                _isStarting.value = false
                return@launch
            }
            startPlayerTrack(track, light.url, crossfade, startPositionMs, emitStarted)
        }
    }

    /** The stream of the chosen quality, as always. */
    private fun playChosenStream(
        track: TrackDetailsDto,
        crossfade: Boolean,
        startPositionMs: Long,
        request: Long,
        emitStarted: Boolean
    ) {
        val trackId = track.idString
        // Check durable Read-Through / Pre-Buffer reserve first in user's chosen quality (instant Back navigation #20/#21)
        val cachedQuality = reserve.qualityOf(trackId)
        val compatible = soundMode.compatible.value
        val reserveUsable = isUsableReserveCopy(trackId, cachedQuality)
        val hasEnoughReserve = reserveUsable && cachedQuality != null && RoadPlan.preferCopyAtStart(
            cachedQuality, soundMode.quality.value, compatible, networkMonitor.route.value
        )
        if (hasEnoughReserve) {
            currentPlayJob = scope.launch {
                val hasFile = withContext(Dispatchers.IO) { reserve.fileOf(trackId) != null }
                if (request != startRequestId || _currentTrack.value?.idString != trackId) return@launch
                if (hasFile) {
                    playCopy(track, crossfade, startPositionMs, emitStarted)
                } else {
                    resolveAndStartChosenUrl(track, crossfade, startPositionMs, request, emitStarted)
                }
            }
            return
        }
        resolveAndStartChosenUrl(track, crossfade, startPositionMs, request, emitStarted)
    }

    private fun resolveAndStartChosenUrl(
        track: TrackDetailsDto,
        crossfade: Boolean,
        startPositionMs: Long,
        request: Long,
        emitStarted: Boolean
    ) {
        val trackId = track.idString
        val allowBypass = censorBypass.enabled.value && trackId !in failedBypassTrackIds
        // Instant start when the URL is already resolved
        val fastUrl = preloadManager.getResolvedUrl(trackId)
            ?.takeIf { allowBypass || !CensorBypassRepository.isBypassUrl(it) }
        if (fastUrl != null) {
            playStreamOrEqualCopy(track, fastUrl, crossfade, startPositionMs, emitStarted)
            return
        }

        currentPlayJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val url = preloadManager.playbackLocation(trackId, allowBypass = allowBypass)
                ?: if (preloadManager.noCompatibleStream(trackId)) null else run {
                    delay(URL_RETRY_DELAY_MS)
                    preloadManager.playbackLocation(trackId, allowBypass = allowBypass)
                }
            if (request != startRequestId) return@launch
            if (url != null) {
                unresolved.onResolved()
                if (url.startsWith("file:") || url.startsWith("content:")) {
                    startDownloadedTrack(track, url, crossfade, startPositionMs, emitStarted)
                    return@launch
                }
                updateLink(LinkReason.SERVER_ANSWERED) { onServerReachable() }
                playStreamOrEqualCopy(track, url, crossfade, startPositionMs, emitStarted)
            } else {
                if (preloadManager.noCompatibleStream(trackId)) {
                    skipUnavailable(track, format = true)
                    return@launch
                }
                Log.e(TAG, "Failed to resolve mp3 URL for track $trackId")
                // The server answers and only this track has no link: the track's trouble, the link stays as it is
                val markedUnavailable = track.available == false
                val verdict = unresolved.onFailed(trackId, serverAnswersNow(), markedUnavailable)
                if (verdict == UnresolvedTracks.Verdict.LINK) reportTrouble(LinkReason.REQUEST_FAILED)
                // Moved on, or the track already plays from its copy: this answer is late and changes nothing
                if (request != startRequestId || _currentTrack.value?.idString != trackId || playingCopyId == trackId) return@launch
                val reason = if (verdict == UnresolvedTracks.Verdict.TRACK && markedUnavailable) TRACK_UNAVAILABLE else "URL_RESOLVE"
                onPlaybackFailure(PlaybackFailure(trackId, startPositionMs, reason))
            }
        }
        currentPlayJob?.start()
    }

    /** Re-check the current catalogue item after changing either format restriction. */
    private fun onSoundModeChanged(formatsChanged: Boolean) {
        val track = _currentTrack.value?.takeUnless { it.isRadio || it.isLocal }
        val id = track?.idString
        val detected = playerRepository.detectedAudioFormat.value?.takeIf { it.trackId == id }?.codec
        val codec = detected ?: when {
            id == null -> null
            playingCopyId == id -> reserve.qualityOf(id)?.codec
            streamingTrackId == id -> preloadManager.qualityOf(id)?.codec
            else -> downloadManager.downloadedQuality(id)?.codec
        }
        val blockedFormat = !soundMode.codecs.value.allowsLocal(codec)
        // Resolved URLs are keyed by quality and compatibility. Preserve a playing stream's
        // metadata and in-flight request when changing the preference for subsequent tracks.
        lightStreams.clear()
        standbyJob?.cancel()
        playerRepository.dropStandby()
        if (formatsChanged) failedQueueIds.clear()
        if (!formatsChanged || track == null || !blockedFormat) {
            prepareNextTrackInQueue()
            return
        }
        if (isPlaying.value || isStarting.value) {
            startRequestId++
            resolveAndPlay(track, crossfade = false, startPositionMs = progress.value)
        } else {
            // On pause: Play starts it again from here
            restoredPositionMs.value = progress.value
            playerRepository.stop()
        }
    }

    /** The stream, unless the reserve holds as good a copy: then it starts at once and costs no traffic. */
    private fun playStreamOrEqualCopy(
        track: TrackDetailsDto,
        url: String,
        crossfade: Boolean,
        startPositionMs: Long,
        emitStarted: Boolean
    ) {
        val trackId = track.idString
        val copy = reserve.qualityOf(trackId)
        if (copy != null && isUsableReserveCopy(trackId, copy) &&
            meetsSelectedQuality(trackId, copy)
        ) {
            playCopy(track, crossfade, startPositionMs, emitStarted)
            return
        }
        publishQuality(trackId)
        streamingTrackId = trackId
        playingCopyId = null
        if (!audioFocusBridge.ensureFocusBeforePlay()) {
            _isStarting.value = false
            return
        }
        startPlayerTrack(track, url, crossfade, startPositionMs, emitStarted)
    }

    private fun meetsSelectedQuality(trackId: String, copy: TrackPreloadManager.StreamQuality): Boolean =
        copy.original || soundMode.quality.value != SoundQuality.EXCELLENT ||
            RoadPlan.copyIsEnough(preloadManager.qualityOf(trackId), copy)

    private fun hasExcludedCopy(id: String): Boolean =
        preloadManager.incompatibleCopy(id) ||
            reserve.qualityOf(id)?.let { !soundMode.codecs.value.allows(it.codec) } == true

    private fun isUsableReserveCopy(trackId: String, copy: TrackPreloadManager.StreamQuality?): Boolean {
        if (clearingReserve.value) return false
        if (copy == null || !reserve.has(trackId)) return false
        if (copy.original && (!censorBypass.enabled.value || trackId in failedBypassTrackIds)) return false
        return !downloadsOnly && soundMode.codecs.value.allows(copy.codec)
    }

    private fun playCopy(track: TrackDetailsDto, crossfade: Boolean, startPositionMs: Long, emitStarted: Boolean = false) {
        val trackId = track.idString
        if (downloadsOnly) {
            resolveAndPlay(track, crossfade, startPositionMs, emitStarted)
            return
        }
        val copyGeneration = reserve.generation
        currentPlayJob?.cancel()
        val request = ++startRequestId
        _isStarting.value = true
        currentPlayJob = scope.launch {
            val file = withContext(Dispatchers.IO) { reserve.fileOf(trackId) }
            val allowed = soundMode.selectedCodecs()
            if (request != startRequestId || _currentTrack.value?.idString != trackId) return@launch
            if (file != null && !allowed.allows(reserve.qualityOf(trackId)?.codec)) {
                if (isOffline()) skipUnavailable(track, format = true)
                else resolveAndStartChosenUrl(track, crossfade, startPositionMs, request, emitStarted)
                return@launch
            }
            if (copyGeneration != reserve.generation || clearingReserve.value) {
                _isStarting.value = false
                if (isOffline()) skipToNextOnDevice(track) else resolveAndPlay(track, crossfade, startPositionMs, emitStarted)
                return@launch
            }
            if (file == null) {
                reserve.evictInMemory(trackId)
                scope.launch { reserve.remove(trackId) }
                _isStarting.value = false
                skipToNextOnDevice(track)
                return@launch
            }
            bufferingWatchdog?.cancel()
            stallWatchdog?.cancel()
            _streamQuality.value = reserve.qualityOf(trackId)?.let { context.getString(R.string.quality_from_cache, it.codec.uppercase(), it.bitrateKbps) }
            _isOriginalVersion.value = reserve.entries.value[trackId]?.original == true
            streamingTrackId = null
            playingCopyId = trackId
            if (!audioFocusBridge.ensureFocusBeforePlay()) {
                _isStarting.value = false
                return@launch
            }
            startPlayerTrack(track, file.toUri().toString(), crossfade, startPositionMs, emitStarted)
        }
    }

    /**
     * Android closed the app while the music played (found at this start), and the phone is set to do it again:
     * once the screen is up, the listener is told how to let the app work in the background.
     */
    private fun tellOfAClosedApp() {
        val killed = journal.takeKillNotice() ?: return
        if (!ProcessExits.closedByThePhone(killed.detail)) return
        scope.launch {
            if (!withContext(Dispatchers.IO) { BackgroundWork.restricted(context) }) return@launch
            _messages.subscriptionCount.first { it > 0 }
            delay(KILL_NOTICE_DELAY_MS)
            _messages.tryEmit(context.getString(R.string.msg_closed_in_background))
        }
    }

    /** The music has stood still long enough to matter: go on from the copy if there is one, and find out why. */
    private fun onStreamStalled(track: TrackDetailsDto) {
        if (downloadsOnly || streamingTrackId != track.idString) return
        // In its own job: the music coming back ends the watchdog, and the music must not wait for the check
        val streamHost = playerRepository.currentStreamHost
        troubleCheckJob?.cancel()
        troubleCheckJob = scope.launch { reportTrouble(LinkReason.STREAM_STALLED, streamHost) }
        val trackId = track.idString
        if (!reserve.has(trackId)) return
        val position = if (playerRepository.currentTrackId.value == trackId) progress.value else restoredPositionMs.value
        journal.record(PlaybackJournal.Kind.COPY, track.title, position)
        playCopy(track, crossfade = false, startPositionMs = position)
    }

    /**
     * Stops in the middle of a track tell an uneven link: one longer than 1.5 s, or two within two minutes.
     * Then the playing track goes on from its copy or a light stream, and the next ones follow; after five
     * steady minutes the chosen quality comes back with the next track.
     */
    private fun watchTheSteadiness() {
        playerRepository.isBuffering.onEach { buffering ->
            stallConfirmJob?.cancel()
            stallLastedJob?.cancel()
            val trackId = playerRepository.currentTrackId.value
            val track = _currentTrack.value
            if (buffering) {
                stallCountedForCurrentBuffering = false
                // Going to another second: the listener asked for this wait
                if (playerRepository.waitsAfterSeek) {
                    startWait = null
                    return@onEach
                }
                // A slow flash drive is not a bad link
                val midTrack = heard.isMidTrack(trackId) && track != null && track.idString == trackId && streamingTrackId == trackId && track.isStreamed
                if (!midTrack) {
                    startWait = if (track?.isStreamed == true && track.idString == trackId) SystemClock.elapsedRealtime() to track.title else null
                    return@onEach
                }
                startWait = null
                // Filter < 150 ms buffering flickers on track/screen-off transitions (#10)
                stallConfirmJob = scope.launch {
                    delay(STALL_FLICKER_MS)
                    if (!playerRepository.isBuffering.value) return@launch
                    stallCountedForCurrentBuffering = true
                    steadiness.onStall(startedAtMs = SystemClock.elapsedRealtime() - STALL_FLICKER_MS)
                    stallLastedJob = scope.launch {
                        delay(LinkSteadiness.LONG_STALL_MS - STALL_FLICKER_MS)
                        if (playerRepository.isBuffering.value && steadiness.onStallLasted()) onLinkUneven()
                    }
                }
            } else {
                if (stallCountedForCurrentBuffering) {
                    stallCountedForCurrentBuffering = false
                    steadiness.onStallOver()?.let { journal.record(PlaybackJournal.Kind.STALL, track?.title, it) }
                    if (steadiness.unevenByLastStop) onLinkUneven()
                }
                startWait?.let { (since, title) ->
                    val waited = SystemClock.elapsedRealtime() - since
                    if (waited >= SLOW_START_MS) journal.record(PlaybackJournal.Kind.SLOW_START, title, waited)
                }
                startWait = null
            }
        }.launchIn(scope)
        scope.launch {
            while (true) {
                delay(STEADY_CHECK_MS)
                if (steadiness.checkSteady()) {
                    lightStreams.clear()
                    journal.record(PlaybackJournal.Kind.STEADY)
                }
            }
        }
    }

    private fun canSwitchForUnevenLink() = smoothOn.value || soundMode.quality.value == SoundQuality.AUTO

    /** The link has just become uneven. */
    private fun onLinkUneven() {
        if (downloadsOnly) return
        if (streamingTrackId != null) delivery.trouble()
        journal.record(PlaybackJournal.Kind.UNEVEN)
        if (!canSwitchForUnevenLink()) return
        val track = _currentTrack.value?.takeIf { !it.isRadio && !it.isLocal } ?: return
        val trackId = track.idString
        val fromStream = streamingTrackId == trackId && playerRepository.currentTrackId.value == trackId
        val switching = fromStream && switchToSmoothSource(track)
        // The next track was prepared from the chosen stream: it follows the uneven link too
        if (!switching) {
            playerRepository.dropStandby()
            prepareNextTrackInQueue()
        }
    }

    /** The playing track goes on from its copy, or a light stream when it is heavier. @return true if it does. */
    private fun switchToSmoothSource(track: TrackDetailsDto): Boolean {
        val trackId = track.idString
        val artist = track.artists.firstOrNull()?.name
        val copy = if (isUsableReserveCopy(trackId, reserve.qualityOf(trackId))) copyUri(trackId) else null
        if (copy != null) {
            switchToReserve(track, copy)
            return true
        }
        val playing = preloadManager.qualityOf(trackId)
        val alreadyLight = playing != null && !playing.isLossless && playing.bitrateKbps <= SmoothPlan.LIGHT_KBPS
        if (alreadyLight && preloadManager.targetNow() != StreamTarget.MINIMUM) return false
        smoothSwitchJob?.cancel()
        smoothSwitchJob = scope.launch {
            val light = lightStream(trackId) ?: return@launch
            if (playing != null && !playing.isLossless && light.quality.bitrateKbps >= playing.bitrateKbps) return@launch
            if (_currentTrack.value?.idString != trackId || !steadiness.uneven || !playerRepository.isPlaying.value) return@launch
            _streamQuality.value = context.getString(R.string.quality_light, light.quality.codec.uppercase(), light.quality.bitrateKbps)
            journal.record(PlaybackJournal.Kind.LIGHT, track.title)
            playerRepository.switchSource(trackId, light.url, track.title, artist, coverUrlFor(track), track.albums.firstOrNull()?.title)
        }
        return true
    }

    /** A light ordinary stream, asked for once per track while the link is uneven. */
    private suspend fun lightStream(trackId: String): TrackPreloadManager.ResolvedStream? {
        lightStreams[trackId]?.takeIf {
            SystemClock.elapsedRealtime() - it.second < LIGHT_URL_TTL_MS &&
                soundMode.codecs.value.allows(it.first.quality.codec)
        }?.let { return it.first }
        val light = preloadManager.resolveLightStream(trackId, SmoothPlan.LIGHT_KBPS) ?: return null
        lightStreams[trackId] = light to SystemClock.elapsedRealtime()
        return light
    }

    /** Where a track comes from while the link is uneven; the chosen stream otherwise. */
    private fun smoothOrigin(trackId: String): SmoothOrigin = SmoothPlan.originFor(
        steadiness.uneven, smoothOn.value, isUsableReserveCopy(trackId, reserve.qualityOf(trackId))
    )

    /** Is the server there at all? A short check, with no data to speak of: it tells a weak link from no link. */
    private suspend fun reportTrouble(why: LinkReason, streamHost: String? = null) {
        val epoch = audibleEpoch
        // A second try: on a very slow, busy link one connection can fail with the server still there
        val reachable = networkMonitor.isCurrentlyConnected() &&
            (networkMonitor.isYandexReachable(SERVER_CHECK_TIMEOUT_MS) || networkMonitor.isYandexReachable(SERVER_CHECK_TIMEOUT_MS))
        // The service answers, but the server of the stream does not: a network that lets only some addresses
        // through ("белые списки"). Only set temporary TTL block — never poison global link as NONE if API answers.
        val streamsBlocked = reachable && streamHost != null && !streamServerAnswers(streamHost)
        if (audibleEpoch != epoch) return
        if (streamHost != null) {
            blockedStreamHost = if (streamsBlocked) streamHost else null
            blockedStreamHostAtMs = if (streamsBlocked) SystemClock.elapsedRealtime() else 0L
        }
        val reason = when {
            streamsBlocked -> LinkReason.STREAMS_BLOCKED
            reachable -> why
            else -> LinkReason.SERVER_SILENT
        }
        updateLink(reason) { onTrouble(reachable) }
    }

    private fun activeBlockedStreamHost(): String? {
        val host = blockedStreamHost ?: return null
        val setAt = blockedStreamHostAtMs
        if (setAt > 0L && SystemClock.elapsedRealtime() - setAt >= BLOCKED_STREAM_TTL_MS) {
            blockedStreamHost = null
            blockedStreamHostAtMs = 0L
            return null
        }
        return host
    }

    /** The server the streams come from answers at all (twice, as for the service). */
    /** The link is back: connected, Yandex answers, and the stream server that was blocked answers too. */
    private suspend fun serverAnswersAgain(): Boolean {
        val blocked = activeBlockedStreamHost()
        return networkMonitor.isCurrentlyConnected() && networkMonitor.isYandexReachable(SERVER_CHECK_TIMEOUT_MS) &&
            (blocked == null || streamServerAnswers(blocked))
    }

    private suspend fun streamServerAnswers(host: String): Boolean =
        networkMonitor.isReachable("https://$host/", SERVER_CHECK_TIMEOUT_MS) || networkMonitor.isReachable("https://$host/", SERVER_CHECK_TIMEOUT_MS)

    /** Connected, and the service answers (twice: one connection can fail on a busy link). */
    private suspend fun serverAnswersNow(): Boolean = networkMonitor.isCurrentlyConnected() &&
        (networkMonitor.isYandexReachable(SERVER_CHECK_TIMEOUT_MS) || networkMonitor.isYandexReachable(SERVER_CHECK_TIMEOUT_MS))

    /** The server of streams found not answering while the service did; null while streams get through. */
    @Volatile
    private var blockedStreamHost: String? = null
    @Volatile
    private var blockedStreamHostAtMs: Long = 0L

    /** Whether the streams may be tried again after they failed, and how long to wait (see [StreamReturn]). */
    private val streamReturn = StreamReturn { SystemClock.elapsedRealtime() }

    /** The return to the streams on trial: the place it left and its check. */
    private var returnTrial: Job? = null

    /** Changes the link's state; a change is written to the journal with [why], so a report can be read later. */
    private fun updateLink(why: LinkReason? = null, change: LinkTracker.() -> Unit) {
        val before = link.state
        link.change()
        val after = link.state
        _linkState.value = after
        delivery.connection(after)
        if (before != after && why != null) {
            val kind = when (after) {
                LinkState.WEAK -> PlaybackJournal.Kind.LINK_WEAK
                LinkState.NONE -> PlaybackJournal.Kind.LINK_NONE
                LinkState.GOOD -> PlaybackJournal.Kind.LINK_BACK
            }
            journal.record(kind, valueMs = why.ordinal.toLong())
        }
    }

    /** Record the estimate separately from the format of the audio already playing. */
    private fun logDelivery(level: DeliveryLevel) {
        val buffer = playerRepository.bufferedAheadMs.let { if (it == Long.MAX_VALUE) "полный" else "${it / 1000} с" }
        val label = context.getString(when (level) {
            DeliveryLevel.CHECKING -> R.string.link_checking
            DeliveryLevel.NONE -> R.string.link_none
            DeliveryLevel.WEAK -> R.string.link_weak
            DeliveryLevel.MEDIUM -> R.string.link_medium
            DeliveryLevel.GOOD -> R.string.link_good
            DeliveryLevel.EXCELLENT -> R.string.link_excellent
        })
        val target = when (preloadManager.targetNow()) {
            StreamTarget.MINIMUM -> "минимум"
            StreamTarget.BALANCED -> "до 192"
            StreamTarget.HIGH -> "до 320"
            StreamTarget.BEST -> "лучшее"
        }
        val rate = delivery.recentSpeed()?.let { "$it кбит/с" } ?: "скорость неизвестна"
        journal.record(PlaybackJournal.Kind.DELIVERY, detail = listOfNotNull(
            label, rate, "буфер $buffer", "запрос $target", _streamQuality.value,
            "${delivery.receivedBytes / 1024} КиБ"
        ).joinToString(" · "))
    }

    internal fun resumeIfConnected() {
        if (!waitingForConnection || _linkState.value != LinkState.GOOD) return
        // We may have already abandoned focus while offline. No GAIN is due in that case.
        if (audioFocusBridge.deferForCall()) return
        waitingForConnection = false
        // We may have released focus while offline and missed another app taking over.
        if (_currentTrack.value?.isRadio == true && !hasPlaybackIntent() && audioFocusBridge.isExternalMusicActive()) {
            waitingForNext = false
            return
        }
        if (waitingForNext) {
            waitingForNext = false
            playNext(isAuto = true, sendFeedback = false)
        } else play()
    }

    private fun switchToReserve(
        track: TrackDetailsDto,
        copy: String,
        stillNeeded: () -> Boolean = { true }
    ) {
        val id = track.idString
        val entry = reserve.entries.value[id] ?: return
        val generation = reserve.generation
        playerRepository.switchSource(
            id, copy, track.title, track.artists.firstOrNull()?.name, coverUrlFor(track), track.albums.firstOrNull()?.title
        ) {
            // The old player stays authoritative until its replacement is ready to take over.
            if (!canSwitchForUnevenLink() || streamingTrackId != id || _currentTrack.value?.idString != id) return@switchSource false
            if (generation != reserve.generation || entry.fileRevision != reserve.entries.value[id]?.fileRevision) return@switchSource false
            if (!catalogueAvailable() || !isUsableReserveCopy(id, reserve.qualityOf(id)) || !stillNeeded()) return@switchSource false
            streamingTrackId = null
            playingCopyId = id
            _streamQuality.value = context.getString(R.string.quality_from_cache, entry.codec.uppercase(), entry.bitrateKbps)
            journal.record(PlaybackJournal.Kind.COPY, track.title, progress.value)
            true
        }
    }

    // An unvalidated Wi-Fi route can still be delivering audio. Wait for a draining buffer
    // on that route. With no connection, start preparing the copy immediately in the window.
    private suspend fun useReserveBeforeStall(id: String, draining: Boolean) {
        val track = _currentTrack.value ?: return
        val entry = reserve.entries.value[id] ?: return
        if (track.idString != id) return
        if (track.isRadio || track.isLocal || track.isSpoken) return
        if (entry.original != _isOriginalVersion.value || !isUsableReserveCopy(id, reserve.qualityOf(id))) return
        val folder = activeUserFolder
        val generation = reserve.generation
        val initialRoute = networkMonitor.route.value
        val drainingWifi = draining && initialRoute.transport == DeliveryTransport.WIFI && !initialRoute.validated &&
            networkMonitor.isCurrentlyConnected()
        fun needed(): Boolean {
            // LinkTracker may still report NONE for a just-restored connection.
            val noConnection = !networkMonitor.isCurrentlyConnected()
            return streamingTrackId == id && _currentTrack.value === track && activeUserFolder == folder &&
                playerRepository.currentTrackId.value == id && playerRepository.soundingTrackId.value == id &&
                playerRepository.isPlaying.value && !_isStarting.value && !playerRepository.waitsAfterSeek &&
                playerRepository.bufferedAheadMs in 1..COPY_HANDOFF_WINDOW_MS &&
                (noConnection || (drainingWifi && initialRoute == networkMonitor.route.value))
        }
        if (playerRepository.inTransition || !needed() || !catalogueAvailable()) return
        val copy = copyUriIo(id) ?: return
        if (playerRepository.inTransition || !needed()) return
        if (generation != reserve.generation || entry.fileRevision != reserve.entries.value[id]?.fileRevision) return
        switchToReserve(track, copy, ::needed)
    }

    private fun watchTheLink() {
        networkMonitor.route.onEach { delivery.changeRoute(it) }.launchIn(scope)
        deliveryLevel.onEach { level ->
            if (_currentTrack.value != null) logDelivery(level)
        }.launchIn(scope)
        playerRepository.isPlaying.onEach { playing ->
            delivery.suspendMeasurement(!playing)
        }.launchIn(scope)
        scope.launch {
            playerRepository.isPlaying.collectLatest { playing ->
                if (!playing) return@collectLatest
                var priorId: String? = null
                var priorPosition = 0L
                var stableRadioMs = 0L
                var previousAhead = Long.MAX_VALUE
                while (true) {
                    val sounding = playerRepository.soundingTrackId.value
                    val position = playerRepository.progress.value
                    val elapsed = position - priorPosition
                    val continuous = elapsed in 1..2_500L && !playerRepository.waitsAfterSeek
                    if (sounding != null && sounding == priorId && continuous) {
                        aheadBudget.heard(sounding, elapsed)
                        // A server sending a few frames then closing must not buy four more attempts.
                        if (radioRetryCount > 0 && _currentTrack.value?.isRadio == true) {
                            stableRadioMs += elapsed
                            if (stableRadioMs >= RADIO_STABLE_MS) radioRetryCount = 0
                        }
                    } else {
                        stableRadioMs = 0L
                    }
                    val streaming = streamingTrackId != null && heard.isMidTrack(streamingTrackId)
                    delivery.suspendMeasurement(playerRepository.waitsAfterSeek)
                    if (!playerRepository.waitsAfterSeek) {
                        val ahead = playerRepository.bufferedAheadMs
                        delivery.buffer(ahead, streaming && playerRepository.isBuffering.value)
                        val nearBufferEnd = ahead in 1..COPY_HANDOFF_WINDOW_MS
                        val stream = sounding?.takeIf { streamingTrackId == it }
                        if (stream != null && nearBufferEnd && canSwitchForUnevenLink()) {
                            val draining = sounding == priorId && continuous && previousAhead != Long.MAX_VALUE && ahead < previousAhead
                            useReserveBeforeStall(stream, draining)
                        }
                        previousAhead = ahead
                    } else {
                        previousAhead = Long.MAX_VALUE
                    }
                    priorId = sounding
                    priorPosition = position
                    delay(1_000L)
                }
            }
        }
        networkMonitor.isConnectedFlow.onEach { present ->
            updateLink(if (present) LinkReason.NETWORK_BACK else LinkReason.NETWORK_GONE) { onNetwork(present) }
        }.launchIn(scope)
        scope.launch {
            _linkState.collectLatest { state ->
                if (state == LinkState.GOOD) resumeIfConnected()
                val pendingReturn = returnPoint
                if (state == LinkState.GOOD && pendingReturn?.source == PlaylistSource.VIBE) {
                    pendingReturn.waveSeed?.let { ensureTrackWaveStation(pendingReturn, it) }
                    // (#12) Never cut an active cached/offline track mid-song on reconnect; warm wave and transition cleanly on track end
                    if (playerRepository.isPlaying.value && _currentTrack.value != null) {
                        if (wave.firstUnplayed() == null) wave.fetchMore()
                    } else if (playerRepository.isPlaying.value || waitingForConnection) {
                        returnFromOfflineMix()
                    }
                }
                // Soon at first (a short drop), then every half-minute; skip polling while completely idle
                var pause = SERVER_CHECK_FIRST_MS
                while (state == LinkState.NONE) {
                    delay(pause)
                    pause = SERVER_CHECK_INTERVAL_MS
                    val needsLink = playerRepository.isPlaying.value || _isStarting.value || waitingForConnection
                    if (!needsLink) continue
                    if (serverAnswersAgain()) {
                        blockedStreamHost = null
                        blockedStreamHostAtMs = 0L
                        updateLink(LinkReason.SERVER_ANSWERED) { onServerReachable() }
                    }
                }
            }
        }
    }

    private fun ensureTrackWaveStation(point: ReturnPoint, seed: TrackDetailsDto) {
        val targetStation = WaveQueue.trackStation(seed.idString)
        if (wave.station != targetStation) {
            val idx = point.leftTrackId?.let { id -> point.queue.indexOfFirst { it.idString == id } } ?: -1
            val remaining = if (idx >= 0) point.queue.drop(idx + 1) else point.queue
            wave.switchTo(targetStation, remaining)
            _waveSeed.value = seed
            loadWaveTuning()
        } else {
            _waveSeed.value = seed
        }
    }

    /** The connection is good again: the music left for a mix of what is on the device goes back. */
    private fun returnFromOfflineMix(): Boolean {
        val point = returnPoint ?: return false
        // The server answers (a weak link too: the trial tells), and not too soon after a failed return
        if (currentLink() == LinkState.NONE || !streamReturn.mayTry()) return false
        if (point.source == PlaylistSource.VIBE) {
            val seed = point.waveSeed
            if (seed != null) {
                ensureTrackWaveStation(point, seed)
                val next = wave.firstUnplayed()
                if (next == null) {
                    wave.fetchMore()
                    return false
                }
                returnPoint = null
                playTrack(next.idString, wave.tracks.value, PlaylistSource.VIBE, chosen = false)
                onTrial(point)
                return true
            }
            // Back to the wave only with something new in it; otherwise it is asked again and the mix plays on
            if (wave.firstUnplayed() == null) {
                wave.fetchMore()
                return false
            }
            returnPoint = null
            playMyVibe()
            onTrial(point)
            return true
        }
        returnPoint = null
        val index = point.queue.indexOfFirst { it.idString == point.leftTrackId }
        val next = point.queue.getOrNull(index + 1) ?: point.queue.firstOrNull() ?: return false
        playTrack(next.idString, point.queue, point.source, chosen = false)
        onTrial(point)
        return true
    }

    /**
     * The music went back to the streams: a stream that does not sound within [StreamReturn.TRIAL_MS] sends it back
     * to the device at once, and the next try waits longer (see [StreamReturn]).
     */
    private fun onTrial(point: ReturnPoint) {
        journal.record(PlaybackJournal.Kind.RETURN_TRY)
        returnTrial?.cancel()
        returnTrial = scope.launch {
            delay(StreamReturn.TRIAL_MS)
            val current = _currentTrack.value ?: return@launch
            // Back on the device already (a failure got there first), or paused by the listener: nothing to judge
            if (returnPoint != null || !(playerRepository.isPlaying.value || _isStarting.value)) return@launch
            val sounds = playerRepository.isPlaying.value && !isBuffering.value && playerRepository.soundingTrackId.value == current.idString
            if (sounds || !current.isStreamed || playingCopyId == current.idString) return@launch
            streamReturn.onStreamsFailed()
            journal.record(PlaybackJournal.Kind.RETURN_FAILED, current.title, streamReturn.nextTryInMs())
            playOfflineMix(point)
        }
    }

    /** Anything of the service or the user's own on the device to go on with. */
    private fun deviceHasMusic(): Boolean =
        reserve.entries.value.isNotEmpty() || likedPool().any { preloadManager.hasPlayableCopy(it.idString) } ||
            localMusic.library.value.tracks.isNotEmpty()

    /** The currently selected item and the playable sequence exposed to voice and Android Auto. */
    internal fun visibleQueue(limit: Int): List<TrackDetailsDto> {
        if (limit <= 0) return emptyList()
        val current = _currentTrack.value?.takeIf(::canPlay) ?: return emptyList()
        if (limit == 1 || current.isRadio) return listOf(current)
        val queue = _currentPlaylist.value
        val index = activeIndex(queue, current.idString)
        return listOf(current) + PlaybackQueue.upcoming(queue, index, _currentSource.value, limit - 1, _repeatMode.value) {
            skippedOnTheWay(it) || !canPlay(it)
        }
    }

    private fun upcomingTracks(): List<TrackDetailsDto> {
        val queue = _currentPlaylist.value
        val currentId = _currentTrack.value?.idString
        val index = _currentIndex.value.takeIf { queue.getOrNull(it)?.idString == currentId }
            ?: queue.indexOfFirst { it.idString == currentId }
        if (index < 0 || _repeatMode.value == RepeatMode.ONE) return emptyList()
        return queue.subList(index + 1, queue.size).asSequence()
            .filterNot { skippedOnTheWay(it) }.take(4).toList()
    }

    private fun isLocalCopyFailure(reason: String): Boolean =
        reason.startsWith("ERROR_CODE_IO_") ||
            reason.startsWith("ERROR_CODE_PARSING_") ||
            reason.startsWith("ERROR_CODE_DECOD") ||
            reason == "ERROR_CODE_UNSPECIFIED"

    private fun canAttemptOnlineRetry(current: TrackDetailsDto, failure: PlaybackFailure): Boolean {
        if (current.isRadio || isOffline() || playingCopyId == failure.trackId) return false
        if (preloadManager.hasPlayableCopy(current.idString)) return false
        return failure.reason != TRACK_UNAVAILABLE && failure.reason != STUCK_OUTPUT && failure.reason != "URL_RESOLVE"
    }

    private fun tryOnlineRetryLadder(current: TrackDetailsDto, failure: PlaybackFailure): Boolean {
        val tried = failedStreamUrls.getOrPut(current.idString) { mutableSetOf() }
        preloadManager.getResolvedUrl(current.idString)?.let { tried += it }
        val nextMirror = preloadManager.peekNextMirrorUrl(current.idString, tried)
        val wasLossless = preloadManager.qualityOf(current.idString)?.isLossless == true
        val step = PlaybackQueue.nextOnlineStep(
            triedMirrorCount = (tried.size - 1).coerceAtLeast(0),
            hasUnusedMirror = nextMirror != null,
            wasLossless = wasLossless,
            degradedToHq = current.idString in degradedToHqIds,
            degradedToLight = current.idString in degradedToLightIds
        ) ?: return false

        return when (step) {
            OnlineRetryStep.CDN_MIRROR -> retryWithMirror(current, nextMirror, tried, failure.positionMs)
            OnlineRetryStep.DEGRADE_HQ -> retryWithHqFallback(current, failure)
            OnlineRetryStep.DEGRADE_LIGHT -> retryWithLightFallback(current, failure)
        }
    }

    private fun retryWithMirror(
        current: TrackDetailsDto,
        nextMirror: String?,
        tried: MutableSet<String>,
        positionMs: Long
    ): Boolean {
        if (nextMirror == null) return false
        preloadManager.selectMirrorUrl(current.idString, nextMirror)
        tried += nextMirror
        Log.w(TAG, "Switching CDN mirror for ${current.idString}")
        publishQuality(current.idString)
        if (!audioFocusBridge.ensureFocusBeforePlay()) {
            _isStarting.value = false
            return true
        }
        startPlayerTrack(current, nextMirror, crossfade = false, startPositionMs = positionMs)
        return true
    }

    private fun retryWithHqFallback(current: TrackDetailsDto, failure: PlaybackFailure): Boolean {
        degradedToHqIds += current.idString
        currentPlayJob?.cancel()
        val req = ++startRequestId
        currentPlayJob = scope.launch {
            val hq = preloadManager.resolveHqFallback(current.idString)
            if (req != startRequestId || _currentTrack.value?.idString != current.idString) return@launch
            if (hq != null) {
                if (!audioFocusBridge.ensureFocusBeforePlay()) {
                    _isStarting.value = false
                    return@launch
                }
                publishQuality(current.idString)
                startPlayerTrack(current, hq.url, crossfade = false, startPositionMs = failure.positionMs)
                return@launch
            }
            onPlaybackFailure(failure)
        }
        return true
    }

    private fun retryWithLightFallback(current: TrackDetailsDto, failure: PlaybackFailure): Boolean {
        degradedToLightIds += current.idString
        currentPlayJob?.cancel()
        val req = ++startRequestId
        currentPlayJob = scope.launch {
            val light = lightStream(current.idString)
            if (req != startRequestId || _currentTrack.value?.idString != current.idString) return@launch
            if (light != null) {
                if (!audioFocusBridge.ensureFocusBeforePlay()) {
                    _isStarting.value = false
                    return@launch
                }
                _streamQuality.value = context.getString(R.string.quality_light, light.quality.codec.uppercase(), light.quality.bitrateKbps)
                startPlayerTrack(current, light.url, crossfade = false, startPositionMs = failure.positionMs)
                return@launch
            }
            onPlaybackFailure(failure)
        }
        return true
    }

    /**
     * First failure of a track: retry it once with a fresh URL from the same position (expired links
     * after a long pause). Repeated failure: skip. Several broken tracks in a row: stop and tell the user.
     */
    private fun onPlaybackFailure(failure: PlaybackFailure) {
        val current = _currentTrack.value ?: return
        if (failure.trackId != current.idString) return // stale event from a track we already left
        // The watchdog and player may both report the same interruption.
        if (current.isRadio && radioReconnectPending) return
        if (failure.reason == "EMPTY_URL" && preloadManager.noCompatibleStream(current.idString)) {
            skipUnavailable(current, format = true)
            return
        }
        if (failure.reason == STALE_AFTER_REST) {
            reopenAfterRest(current, failure.positionMs)
            return
        }
        if (downloadsOnly && !current.isLocal && !current.isRadio) {
            skipUnavailable(current, preloadManager.incompatibleCopy(current.idString))
            return
        }
        if (current.isLocal) {
            onLocalFailure(current, failure)
            return
        }
        if (_isOriginalVersion.value && playingCopyId != failure.trackId && activeBypassTrackId == failure.trackId) {
            val tried = failedBypassUrls.getOrPut(failure.trackId) { mutableSetOf() }
            activeBypassUrl?.let { tried += it }
            val nextMirror = censorBypass.nextPreferredFallbackUrl(current, tried)
            if (nextMirror != null) {
                Log.w(TAG, "Original mirror failed for ${failure.trackId}, switching to fallback CDN/source")
                resolveAndPlay(current, crossfade = false, startPositionMs = failure.positionMs)
                return
            }
            failedBypassTrackIds += failure.trackId
            activeBypassTrackId = null
            activeBypassUrl = null
            _isOriginalVersion.value = false
            preloadManager.evictUrl(failure.trackId)
            Log.w(TAG, "Original version failed for ${failure.trackId}, falling back to default stream")
            resolveAndPlay(current, crossfade = false, startPositionMs = failure.positionMs)
            return
        }
        if (shouldFallbackFromBrokenDownload(current, failure)) {
            Log.w(TAG, "Downloaded copy failed for ${failure.trackId} (${failure.reason}), falling back to online stream")
            preloadManager.markLocalCopyBroken(current.idString)
            preloadManager.evictUrl(current.idString)
            resolveAndPlay(current, crossfade = false, startPositionMs = failure.positionMs)
            return
        }

        // Progressive online retry ladder (CDN mirror -> HQ MP3 320 -> Light <= 192 kbps) before entering offline mix (#5, #14, #16, #18)
        if (canAttemptOnlineRetry(current, failure) && tryOnlineRetryLadder(current, failure)) {
            return
        }

        preloadManager.evictUrl(failure.trackId)
        if (failure.reason == STUCK_OUTPUT) {
            earlyStandbyOff = true
            playerRepository.dropStandby()
        }
        // A copy that does not play is no use to anyone. No link for the stream is never the copy's fault: taking the
        // copy away for it skipped a track that was playing from its copy
        val copyFailed = playingCopyId == failure.trackId && failure.reason != "URL_RESOLVE" && failure.reason != TRACK_UNAVAILABLE
        if (copyFailed) {
            playingCopyId = null
            scope.launch { reserve.remove(failure.trackId) }
        }
        val networkFailure = PlaybackQueue.isNetworkFailure(failure.reason) && !copyFailed
        val action = PlaybackQueue.recoveryFor(
            offline = isOffline(),
            isRadio = current.isRadio,
            isDownloaded = preloadManager.hasPlayableCopy(current.idString),
            // A track the service marks unavailable gets no link a second time either
            alreadyRetried = retriedTrackId == failure.trackId || failure.reason == TRACK_UNAVAILABLE,
            failedTracksInARow = consecutiveFailedTracks + 1,
            hasCopy = !copyFailed && reserve.has(failure.trackId),
            weakLink = _linkState.value == LinkState.WEAK,
            networkFailure = networkFailure,
            deviceHasMusic = networkFailure && deviceHasMusic(),
            radioRetryCount = if (current.isRadio) radioRetryCount else null
        )
        // The streams failed the music: the way back to them is a trial, and not at once
        if (networkFailure && current.isStreamed) streamReturn.onStreamsFailed()
        journal.record(
            PlaybackJournal.Kind.ERROR,
            current.title,
            if (current.isRadio) 0L else failure.positionMs,
            action.ordinal,
            if (current.isRadio && action == Recovery.RETRY) "RADIO_RECONNECT" else failure.reason
        )
        // Radio CDN hosts should not poison Yandex Music connectivity state.
        if (!current.isRadio && PlaybackQueue.isNetworkFailure(failure.reason) && failure.streamHost != null) {
            troubleCheckJob?.cancel()
            troubleCheckJob = scope.launch { reportTrouble(LinkReason.STREAM_FAILED, failure.streamHost) }
        }
        when (action) {
            Recovery.RESUME_FROM_COPY -> {
                retriedTrackId = null
                playCopy(current, crossfade = false, startPositionMs = failure.positionMs)
            }
            Recovery.CONTINUE_OFFLINE -> {
                // The link dropped mid-track: not a broken track, continue with what is on the device
                retriedTrackId = null
                // With the link "there" but the stream not coming, the device's music plays until a trial return
                // proves the streams again (not the queue's next online track, which would hang the same way)
                if (networkFailure && !isOffline()) {
                    val src = _currentSource.value
                    playOfflineMix(ReturnPoint(src, _currentPlaylist.value, current.idString, _waveSeed.value.takeIf { src == PlaylistSource.VIBE }))
                } else {
                    skipToNextOnDevice(current)
                }
            }
            Recovery.RETRY -> {
                if (current.isRadio) {
                    scheduleRadioReconnect(current)
                } else {
                    retriedTrackId = failure.trackId
                    Log.w(TAG, "Retrying ${failure.trackId} from ${failure.positionMs} ms after ${failure.reason}")
                    resolveAndPlay(current, crossfade = false, startPositionMs = failure.positionMs)
                }
            }
            Recovery.STOP -> stopAfterFailure(current, failure.positionMs)
            Recovery.SKIP -> {
                consecutiveFailedTracks++
                retriedTrackId = null
                showMessage(context.getString(R.string.player_cannot_play_song, current.title.orEmpty()))
                playNext(sendFeedback = false)
            }
        }
    }

    private fun needsRadioReconnect(sameItem: Boolean): Boolean {
        if (radioReconnectPending) return true
        return sameItem && playerRepository.activePlayerState.value.playbackState == Player.STATE_ENDED
    }

    private fun scheduleRadioReconnect(current: TrackDetailsDto) {
        val attempt = ++radioRetryCount
        val revision = startRequestId
        radioRetryJob = scope.launch {
            delay(1_500L * attempt)
            if (revision != startRequestId || _currentTrack.value?.idString != current.idString) return@launch
            radioRetryJob = null
            // Media3 can recover while the watchdog is waiting.
            if (playerRepository.soundingTrackId.value == current.idString && !playerRepository.isBuffering.value) return@launch
            if (isOffline()) {
                stopAfterFailure(current, 0L)
                return@launch
            }
            Log.w(TAG, "Reconnecting live radio ${current.idString} (attempt $attempt)")
            resolveAndPlay(current, crossfade = false, startPositionMs = 0L)
        }
    }

    private fun stopAfterFailure(current: TrackDetailsDto, positionMs: Long) {
        consecutiveFailedTracks = 0
        radioRetryCount = 0
        retriedTrackId = null
        _isStarting.value = false
        if (current.isRadio) playerPausedByController = true
        // Keep the live item in the session while waiting for the connection to return.
        waitingForConnection = isOffline()
        if (current.isRadio && waitingForConnection) playerRepository.stopForRadioPause() else playerRepository.stop()
        // Keep the track on screen so Play retries it
        restoredPositionMs.value = if (current.isRadio) 0L else positionMs
        showMessage(context.getString(if (current.isRadio) R.string.msg_station_unavailable else R.string.msg_playback_failed))
    }

    private fun shouldFallbackFromBrokenDownload(current: TrackDetailsDto, failure: PlaybackFailure): Boolean {
        if (current.isRadio || isOffline()) return false
        if (playingCopyId == failure.trackId || streamingTrackId == failure.trackId) return false
        return preloadManager.hasPlayableCopy(current.idString) && isLocalCopyFailure(failure.reason)
    }

    private fun reopenAfterRest(current: TrackDetailsDto, positionMs: Long) {
        val trackId = current.idString
        if (downloadsOnly || current.isLocal) {
            resolveAndPlay(current, crossfade = false, startPositionMs = positionMs)
            return
        }
        if (current.isRadio) {
            if (!isOffline()) resolveAndPlay(current, crossfade = false, startPositionMs = 0L)
            return
        }
        if (playingCopyId == trackId && reserve.has(trackId)) {
            playCopy(current, crossfade = false, startPositionMs = positionMs)
            return
        }
        if (preloadManager.hasPlayableCopy(trackId)) {
            resolveAndPlay(current, crossfade = false, startPositionMs = positionMs)
            return
        }
        if (isOffline()) {
            if (reserve.has(trackId)) {
                playCopy(current, crossfade = false, startPositionMs = positionMs)
            }
            return
        }
        if (RoadPlan.originFor(currentLink(), link.mayTryStream(), reserve.has(trackId)) == TrackOrigin.UNAVAILABLE) {
            return
        }
        preloadManager.evictUrl(trackId)
        resolveAndPlay(current, crossfade = false, startPositionMs = positionMs)
    }

    /**
     * A file of the user's music failed. Taken out with the drive, it is skipped at once; a file that is there
     * but does not play (a format the device does not know) is skipped too, and several in a row stop the music.
     */
    private fun onLocalFailure(current: TrackDetailsDto, failure: PlaybackFailure) {
        Log.w(TAG, "Local file ${failure.trackId} failed: ${failure.reason}")
        journal.record(PlaybackJournal.Kind.ERROR, current.title, failure.positionMs, ERROR_OF_A_FILE, failure.reason)
        retriedTrackId = null
        // Permission may be revoked after the initial check but before the player opens the URI.
        if (failure.reason.startsWith("ERROR_CODE_IO_") && current.localUri?.let(::needsMediaAccessCheck) == true) {
            val position = failure.positionMs.takeIf { it > 0 }
                ?: playerRepository.progress.value.takeIf { it > 0 && playerRepository.currentTrackId.value == failure.trackId }
                ?: restoredPositionMs.value
            stopForMissingMediaAccess(position)
            return
        }
        consecutiveFailedTracks++
        if (consecutiveFailedTracks >= PlaybackQueue.MAX_FAILED_TRACKS) {
            consecutiveFailedTracks = 0
            _isStarting.value = false
            playerRepository.stop()
            restoredPositionMs.value = failure.positionMs
            showMessage(context.getString(R.string.msg_local_unavailable))
            return
        }
        skipToNextLocal(current)
    }

    /** Snapshot of the active source and the contiguous ready queue. Never resolves a URL. */
    fun deliverySnapshot(): DeliverySnapshot {
        val track = _currentTrack.value
        val id = track?.idString
        val source = if (track != null && id == playerRepository.currentTrackId.value) {
            track.activeDeliverySource(playerRepository.getPlayer().currentMediaItem, reserve.tempDirPath())
        } else {
            DeliverySource.UNKNOWN
        }
        val detected = playerRepository.detectedAudioFormat.value?.takeIf { it.trackId == id }
        val format = when {
            source == DeliverySource.UNKNOWN -> null
            detected?.codec.equals("FLAC", ignoreCase = true) -> "FLAC · LOSSLESS"
            detected != null && detected.bitrateKbps > 0 ->
                context.getString(R.string.quality_stream, detected.codec.uppercase(), detected.bitrateKbps)
            source == DeliverySource.RADIO -> null
            else -> _streamQuality.value
        }
        val ready = if (track == null || track.isRadio || track.isSpoken) 0 else
            LookAhead.window(upcomingTracks().asSequence(), 4).takeWhile { next ->
                next.isLocal || preloadManager.hasPlayableCopy(next.idString) ||
                    (!downloadsOnly && isUsableReserveCopy(next.idString, reserve.qualityOf(next.idString)))
            }.size
        val measurement = delivery.measurement()
        return DeliverySnapshot(
            measurement.level, measurement.transport, measurement.speedKbps, soundMode.quality.value,
            format, source, ready, measurement.ageMs, measurement.warning
        )
    }

    /** What plays now and what the server offered, for the player's quality details. */
    data class QualityDetails(
        val playing: String?,
        val offered: String?,
        val hasPlus: Boolean? = null
    )

    fun qualityDetails(): QualityDetails? {
        val track = _currentTrack.value ?: return null
        val id = track.idString
        if (track.isRadio) return _streamQuality.value?.let { QualityDetails(it, offered = null) }
        if (track.isLocal) return QualityDetails(_streamQuality.value, offered = null)
        val hasPlus = authRepository.getActiveAccount()?.hasPlus
        return QualityDetails(
            _streamQuality.value,
            preloadManager.offeredOf(id),
            hasPlus
        )
    }

    private fun publishQuality(trackId: String) {
        _streamQuality.value = if (preloadManager.hasPlayableCopy(trackId)) {
            val q = downloadManager.downloadedQuality(trackId)
            if (q != null) {
                if (q.codec.startsWith("flac", ignoreCase = true)) "FLAC · ОФЛАЙН"
                else context.getString(R.string.quality_offline_known, q.codec.uppercase(), q.bitrateKbps)
            } else {
                context.getString(R.string.quality_offline)
            }
        } else {
            preloadManager.qualityOf(trackId)?.let {
                if (it.isLossless) "FLAC · LOSSLESS"
                else context.getString(R.string.quality_stream, it.codec.uppercase(), it.bitrateKbps)
            }
        }
    }

    private fun isOffline(): Boolean = !networkMonitor.isCurrentlyConnected() || link.state == LinkState.NONE

    private fun currentLink(): LinkState = if (isOffline()) LinkState.NONE else link.state

    private fun isOnDevice(track: TrackDetailsDto): Boolean =
        track.isLocal || preloadManager.hasPlayableCopy(track.idString) ||
            isUsableReserveCopy(track.idString, reserve.qualityOf(track.idString))

    /**
     * Rank copies together by recency, independent of how each copy reached the device.
     */
    private fun playOfflineMix(
        leaving: ReturnPoint,
        emptyMessage: Int = R.string.msg_offline_no_downloads,
        playingMessage: Int? = null,
        excludeTrackId: String? = null,
        fromSkip: Boolean = false
    ) {
        if (!fromSkip && ++offlineSkipDepth > MAX_OFFLINE_SKIP_DEPTH) {
            offlineSkipDepth = 0
            _isStarting.value = false
            waitingForConnection = true
            journal.expectPause(StopCause.OFFLINE)
            playerRepository.pause()
            showMessage(context.getString(emptyMessage))
            return
        }
        val source = returnPoint ?: leaving
        val filteredWave = source.source == PlaylistSource.VIBE &&
            (_waveTuning.value.favoriteArtistsOnly || _waveTuning.value.isChildMode)
        val confirmed = if (filteredWave) (source.queue + wave.tracks.value).mapTo(hashSetOf()) { it.idString } else emptySet()
        fun eligible(song: TrackDetailsDto): Boolean {
            if (song.isSpoken || song.idString == excludeTrackId || !canPlay(song)) return false
            if (filteredContent(song) || song.matchesAny(dislikedWaveIds)) return false
            if (!filteredWave) return true
            if (song.idString !in confirmed) return false
            if (_waveTuning.value.isChildMode && song.isExplicit) return false
            return !_waveTuning.value.favoriteArtistsOnly ||
                wave.artistOf(song.idString)?.let { it in likedArtists.likedIds.value } == true
        }
        val reserved = reserve.entries.value.values.map { it.track }.filter {
            eligible(it) && !preloadManager.hasPlayableCopy(it.idString) && isOnDevice(it)
        }
        val downloaded = (if (filteredWave) source.queue + wave.tracks.value else likedPool()).filter {
            eligible(it) && preloadManager.hasPlayableCopy(it.idString)
        }
        val history = waveHistoryStore.ageLookup(waveAccountKey)
        val mix = WaveSelection.offline(reserved, downloaded, _currentTrack.value) {
            recentPlayedTrackIds.ageTrack(it) ?: history(it)
        }.ifEmpty {
            if (filteredWave) emptyList() else localMusic.toDtos(localMusic.library.value.tracks)
                .filter { it.idString != _currentTrack.value?.idString && eligible(it) }.shuffled()
        }
        if (mix.isEmpty()) {
            offlineSkipDepth = 0
            _isStarting.value = false
            waitingForConnection = true
            journal.expectPause(StopCause.OFFLINE)
            playerRepository.pause()
            showMessage(context.getString(if (filteredWave && _waveTuning.value.favoriteArtistsOnly) R.string.wave_artists_unavailable else emptyMessage))
            return
        }
        playingMessage?.let { showMessage(context.getString(it)) }
        // Coming from a mix already, the place to go back to stays what it was
        val point = returnPoint ?: leaving
        playTrack(mix.first().idString, mix, PlaylistSource.LIBRARY, chosen = false, respectShufflePin = false)
        returnPoint = point
    }

    /**
     * The wave got nothing new to play (no connection, streams blocked, or the station gave only what was just
     * heard): it does not start over. What is on the device plays meanwhile, and the wave comes back once it has
     * unheard tracks; the journal says why.
     */
    private fun onWaveStuck() {
        _isStarting.value = false
        val why = when {
            activeBlockedStreamHost() != null -> WAVE_STUCK_BLOCKED
            isOffline() -> WAVE_STUCK_OFFLINE
            else -> WAVE_STUCK_NOTHING_NEW
        }
        journal.record(PlaybackJournal.Kind.WAVE_STUCK, detail = why)
        playOfflineMix(
            ReturnPoint(PlaylistSource.VIBE, emptyList(), null, _waveSeed.value),
            emptyMessage = R.string.msg_wave_stuck_nothing,
            playingMessage = R.string.msg_wave_stuck_saved
        )
    }

    /** The next track after [from] that is on the device, otherwise the mix of what is. */
    private fun skipToNextOnDevice(from: TrackDetailsDto) {
        if (from.isRadio) {
            offlineSkipDepth = 0
            playerRepository.stopForRadioPause()
            waitingForConnection = true
            showMessage(context.getString(R.string.msg_station_unavailable))
            return
        }
        if (++offlineSkipDepth > MAX_OFFLINE_SKIP_DEPTH) {
            offlineSkipDepth = 0
            _isStarting.value = false
            waitingForConnection = true
            journal.expectPause(StopCause.OFFLINE)
            playerRepository.pause()
            showMessage(context.getString(R.string.msg_offline_no_downloads))
            return
        }
        val queue = _currentPlaylist.value
        val start = activeIndex(queue, from.idString)
        val next = PlaybackQueue.nextMatching(queue, start) {
            it.idString != from.idString && !skippedOnTheWay(it) && isOnDevice(it)
        }
        if (next != null) {
            playTrack(queue[next].idString, queue, chosen = false, queueIndex = next)
        } else {
            val src = _currentSource.value
            playOfflineMix(ReturnPoint(src, queue, from.idString, _waveSeed.value.takeIf { src == PlaylistSource.VIBE }), excludeTrackId = from.idString, fromSkip = true)
        }
    }

    private fun prepareNextTrackInQueue() {
        val current = _currentTrack.value ?: return
        if (current.isRadio) return
        if (_repeatMode.value == RepeatMode.ONE) return
        val playlist = _currentPlaylist.value
        val currentIndex = activeIndex(playlist, current.idString)

        // Proactively refill the wave while 10 tracks are still ahead: the "next up" shelf never runs dry
        if (_currentSource.value == PlaylistSource.VIBE && playlist.size - currentIndex <= 10) {
            wave.fetchMore()
        }

        val nextTrack = when (val action = PlaybackQueue.nextActionForRepeat(playlist, currentIndex, _currentSource.value, _repeatMode.value, isAuto = true, ::skippedOnTheWay)) {
            is NextAction.PlayIndex -> playlist[action.index]
            else -> null
        }
        nextTrack?.let { prepareStandby(it) }
    }

    private var standbyJob: Job? = null

    private fun prepareStandby(track: TrackDetailsDto) {
        if (clearingReserve.value) return
        if (!canPlay(track)) return
        // The output got stuck in this run: nothing is readied beside the playing track any more
        if (earlyStandbyOff) return
        if (track.isRadio || track.isSpoken || _currentTrack.value?.isSpoken == true) return
        if (_repeatMode.value == RepeatMode.ONE || skippedOnTheWay(track)) return
        val currentId = _currentTrack.value?.idString
        standbyJob?.cancel()
        standbyJob = scope.launch {
            val nextId = track.idString
            val generation = reserve.generation
            val url = resolveStandbyUrl(track, nextId) ?: return@launch
            if (clearingReserve.value || generation != reserve.generation) return@launch
            if (_currentTrack.value?.idString != currentId || _repeatMode.value == RepeatMode.ONE || skippedOnTheWay(track)) return@launch
            standbyUsesReserve = !downloadsOnly && !track.isLocal && url.isNotEmpty()
            preparedId = nextId
            playerRepository.prepareNextTrack(nextId, url, track.title, track.artists.firstOrNull()?.name, coverUrlFor(track), track.albums.firstOrNull()?.title)
        }
    }

    private suspend fun resolveStandbyUrl(track: TrackDetailsDto, nextId: String): String? {
        if (track.isLocal) return track.localUri
        if (downloadsOnly) return downloadUri(nextId)
        if (preloadManager.hasPlayableCopy(nextId)) return ""
        val copy = reserve.qualityOf(nextId)
        if (!isUsableReserveCopy(nextId, copy)) return null
        val canUpgrade = copy != null && !copy.isLossless && !soundMode.compatible.value
        if (canUpgrade && soundMode.quality.value == SoundQuality.EXCELLENT && connectionIsSteady()) return null
        // Only a completed local file may warm the second decoder. The keeper owns network prefetch.
        return copyUriIo(nextId)
    }

    private fun connectionIsSteady(): Boolean = !isOffline() && !steadiness.uneven

    private suspend fun copyUriIo(trackId: String): String? = withContext(Dispatchers.IO) { copyUri(trackId) }

    /**
     * The wave page's "next up" shelf must never stay empty. Whenever it is short (first launch, a restored
     * paused wave with nothing after the current track, a failed request) more of the wave is fetched, again
     * after a growing pause if a request fails, and at once when the network comes back. Waits for the saved
     * session, so the first request does not race the restore.
     */
    private fun keepWaveShelfFilled() {
        scope.launch {
            sessionRestored.await()
            combine(
                _currentSource,
                _currentTrack,
                _currentPlaylist,
                wave.tracks,
                // Online and signed in: signed out there is nothing to fetch, and signing in checks again
                combine(networkMonitor.isConnectedFlow, authRepository.isAuthorized(), plusBlocked) { online, signedIn, noPlus ->
                    online && signedIn && !noPlus
                }
            ) { source, track, queue, wave, canFetch ->
                canFetch && source != PlaylistSource.DOWNLOADS && PlaybackQueue.waveShelfIsShort(
                    waveActive = source == PlaylistSource.VIBE && track != null,
                    currentId = track?.idString,
                    queue = if (source == PlaylistSource.VIBE) queue.map { it.idString } else emptyList(),
                    wave = wave.map { it.idString }
                )
            }.distinctUntilChanged().collectLatest { short ->
                if (!short) return@collectLatest
                var pause = WAVE_RETRY_START_MS
                // A successful request changes the lists, which re-checks the shelf from the top
                while (!wave.fetchMoreAwait()) {
                    delay(pause)
                    pause = (pause * 2).coerceAtMost(WAVE_RETRY_MAX_MS)
                }
            }
        }
    }

    private fun copyUri(trackId: String): String? = reserve.fileOf(trackId)?.toUri()?.toString()

    private fun recordTrackPlayed(track: TrackDetailsDto) {
        val trackId = track.idString
        val accountKey = waveAccountKey
        val snapshot = recentPlayedTrackIds.record(trackId, track.realId)
        val folder = activeUserFolder
        scope.launch {
            if (snapshot != null) cacheManager.saveRecentTrackIds(folder, snapshot)
            waveHistoryStore.record(
                accountKey = accountKey,
                id = trackId,
                realId = track.realId,
                artist = WaveQueue.primaryArtist(track)
            )
        }
    }

    /**
     * Tells the wave's station what happened to [track]: the first track of a start of the station also tells it the
     * station started. Each goes with the batch the track came in (unknown for a saved list: none).
     */
    private fun sendRotorFeedback(type: String, track: TrackDetailsDto, playedSeconds: Double? = null) {
        if (track.idString in manualWaveIds || wave.artistOf(track.idString) != null) return
        if (authRepository.getToken().isNullOrEmpty()) return
        val station = wave.station
        val batchId = wave.batchOf(track.idString)
        val sessionId = wave.sessionIdOf(track.idString)
        val accountKey = waveAccountKey
        val now = System.currentTimeMillis()
        if (type == RotorFeedback.TRACK_STARTED && wave.takeStart()) {
            rotorFeedback.trySend(RotorFeedback(station, RotorFeedback.RADIO_STARTED, now, batchId = batchId, sessionId = sessionId, accountKey = accountKey))
        }
        rotorFeedback.trySend(RotorFeedback(station, type, now, track.idString, track.albumId, batchId, playedSeconds, sessionId = sessionId, accountKey = accountKey))
    }

    private suspend fun deliverFeedback(item: RotorFeedback) {
        val currentAccount = waveAccountKey
        val pending = synchronized(failedFeedbackQueue) {
            if (failedFeedbackQueue.isEmpty()) emptyList()
            else failedFeedbackQueue.toList().also { failedFeedbackQueue.clear() }
        }
        for (old in pending) {
            if (old.accountKey.isNotEmpty() && old.accountKey != currentAccount) continue
            if (!sendSingleFeedback(old, currentAccount)) {
                enqueueFailedFeedback(old)
            }
        }
        if (item.accountKey.isNotEmpty() && item.accountKey != currentAccount) return
        if (!sendSingleFeedback(item, currentAccount)) {
            enqueueFailedFeedback(item)
        }
    }

    private suspend fun sendSingleFeedback(item: RotorFeedback, currentAccount: String): Boolean {
        if (item.accountKey.isNotEmpty() && item.accountKey != currentAccount) return true
        return try {
            val sid = item.sessionId
            if (!sid.isNullOrBlank()) {
                try {
                    api.sendRotorSessionFeedback(sid, item.toSessionRequest())
                } catch (e: HttpException) {
                    Log.w(TAG, "Session feedback HTTP ${e.code()}, retrying legacy station endpoint")
                    api.sendStationFeedback(item.station, item.body(), item.batchId)
                }
            } else {
                api.sendStationFeedback(item.station, item.body(), item.batchId)
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Log.w(TAG, "Rotor feedback ${item.type} deferred (IO)", e)
            false
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            Log.w(TAG, "Rotor feedback ${item.type} not sent", e)
            true
        }
    }

    private fun enqueueFailedFeedback(item: RotorFeedback) {
        synchronized(failedFeedbackQueue) {
            while (failedFeedbackQueue.size >= MAX_FAILED_FEEDBACK) failedFeedbackQueue.removeFirst()
            failedFeedbackQueue.addLast(item)
        }
    }

    private fun stepRadioStation(current: TrackDetailsDto, step: Int) {
        val stations = radioRepository.getBuiltinStations()
        RadioRules.step(stations, favouriteStations.value, current.idString.removePrefix("radio_"), step)?.let(::playRadioStation)
    }

    private fun stationFor(trackId: String): RadioStation? =
        radioRepository.getBuiltinStations().firstOrNull { "radio_${it.id}" == trackId }

    private fun radioTrackFor(station: RadioStation) = TrackDetailsDto(
        id = JsonPrimitive("radio_${station.id}"),
        title = station.name,
        artists = listOf(ArtistDto(id = JsonPrimitive("0"), name = listOfNotNull(context.getString(R.string.radio_live_frequency, station.frequency), station.format).joinToString(" • "))),
        coverUri = station.iconRes?.let { "android.resource://${BuildConfig.APPLICATION_ID}/$it" } ?: station.logoUrl.ifEmpty { null },
        durationMs = 0,
        isRadio = true,
        // The station's own loudness: normalized like a track (louder than the wave after it before)
        r128 = station.loudness?.let { R128Dto(integrated = it) }
    )

    private suspend fun persistSession() {
        val current = _currentTrack.value ?: return
        val queue = _currentPlaylist.value
        val index = activeIndex(queue, current.idString)
        stateStore.save(
            PlaybackSnapshot(
                userFolder = activeUserFolder,
                source = _currentSource.value.name,
                queue = if (index >= 0) queue else listOf(current),
                currentIndex = index.coerceAtLeast(0),
                currentTrackId = current.idString,
                // Keep the end visible until Play but persist the next resume position, even on a late save.
                positionMs = when {
                    restartOnPlay -> 0L
                    playerRepository.currentTrackId.value == current.idString -> playerRepository.progress.value
                    else -> restoredPositionMs.value
                },
                waveSeed = _waveSeed.value.takeIf { _currentSource.value == PlaylistSource.VIBE },
                manualWaveIds = manualWaveIds.toList(),
                waveTuning = _waveTuning.value.toStorageString(),
                waveArtistOwners = wave.artistSnapshot(),
                shuffled = _shuffled.value,
                repeatMode = _repeatMode.value.name,
                originalOrderIds = orderBeforeShuffle.takeIf { _shuffled.value }
            )
        )
    }

    private suspend fun loadUserState(userFolder: String, restoreSession: Boolean) {
        val account = authRepository.getActiveAccount()
        if (account != null && account.hasRealUid) {
            waveTuningStore.migrateIfNeeded(account.folderName, account.uid)
        }
        val accountKey = waveAccountKey
        waveHistoryStore.preload(accountKey)
        val localTuning = waveTuningStore.loadAsync(accountKey)
        if (activeUserFolder != userFolder) return
        if (localTuning != null) {
            _waveTuning.value = localTuning
        }
        val savedRecent = cacheManager.loadRecentTrackIds(userFolder)
        val cachedWave = cacheManager.loadWaveQueue(userFolder)
        val shelfArtists = if (localTuning?.favoriteArtistsOnly == true) {
            waveTuningStore.shelfArtists(accountKey)
        } else emptyMap()
        val snapshot = if (restoreSession) stateStore.load()?.takeIf { it.userFolder == userFolder } else null
        if (snapshot?.source == PlaylistSource.DOWNLOADS.name && !catalogueAvailable() && downloadsAvailable()) {
            downloadManager.awaitInitialScan()
            offlineCollections?.ensureLoaded()
            libraryRepository.loadCached()
        }
        if (localTuning?.favoriteArtistsOnly == true || !snapshot?.waveArtistOwners.isNullOrEmpty()) {
            likedArtists.loadCached()
        }
        if (activeUserFolder != userFolder) return // account switched while loading

        recentPlayedTrackIds.restore(savedRecent)
        // Without what was just heard, so the wave starts with something fresh
        wave.restoreOwners(snapshot?.waveArtistOwners.orEmpty())
        wave.restoreOwners(shelfArtists)
        wave.restore(cachedWave)

        if (!restoreSession || _currentTrack.value != null || playerRepository.currentTrackId.value != null) return
        if (snapshot == null || activeUserFolder != userFolder || _currentTrack.value != null) return

        val source = runCatching { PlaylistSource.valueOf(snapshot.source) }.getOrDefault(PlaylistSource.NONE)
        // isRadio is @Transient, so it is rebuilt from the id prefix.
        val index = snapshot.resolveIndex()
        val queue = if (snapshot.currentTrackId.startsWith("radio_")) {
            snapshot.queue.map { if (it.idString.startsWith("radio_")) it.copy(isRadio = true) else it }
        } else snapshot.queue
        val track = queue.getOrNull(index) ?: return
        // A wave by a track goes on from where it was, with its own upcoming tracks
        val seed = snapshot.waveSeed?.takeIf { source == PlaylistSource.VIBE }
        if (seed != null) {
            val station = WaveQueue.trackStation(seed.idString)
            val savedTrackTuning = waveTuningStore.loadAsync(tuningKey(accountKey, station))
            if (activeUserFolder != userFolder || _currentTrack.value != null) return
            wave.switchTo(station, queue.dropWhile { it.idString != track.idString }.drop(1))
            _waveSeed.value = seed
            _waveTuning.value = savedTrackTuning ?: WaveTuning()
            if (savedTrackTuning == null) loadWaveTuning()
        }
        if (source == PlaylistSource.VIBE) manualWaveIds.addAll(snapshot.manualWaveIds)
        // If a saved queue predates a tuning change, its automatic tail is no longer authoritative.
        val stale = snapshot.waveTuning != null && snapshot.waveTuning != _waveTuning.value.toStorageString()
        val restored = if (source == PlaylistSource.VIBE) {
            queue.take(index + 1) + queue.drop(index + 1).filter {
                it.idString in manualWaveIds || (!stale && (!_waveTuning.value.favoriteArtistsOnly ||
                    wave.artistOf(it.idString)?.let { owner -> owner in likedArtists.likedIds.value } == true))
            }
        } else queue
        // Shown paused, like Apple Music: Play continues from the saved position.
        setQueueSource(source)
        _currentPlaylist.value = if (source == PlaylistSource.VIBE && seed == null && wave.tracks.value.isNotEmpty()) {
            (restored + wave.tracks.value).distinctBy { it.idString }
        } else {
            restored
        }
        _currentIndex.value = index
        endPause = EndPause.NONE
        tracker.start(track)
        _currentTrack.value = track
        val supportsModes = PlaybackQueue.supportsRepeatAndShuffle(source, track.isRadio)
        val restoredShuffle = snapshot.shuffled && supportsModes
        _shuffled.value = restoredShuffle
        orderBeforeShuffle = snapshot.originalOrderIds?.takeIf { restoredShuffle && it.isNotEmpty() }
        _repeatMode.value = if (supportsModes) {
            RepeatMode.entries.firstOrNull { it.name == snapshot.repeatMode } ?: RepeatMode.OFF
        } else if (source == PlaylistSource.VIBE && !track.isRadio && snapshot.repeatMode == RepeatMode.ONE.name) {
            RepeatMode.ONE
        } else {
            RepeatMode.OFF
        }
        restoredPositionMs.value = if (track.isRadio) 0L else snapshot.positionMs
    }

    private fun coverUrlFor(track: TrackDetailsDto): String? = track.coverUri?.let { uri ->
        when {
            downloadsOnly || OfflineArtworkMode.localOnly -> uri.toOfflineCoverUri()
            uri.startsWith("android.resource") -> uri
            else -> uri.toCoverUrl(CoverSize.Medium)
        }
    }

    /** User-facing playback errors; the visible UI shows them as a Snackbar. */
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages

    private fun showMessage(text: String) {
        // No screen is collecting (app in background): fall back to a system toast
        if (_messages.subscriptionCount.value == 0) {
            Toast.makeText(context, text, Toast.LENGTH_LONG).show()
        } else {
            _messages.tryEmit(text)
        }
    }

    /** Comes over the network: not a station (live, no copy) and not the user's own file. */
    private val TrackDetailsDto.isStreamed: Boolean get() = !isRadio && !isLocal

    companion object {
        const val WAVE_RETRY_START_MS = 2_000L
        const val WAVE_RETRY_MAX_MS = 60_000L
        private const val TAG = "PlaybackController"
        /** About a day of listening: the wave does not bring these back. */
        private const val RECENT_LIMIT = 300
        private const val URL_RETRY_DELAY_MS = 700L
        private const val SNAPSHOT_INTERVAL_MS = 15_000L
        private const val SNAPSHOT_INTERVAL_SCREEN_OFF_MS = 90_000L
        private const val STALL_FLICKER_MS = 150L
        private const val PLUS_CLOCK_TICK_MS = 15 * 60_000L
        private const val KILL_NOTICE_DELAY_MS = 1_500L
        private const val RESUMPTION_START_TIMEOUT_MS = 4_000L
        private const val OFFLINE_INDEX_TIMEOUT_MS = 3_000L
        /** Longest a stream may keep buffering before we treat the stall as a failure and recover. */
        private const val BUFFERING_TIMEOUT_MS = 15_000L
        private const val RADIO_BUFFERING_TIMEOUT_MS = 30_000L
        private const val RADIO_STABLE_MS = 15_000L
        private const val RADIO_RECONNECT_PAUSE_MS = 8_000L
        private const val RADIO_PAUSE_STOP_MS = 6_000L
        private const val INITIAL_VIBE_WAIT_MS = 5_000L
        private const val BLOCKED_STREAM_TTL_MS = 180_000L
        private const val MAX_OFFLINE_SKIP_DEPTH = 8
        /** The player's buffer is empty and the music stands: the moment to look at the link. */
        private const val LINK_STALL_MS = 6_000L

        /** A start of a track this long is worth a line of the journal. */
        const val SLOW_START_MS = 2_000L

        /** [PlaybackJournal.Kind.ERROR] of a file of the device (no [Recovery]). */
        const val ERROR_OF_A_FILE = -1

        /** [PlaybackJournal.Kind.WAVE_STUCK]'s detail: why the wave got nothing new. */
        /** media3 found the player stuck: playing, and the output took no sound for 10 s. */
        const val STUCK_OUTPUT = "ERROR_CODE_TIMEOUT"
        /** Player resumed after deep sleep with zero volume; reopen cleanly without degrading or skipping. */
        const val STALE_AFTER_REST = "STALE_AFTER_REST"
        /** A track the service took out of its catalogue: skipped, the link is not to blame. */
        const val TRACK_UNAVAILABLE = "TRACK_UNAVAILABLE"
        const val WAVE_STUCK_OFFLINE = "offline"
        const val WAVE_STUCK_BLOCKED = "streams_blocked"
        const val WAVE_STUCK_NOTHING_NEW = "nothing_new"
        /** The cache fills only while the playing track has this much in hand. */
        const val RESERVE_HEADROOM_MS = 20_000L
        /** How many tracks ahead the AI marks are asked for. */
        private const val AI_LOOK_AHEAD = 5
        /** A mark that comes later than this into a track no longer takes it away: it has been heard. */
        private const val AI_LATE_LEAVE_MS = 20_000L
        private const val COPY_HANDOFF_WINDOW_MS = 8_000L
        private const val STEADY_CHECK_MS = 30_000L
        private const val LIGHT_URL_TTL_MS = 30 * 60_000L
        private const val SERVER_CHECK_INTERVAL_MS = 30_000L
        private const val SERVER_CHECK_FIRST_MS = 5_000L
        /** The first half-minute of a track: its own, not the cache's. */
        private const val TRACK_SETTLE_MS = 30_000L
        /** Long enough for a slow link to answer: a weak link must not read as no link. */
        private const val SERVER_CHECK_TIMEOUT_MS = 6_000
        private const val MAX_WAVE_PLAYLIST_SIZE = 200
        private const val WAVE_HISTORY_KEEP_BEHIND = 50
        private const val PRIME_WAVE_MIN_UNPLAYED = 5
        private const val MAX_FAILED_FEEDBACK = 20
    }
}
