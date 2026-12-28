package com.korenskoy.yandexmusic.presentation.main

import kotlinx.coroutines.flow.first
import androidx.compose.foundation.layout.safeDrawing
import com.korenskoy.yandexmusic.presentation.hifi.LocalLyrics
import kotlinx.coroutines.flow.map
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.compose.animation.ContentTransform
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import com.korenskoy.yandexmusic.data.download.OfflineState
import com.korenskoy.yandexmusic.presentation.catalog.CatalogPage
import com.korenskoy.yandexmusic.presentation.hifi.HiFiSnackbar
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.systemBars
import kotlinx.coroutines.launch
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarDuration
import com.korenskoy.yandexmusic.domain.model.AnimationMode
import com.korenskoy.yandexmusic.presentation.main.components.DockScrim
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.WindowInsets
import com.korenskoy.yandexmusic.presentation.hifi.LocalLinkState
import com.korenskoy.yandexmusic.utils.CoverSize
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import com.korenskoy.yandexmusic.presentation.hifi.LocalAiMarks
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.korenskoy.yandexmusic.presentation.hifi.behindPlayer
import com.korenskoy.yandexmusic.presentation.hifi.remoteFocus
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.presentation.account.AccountViewModel
import com.korenskoy.yandexmusic.presentation.catalog.CatalogActions
import com.korenskoy.yandexmusic.presentation.catalog.CatalogPageScreen
import com.korenskoy.yandexmusic.presentation.catalog.CatalogViewModel
import com.korenskoy.yandexmusic.presentation.crash.CrashLogViewModel
import com.korenskoy.yandexmusic.presentation.hifi.ArtworkTint
import com.korenskoy.yandexmusic.presentation.hifi.HiFiBackdrop
import com.korenskoy.yandexmusic.presentation.hifi.HiFiMotion
import com.korenskoy.yandexmusic.presentation.hifi.LocalArtworkTint
import com.korenskoy.yandexmusic.presentation.hifi.LocalHiFiLite
import com.korenskoy.yandexmusic.presentation.hifi.TintMath
import com.korenskoy.yandexmusic.presentation.hifi.rememberArtworkTint
import com.korenskoy.yandexmusic.presentation.hifi.rememberHiFiLite
import com.korenskoy.yandexmusic.presentation.main.components.FloatingGlassBottomBar
import com.korenskoy.yandexmusic.presentation.main.components.DockBottomGap
import com.korenskoy.yandexmusic.presentation.main.components.DockClearance
import com.korenskoy.yandexmusic.presentation.main.components.FloatingGlassDock
import com.korenskoy.yandexmusic.presentation.main.components.LocalTrackMenu
import com.korenskoy.yandexmusic.presentation.main.components.MainTab
import com.korenskoy.yandexmusic.presentation.main.components.MiniPlayer
import com.korenskoy.yandexmusic.presentation.main.components.TrackMenuLauncher
import com.korenskoy.yandexmusic.presentation.player.FullScreenPlayer
import com.korenskoy.yandexmusic.presentation.player.QualityDetailsDialog
import com.korenskoy.yandexmusic.presentation.player.DeliveryDetailsDialog
import com.korenskoy.yandexmusic.presentation.player.playerSourceLabelRes
import com.korenskoy.yandexmusic.presentation.radio.RadioViewModel
import com.korenskoy.yandexmusic.presentation.update.UpdateViewModel
import com.korenskoy.yandexmusic.data.player.PlaybackController
import com.korenskoy.yandexmusic.utils.LocalStreamQuality
import com.korenskoy.yandexmusic.utils.toCoverUrl
import kotlinx.coroutines.flow.merge

private const val PLAYER_COVER_KEY = "player_cover"

