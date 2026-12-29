package com.korenskoy.yandexmusic.presentation.main

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.presentation.hifi.GlassCircleButton
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.hifi.HiFiMotion
import com.korenskoy.yandexmusic.presentation.car.CarPlaylists
import com.korenskoy.yandexmusic.presentation.car.CarRadio
import com.korenskoy.yandexmusic.presentation.local.LocalMusicUi
import com.korenskoy.yandexmusic.presentation.voice.LocalAppVoice
import com.korenskoy.yandexmusic.presentation.voice.VoiceCarOverlayEffect
import com.korenskoy.yandexmusic.presentation.voice.VoiceDestination
import com.korenskoy.yandexmusic.presentation.voice.VoiceDestinationEffect
import androidx.compose.runtime.LaunchedEffect
import com.korenskoy.yandexmusic.presentation.main.components.SettingsSheet
import com.korenskoy.yandexmusic.presentation.main.components.SettingsUiState
import com.korenskoy.yandexmusic.presentation.main.components.WaveTuneSheet
import com.korenskoy.yandexmusic.data.download.OfflineState
import com.korenskoy.yandexmusic.data.download.OfflineCollection
import com.korenskoy.yandexmusic.presentation.car.CAR_QUEUE_LIMIT
import com.korenskoy.yandexmusic.data.player.PlaybackQueue
import com.korenskoy.yandexmusic.presentation.main.components.SettingsActions
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.domain.model.RadioCategory
import com.korenskoy.yandexmusic.presentation.account.AccountViewModel
import com.korenskoy.yandexmusic.presentation.car.CarScreen
import com.korenskoy.yandexmusic.presentation.catalog.CatalogViewModel
import com.korenskoy.yandexmusic.presentation.crash.CrashLogViewModel
import com.korenskoy.yandexmusic.presentation.radio.RadioScreen
import com.korenskoy.yandexmusic.presentation.radio.RadioViewModel
import com.korenskoy.yandexmusic.presentation.update.UpdateViewModel

/**
 * What every tab needs to know about playback. Each tab collects the rest of its state itself, so a
 * change on one tab (search results, a download's progress) recomposes only that tab, not the app.
 */
@Immutable
data class NowPlaying(
    val track: TrackDetailsDto?,
    val isPlaying: Boolean,
    val isBuffering: Boolean,
    val source: PlaylistSource,
    val likedTrackIds: Set<String>
) {
    val trackId: String? get() = track?.idString
    val hasTrack: Boolean get() = track != null
    /** The wave is what plays (or is paused) right now. */
    val waveActive: Boolean get() = source == PlaylistSource.VIBE && track != null
}

/** The tracks after the current one (at most [limit]), without those [passOver] rejects. Pure; unit-tested. */
fun upcomingOf(queue: List<TrackDetailsDto>, currentId: String?, limit: Int = 10, passOver: (TrackDetailsDto) -> Boolean = { false }): List<TrackDetailsDto> {
    val index = queue.indexOfFirst { it.idString == currentId }
    return if (index < 0) emptyList() else queue.subList(index + 1, queue.size).asSequence().filterNot(passOver).take(limit).toList()
}

/**
 * The room the wave page leaves at the bottom. Standing, the playing wave without the mini-player needs only the
 * tab bar's; with the mini-player (the setting) it needs the room every page leaves for both. Pure; unit-tested.
 */
fun waveContentBottom(waveActive: Boolean, isLandscape: Boolean, miniShown: Boolean, contentBottom: Dp): Dp =
    if (waveActive && !isLandscape && !miniShown) WAVE_ALONE_BOTTOM else contentBottom

private val WAVE_ALONE_BOTTOM = 100.dp

