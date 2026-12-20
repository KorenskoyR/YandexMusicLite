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
import com.korenskoy.yandexmusic.presentation.local.LocalMusicUi
import com.korenskoy.yandexmusic.data.player.VoicePhrase
import com.korenskoy.yandexmusic.presentation.voice.rememberVoiceInput
import androidx.compose.runtime.LaunchedEffect
import com.korenskoy.yandexmusic.presentation.main.components.SettingsSheet
import com.korenskoy.yandexmusic.presentation.main.components.SettingsUiState
import com.korenskoy.yandexmusic.presentation.main.components.WaveTuneSheet
import com.korenskoy.yandexmusic.data.download.OfflineState
import com.korenskoy.yandexmusic.data.download.OfflineCollection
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
    val likedTrackIds: Set<String>,
    val hasMiniPlayer: Boolean = track != null
) {
    val trackId: String? get() = track?.idString
    val hasTrack: Boolean get() = track != null
    /** The wave is what plays (or is paused) right now. */
    val waveActive: Boolean get() = source == PlaylistSource.VIBE && track != null
}

/** The tracks after the current one (at most [limit]), without those [passOver] rejects. Pure; unit-tested. */
fun upcomingOf(queue: List<TrackDetailsDto>, currentId: String?, limit: Int = 10, passOver: (TrackDetailsDto) -> Boolean = { false }): List<TrackDetailsDto> {
    val index = queue.indexOfFirst { it.idString == currentId }
    return if (index < 0) emptyList() else queue.drop(index + 1).filterNot(passOver).take(limit)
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
    miniShown: Boolean = false
) {
    val queue by viewModel.currentPlaylist.collectAsStateWithLifecycle()
    val wavePreview by viewModel.wavePreview.collectAsStateWithLifecycle()
    val isFetchingWave by viewModel.isFetchingMoreQueue.collectAsStateWithLifecycle()
    val skipAi by viewModel.skipAi.collectAsStateWithLifecycle()
    val aiMarks by viewModel.aiMarks.collectAsStateWithLifecycle()
    val upcoming = remember(queue, now.trackId, skipAi, aiMarks) { upcomingOf(queue, now.trackId, passOver = { skipAi && it.idString in aiMarks }) }
    val preview = remember(wavePreview, skipAi, aiMarks) { if (skipAi) wavePreview.filterNot { it.idString in aiMarks } else wavePreview }
    val shelf = remember(now.waveActive, upcoming, preview) { waveShelfOf(now.waveActive, upcoming, preview) }
    val waveActive = now.waveActive
    val tuning by viewModel.waveTuning.collectAsStateWithLifecycle()
    val seed by viewModel.waveSeed.collectAsStateWithLifecycle()
    var tuneOpen by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    if (tuneOpen) {
        WaveTuneSheet(tuning, onChange = viewModel::setWaveTuning, onDismiss = { tuneOpen = false })
    }
    HomeScreen(
        waveTrack = if (waveActive) now.track else null,
        isPlaying = now.isPlaying,
        isLoading = now.isBuffering && now.source == PlaylistSource.VIBE,
        isLiked = now.trackId?.let { it in now.likedTrackIds } == true,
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
    now: NowPlaying
) {
    val query by searchVm.query.collectAsStateWithLifecycle()
    val results by searchVm.results.collectAsStateWithLifecycle()
    val isSearching by searchVm.isSearching.collectAsStateWithLifecycle()
    val found by searchVm.found.collectAsStateWithLifecycle()
    val suggestions by searchVm.suggestions.collectAsStateWithLifecycle()
    val correctedQuery by searchVm.correctedQuery.collectAsStateWithLifecycle()
    val history by searchVm.history.collectAsStateWithLifecycle()
    val weeklyHits by searchVm.weeklyHits.collectAsStateWithLifecycle()
    val topChart by searchVm.topChart.collectAsStateWithLifecycle()
    val trendTracks by searchVm.trendTracks.collectAsStateWithLifecycle()
    // What was said goes into the field without "включи" and the like, and the search runs at once
    val voice = rememberVoiceInput { phrase ->
        searchVm.onQueryChange(VoicePhrase.query(phrase))
        searchVm.rememberQuery()
    }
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
        hasActiveTrack = now.hasMiniPlayer,
        artists = found.artists,
        albums = found.albums,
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
            searchVm.onQueryChange(suggestion)
            searchVm.rememberQuery()
        }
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
    settingsVm: SettingsViewModel = hiltViewModel()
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
        if (viewModel.tracks.value.isEmpty()) viewModel.loadLikedTracks() else viewModel.onLibraryShown()
    }

    val (settings, settingsActions) = settingsHost(viewModel, accountVm, updateVm, crashVm, onOpenAccounts, onOpenCrashLog, onAddAccount, settingsVm)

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
        onTrackClick = { id -> viewModel.playTrack(id, tracks, PlaylistSource.LIBRARY) },
        onPlayAllClick = { viewModel.playAllLikedTracks() },
        onShuffleClick = { viewModel.shuffleLikedTracks() },
        onDownloadAllClick = { viewModel.downloadAllLikedTracks() },
        onCancelDownload = { viewModel.cancelDownloadAll() },
        settings = settings,
        settingsActions = settingsActions,
        onToggleLike = { track -> viewModel.toggleLike(track) },
        onRefresh = { viewModel.loadLikedTracks() },
        hasActiveTrack = now.hasMiniPlayer,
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
        onDownloadedTrackClick = { id -> viewModel.playTrack(id, downloadedTracks, PlaylistSource.LIBRARY) },
        onOpenCollection = { kept ->
            if (kept.isAlbum) onOpenAlbum(kept.itemId, kept.title)
            else (userPlaylists + savedPlaylists).firstOrNull { OfflineCollection.keyOf(it) == kept.key }?.let { playlistsVm.open(it) }
        },
        savedPlaylists = savedPlaylists,
        albums = likedAlbums,
        onOpenAlbum = { album -> album.idString?.let { onOpenAlbum(it, album.title.orEmpty()) } },
        onSectionShown = { viewModel.onLibraryShown() },
        localMusic = localMusic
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
        hasActiveTrack = now.hasMiniPlayer
    )
}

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
    val settings = settingsState.copy(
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
            onCompatibleSoundChange = settingsVm::setCompatibleSound,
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
            onMiniOnWaveChange = settingsVm::setMiniOnWave,
            onStoragePlaceChange = settingsVm::setStoragePlace,
            onUsbFolderChosen = settingsVm::useUsbFolder,
            onDriveChosen = settingsVm::useDrive,
            onUiScaleAutoChange = settingsVm::setUiScaleAuto,
            onUiScaleManualChange = settingsVm::setUiScaleManual,
            onAnimationModeChange = settingsVm::setAnimationMode,
            onAutoCheckUpdatesChange = settingsVm::setAutoCheckUpdates,
            onThemeModeChange = settingsVm::setThemeMode,
            onThemeScheduleTypeChange = settingsVm::setThemeScheduleType,
            onThemeLightMinutesChange = settingsVm::setThemeLightMinutes,
            onThemeDarkMinutesChange = settingsVm::setThemeDarkMinutes,
            onFullscreenModeChange = settingsVm::setFullscreenMode,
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