/**
 * The app's frame: the tab content, the floating mini-player and tab bar, the full-screen player and
 * the dialogs. Only what all of them share is collected here (the playing track, play state, likes);
 * every tab collects its own state, so a change on one tab does not recompose the others.
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun MainScreen(
    viewModel: MainViewModel,
    onNavigateToAuth: () -> Unit = {},
    openPlayerSignal: Int = 0,
    /** This opening of the app (MainActivity): the music on launch is started once for it. */
    launch: Long = 0L,
    /** A widget asked for «Моя волна»: each new value starts it once. */
    waveSignal: Int = 0,
    /** A widget asked for a page (route, with a count). */
    tabSignal: Pair<Int, String>? = null,
    /** The steering wheel's voice button: each new value listens once, whatever tab is open. */
    voiceSignal: Int = 0,
    /** An update notification tap: each new value opens or checks updates bypassing the 6h schedule. */
    openUpdateSignal: Int = 0,
    /** Opens the account switcher/management dialog hosted above the Plus gate when provided. */
    onOpenAccounts: (() -> Unit)? = null,
    accountVm: AccountViewModel = hiltViewModel(),
    searchVm: SearchViewModel = hiltViewModel(),
    playlistsVm: PlaylistsViewModel = hiltViewModel(),
    radioVm: RadioViewModel = hiltViewModel(),
    updateVm: UpdateViewModel = hiltViewModel(),
    catalogVm: CatalogViewModel = hiltViewModel(),
    crashVm: CrashLogViewModel = hiltViewModel()
) {
    val currentTrack by viewModel.currentTrack.collectAsStateWithLifecycle()
    val isPlaying by viewModel.isPlaying.collectAsStateWithLifecycle()
    val isBuffering by viewModel.isBuffering.collectAsStateWithLifecycle()
    val currentSource by viewModel.currentSource.collectAsStateWithLifecycle()
    val likedTrackIds by viewModel.likedTrackIds.collectAsStateWithLifecycle()
    val favoriteStationIds by radioVm.favoriteStationIds.collectAsStateWithLifecycle()
    val streamQuality by viewModel.streamQuality.collectAsStateWithLifecycle()
    val linkState by viewModel.deliveryLevel.collectAsStateWithLifecycle()
    val catalogStack by catalogVm.stack.collectAsStateWithLifecycle()
    val likedAlbumIds by catalogVm.likedAlbumIds.collectAsStateWithLifecycle()
    val likedArtistIds by catalogVm.likedArtistIds.collectAsStateWithLifecycle()
    val radioStations by radioVm.stations.collectAsStateWithLifecycle()
    // Progress ticks 10× a second: the State is handed out as `{ progressState.value }` and read only where
    // it is drawn, so nothing here recomposes on a tick
    val progressState = viewModel.progress.collectAsStateWithLifecycle()
    val progress = remember(progressState) { { progressState.value } }

    // The library keeps up with the official app while the app is on the screen
    LifecycleStartEffect(viewModel) {
        viewModel.onAppShown()
        onStopOrDispose { viewModel.onAppHidden() }
    }

    val now = NowPlaying(currentTrack, isPlaying, isBuffering, currentSource, likedTrackIds)

    // The tab chosen in this session; before any choice, the one the settings open on
    val profile by viewModel.activeAccount.collectAsStateWithLifecycle()
    val navigation by viewModel.navigation.collectAsStateWithLifecycle()
    val profileId = profile?.uid
    val nav = navigation?.takeIf { it.uid == profileId }
    var libraryStart by rememberSaveable(profileId) { mutableStateOf<String?>(null) }
    var chosenTab by rememberSaveable(profileId) { mutableStateOf<MainTab?>(null) }
    var previousTab by rememberSaveable(profileId) { mutableStateOf(MainTab.HOME) }
    val hideCarTab = nav?.hiddenCarTab == true
    val permanentCar = nav?.carOnly == true
    val initialTab = remember(profileId, nav != null) {
        when (nav?.start) {
            com.korenskoy.yandexmusic.domain.model.StartPage.CAR -> MainTab.CAR
            com.korenskoy.yandexmusic.domain.model.StartPage.LAST -> MainTab.entries.firstOrNull { it.route == nav.last } ?: MainTab.HOME
            else -> MainTab.HOME
        }
    }
    val currentTab = if (permanentCar) MainTab.CAR else chosenTab ?: initialTab
    val tabKnown = nav != null
    val currentTabState = androidx.compose.runtime.rememberUpdatedState(currentTab)
    LaunchedEffect(currentTab) { if (currentTab != MainTab.CAR) previousTab = currentTab }
    LaunchedEffect(currentTab, tabKnown, permanentCar, profileId) {
        if (tabKnown && !permanentCar) viewModel.rememberTab(currentTab)
    }
    LaunchedEffect(launch) { viewModel.applyStartMusic(launch) }
    // From a widget: the wave starts (as its knob does: the player may open), a page opens
    var lastHandledWave by rememberSaveable { androidx.compose.runtime.mutableIntStateOf(0) }
    var lastHandledTab by rememberSaveable { androidx.compose.runtime.mutableIntStateOf(0) }
    var lastHandledUpdate by rememberSaveable { androidx.compose.runtime.mutableIntStateOf(0) }
    var lastHandledOpenPlayer by rememberSaveable { androidx.compose.runtime.mutableIntStateOf(0) }
    var lastHandledVoice by rememberSaveable { androidx.compose.runtime.mutableIntStateOf(0) }
    LaunchedEffect(waveSignal) {
        if (waveSignal < lastHandledWave) lastHandledWave = waveSignal
        if (waveSignal > lastHandledWave) {
            lastHandledWave = waveSignal
            if (!viewModel.isSessionRestored.value) {
                kotlinx.coroutines.withTimeoutOrNull(OPEN_PLAYER_WAIT_MS) { viewModel.isSessionRestored.first { it } }
            }
            val keepTrackWave = viewModel.waveSeed.value != null &&
                viewModel.currentSource.value == com.korenskoy.yandexmusic.data.player.PlaylistSource.VIBE &&
                viewModel.currentTrack.value != null
            if (!(keepTrackWave && viewModel.isPlaying.value)) {
                viewModel.waveKnob(waveActive = keepTrackWave)
            }
        }
    }
    LaunchedEffect(tabSignal) {
        val seq = tabSignal?.first ?: 0
        if (seq < lastHandledTab) lastHandledTab = seq
        val sig = tabSignal ?: return@LaunchedEffect
        if (sig.first > lastHandledTab) {
            lastHandledTab = sig.first
            if (!permanentCar) MainTab.entries.firstOrNull { it.route == sig.second }?.let { chosenTab = it }
        }
    }
    val swipeToClose by viewModel.swipeToCloseMiniPlayer.collectAsStateWithLifecycle()
    val animationMode by viewModel.animationMode.collectAsStateWithLifecycle()
    var isPlayerExpanded by rememberSaveable(profileId) { mutableStateOf(false) }
    LaunchedEffect(permanentCar) { if (permanentCar) isPlayerExpanded = false }
    LaunchedEffect(openUpdateSignal) {
        if (openUpdateSignal < lastHandledUpdate) lastHandledUpdate = openUpdateSignal
        if (openUpdateSignal > lastHandledUpdate) {
            lastHandledUpdate = openUpdateSignal
            updateVm.openFromNotification()
        }
    }
    LaunchedEffect(openPlayerSignal) {
        if (openPlayerSignal < lastHandledOpenPlayer) lastHandledOpenPlayer = openPlayerSignal
        if (openPlayerSignal <= lastHandledOpenPlayer) return@LaunchedEffect
        lastHandledOpenPlayer = openPlayerSignal
        // Opened from the notification, the widget or the assistant before the session is back (the app was closed):
        // the player opens as soon as there is a track, instead of the request being dropped
        val track = kotlinx.coroutines.withTimeoutOrNull(OPEN_PLAYER_WAIT_MS) { viewModel.currentTrack.first { it != null } }
        if (track != null && !permanentCar) isPlayerExpanded = true
    }
    val context = LocalContext.current
    val voice = com.korenskoy.yandexmusic.presentation.voice.rememberAppVoice(profileId)
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val currentVoice = androidx.compose.runtime.rememberUpdatedState(voice)
    LaunchedEffect(voiceSignal, profileId, tabKnown) {
        if (voiceSignal < lastHandledVoice) lastHandledVoice = voiceSignal
        if (voiceSignal <= lastHandledVoice || !tabKnown || profileId == null) return@LaunchedEffect
        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
        lastHandledVoice = voiceSignal
        val start = currentVoice.value.play
        if (start != null) start() else android.widget.Toast.makeText(
            context, com.korenskoy.yandexmusic.R.string.settings_voice_none, android.widget.Toast.LENGTH_SHORT
        ).show()
    }
    // "Open the player when the music starts": track processNonce across process death so id reset to 1 never drops taps (#4)
    var handledStart by rememberSaveable { androidx.compose.runtime.mutableLongStateOf(0L) }
    var handledProcessNonce by rememberSaveable { androidx.compose.runtime.mutableLongStateOf(0L) }
    val tabKnownState = androidx.compose.runtime.rememberUpdatedState(tabKnown)
    LaunchedEffect(Unit) {
        viewModel.musicStarts.collect { start ->
            if (start == null) return@collect
            if (start.processNonce != handledProcessNonce) {
                handledProcessNonce = start.processNonce
                handledStart = 0L
            }
            if (start.id <= handledStart) return@collect
            handledStart = start.id
            val fresh = com.korenskoy.yandexmusic.data.player.PlayRequests.isFresh(start, android.os.SystemClock.elapsedRealtime())
            if (!fresh) return@collect
            if (!tabKnownState.value) {
                kotlinx.coroutines.withTimeoutOrNull(500L) {
                    androidx.compose.runtime.snapshotFlow { tabKnownState.value }.first { it }
                }
            }
            if (currentTabState.value == MainTab.CAR || !viewModel.expandsOnPlay()) return@collect
            if (viewModel.currentTrack.value == null) {
                kotlinx.coroutines.withTimeoutOrNull(OPEN_PLAYER_WAIT_MS) { viewModel.currentTrack.first { it != null } }
            }
            if (viewModel.currentTrack.value != null && currentTabState.value != MainTab.CAR && viewModel.expandsOnPlay()) {
                isPlayerExpanded = true
            }
        }
    }
    // Nothing to show: a stale "expanded" would open an empty player with the next track
    LaunchedEffect(currentTrack == null) { if (currentTrack == null) isPlayerExpanded = false }
    var showAccountDialog by remember { mutableStateOf(false) }
    val openAccounts = onOpenAccounts ?: { showAccountDialog = true }
    var showCrashLog by remember { mutableStateOf(false) }
    var startupPickerHandled by rememberSaveable { mutableStateOf(false) }
    var qualityDetails by remember(profileId, currentTrack?.idString) {
        mutableStateOf<PlaybackController.QualityDetails?>(null)
    }
    LaunchedEffect(streamQuality) {
        if (qualityDetails != null) qualityDetails = viewModel.qualityDetails()
    }
    var shareTrack by remember { mutableStateOf<TrackDetailsDto?>(null) }
    var trackMenu by remember { mutableStateOf<TrackMenuRequest?>(null) }
    val trackMenuLauncher = remember {
        TrackMenuLauncher { track, playlist -> trackMenu = TrackMenuRequest(track, playlist, pickPlaylist = false) }
    }
    val catalogActions = remember(catalogVm, viewModel) {
        CatalogActions(
            onBack = { catalogVm.back() },
            onRetry = { catalogVm.retry() },
            onOpenArtist = { id, name -> catalogVm.openArtist(id, name) },
            onOpenAlbum = { id, title -> catalogVm.openAlbum(id, title) },
            onPlay = { tracks, trackId, shuffle -> catalogVm.play(tracks, trackId, shuffle) },
            onToggleLike = { viewModel.toggleLike(it) },
            onDownloadAlbum = { catalogVm.downloadAlbum(it) },
            onRemoveAlbum = { catalogVm.removeAlbumFromDevice(it) },
            onToggleAlbumLike = { catalogVm.toggleAlbumLike(it) },
            onToggleArtistLike = { catalogVm.toggleArtistLike(it) }
        )
    }
    // Another tab: the catalog pages belong to where they were opened
    LaunchedEffect(currentTab) { catalogVm.closeAll() }
    PrefetchCovers(viewModel, currentTrack, needsLarge = isPlayerExpanded || currentTab == MainTab.CAR)

    val isLandscape = com.korenskoy.yandexmusic.utils.isLandscapeWindow()

    // One tint for the whole app: the playing cover, or the station's brand colours on air
    val autoLite = rememberHiFiLite()
    val lite = when (animationMode) {
        AnimationMode.FULL -> false
        AnimationMode.MINIMUM -> true
        else -> autoLite
    }
    val stationTint = remember(currentTrack?.idString, radioStations) {
        val track = currentTrack
        if (track?.isRadio != true) null
        else radioStations.firstOrNull { it.id == track.idString.removePrefix("radio_") }?.let {
            ArtworkTint(Color(TintMath.normalize(it.brandColorStart.toInt())), Color(TintMath.normalize(it.brandColorEnd.toInt())))
        }
    }
    val coverForTint = if (currentTrack?.isRadio == true) null else currentTrack?.coverUri.toCoverUrl(CoverSize.Small)
    val appTint = rememberArtworkTint(coverForTint, stationTint)
    val tabStates = rememberSaveableStateHolder()
    val windowSizeDp = com.korenskoy.yandexmusic.utils.currentWindowSizeDp()
    val singleRowDock = isLandscape && windowSizeDp.widthDp >= 580
    val contentBottom = if (singleRowDock) DockClearance else if (currentTrack != null) 168.dp else 100.dp
    // A notch, a three-button bar or a car's own panel can sit on either side, standing or lying: the pages keep
    // clear of all of them, their backgrounds run edge to edge
    val sideInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
    // On the wave page the mini-player shows in the orientations chosen in the settings; elsewhere the page
    // already shows the playing wave. Where it shows, the page's own "Плеер ›" is not needed
    val miniOnWave by viewModel.miniOnWave.collectAsStateWithLifecycle()
    val showMini = currentTrack != null && currentTab != MainTab.CAR &&
        !(currentTab == MainTab.HOME && now.waveActive && !miniOnWave.shows(isLandscape))
    val snackbar = remember { SnackbarHostState() }
    val openPlayer = { isPlayerExpanded = true }
    val aiMarks by viewModel.aiMarks.collectAsStateWithLifecycle()
    val aiMarksUi = remember(aiMarks) { com.korenskoy.yandexmusic.presentation.hifi.AiMarksUi(aiMarks, viewModel::wantAiMark, viewModel::unwantAiMark) }

    // From a playing track to its artist's or album's page (the player, the wave): the player closes, the page opens;
    // a track of several artists asks which one first
    var artistChoice by remember { mutableStateOf<TrackDetailsDto?>(null) }
    val openArtist = { id: String, name: String ->
        isPlayerExpanded = false
        catalogVm.openArtist(id, name)
    }
    val trackLinks = remember(catalogVm) {
        com.korenskoy.yandexmusic.presentation.hifi.TrackLinks(
            onArtist = { track ->
                val withPages = track.artists.filter { it.idString != null }
                if (withPages.size == 1) openArtist(withPages[0].idString!!, withPages[0].name.orEmpty()) else artistChoice = track
            },
            onAlbum = { track ->
                val album = track.albums.firstOrNull()
                val id = (album?.id as? kotlinx.serialization.json.JsonPrimitive)?.content
                if (album != null && id != null) {
                    isPlayerExpanded = false
                    catalogVm.openAlbum(id, album.title.orEmpty())
                }
            }
        )
    }
    artistChoice?.let { track ->
        com.korenskoy.yandexmusic.presentation.hifi.ArtistChoiceDialog(
            track,
            onPick = { id, name ->
                artistChoice = null
                openArtist(id, name)
            },
            onDismiss = { artistChoice = null }
        )
    }

    var historyRequest by remember(profileId) {
        mutableStateOf<com.korenskoy.yandexmusic.presentation.voice.VoiceHistoryAction?>(null)
    }
    val onVoiceHistory: (com.korenskoy.yandexmusic.presentation.voice.VoiceHistoryAction) -> Unit = {
        if (it == com.korenskoy.yandexmusic.presentation.voice.VoiceHistoryAction.CLEAR) {
            // VoiceEnvironment.confirmed consumed the profile-bound confirmation already.
            profileId?.let(viewModel::clearHistory)
        } else {
            historyRequest = it
        }
    }
    CompositionLocalProvider(
        com.korenskoy.yandexmusic.presentation.voice.LocalAppVoice provides voice,
        LocalOpenHistory provides { historyRequest = com.korenskoy.yandexmusic.presentation.voice.VoiceHistoryAction.OPEN },
        com.korenskoy.yandexmusic.presentation.hifi.LocalTrackLinks provides trackLinks,
        LocalStreamQuality provides streamQuality,
        LocalLinkState provides linkState,
        LocalTrackMenu provides trackMenuLauncher,
        LocalAiMarks provides aiMarksUi,
        LocalLyrics provides viewModel.lyricsUi,
        LocalHiFiLite provides lite,
        LocalArtworkTint provides appTint
    ) {
        SharedTransitionLayout(modifier = Modifier.fillMaxSize().remoteFocus()) {
            val sharedScope = this
            Box(modifier = Modifier.fillMaxSize()) {
                // One living background under every tab: stops rendering beneath CAR or expanded full player
                AnimatedVisibility(
                    visible = tabKnown && currentTab != MainTab.CAR && !isPlayerExpanded,
                    enter = fadeIn(HiFiMotion.standard()),
                    exit = fadeOut(HiFiMotion.quick())
                ) {
                    HiFiBackdrop(coverUrl = coverForTint)
                }
                // Nothing until the start tab is known: no other tab flashes on the way
                if (tabKnown) AnimatedContent(
                    targetState = currentTab,
                    transitionSpec = {
                        (fadeIn(HiFiMotion.standard()) + slideInVertically(HiFiMotion.standard()) { it / 100 }) togetherWith
                            fadeOut(HiFiMotion.quick())
                    },
                    label = "tabs",
                    modifier = Modifier.fillMaxSize().behindPlayer(isPlayerExpanded)
                ) { tab ->
                    tabStates.SaveableStateProvider(tab.route) {
                        // An artist or album page covers the tab until Back (or another tab) closes it. Pages
                        // slide in from the right as they open and back out to the right on Back.
                        // Over «В авто» too: the artist or the album opened from it shows, Back returns to the car
                        val depth = catalogStack.size
                        AnimatedContent(
                            targetState = depth to catalogStack.lastOrNull()?.takeIf { depth > 0 },
                            contentKey = { (_, page) -> page?.page },
                            transitionSpec = { catalogTransition(forward = targetState.first > initialState.first, lite = lite) },
                            label = "catalog_page",
                            modifier = Modifier.fillMaxSize()
                        ) { (_, catalogTop) ->
                        val pageModifier = if (tab != MainTab.CAR || catalogTop != null) {
                            Modifier.fillMaxSize().windowInsetsPadding(sideInsets)
                        } else {
                            Modifier.fillMaxSize()
                        }
                        Box(modifier = pageModifier) {
                        if (catalogTop != null) {
                            val albumId = (catalogTop.page as? CatalogPage.Album)?.id
                            val albumOffline by remember(albumId) {
                                albumId?.let(catalogVm::offlineState) ?: kotlinx.coroutines.flow.flowOf(OfflineState.None)
                            }.collectAsStateWithLifecycle(OfflineState.None)
                            val downloadedIds by viewModel.downloadedTrackIds.collectAsStateWithLifecycle()
                            CatalogPageScreen(
                                state = catalogTop,
                                currentTrackId = now.trackId,
                                isPlaying = isPlaying,
                                likedTrackIds = likedTrackIds,
                                contentBottom = contentBottom,
                                actions = catalogActions,
                                downloadedTrackIds = downloadedIds,
                                offline = albumOffline,
                                albumLiked = catalogTop.album?.idString?.let { it in likedAlbumIds } == true,
                                artistLiked = catalogTop.artist?.artist?.idString?.let { it in likedArtistIds } == true
                            )
                        } else when (tab) {
                            MainTab.HOME -> HomeTab(
                                viewModel, now, progress, isLandscape, contentBottom,
                                onOpenPlayer = if (currentTrack != null && !showMini) openPlayer else null,
                                miniShown = showMini,
                                onRadio = { chosenTab = MainTab.RADIO },
                                onLibrary = { start -> libraryStart = start; chosenTab = MainTab.LIBRARY }
                            )
                            MainTab.SEARCH -> SearchTab(viewModel, searchVm, catalogVm, now, contentBottom = contentBottom)
                            MainTab.LIBRARY -> LibraryTab(
                                viewModel, accountVm, playlistsVm, updateVm, crashVm, now,
                                onOpenAccounts = openAccounts,
                                onOpenCrashLog = { showCrashLog = true },
                                onAddAccount = onNavigateToAuth,
                                onOpenAlbum = { id, title -> catalogVm.openAlbum(id, title) },
                                contentBottom = contentBottom,
                                initialSection = libraryStart,
                                consumeSection = { libraryStart = null }
                            )
                            MainTab.RADIO -> RadioTab(viewModel, radioVm, now)
                            MainTab.CAR -> CarTab(
                                viewModel, radioVm, searchVm, catalogVm, now, progress, isLandscape, onExit = { chosenTab = previousTab },
                                accountVm = accountVm, updateVm = updateVm, crashVm = crashVm,
                                onOpenAccounts = openAccounts,
                                onOpenCrashLog = { showCrashLog = true },
                                onAddAccount = onNavigateToAuth,
                                playlistsVm = playlistsVm,
                                onShare = { shareTrack = it },
                                onQualityClick = { qualityDetails = viewModel.qualityDetails() }
                            )
                        }
                        }
                        }
                    }
                }

                // Floating navigation and mini-player (hidden in the car)
                AnimatedVisibility(
                    visible = tabKnown && currentTab != MainTab.CAR,
                    enter = fadeIn(HiFiMotion.standard()),
                    exit = fadeOut(HiFiMotion.quick()),
                    modifier = Modifier.fillMaxSize()
                ) {
                    Box(Modifier.fillMaxSize().behindPlayer(isPlayerExpanded)) {
                        val mini: @Composable () -> Unit = {
                            val track = currentTrack
                            if (showMini && track != null) {
                                AnimatedVisibility(
                                    visible = !isPlayerExpanded,
                                    enter = fadeIn(HiFiMotion.standard()),
                                    exit = fadeOut(HiFiMotion.quick())
                                ) {
                                    MiniPlayer(
                                        track = track,
                                        isPlaying = isPlaying,
                                        progress = progress,
                                        onPlayPauseClick = { viewModel.togglePlayPause() },
                                        onNextClick = { viewModel.playNext() },
                                        onPrevClick = { viewModel.playPrev() },
                                        onClick = openPlayer,
                                        onDismiss = { viewModel.stopAndClearPlayer() },
                                        swipeToDismiss = swipeToClose,
                                        coverModifier = Modifier.sharedCover(sharedScope, this, enabled = !lite && !track.isRadio && currentTab != MainTab.CAR)
                                    )
                                }
                            }
                        }
                        val bottomBarInsets = WindowInsets.navigationBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Bottom)
                        if (singleRowDock) {
                            DockScrim(Modifier.align(Alignment.BottomCenter))
                            FloatingGlassDock(
                                hideCarTab = hideCarTab,
                                currentRoute = currentTab.route,
                                onNavigate = { chosenTab = it },
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .windowInsetsPadding(sideInsets)
                                    .windowInsetsPadding(bottomBarInsets)
                                    .padding(start = 16.dp, end = 16.dp, bottom = DockBottomGap),
                                player = mini
                            )
                        } else {
                            Column(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .windowInsetsPadding(sideInsets)
                                    .windowInsetsPadding(bottomBarInsets)
                                    .padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                                    .fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                if (showMini) {
                                    mini()
                                    Spacer(modifier = Modifier.height(10.dp))
                                }
                                FloatingGlassBottomBar(hideCarTab = hideCarTab, currentRoute = currentTab.route, onNavigate = { chosenTab = it })
                            }
                        }
                    }
                }

                AnimatedVisibility(
                    visible = tabKnown && !permanentCar && isPlayerExpanded,
                    enter = fadeIn(HiFiMotion.large()) + slideInVertically(HiFiMotion.large()) { it / 6 },
                    exit = fadeOut(HiFiMotion.standard()) + slideOutVertically(HiFiMotion.standard()) { it / 6 },
                    modifier = Modifier.fillMaxSize()
                ) {
                    val track = currentTrack
                    if (track != null) {
                        PlayerHost(
                            expanded = isPlayerExpanded,
                            track = track,
                            now = now,
                            favoriteStationIds = favoriteStationIds,
                            progress = progress,
                            viewModel = viewModel,
                            radioVm = radioVm,
                            onCollapse = { isPlayerExpanded = false },
                            onAddToPlaylist = { trackMenu = TrackMenuRequest(track, null, pickPlaylist = true) },
                            onQualityClick = { qualityDetails = viewModel.qualityDetails() },
                            onShareClick = { shareTrack = track },
                            coverModifier = Modifier.sharedCover(sharedScope, this, enabled = !lite && !track.isRadio)
                        )
                    }
                }

                // Playback and playlist errors ("no connection", "station unavailable"), above the mini-player
                val lifecycleOwner = LocalLifecycleOwner.current
                val resources = LocalResources.current
                LaunchedEffect(lifecycleOwner) {
                    // Collected only while visible, so a message raised in the background falls back to a toast
                    lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        merge(
                            viewModel.playbackMessages,
                            playlistsVm.messages,
                            catalogVm.messages.map { resources.getString(it) },
                            viewModel.trackMessages.map { it.text(resources) }
                        ).collect {
                            snackbar.currentSnackbarData?.dismiss()
                            snackbar.showSnackbar(it)
                        }
                    }
                }
                // A wave by a track has started: say so, and offer to undo it
                val undoLabel = stringResource(com.korenskoy.yandexmusic.R.string.action_undo)
                LaunchedEffect(lifecycleOwner) {
                    lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        viewModel.trackWaveStarted.collect { seed ->
                            launch {
                                val result = snackbar.showSnackbar(
                                    message = resources.getString(com.korenskoy.yandexmusic.R.string.wave_by_track_started, seed.title.orEmpty()),
                                    actionLabel = undoLabel,
                                    duration = SnackbarDuration.Long
                                )
                                if (result == SnackbarResult.ActionPerformed) viewModel.undoTrackWave()
                            }
                        }
                    }
                }
                // In the car the message sits right above the big source dock, never over it
                MainSnackbarHost(
                    snackbar = snackbar,
                    currentTab = currentTab,
                    singleRowDock = singleRowDock,
                    isLandscape = isLandscape,
                    hasTrack = currentTrack != null,
                    modifier = Modifier.align(Alignment.BottomCenter)
                )

                if (showCrashLog) CrashLogHost(crashVm) { showCrashLog = false }
                qualityDetails?.let { details -> QualityDetailsDialog(details) { qualityDetails = null } }
                shareTrack?.let { target -> com.korenskoy.yandexmusic.presentation.player.ShareTrackDialog(target) { shareTrack = null } }
                historyRequest?.let { request ->
                    if (profileId != null) HistoryWindow(
                        viewModel, profileId, request,
                        onMenu = { track, event -> trackMenu = TrackMenuRequest(track, null, false, event) },
                        onDismiss = { historyRequest = null },
                        onPicked = {
                            historyRequest = null
                            if (currentTab != MainTab.CAR) isPlayerExpanded = true
                        }
                    )
                }
                trackMenu?.let { request ->
                    TrackMenuHost(
                        request, viewModel, playlistsVm, catalogVm, likedTrackIds,
                        onDismiss = { trackMenu = null },
                        onLeavePlayer = { isPlayerExpanded = false; historyRequest = null },
                        onShare = { shareTrack = it }
                    )
                }
                UpdateHost(updateVm)
                com.korenskoy.yandexmusic.presentation.voice.AppVoiceHost(
                    voice, viewModel, searchVm, playlistsVm, catalogVm, radioVm, currentTab, previousTab,
                    switchTab = { chosenTab = it },
                    expand = { isPlayerExpanded = it },
                    share = { shareTrack = it },
                    history = onVoiceHistory
                ) {
                    settingsHost(
                        viewModel, accountVm, updateVm, crashVm, openAccounts,
                        { showCrashLog = true }, onNavigateToAuth, hiltViewModel()
                    )
                }
                if (onOpenAccounts == null) {
                    AccountHost(
                        accountVm,
                        showManagement = showAccountDialog,
                        onCloseManagement = { showAccountDialog = false },
                        startupPickerHandled = startupPickerHandled,
                        onStartupPickerHandled = { startupPickerHandled = true },
                        onAddAccount = onNavigateToAuth
                    )
                }
            }
        }
    }
}