@Composable
internal fun HomeTab(
    viewModel: MainViewModel,
    now: NowPlaying,
    progress: () -> Long,
    isLandscape: Boolean,
    contentBottom: Dp,
    onOpenPlayer: (() -> Unit)?,
    /** The mini-player shows over this page (the "Мини-плеер на «Моей волне»" setting). */
    miniShown: Boolean = false,
    onRadio: () -> Unit = {},
    onLibrary: (String) -> Unit = {}
) {
    val blocked by viewModel.plusBlocked.collectAsStateWithLifecycle()
    if (blocked) {
        LimitedAccess(viewModel, contentBottom, onRadio, onLibrary)
        return
    }
    val queue by viewModel.currentPlaylist.collectAsStateWithLifecycle()
    val wavePreview by viewModel.wavePreview.collectAsStateWithLifecycle()
    val isFetchingWave by viewModel.isFetchingMoreQueue.collectAsStateWithLifecycle()
    val skipAi by viewModel.skipAi.collectAsStateWithLifecycle()
    val skipExplicit by viewModel.skipExplicit.collectAsStateWithLifecycle()
    val aiMarks by viewModel.aiMarks.collectAsStateWithLifecycle()
    val shouldSkip = { item: com.korenskoy.yandexmusic.data.dto.TrackDetailsDto -> (skipExplicit && item.isExplicit) || (skipAi && item.idString in aiMarks) }
    val upcoming = remember(queue, now.waveActive, now.trackId, skipAi, skipExplicit, aiMarks) {
        if (now.waveActive) upcomingOf(queue, now.trackId, passOver = shouldSkip) else emptyList()
    }
    val preview = remember(wavePreview, skipAi, skipExplicit, aiMarks) { wavePreview.filterNot(shouldSkip) }
    val shelf = remember(now.waveActive, upcoming, preview) { waveShelfOf(now.waveActive, upcoming, preview) }
    val waveActive = now.waveActive
    val tuning by viewModel.waveTuning.collectAsStateWithLifecycle()
    val seed by viewModel.waveSeed.collectAsStateWithLifecycle()
    var tuneOpen by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    VoiceDestinationEffect(VoiceDestination.TUNE) { tuneOpen = true }
    if (tuneOpen) {
        WaveTuneSheet(
            tuning, onChange = viewModel::setWaveTuning, onDismiss = { tuneOpen = false },
            onShake = viewModel::shakeWave,
            refreshing = viewModel.waveRefreshing.collectAsStateWithLifecycle().value,
            preview = viewModel.wavePreview.collectAsStateWithLifecycle().value,
            waveActive = waveActive
        )
    }
    HomeScreen(
        waveTrack = if (waveActive) now.track else null,
        isPlaying = now.isPlaying,
        isLoading = now.isBuffering && now.source == PlaylistSource.VIBE,
        isLiked = now.track?.let { it.likeKey in now.likedTrackIds } == true,
        progress = progress,
        shelf = shelf,
        shimmer = isFetchingWave || now.isBuffering,
        // Like Yandex Music: the knob controls the wave; from any other context it starts the wave
        onPlayPause = { viewModel.waveKnob(waveActive) },
        onLike = { now.track?.let { viewModel.toggleLike(it) } },
        onDislike = { now.track?.let { viewModel.dislikeTrack(it) } },
        onOpenPlayer = onOpenPlayer,
        onShelfClick = {
            if (waveActive) viewModel.playTrack(it.idString, queue, PlaylistSource.VIBE)
            else viewModel.playWaveFrom(it.idString)
        },
        contentBottom = waveContentBottom(waveActive, isLandscape, miniShown, contentBottom),
        tuning = tuning,
        trackWaveSeed = seed?.takeIf { waveActive },
        onTune = { tuneOpen = true },
        onBackToMyWave = viewModel::returnToMyWave,
        onResetTuning = { viewModel.setWaveTuning(com.korenskoy.yandexmusic.domain.model.WaveTuning()) }
    )
}

@Composable
internal fun SearchTab(
    viewModel: MainViewModel,
    searchVm: SearchViewModel,
    catalogVm: CatalogViewModel,
    now: NowPlaying,
    contentBottom: Dp? = null
) {
    val query by searchVm.query.collectAsStateWithLifecycle()
    val results by searchVm.results.collectAsStateWithLifecycle()
    val isSearching by searchVm.isSearching.collectAsStateWithLifecycle()
    val searchError by searchVm.searchError.collectAsStateWithLifecycle()
    val found by searchVm.found.collectAsStateWithLifecycle()
    val suggestions by searchVm.suggestions.collectAsStateWithLifecycle()
    val correctedQuery by searchVm.correctedQuery.collectAsStateWithLifecycle()
    val history by searchVm.history.collectAsStateWithLifecycle()
    val weeklyHits by searchVm.weeklyHits.collectAsStateWithLifecycle()
    val topChart by searchVm.topChart.collectAsStateWithLifecycle()
    val trendTracks by searchVm.trendTracks.collectAsStateWithLifecycle()
    val voice = LocalAppVoice.current?.search
    SearchScreen(
        query = query,
        onQueryChange = { searchVm.onQueryChange(it) },
        results = results,
        weeklyHits = weeklyHits,
        topChart = topChart,
        trendTracks = trendTracks,
        isSearching = isSearching,
        currentTrackId = now.trackId,
        isPlaying = now.isPlaying,
        likedTrackIds = now.likedTrackIds,
        onTrackClick = { id, playlist ->
            searchVm.rememberQuery()
            viewModel.playTrack(id, playlist, PlaylistSource.SEARCH)
        },
        onToggleLike = { track -> viewModel.toggleLike(track) },
        onLoadMoreHits = { searchVm.loadMoreHits() },
        onLoadMoreTrends = { searchVm.loadMoreTrends() },
        hasActiveTrack = now.hasTrack,
        artists = found.artists,
        albums = found.albums,
        onToggleAlbumLike = catalogVm::toggleAlbumLike,
        history = history,
        onArtistClick = { artist ->
            val id = artist.idString ?: return@SearchScreen
            searchVm.rememberQuery()
            catalogVm.openArtist(id, artist.name.orEmpty())
        },
        onAlbumClick = { album ->
            val id = album.idString ?: return@SearchScreen
            searchVm.rememberQuery()
            catalogVm.openAlbum(id, album.title.orEmpty())
        },
        onRemoveFromHistory = { searchVm.removeFromHistory(it) },
        onClearHistory = { searchVm.clearHistory() },
        onSubmit = { searchVm.rememberQuery() },
        onVoice = voice,
        best = found.best,
        suggestions = suggestions,
        correctedQuery = correctedQuery,
        onSuggestionClick = { suggestion ->
            searchVm.searchImmediate(suggestion)
            searchVm.rememberQuery()
        },
        bottomPaddingOverride = contentBottom,
        searchError = searchError,
        onRetry = searchVm::retry
    )
}