/** A catalog page slides a fifth of the way in from the right and fades in; Back mirrors it. */
private fun catalogTransition(forward: Boolean, lite: Boolean): ContentTransform =
    if (lite) {
        fadeIn(HiFiMotion.quick()) togetherWith fadeOut(HiFiMotion.quick())
    } else {
        val dir = if (forward) 1 else -1
        (androidx.compose.animation.slideInHorizontally(HiFiMotion.large()) { it * dir / 5 } + fadeIn(HiFiMotion.standard())) togetherWith
            (androidx.compose.animation.slideOutHorizontally(HiFiMotion.standard()) { -it * dir / 5 } + fadeOut(HiFiMotion.quick()))
    }

/** The full-screen player wired to the view models. */
// coverModifier is the shared cover transition handed through to the player's cover
@Suppress("ModifierParameter")
@Composable
private fun PlayerHost(
    expanded: Boolean,
    track: TrackDetailsDto,
    now: NowPlaying,
    favoriteStationIds: Set<String>,
    progress: () -> Long,
    viewModel: MainViewModel,
    radioVm: RadioViewModel,
    onCollapse: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onQualityClick: () -> Unit,
    onShareClick: () -> Unit,
    coverModifier: Modifier
) {
    val queue by viewModel.currentPlaylist.collectAsStateWithLifecycle()
    val currentIndex by viewModel.currentTrackIndex.collectAsStateWithLifecycle()
    val skipAi by viewModel.skipAi.collectAsStateWithLifecycle()
    val skipExplicit by viewModel.skipExplicit.collectAsStateWithLifecycle()
    val aiMarks by viewModel.aiMarks.collectAsStateWithLifecycle()
    val passOver = remember(skipExplicit, skipAi, aiMarks) {
        { item: TrackDetailsDto -> (skipExplicit && item.isExplicit) || (skipAi && item.idString in aiMarks) }
    }
    val isFetchingMoreQueue by viewModel.isFetchingMoreQueue.collectAsStateWithLifecycle()
    val sleepTimer by viewModel.sleepTimer.collectAsStateWithLifecycle()
    val offline by viewModel.currentTrackOffline.collectAsStateWithLifecycle()
    val steeringWheelOnLeft by viewModel.steeringWheelOnLeft.collectAsStateWithLifecycle()
    val repeatMode by viewModel.repeatMode.collectAsStateWithLifecycle()
    val shuffled by viewModel.shuffled.collectAsStateWithLifecycle()
    val isOriginalVersion by viewModel.isOriginalVersion.collectAsStateWithLifecycle()
    val showRepeatAndShuffle = com.korenskoy.yandexmusic.data.player.PlaybackQueue.supportsRepeatAndShuffle(now.source, track.isRadio)
    val stationId = track.idString.removePrefix("radio_")
    var showDelivery by remember { mutableStateOf(false) }
    if (showDelivery) {
        DeliveryDetailsDialog(viewModel::deliverySnapshot) { showDelivery = false }
    }
    FullScreenPlayer(
        expanded = expanded,
        track = track,
        coverOnRight = steeringWheelOnLeft,
        isPlaying = now.isPlaying,
        isLiked = if (track.isRadio) stationId in favoriteStationIds else track.likeKey in now.likedTrackIds,
        progress = progress,
        queue = queue,
        sourceLabel = if (viewModel.inOfflineMix.collectAsStateWithLifecycle().value) stringResource(com.korenskoy.yandexmusic.R.string.offline_mix_label)
            else playerSourceLabelRes(now.source, track.isRadio)?.let { stringResource(it) }.orEmpty(),
        onPlayPauseClick = { viewModel.togglePlayPause() },
        onToggleLike = { viewModel.toggleLike(track) },
        onNextClick = { viewModel.playNext() },
        onPrevClick = { viewModel.playPrev() },
        onSeekTo = { viewModel.seekTo(it) },
        onTrackSelect = { id -> viewModel.playTrack(id, queue) },
        onRemoveFromQueue = { viewModel.removeFromQueue(it) },
        onMoveInQueue = { id, target -> viewModel.moveInQueue(id, target) },
        onCollapse = onCollapse,
        onCloseAndClear = {
            onCollapse()
            viewModel.stopAndClearPlayer()
        },
        onDislikeClick = { viewModel.dislikeTrack(track) },
        onTrackWave = { viewModel.startTrackWave(track) },
        onLoadMoreQueue = { viewModel.loadMoreQueue() },
        isFetchingMoreQueue = isFetchingMoreQueue,
        sleepTimer = sleepTimer,
        onSleepTimer = { viewModel.setSleepTimer(it) },
        onSleepAtEndOfTrack = { viewModel.setSleepAtEndOfTrack() },
        onCancelSleepTimer = { viewModel.cancelSleepTimer() },
        onAddToPlaylist = onAddToPlaylist,
        offline = offline.takeUnless { track.isRadio || track.isLocal },
        onDownload = { viewModel.downloadTrack(track) },
        onRemoveDownload = { viewModel.removeTrackFromDevice(track) },
        onQualityClick = onQualityClick,
        onDeliveryClick = { showDelivery = true },
        repeatMode = repeatMode,
        onCycleRepeat = viewModel::cycleRepeatMode,
        shuffled = shuffled,
        onToggleShuffle = viewModel::toggleShuffle,
        showRepeatAndShuffle = showRepeatAndShuffle,
        onShareClick = onShareClick,
        isOriginalVersion = isOriginalVersion,
        currentIndex = currentIndex,
        source = now.source,
        passOver = passOver,
        coverModifier = coverModifier
    )
}