@Composable
internal fun LibraryTab(
    viewModel: MainViewModel,
    accountVm: AccountViewModel,
    playlistsVm: PlaylistsViewModel,
    updateVm: UpdateViewModel,
    crashVm: CrashLogViewModel,
    now: NowPlaying,
    onOpenAccounts: () -> Unit,
    onOpenCrashLog: () -> Unit,
    onAddAccount: () -> Unit,
    onOpenAlbum: (id: String, title: String) -> Unit = { _, _ -> },
    contentBottom: Dp? = null,
    settingsVm: SettingsViewModel = hiltViewModel(),
    initialSection: String? = null,
    consumeSection: () -> Unit = {}
) {
    LaunchedEffect(initialSection) { if (initialSection != null) consumeSection() }
    val tracks by viewModel.tracks.collectAsStateWithLifecycle()
    val downloadedTracks by viewModel.downloadedTracks.collectAsStateWithLifecycle()
    val offlineCollections by viewModel.offlineCollections.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val loadFailed by viewModel.libraryLoadFailed.collectAsStateWithLifecycle()
    val downloadState by viewModel.downloadAllState.collectAsStateWithLifecycle()
    val downloadedTrackIds by viewModel.downloadedTrackIds.collectAsStateWithLifecycle()
    val downloadProgress by viewModel.downloadProgress.collectAsStateWithLifecycle()
    val userPlaylists by playlistsVm.playlists.collectAsStateWithLifecycle()
    val savedPlaylists by playlistsVm.saved.collectAsStateWithLifecycle()
    val likedAlbums by viewModel.likedAlbums.collectAsStateWithLifecycle()
    val likedParts by viewModel.likedParts.collectAsStateWithLifecycle()
    val localLibrary by viewModel.localLibrary.collectAsStateWithLifecycle()
    val localSeen by viewModel.localSeen.collectAsStateWithLifecycle()
    val localMusic = remember(localLibrary, localSeen) {
        LocalMusicUi(
            library = localLibrary,
            seen = localSeen,
            toTrack = viewModel::localTrack,
            onPlay = viewModel::playLocal,
            onPlayAll = viewModel::playLocalAll,
            onAccessChanged = viewModel::onLocalAccessChanged,
            onAddFolder = viewModel::addLocalFolder,
            onRemoveFolder = viewModel::removeLocalFolder,
            pickerStart = viewModel::localPickerStart,
            onOpened = viewModel::markLocalSeen
        )
    }
    val openedPlaylist by playlistsVm.opened.collectAsStateWithLifecycle()
    val openedKey = openedPlaylist?.playlist?.let(OfflineCollection::keyOf)
    val openedOffline by remember(openedKey) {
        openedPlaylist?.playlist?.let(playlistsVm::offlineState) ?: kotlinx.coroutines.flow.flowOf(OfflineState.None)
    }.collectAsStateWithLifecycle(OfflineState.None)

    // Changes made in the official app show up when the library opens
    LaunchedEffect(Unit) {
        viewModel.onLibraryShown()
    }

    val (settings, settingsActions) = settingsHost(viewModel, accountVm, updateVm, crashVm, onOpenAccounts, onOpenCrashLog, onAddAccount, settingsVm)

    LibraryScreen(
        initialSection = initialSection,
        tracks = tracks,
        isLoading = isLoading,
        loadFailed = loadFailed,
        downloadState = downloadState,
        currentTrackId = now.trackId,
        isPlaying = now.isPlaying,
        likedTrackIds = now.likedTrackIds,
        downloadedTrackIds = downloadedTrackIds,
        downloadProgress = downloadProgress,
        onTrackClick = { id -> viewModel.playTrack(id, tracks, PlaylistSource.LIBRARY) },
        onPlayAllClick = { viewModel.playAllLikedTracks() },
        onShuffleClick = { viewModel.shuffleLikedTracks() },
        onDownloadAllClick = { viewModel.downloadAllLikedTracks() },
        onCancelDownload = { viewModel.cancelDownloadAll() },
        settings = settings,
        settingsActions = settingsActions,
        onToggleLike = { track -> viewModel.toggleLike(track) },
        onRefresh = { viewModel.loadLikedTracks() },
        hasActiveTrack = now.hasTrack,
        playlists = userPlaylists,
        openedPlaylist = openedPlaylist,
        onOpenPlaylist = { playlistsVm.open(it) },
        onClosePlaylist = { playlistsVm.close() },
        onPlayPlaylist = { playlistsVm.play(it) },
        onPlaylistTrackClick = { playlistsVm.playTrack(it) },
        onCreatePlaylist = { playlistsVm.create(it) },
        onRenamePlaylist = { playlist, title -> playlistsVm.rename(playlist, title) },
        onDeletePlaylist = { playlistsVm.delete(it) },
        onReorderPlaylist = { playlist, shown, new -> playlistsVm.reorder(playlist, shown, new) },
        onSetPlaylistPublic = { playlist, public -> playlistsVm.setPublic(playlist, public) },
        openedOffline = openedOffline,
        onDownloadPlaylist = { playlistsVm.downloadOpened() },
        onRemovePlaylistDownload = { playlistsVm.removeOpenedFromDevice() },
        downloadedTracks = downloadedTracks,
        offlineCollections = offlineCollections,
        onDownloadedTrackClick = { id -> viewModel.playTrack(id, downloadedTracks, PlaylistSource.DOWNLOADS) },
        onPlayDownloadedGroup = { id, parts -> viewModel.playTrack(id, parts, PlaylistSource.DOWNLOADS) },
        onOpenCollection = { kept ->
            if (kept.isAlbum) onOpenAlbum(kept.itemId, kept.title)
            else (userPlaylists + savedPlaylists).firstOrNull { OfflineCollection.keyOf(it) == kept.key }?.let { playlistsVm.open(it) }
        },
        savedPlaylists = savedPlaylists,
        albums = likedAlbums,
        likedParts = likedParts,
        onOpenAlbum = { album -> album.idString?.let { onOpenAlbum(it, album.title.orEmpty()) } },
        onSectionShown = { viewModel.onLibraryShown() },
        localMusic = localMusic,
        bottomPaddingOverride = contentBottom
    )
}

@Composable
internal fun RadioTab(viewModel: MainViewModel, radioVm: RadioViewModel, now: NowPlaying) {
    val stations by radioVm.stations.collectAsStateWithLifecycle()
    val favoriteStationIds by radioVm.favoriteStationIds.collectAsStateWithLifecycle()
    var selectedCategory by rememberSaveable { mutableStateOf(RadioCategory.ALL) }
    val filtered = remember(stations, favoriteStationIds, selectedCategory) {
        stations.filter {
            selectedCategory == RadioCategory.ALL ||
                (selectedCategory == RadioCategory.FAVORITES && it.id in favoriteStationIds) ||
                it.category == selectedCategory
        }
    }
    RadioScreen(
        stations = filtered,
        allStations = stations,
        selectedCategory = selectedCategory,
        onCategorySelect = { selectedCategory = it },
        currentStationId = now.track?.takeIf { it.isRadio }?.idString?.removePrefix("radio_"),
        isPlaying = now.isPlaying,
        favoriteStationIds = favoriteStationIds,
        onStationClick = { radioVm.play(it) },
        onToggleFavorite = { radioVm.toggleFavorite(it) },
        onPlayPause = { viewModel.radioKnob() },
        hasActiveTrack = now.hasTrack
    )
}

@Composable
internal fun CarTab(
    viewModel: MainViewModel,
    radioVm: RadioViewModel,
    searchVm: SearchViewModel,
    catalogVm: CatalogViewModel,
    now: NowPlaying,
    progress: () -> Long,
    isLandscape: Boolean,
    onExit: () -> Unit,
    accountVm: AccountViewModel,
    updateVm: UpdateViewModel,
    crashVm: CrashLogViewModel,
    onOpenAccounts: () -> Unit,
    onOpenCrashLog: () -> Unit,
    onAddAccount: () -> Unit,
    playlistsVm: PlaylistsViewModel,
    onShare: ((TrackDetailsDto) -> Unit)? = null,
    onQualityClick: (() -> Unit)? = null,
    settingsVm: SettingsViewModel = hiltViewModel()
) {
    // The same settings as on "Моя музыка"; closing them returns here, the music goes on
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var showSearch by rememberSaveable { mutableStateOf(false) }
    var showLibrary by rememberSaveable { mutableStateOf(false) }
    VoiceCarOverlayEffect { search, library ->
        showSearch = search
        showLibrary = library
        showSettings = false
    }
    BackHandler(enabled = showSearch) { showSearch = false }
    BackHandler(enabled = showLibrary) { showLibrary = false }
    val (settings, settingsActions) = settingsHost(viewModel, accountVm, updateVm, crashVm, onOpenAccounts, onOpenCrashLog, onAddAccount, settingsVm)
    if (showSettings) {
        SettingsSheet(
            state = settings,
            actions = settingsActions,
            onDismiss = { showSettings = false }
        )
    }
    val queue by viewModel.currentPlaylist.collectAsStateWithLifecycle()
    val steeringWheelOnLeft by viewModel.steeringWheelOnLeft.collectAsStateWithLifecycle()
    val showClock by viewModel.carClock.collectAsStateWithLifecycle()
    val underCover by viewModel.carUnderCover.collectAsStateWithLifecycle()
    val carLayout by viewModel.carLayout.collectAsStateWithLifecycle()
    val waveTuning by viewModel.waveTuning.collectAsStateWithLifecycle()
    val waveSeed by viewModel.waveSeed.collectAsStateWithLifecycle()
    val skipExplicit by viewModel.skipExplicit.collectAsStateWithLifecycle()
    val skipAi by viewModel.skipAi.collectAsStateWithLifecycle()
    val aiMarks by viewModel.aiMarks.collectAsStateWithLifecycle()
    val deviceMusic by viewModel.carDeviceMusic.collectAsStateWithLifecycle()
    val shuffled by viewModel.shuffled.collectAsStateWithLifecycle()
    val repeatMode by viewModel.repeatMode.collectAsStateWithLifecycle()
    val stations by radioVm.stations.collectAsStateWithLifecycle()
    val favouriteStations by radioVm.favoriteStationIds.collectAsStateWithLifecycle()
    val onAir = now.track?.takeIf { it.isRadio }?.idString?.removePrefix("radio_")
    val radio = remember(stations, favouriteStations, onAir) {
        CarRadio(stations, favouriteStations, onAir, onPlay = radioVm::play, onToggleFavourite = radioVm::toggleFavorite)
    }
    // «В плейлист»: the user's own playlists, a tap adds the track on screen
    val ownPlaylists by playlistsVm.playlists.collectAsStateWithLifecycle()
    val quickAdd by playlistsVm.quickAdd.collectAsStateWithLifecycle()
    val carPlaylists = remember(ownPlaylists, quickAdd) {
        CarPlaylists(ownPlaylists, quickAdd, onOpen = playlistsVm::quickAddOpened, onAdd = playlistsVm::quickAdd, onCreate = playlistsVm::quickCreate)
    }
    val voice = LocalAppVoice.current?.play
    val sessionRestored by viewModel.isSessionRestored.collectAsStateWithLifecycle()
    val track = now.track
    // What will really play next, by the player's own rule (explicit passed over, RepeatMode.OFF stops at end)
    val currentIndex by viewModel.currentTrackIndex.collectAsStateWithLifecycle()
    val upcoming = remember(queue, currentIndex, now.trackId, now.source, repeatMode, skipExplicit, skipAi, aiMarks, track?.isRadio) {
        val index = currentIndex.takeIf { queue.getOrNull(it)?.idString == now.trackId }
            ?: queue.indexOfFirst { it.idString == now.trackId }
        if (track == null || track.isRadio) emptyList()
        else PlaybackQueue.upcoming(queue, index, now.source, CAR_QUEUE_LIMIT, repeatMode) {
            (skipExplicit && it.isExplicit) || (skipAi && it.idString in aiMarks)
        }
    }
    Box(Modifier.fillMaxSize()) {
        CarScreen(
            currentTrack = track,
            isPlaying = now.isPlaying,
            likedTrackIds = now.likedTrackIds,
            onPlayPauseClick = { viewModel.togglePlayPause() },
            onNextClick = { viewModel.playNext() },
            onPrevClick = { viewModel.playPrev() },
            onToggleLike = { viewModel.toggleLike(it) },
            onDislikeClick = { viewModel.dislikeTrack(it) },
            onPlayMyVibe = { viewModel.playMyVibe() },
            onPlayFavorites = { viewModel.playAllLikedTracks() },
            onPlayHits = { viewModel.playHits(shuffle = true) },
            onPlayDownloaded = { viewModel.playDownloaded() },
            onPlayRadio = { radioVm.playFirst() },
            onExit = onExit,
            carOnlyMode = settings.carOnlyMode,
            carSourceBar = settings.carSourceBar,
            onExitPermanent = {
                settingsActions.onCarOnlyModeChange(false)
                onExit()
            },
            onShake = viewModel::shakeWave,
            refreshing = viewModel.waveRefreshing.collectAsStateWithLifecycle().value,
            preview = viewModel.wavePreview.collectAsStateWithLifecycle().value,
            inOfflineMix = viewModel.inOfflineMix.collectAsStateWithLifecycle().value,
            isLandscape = isLandscape,
            steeringWheelOnLeft = steeringWheelOnLeft,
            progress = progress,
            durationMs = track?.durationMs ?: 0L,
            onSeek = { viewModel.seekTo(it) },
            upcoming = upcoming,
            // The wave with nothing fetched yet ahead: placeholders keep the row's place
            upcomingLoading = now.source == PlaylistSource.VIBE && track != null && !track.isRadio && upcoming.isEmpty(),
            onUpcomingClick = { viewModel.playTrack(it.idString, queue, source = null, byUser = false) },
            source = now.source,
            isBuffering = now.isBuffering,
            showClock = showClock,
            underCover = underCover,
            layout = carLayout,
            playlists = carPlaylists,
            waveTuning = waveTuning,
            trackWaveSeed = waveSeed,
            onWaveTuningChange = viewModel::setWaveTuning,
            onTrackWave = viewModel::startTrackWave,
            onBackToMyWave = viewModel::returnToMyWave,
            shuffled = shuffled,
            onToggleShuffle = viewModel::toggleShuffle,
            repeatMode = repeatMode,
            onCycleRepeat = viewModel::cycleRepeatMode,
            radio = radio,
            // A station's heart is its place among the favourites, not a like
            isLiked = if (onAir != null) onAir in favouriteStations else now.track?.let { it.likeKey in now.likedTrackIds } == true,
            onOpenSettings = { showSettings = true },
            deviceMusic = deviceMusic,
            onPlayDevice = { key -> viewModel.playDevice(key) },
            onVoiceSearch = voice,
            onOpenSearch = {
                showLibrary = false
                showSearch = true
            },
            onOpenLibrary = {
                showSearch = false
                showLibrary = true
            },
            onQualityClick = onQualityClick,
            readDelivery = viewModel::deliverySnapshot,
            onShareClick = onShare,
            sessionRestored = sessionRestored
        )
        if (showSearch) {
            CarSearchOverlay(
                viewModel = viewModel,
                searchVm = searchVm,
                catalogVm = catalogVm,
                now = now,
                onClose = { showSearch = false }
            )
        }
        if (showLibrary) {
            val history = LocalOpenHistory.current
            androidx.compose.runtime.CompositionLocalProvider(LocalOpenHistory provides {
                playlistsVm.close()
                showLibrary = false
                history()
            }) {
                CarLibraryOverlay(
                    viewModel = viewModel,
                    playlistsVm = playlistsVm,
                    catalogVm = catalogVm,
                    now = now,
                    settings = settings,
                    settingsActions = settingsActions,
                    onClose = {
                        playlistsVm.close()
                        showLibrary = false
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CarModalOverlay(
    onClose: () -> Unit,
    content: @Composable () -> Unit
) {
    val palette = HiFi.palette
    val isLandscape = com.korenskoy.yandexmusic.utils.isLandscapeWindow()
    val visible = remember { MutableTransitionState(false).apply { targetState = true } }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.62f))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClose)
            .safeDrawingPadding(),
        contentAlignment = Alignment.Center
    ) {
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val modalWidth = if (isLandscape) minOf(maxWidth * 0.90f, 900.dp) else maxWidth * 0.94f
            val modalHeight = if (isLandscape) minOf(maxHeight * 0.88f, 640.dp) else maxHeight * 0.86f
            val shape = RoundedCornerShape(28.dp)
            AnimatedVisibility(
                visibleState = visible,
                enter = HiFiMotion.windowEnter()
            ) {
                Column(
                    Modifier
                        .width(modalWidth)
                        .height(modalHeight)
                        .clip(shape)
                        .background(palette.ground)
                        .border(1.dp, palette.glassBorder, shape)
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Spacer(Modifier.weight(1f))
                        GlassCircleButton(onClick = onClose, contentDescription = stringResource(R.string.cd_zakryt), size = 38.dp) {
                            Icon(Icons.Rounded.Close, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(18.dp))
                        }
                    }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .consumeWindowInsets(WindowInsets.safeDrawing)
                    ) {
                        content()
                    }
                }
            }
        }
    }
}