/** The cover shared between the mini-player and the full player (off in lite mode and for radio). */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun Modifier.sharedCover(scope: SharedTransitionScope, visibility: AnimatedVisibilityScope, enabled: Boolean): Modifier =
    if (!enabled) this else with(scope) {
        this@sharedCover.sharedElement(rememberSharedContentState(PLAYER_COVER_KEY), visibility)
    }

/**
 * Covers are fetched before they are needed: the playing track and the next two (player and small
 * size), and the wave's "next up" cards — opening the player or moving on finds them ready.
 */
@Composable
private fun PrefetchCovers(viewModel: MainViewModel, track: TrackDetailsDto?, needsLarge: Boolean) {
    val context = LocalContext.current
    val queue by viewModel.currentPlaylist.collectAsStateWithLifecycle()
    val wavePreview by viewModel.wavePreview.collectAsStateWithLifecycle()
    val ahead = remember(queue, track?.idString) { listOfNotNull(track) + upcomingOf(queue, track?.idString, limit = 2) }
    val sizes = if (needsLarge) listOf(CoverSize.Large, CoverSize.Small) else listOf(CoverSize.Small)
    androidx.compose.runtime.DisposableEffect(ahead, sizes) {
        val disposables = com.korenskoy.yandexmusic.utils.prefetchCovers(context, ahead, sizes)
        onDispose { disposables.forEach { it.dispose() } }
    }
    androidx.compose.runtime.DisposableEffect(wavePreview) {
        val disposables = com.korenskoy.yandexmusic.utils.prefetchCovers(context, wavePreview.take(5), listOf(CoverSize.Medium))
        onDispose { disposables.forEach { it.dispose() } }
    }
}