@Composable
private fun CarSearchOverlay(
    viewModel: MainViewModel,
    searchVm: SearchViewModel,
    catalogVm: CatalogViewModel,
    now: NowPlaying,
    onClose: () -> Unit
) {
    val query by searchVm.query.collectAsStateWithLifecycle()
    val results by searchVm.results.collectAsStateWithLifecycle()
    val isSearching by searchVm.isSearching.collectAsStateWithLifecycle()
    val searchError by searchVm.searchError.collectAsStateWithLifecycle()
    val found by searchVm.found.collectAsStateWithLifecycle()
    val suggestions by searchVm.suggestions.collectAsStateWithLifecycle()
    val correctedQuery by searchVm.correctedQuery.collectAsStateWithLifecycle()
    val history by searchVm.history.collectAsStateWithLifecycle()
    val weeklyHits by searchVm.weeklyHits.collectAsStateWithLifecycle()
    val topChart by searchVm.topChart.collectAsStateWithLifecycle()
    val trendTracks by searchVm.trendTracks.collectAsStateWithLifecycle()
    val searchVoice = LocalAppVoice.current?.search
    CarModalOverlay(onClose = onClose) {
        SearchScreen(
            query = query,
            onQueryChange = { searchVm.onQueryChange(it) },
            results = results,
            weeklyHits = weeklyHits,
            topChart = topChart,
            trendTracks = trendTracks,
            isSearching = isSearching,
            currentTrackId = now.trackId,
            isPlaying = now.isPlaying,
            likedTrackIds = now.likedTrackIds,
            onTrackClick = { id, playlist ->
                searchVm.rememberQuery()
                viewModel.playTrack(id, playlist, PlaylistSource.SEARCH, byUser = false)
                onClose()
            },
            onToggleLike = { track -> viewModel.toggleLike(track) },
            onLoadMoreHits = { searchVm.loadMoreHits() },
            onLoadMoreTrends = { searchVm.loadMoreTrends() },
            hasActiveTrack = now.hasTrack,
            artists = found.artists,
            albums = found.albums,
            onToggleAlbumLike = catalogVm::toggleAlbumLike,
            history = history,
            onArtistClick = { artist ->
                val id = artist.idString ?: return@SearchScreen
                searchVm.rememberQuery()
                catalogVm.openArtist(id, artist.name.orEmpty())
                onClose()
            },
            onAlbumClick = { album ->
                val id = album.idString ?: return@SearchScreen
                searchVm.rememberQuery()
                catalogVm.openAlbum(id, album.title.orEmpty())
                onClose()
            },
            onRemoveFromHistory = { searchVm.removeFromHistory(it) },
            onClearHistory = { searchVm.clearHistory() },
            onSubmit = { searchVm.rememberQuery() },
            onVoice = searchVoice,
            onBack = null,
            bottomPaddingOverride = 24.dp,
            showTitle = false,
            best = found.best,
            suggestions = suggestions,
            correctedQuery = correctedQuery,
            onSuggestionClick = { suggestion ->
                searchVm.searchImmediate(suggestion)
                searchVm.rememberQuery()
            },
            searchError = searchError,
            onRetry = searchVm::retry
        )
    }
}