/** Snackbar overlay positioned above either the car dock, the landscape dock, or the portrait player. */
@Composable
private fun MainSnackbarHost(
    snackbar: SnackbarHostState,
    currentTab: MainTab,
    singleRowDock: Boolean,
    isLandscape: Boolean,
    hasTrack: Boolean,
    modifier: Modifier = Modifier
) {
    val bars = WindowInsets.safeDrawing.asPaddingValues()
    BoxWithConstraints(modifier.fillMaxSize()) {
        val snackBottom = when {
            currentTab == MainTab.CAR -> com.korenskoy.yandexmusic.presentation.car.carDockClearance(
                maxWidth - bars.calculateLeftPadding(androidx.compose.ui.unit.LayoutDirection.Ltr) -
                    bars.calculateRightPadding(androidx.compose.ui.unit.LayoutDirection.Ltr),
                maxHeight - bars.calculateTopPadding() - bars.calculateBottomPadding(),
                isLandscape,
                com.korenskoy.yandexmusic.presentation.car.currentInterfaceScale()
            )
            singleRowDock -> DockClearance
            hasTrack -> 160.dp
            else -> 90.dp
        }
        SnackbarHost(
            hostState = snackbar,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Bottom))
                .padding(bottom = snackBottom)
        ) { data ->
            HiFiSnackbar(
                message = data.visuals.message,
                actionLabel = data.visuals.actionLabel,
                onAction = { data.performAction() }
            )
        }
    }
}

/** How long a request to open the player waits for the session to come back. */
private const val OPEN_PLAYER_WAIT_MS = 8_000L