@Composable
private fun CarLibraryOverlay(
    viewModel: MainViewModel,
    playlistsVm: PlaylistsViewModel,
    catalogVm: CatalogViewModel,
    now: NowPlaying,
    settings: SettingsUiState,
    settingsActions: SettingsActions,
    onClose: () -> Unit
) {
    val tracks by viewModel.tracks.collectAsStateWithLifecycle()
    val downloadedTracks by viewModel.downloadedTracks.collectAsStateWithLifecycle()
    val offlineCollections by viewModel.offlineCollections.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val loadFailed by viewModel.libraryLoadFailed.collectAsStateWithLifecycle()
    val downloadState by viewModel.downloadAllState.collectAsStateWithLifecycle()
    val downloadedTrackIds by viewModel.downloadedTrackIds.collectAsStateWithLifecycle()
    val downloadProgress by viewModel.downloadProgress.collectAsStateWithLifecycle()
    val userPlaylists by playlistsVm.playlists.collectAsStateWithLifecycle()
    val savedPlaylists by playlistsVm.saved.collectAsStateWithLifecycle()
    val likedAlbums by viewModel.likedAlbums.collectAsStateWithLifecycle()
    val likedParts by viewModel.likedParts.collectAsStateWithLifecycle()
    val localLibrary by viewModel.localLibrary.collectAsStateWithLifecycle()
    val localSeen by viewModel.localSeen.collectAsStateWithLifecycle()
    val localMusic = remember(localLibrary, localSeen) {
        LocalMusicUi(
            library = localLibrary,
            seen = localSeen,
            toTrack = viewModel::localTrack,
            onPlay = { key, index ->
                viewModel.playLocal(key, index)
                onClose()
            },
            onPlayAll = { tracks, shuffle ->
                viewModel.playLocalAll(tracks, shuffle)
                onClose()
            },
            onAccessChanged = viewModel::onLocalAccessChanged,
            onAddFolder = viewModel::addLocalFolder,
            onRemoveFolder = viewModel::removeLocalFolder,
            pickerStart = viewModel::localPickerStart,
            onOpened = viewModel::markLocalSeen
        )
    }
    val openedPlaylist by playlistsVm.opened.collectAsStateWithLifecycle()
    val openedKey = openedPlaylist?.playlist?.let(OfflineCollection::keyOf)
    val openedOffline by remember(openedKey) {
        openedPlaylist?.playlist?.let(playlistsVm::offlineState) ?: kotlinx.coroutines.flow.flowOf(OfflineState.None)
    }.collectAsStateWithLifecycle(OfflineState.None)

    LaunchedEffect(Unit) {
        viewModel.onLibraryShown()
    }

    CarModalOverlay(onClose = onClose) {
        LibraryScreen(
            tracks = tracks,
            isLoading = isLoading,
            loadFailed = loadFailed,
            downloadState = downloadState,
            currentTrackId = now.trackId,
            isPlaying = now.isPlaying,
            likedTrackIds = now.likedTrackIds,
            downloadedTrackIds = downloadedTrackIds,
            downloadProgress = downloadProgress,
            onTrackClick = { id ->
                viewModel.playTrack(id, tracks, PlaylistSource.LIBRARY, byUser = false)
                onClose()
            },
            onPlayAllClick = {
                viewModel.playAllLikedTracks()
                onClose()
            },
            onShuffleClick = {
                viewModel.shuffleLikedTracks()
                onClose()
            },
            onDownloadAllClick = { viewModel.downloadAllLikedTracks() },
            onCancelDownload = { viewModel.cancelDownloadAll() },
            settings = settings,
            settingsActions = settingsActions,
            onToggleLike = { track -> viewModel.toggleLike(track) },
            onRefresh = { viewModel.loadLikedTracks() },
            hasActiveTrack = now.hasTrack,
            playlists = userPlaylists,
            openedPlaylist = openedPlaylist,
            onOpenPlaylist = { playlistsVm.open(it) },
            onClosePlaylist = { playlistsVm.close() },
            onPlayPlaylist = {
                playlistsVm.play(it)
                onClose()
            },
            onPlaylistTrackClick = {
                playlistsVm.playTrack(it)
                onClose()
            },
            onCreatePlaylist = { playlistsVm.create(it) },
            onRenamePlaylist = { playlist, title -> playlistsVm.rename(playlist, title) },
            onDeletePlaylist = { playlistsVm.delete(it) },
            onReorderPlaylist = { playlist, shown, new -> playlistsVm.reorder(playlist, shown, new) },
            onSetPlaylistPublic = { playlist, public -> playlistsVm.setPublic(playlist, public) },
            openedOffline = openedOffline,
            onDownloadPlaylist = { playlistsVm.downloadOpened() },
            onRemovePlaylistDownload = { playlistsVm.removeOpenedFromDevice() },
            downloadedTracks = downloadedTracks,
            offlineCollections = offlineCollections,
            onDownloadedTrackClick = { id ->
                viewModel.playTrack(id, downloadedTracks, PlaylistSource.DOWNLOADS, byUser = false)
                onClose()
            },
            onPlayDownloadedGroup = { id, parts ->
                viewModel.playTrack(id, parts, PlaylistSource.DOWNLOADS, byUser = false)
                onClose()
            },
            onOpenCollection = { kept ->
                if (kept.isAlbum) {
                    catalogVm.openAlbum(kept.itemId, kept.title)
                    onClose()
                } else {
                    (userPlaylists + savedPlaylists).firstOrNull { OfflineCollection.keyOf(it) == kept.key }?.let { playlistsVm.open(it) }
                }
            },
            savedPlaylists = savedPlaylists,
            albums = likedAlbums,
            likedParts = likedParts,
            onOpenAlbum = { album ->
                album.idString?.let {
                    catalogVm.openAlbum(it, album.title.orEmpty())
                    onClose()
                }
            },
            onSectionShown = { viewModel.onLibraryShown() },
            localMusic = localMusic,
            carModalMode = true,
            bottomPaddingOverride = 24.dp
        )
    }
}

/**
 * What the settings show and do, the same wherever they open: on "Моя музыка" behind the gear in the header,
 * and in the car behind the gear next to "back".
 */
@Composable
internal fun settingsHost(
    viewModel: MainViewModel,
    accountVm: AccountViewModel,
    updateVm: UpdateViewModel,
    crashVm: CrashLogViewModel,
    onOpenAccounts: () -> Unit,
    onOpenCrashLog: () -> Unit,
    onAddAccount: () -> Unit,
    settingsVm: SettingsViewModel
): Pair<SettingsUiState, SettingsActions> {
    val settingsState by settingsVm.state.collectAsStateWithLifecycle()
    val activeAccount by accountVm.activeAccount.collectAsStateWithLifecycle()
    val accountName by accountVm.accountName.collectAsStateWithLifecycle()
    val accountAvatarUrl by accountVm.accountAvatarUrl.collectAsStateWithLifecycle()
    val defaultAccountName by accountVm.defaultAccountName.collectAsStateWithLifecycle()
    val updateStatusMessage by updateVm.statusMessage.collectAsStateWithLifecycle()
    val crashReports by crashVm.reports.collectAsStateWithLifecycle()
    val navigation by viewModel.navigation.collectAsStateWithLifecycle()
    val nav = navigation?.takeIf { it.uid == activeAccount?.uid }
    val settings = settingsState.copy(
        profileKey = activeAccount?.uid.orEmpty(),
        carOnlyMode = nav?.carOnly ?: settingsState.carOnlyMode,
        carSourceBar = nav?.sourceBar ?: settingsState.carSourceBar,
        hideCarTab = nav?.hiddenCarTab ?: settingsState.hideCarTab,
        accountName = accountName,
        avatarUrl = accountAvatarUrl,
        hasPlus = activeAccount?.hasPlus == true,
        defaultAccountName = defaultAccountName,
        updateStatus = updateStatusMessage,
        crashReports = crashReports.size
    )
    val activity = LocalActivity.current
    val settingsActions = remember(settingsVm, accountVm, updateVm, viewModel, activity) {
        SettingsActions(
            onAccountManagement = onOpenAccounts,
            onAddAccount = onAddAccount,
            onLogout = { accountVm.logoutCurrentAccount() },
            onCheckForUpdates = { updateVm.checkForUpdates(silent = false) },
            onOpenCrashLog = onOpenCrashLog,
            onSoundQualityChange = settingsVm::setSoundQuality,
            onHideCarTabChange = settingsVm::setHideCarTab,
            onCarOnlyModeChange = settingsVm::setCarOnlyMode,
            onCarSourceBarChange = settingsVm::setCarSourceBar,
            onCompatibleSoundChange = settingsVm::setCompatibleSound,
            onExcludeAacChange = settingsVm::setExcludeAac,
            onCrossfadeChange = settingsVm::setCrossfade,
            onNormalizeVolumeChange = settingsVm::setNormalizeVolume,
            onOpenEqualizer = { settingsVm.openEqualizer(activity) },
            equalizer = settingsVm.equalizerActions.copy(onOpenSystem = { settingsVm.openEqualizer(activity) }),
            onRefreshEqualizer = settingsVm::refreshEqualizer,
            onSmoothPlaybackChange = settingsVm::setSmoothPlayback,
            onShareJournal = settingsVm::shareJournal,
            onClearJournal = settingsVm::clearJournal,
            onStartMusicChange = settingsVm::setStartMusic,
            onBluetoothAutoplayChange = settingsVm::setBluetoothAutoplay,
            onAutoStartChange = settingsVm::setAutoStart,
            onAutoStartModeChange = settingsVm::setAutoStartMode,
            onSkipExplicitChange = settingsVm::setSkipExplicit,
            onSkipAiChange = settingsVm::setSkipAi,
            onReserveChange = settingsVm::setReserveMb,
            onClearReserve = settingsVm::clearReserve,
            onReservePlaceChange = settingsVm::setReserveOnDrive,
            onAutoDownloadChange = settingsVm::setAutoDownload,
            onDownloadAll = { viewModel.downloadAllLikedTracks() },
            onUpgradeDownloads = settingsVm::upgradeDownloads,
            onDownloadsOnCardChange = settingsVm::setDownloadsOnCard,
            onClearDownloads = { viewModel.clearMusicCache() },
            onStartPageChange = settingsVm::setStartPage,
            onExpandPlayerChange = settingsVm::setExpandPlayer,
            onSwipeToCloseChange = settingsVm::setSwipeToClose,
            onSteeringWheelChange = settingsVm::setSteeringWheelOnLeft,
            onCarClockChange = settingsVm::setCarClock,
            onCarUnderCoverChange = settingsVm::setCarUnderCover,
            onMiniOnWaveChange = settingsVm::setMiniOnWave,
            onCarLayoutChange = settingsVm::setCarLayout,
            onStoragePlaceChange = settingsVm::setStoragePlace,
            onUsbFolderChosen = settingsVm::useUsbFolder,
            onDriveChosen = settingsVm::useDrive,
            onCheckPath = settingsVm::checkStoragePath,
            onUiScaleAutoChange = settingsVm::setUiScaleAuto,
            onUiScaleManualChange = settingsVm::setUiScaleManual,
            onAnimationModeChange = settingsVm::setAnimationMode,
            onAutoCheckUpdatesChange = settingsVm::setAutoCheckUpdates,
            onThemeModeChange = settingsVm::setThemeMode,
            onThemeScheduleTypeChange = settingsVm::setThemeScheduleType,
            onThemeLightMinutesChange = settingsVm::setThemeLightMinutes,
            onThemeDarkMinutesChange = settingsVm::setThemeDarkMinutes,
            onFullscreenModeChange = settingsVm::setFullscreenMode,
            onPauseOnHeadUnitSleepChange = settingsVm::setPauseOnHeadUnitSleep,
            onCensorBypassChange = settingsVm::setCensorBypassEnabled,
            onRefreshCensorBypass = settingsVm::refreshCensorBypass,
            onSafeInsetsChange = settingsVm::setSafeInsets,
            onClearStorageError = settingsVm::clearStorageError,
            onOpenTastes = settingsVm::openTastes,
            onToggleTasteGenre = settingsVm::toggleTasteGenre,
            onToggleTasteArtist = settingsVm::toggleTasteArtist,
            onTasteArtistQueryChange = settingsVm::onTasteArtistQueryChange,
            onSaveTastes = settingsVm::saveTastes
        )
    }
    return settings to settingsActions
}
