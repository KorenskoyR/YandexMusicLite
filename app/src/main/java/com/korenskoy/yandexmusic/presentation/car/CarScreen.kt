package com.korenskoy.yandexmusic.presentation.car

import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.automirrored.rounded.TrendingUp
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Share
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import com.korenskoy.yandexmusic.data.player.PlaybackQueue
import com.korenskoy.yandexmusic.domain.model.RepeatMode
import com.korenskoy.yandexmusic.presentation.hifi.toArtist
import com.korenskoy.yandexmusic.presentation.hifi.toAlbum
import com.korenskoy.yandexmusic.presentation.hifi.showsExplicit
import com.korenskoy.yandexmusic.presentation.hifi.TrackHeadline
import com.korenskoy.yandexmusic.presentation.hifi.ShrinkToFit
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.ui.platform.LocalLayoutDirection
import com.korenskoy.yandexmusic.presentation.hifi.TrackLyrics
import com.korenskoy.yandexmusic.presentation.hifi.LyricsPanel
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.semantics.clearAndSetSemantics
import com.korenskoy.yandexmusic.presentation.hifi.lyricsClose
import androidx.compose.runtime.SideEffect
import com.korenskoy.yandexmusic.domain.model.CarLayout
import com.korenskoy.yandexmusic.domain.model.CarSwipeAction
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.Lyrics
import com.korenskoy.yandexmusic.presentation.hifi.rememberLyrics
import com.korenskoy.yandexmusic.presentation.hifi.rememberAiMark
import com.korenskoy.yandexmusic.presentation.hifi.AiChip
import androidx.compose.material.icons.rounded.Mic
import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Density
import com.korenskoy.yandexmusic.presentation.hifi.HiFiWellButton
import androidx.compose.material.icons.rounded.Settings
import com.korenskoy.yandexmusic.utils.russianQuantityString
import com.korenskoy.yandexmusic.domain.model.CarUnderCover
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Tune
import com.korenskoy.yandexmusic.presentation.main.components.waveTuningSummary
import com.korenskoy.yandexmusic.presentation.main.components.WaveTuneChoices
import com.korenskoy.yandexmusic.presentation.main.components.WavePill
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import com.korenskoy.yandexmusic.presentation.hifi.HiFiLinkBadge
import com.korenskoy.yandexmusic.utils.cover
import com.korenskoy.yandexmusic.utils.CoverSize
import com.korenskoy.yandexmusic.presentation.hifi.hifiSoftShadow
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.HeartBroken
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Waves
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.presentation.hifi.ArtworkTint
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.hifi.HiFiBackdrop
import com.korenskoy.yandexmusic.presentation.hifi.HiFiKnob
import com.korenskoy.yandexmusic.presentation.hifi.HiFiMotion
import com.korenskoy.yandexmusic.presentation.hifi.LocalArtworkTint
import com.korenskoy.yandexmusic.presentation.hifi.LocalHiFiLite
import com.korenskoy.yandexmusic.presentation.hifi.PlayPauseGlyph
import com.korenskoy.yandexmusic.presentation.hifi.RingMode
import com.korenskoy.yandexmusic.presentation.hifi.SpectrumRing
import com.korenskoy.yandexmusic.presentation.hifi.hifiAnodized
import com.korenskoy.yandexmusic.presentation.hifi.hifiGlass
import com.korenskoy.yandexmusic.utils.browserUserAgent
import com.korenskoy.yandexmusic.utils.toCoverUrl
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/** Time source of the car clock; screenshot tests pin it. */
val LocalCarClock = androidx.compose.runtime.staticCompositionLocalOf<() -> Long> { System::currentTimeMillis }

/** The source tiles of the dock, in order. */
enum class CarSource { WAVE, LIKED, RADIO, HITS, DOWNLOADED }

/** Which dock tile is lit for the playing [source]. Pure; unit-tested. */
fun carSourceOf(source: PlaylistSource, isRadio: Boolean): CarSource? = when {
    isRadio || source == PlaylistSource.RADIO -> CarSource.RADIO
    source == PlaylistSource.VIBE -> CarSource.WAVE
    source == PlaylistSource.LIBRARY -> CarSource.LIKED
    source == PlaylistSource.TRENDS -> CarSource.HITS
    source == PlaylistSource.DEVICE -> CarSource.DOWNLOADED
    else -> null
}

/**
 * "В авто" — the screen people spend the most time on, built like the digital instrument cluster of a
 * premium car: the driver's side holds a gauge (a large metal knob in a spectrum ring that is also the
 * track progress), knobs for previous/next and a dock of sources; the far side holds the cover with a
 * glass "next" plate. Everything is laid out for 1280×720 and scaled to the head unit, mirrored for
 * right-hand drive.
 *
 * [progress] is read where it is drawn (ring) or once a second (readout), so the screen is not
 * recomposed on every progress tick.
 */
@Composable
fun CarScreen(
    currentTrack: TrackDetailsDto?,
    isPlaying: Boolean,
    likedTrackIds: Set<String>,
    onPlayPauseClick: () -> Unit,
    onNextClick: () -> Unit,
    onPrevClick: () -> Unit,
    onToggleLike: (TrackDetailsDto) -> Unit,
    onDislikeClick: (TrackDetailsDto) -> Unit,
    onPlayMyVibe: () -> Unit,
    onPlayFavorites: () -> Unit,
    onPlayHits: () -> Unit = {},
    onPlayDownloaded: () -> Unit = {},
    onPlayRadio: () -> Unit,
    onExit: () -> Unit,
    isLandscape: Boolean = false,
    steeringWheelOnLeft: Boolean = true,
    progress: () -> Long = { 0L },
    durationMs: Long = 0L,
    onSeek: (Long) -> Unit = {},
    upcoming: List<TrackDetailsDto> = emptyList(),
    upcomingLoading: Boolean = false,
    onUpcomingClick: (TrackDetailsDto) -> Unit = {},
    source: PlaylistSource = PlaylistSource.NONE,
    isLiked: Boolean = currentTrack?.let { likedTrackIds.contains(it.idString) } == true,
    isBuffering: Boolean = false,
    showClock: Boolean = true,
    underCover: CarUnderCover = CarUnderCover.QUEUE,
    /** Lying on a wide head unit: three columns, two, or by the room ([CarWide]). */
    layout: CarLayout = CarLayout.AUTO,
    waveTuning: WaveTuning = WaveTuning(),
    trackWaveSeed: TrackDetailsDto? = null,
    onWaveTuningChange: (WaveTuning) -> Unit = {},
    onTrackWave: (TrackDetailsDto) -> Unit = {},
    onBackToMyWave: () -> Unit = {},
    initialTuneOpen: Boolean = false,
    initialQueueOpen: Boolean = false,
    /** Opens the same settings as on "Моя музыка"; null — no button. */
    onOpenSettings: (() -> Unit)? = null,
    /** The microphone: what is said plays at once; null — the device has no voice input. */
    onVoiceSearch: (() -> Unit)? = null,
    /** Opens in-car search overlay; null — no button (for static previews/legacy callers). */
    onOpenSearch: (() -> Unit)? = null,
    /** The user's own music: with some, "Скачанные" opens a choice; null — it plays the downloads at once. */
    deviceMusic: CarDeviceMusic? = null,
    /** Plays the music on the device, or one of its folders by key. */
    onPlayDevice: (folderKey: String?) -> Unit = {},
    initialDownloadsOpen: Boolean = false,
    initialLyricsOpen: Boolean = false,
    /** "Любимое" plays shuffled; [onToggleShuffle] turns it on and off. */
    shuffled: Boolean = false,
    onToggleShuffle: () -> Unit = {},
    /** The stations, the favourites, and what a tap on them does; null — no «Станции». */
    radio: CarRadio? = null,
    initialStationsOpen: Boolean = false,
    /** The user's playlists for «В плейлист»; null — no such button (not signed in, a preview). */
    playlists: CarPlaylists? = null,
    initialPlaylistsOpen: Boolean = false,
    repeatMode: RepeatMode = RepeatMode.OFF,
    onCycleRepeat: () -> Unit = {},
    onShareClick: ((TrackDetailsDto) -> Unit)? = null,
    sessionRestored: Boolean = true,
    onOpenLibrary: (() -> Unit)? = null,
    onQualityClick: (() -> Unit)? = null,
    autoplayer: Boolean = false,
    swipeAction: CarSwipeAction = CarSwipeAction.CHANGE_TRACK,
    keepScreenOn: Boolean = true,
    onSetRepeatMode: (RepeatMode) -> Unit = {},
    playlistBrowser: CarPlaylistBrowser? = null,
    queueName: String? = null,
    onSelectMyWave: () -> Unit = onPlayMyVibe
) {
    val palette = HiFi.palette
    BackHandler(onBack = onExit)
    var tuneOpen by rememberSaveable { mutableStateOf(initialTuneOpen) }
    var queueOpen by rememberSaveable { mutableStateOf(initialQueueOpen) }
    var downloadsOpen by rememberSaveable { mutableStateOf(initialDownloadsOpen && deviceMusic?.opensPanel == true) }
    BackHandler(enabled = tuneOpen) { tuneOpen = false }
    BackHandler(enabled = queueOpen) { queueOpen = false }
    BackHandler(enabled = downloadsOpen) { downloadsOpen = false }
    // Open words stay open on the next track and show its words; a track without any closes them
    var lyricsOpen by rememberSaveable { mutableStateOf(initialLyricsOpen) }
    // The words of the track, over the cover column; auto-retry only while the panel is open
    val lyrics = rememberLyrics(currentTrack, autoRetry = lyricsOpen)
    LaunchedEffect(lyrics == null, lyrics?.answer) { if (lyricsClose(lyrics)) lyricsOpen = false }
    LaunchedEffect(autoplayer) { if (autoplayer) lyricsOpen = false }
    BackHandler(enabled = lyricsOpen) { lyricsOpen = false }
    var stationsOpen by rememberSaveable { mutableStateOf(initialStationsOpen) }
    BackHandler(enabled = stationsOpen) { stationsOpen = false }
    val canAdd = playlists != null && canAddToPlaylist(currentTrack)
    var playlistsOpen by rememberSaveable { mutableStateOf(initialPlaylistsOpen && canAdd) }
    BackHandler(enabled = playlistsOpen) { playlistsOpen = false }
    var playlistBrowserOpen by rememberSaveable { mutableStateOf(false) }
    val canBrowsePlaylists = autoplayer && playlistBrowser != null
    LaunchedEffect(canBrowsePlaylists) { if (!canBrowsePlaylists) playlistBrowserOpen = false }
    BackHandler(enabled = playlistBrowserOpen) { playlistBrowserOpen = false }
    val openPlaylistBrowser = {
        tuneOpen = false
        queueOpen = false
        downloadsOpen = false
        stationsOpen = false
        lyricsOpen = false
        playlistsOpen = false
        playlistBrowserOpen = true
    }
    // A station or a file of the user's own has no playlists: the panel goes with such a track
    LaunchedEffect(canAdd) { if (!canAdd) playlistsOpen = false }
    // Any other panel takes the same place
    LaunchedEffect(tuneOpen, queueOpen, downloadsOpen, lyricsOpen, stationsOpen) {
        if (listOf(tuneOpen, queueOpen, downloadsOpen, lyricsOpen, stationsOpen).any { it }) playlistsOpen = false
    }
    val togglePlaylists = {
        if (!playlistsOpen) { tuneOpen = false; queueOpen = false; downloadsOpen = false; lyricsOpen = false; stationsOpen = false }
        playlistBrowserOpen = false
        playlistsOpen = !playlistsOpen
    }
    // A panel over the cover column: the column fades away under it (tuneOpen renders as a centered modal window)
    val panelOpen = queueOpen || downloadsOpen || stationsOpen || playlistsOpen
    // The music left the device (the drive was taken out): the choice goes with it
    LaunchedEffect(deviceMusic?.opensPanel) { if (deviceMusic?.opensPanel != true) downloadsOpen = false }
    val view = LocalView.current
    if (keepScreenOn) {
        DisposableEffect(view) {
            val wasKeepingScreenOn = view.keepScreenOn
            view.keepScreenOn = true
            onDispose { view.keepScreenOn = wasKeepingScreenOn }
        }
    }
    LaunchedEffect(sessionRestored) {
        if (sessionRestored && !isPlaying && currentTrack == null) onPlayMyVibe()
    }

    val playPause = { if (!isPlaying && currentTrack == null) onPlayMyVibe() else onPlayPauseClick() }
    val isRadio = currentTrack?.isRadio == true
    val withQueue = underCover == CarUnderCover.QUEUE
    val wideShown = remember { WideShown() }
    val stripShown = remember { StripShown() }
    val lyingShown = remember { LyingShown() }
    // A station has no queue: the panel never stays open over one
    LaunchedEffect(isRadio) { if (isRadio) queueOpen = false }
    // A station leaves «Станции» open only while the radio plays
    LaunchedEffect(isRadio) { if (!isRadio) stationsOpen = false }
    val closeAllPanels = {
        tuneOpen = false
        queueOpen = false
        downloadsOpen = false
        lyricsOpen = false
        stationsOpen = false
        playlistsOpen = false
        playlistBrowserOpen = false
    }
    val openStations = { closeAllPanels(); stationsOpen = true }
    val openQueue = { closeAllPanels(); queueOpen = true }
    val openTune = { closeAllPanels(); tuneOpen = true }
    val active = carSourceOf(source, isRadio)
    val nextCaption = when {
        source == PlaylistSource.VIBE && trackWaveSeed != null -> stringResource(R.string.car_next_track_wave)
        source == PlaylistSource.VIBE -> stringResource(R.string.car_next_wave)
        else -> stringResource(R.string.car_next)
    }
    val sourceLabel = when {
        trackWaveSeed != null && active == CarSource.WAVE -> stringResource(R.string.wave_by_track_car, trackWaveSeed.title.orEmpty())
        else -> null
    } ?: when (active) {
        CarSource.WAVE -> stringResource(R.string.car_source_wave)
        CarSource.LIKED -> queueName ?: if (shuffled) stringResource(R.string.car_liked_shuffled) else stringResource(R.string.library_liked)
        CarSource.RADIO -> if (radio?.onAir != null && radio.onAir in radio.favourites) stringResource(R.string.car_source_radio_favourites)
        else stringResource(R.string.car_source_radio)
        CarSource.HITS -> stringResource(R.string.car_source_hits)
        CarSource.DOWNLOADED -> stringResource(R.string.local_title)
        else -> ""
    }
    val coverUrl = if (isRadio) null else currentTrack?.coverUri.toCoverUrl(CoverSize.Small)
    val tint = LocalArtworkTint.current
    val ringMode = when {
        isBuffering -> RingMode.Loading
        isPlaying -> RingMode.Playing
        else -> RingMode.Paused
    }
    val anyPanelOpen = tuneOpen || queueOpen || downloadsOpen || stationsOpen || playlistsOpen || playlistBrowserOpen
    val trackId = currentTrack?.idString
    var swipePreview by remember(trackId, durationMs, swipeAction, anyPanelOpen, lyricsOpen) { mutableStateOf<Long?>(null) }
    val displayedProgress = { swipePreview ?: progress() }
    val fraction = { if (durationMs > 0 && !isRadio) displayedProgress().toFloat() / durationMs else 0f }
    val searchItem = DockItem(
        source = null,
        icon = Icons.Rounded.Search,
        label = stringResource(R.string.search_title),
        onClick = { onOpenSearch?.invoke() }
    )
    val libraryItem = DockItem(
        source = CarSource.LIKED,
        icon = Icons.Rounded.LibraryMusic,
        label = stringResource(R.string.car_source_music),
        onClick = onOpenLibrary ?: onPlayFavorites
    )
    val sources = listOf(
        DockItem(
            source = null,
            icon = Icons.AutoMirrored.Rounded.ArrowBack,
            label = stringResource(R.string.cd_nazad),
            contentDescription = stringResource(R.string.car_exit),
            onClick = onExit
        ),
        DockItem(
            source = CarSource.WAVE,
            icon = Icons.Rounded.Waves,
            label = stringResource(R.string.car_source_wave),
            onClick = onSelectMyWave
        ),
        searchItem,
        libraryItem,
        DockItem(
            source = CarSource.RADIO,
            icon = Icons.Rounded.Radio,
            label = stringResource(R.string.car_source_radio),
            onClick = onPlayRadio
        )
    )

    val latestPrev by rememberUpdatedState(onPrevClick)
    val latestNext by rememberUpdatedState(onNextClick)
    val latestSeek by rememberUpdatedState(onSeek)
    val latestProgress by rememberUpdatedState(progress)
    val latestPlayPause by rememberUpdatedState(playPause)
    val canSwipe = !anyPanelOpen && !lyricsOpen &&
        (swipeAction == CarSwipeAction.CHANGE_TRACK || (trackId != null && !isRadio && durationMs > 0))
    var rootCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var activePanelCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    LaunchedEffect(anyPanelOpen) { if (!anyPanelOpen) activePanelCoords = null }
    val showRepeatAndShuffle = PlaybackQueue.supportsRepeatAndShuffle(source, isRadio)

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.ground)
            .onGloballyPositioned { rootCoords = it }
            .then(
                if (!anyPanelOpen || autoplayer) Modifier
                else Modifier.pointerInput(anyPanelOpen) {
                    awaitPointerEventScope {
                        var dismissingOutside = false
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val down = event.changes.firstOrNull { it.changedToDown() }
                            if (down != null) {
                                val root = rootCoords
                                val panel = activePanelCoords
                                val outside = if (root != null && panel != null && panel.isAttached) {
                                    val posInWindow = root.localToWindow(down.position)
                                    !panel.boundsInWindow().contains(posInWindow)
                                } else {
                                    true
                                }
                                if (outside) {
                                    dismissingOutside = true
                                    down.consume()
                                    tuneOpen = false
                                    queueOpen = false
                                    downloadsOpen = false
                                    stationsOpen = false
                                    playlistsOpen = false
                                    playlistBrowserOpen = false
                                }
                            } else if (dismissingOutside) {
                                event.changes.forEach { it.consume() }
                                if (event.changes.none { it.pressed }) dismissingOutside = false
                            }
                        }
                    }
                }
            )
            .then(if (canSwipe) Modifier.pointerInput(swipeAction, trackId, durationMs) {
                var travelled = 0f
                var startMs = 0L
                detectHorizontalDragGestures(
                    onDragStart = {
                        travelled = 0f
                        startMs = latestProgress()
                    },
                    onDragEnd = {
                        when (swipeAction) {
                            CarSwipeAction.CHANGE_TRACK -> when (carSwipeStep(travelled, CarSwipeThreshold.toPx())) {
                                1 -> latestPrev()
                                -1 -> latestNext()
                            }
                            CarSwipeAction.SEEK -> swipePreview?.let(latestSeek)
                        }
                        swipePreview = null
                    },
                    onDragCancel = { swipePreview = null }
                ) { _, dragAmount ->
                    travelled += dragAmount
                    if (swipeAction == CarSwipeAction.SEEK) {
                        swipePreview = carSwipePosition(startMs, travelled, size.width, durationMs)
                    }
                }
            } else Modifier)
            .then(if (!anyPanelOpen && !lyricsOpen) Modifier.pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { latestPlayPause() })
            } else Modifier)
    ) {
        // Scale the 1280×720 (landscape) or 600×1200 (portrait: cover, track, controls, the "next" row, sources)
        // layout to this head unit. Exclude IME so a keyboard inside a dialog never collapses the dashboard.
        val carBarInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
        val bars = carBarInsets.asPaddingValues()
        val usableHeight = (maxHeight - bars.calculateTopPadding() - bars.calculateBottomPadding()).coerceAtLeast(0.dp)
        val layoutDirection = LocalLayoutDirection.current
        val usableWidth = (maxWidth - bars.calculateLeftPadding(layoutDirection) - bars.calculateRightPadding(layoutDirection)).coerceAtLeast(0.dp)
        // A window not much wider than high (a split of 60 or 70 %) stands: lying, its controls were fitted to the
        // width of the 1280 design and came out at 10 mm (1.15 feedback: «в сплите 40/60, 30/70 прям беда»)
        val lyingShape = carLyingShape(isLandscape, usableWidth, usableHeight, lyingShown.lying)
        SideEffect { lyingShown.lying = lyingShape }
        // A low wide window lies as one strip: the controls beside the title get the whole height
        val strip = lyingShape && carStripOf(usableWidth, usableHeight, stripShown.strip)
        SideEffect { stripShown.strip = strip }
        // Lying in its usual columns (not the strip): the panels open over the cover column
        val lying = lyingShape && !strip
        // A panel the strip shows over its title and cover
        val stripPanel = strip && (queueOpen || downloadsOpen || stationsOpen || playlistsOpen)
        val interfaceScale = currentInterfaceScale()
        val u = Scale(if (strip) carStripScaleOf(usableWidth, usableHeight) else carScaleOf(usableWidth, usableHeight, lyingShape, interfaceScale))
        val controlsGrow = carControlsGrow(interfaceScale)
        val headerGrow = carHeaderGrow(controlsGrow, usableHeight, u.factor)
        // Standing on a screen too short for the design even at the smallest scale (a small phone): the cover and
        // the panels give up the missing height, the controls and the sources keep their size
        val standingShort = if (lyingShape) 0f else carStandingShortfall(usableHeight, u.factor)
        val titleOnLeft = autoplayer || steeringWheelOnLeft
        val farFocus = if (lyingShape) Offset(if (titleOnLeft) 0.78f else 0.22f, 0.45f) else Offset(0.5f, 0.25f)
        HiFiBackdrop(tint = tint, coverUrl = coverUrl, glowCenter = farFocus, bottomFade = !lyingShape)
        if (lyingShape) {
            // Shade the title side for contrast with the artwork tint.
            val groundColor = palette.ground
            Box(
                Modifier
                    .fillMaxSize()
                    .drawWithCache {
                        val shade = Brush.horizontalGradient(
                            0f to groundColor.copy(alpha = 0.92f), 0.42f to groundColor.copy(alpha = 0.72f), 0.78f to Color.Transparent,
                            startX = if (titleOnLeft) 0f else size.width,
                            endX = if (titleOnLeft) size.width else 0f
                        )
                        onDrawBehind { drawRect(shade) }
                    }
            )
        }

        // The theme's fixed 24sp line height would not follow the head-unit scale and clip small text:
        // lines follow the (scaled) font instead
        // The car's type is already sized for a glance from the driver's seat and the whole layout is fitted to
        // the screen: Android's "font size" does not grow it, or labels get cut and the dock leaves the screen
        val systemDensity = LocalDensity.current
        val carDensity = remember(systemDensity) {
            Density(systemDensity.density, systemDensity.fontScale.coerceAtMost(CAR_MAX_FONT_SCALE))
        }
        CompositionLocalProvider(
            LocalDensity provides carDensity,
            LocalTextStyle provides LocalTextStyle.current.copy(lineHeight = TextUnit.Unspecified),
            // The words, as in the player: on the cover itself, wherever the cover is (lying, flat, standing)
            LocalCoverWords provides CoverWords(
                lyrics = lyrics?.takeIf { lyricsOpen },
                progress = progress,
                onSeek = onSeek,
                onClose = { lyricsOpen = false }
            )
        ) {
        // "Настроить волну": big enough to hit without aiming. Lying down it opens over the cover column,
        // standing it takes the cover's place — the controls and the sources are never covered
        val tunePanel: @Composable (Modifier, Boolean) -> Unit = { panelModifier, segments ->
            Column(
                panelModifier
                    .clip(RoundedCornerShape(u(30f)))
                    .background(palette.sheetFill.copy(alpha = 0.97f))
                    .border(1.dp, palette.glassBorder, RoundedCornerShape(u(30f)))
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }
                    // Never cut: on a cramped screen the panel scrolls inside its place
                    .verticalScroll(rememberScrollState())
                    .padding(start = u(20f), end = u(18f), top = u(16f), bottom = u(18f))
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.wave_tune_title), color = palette.textPrimary, fontSize = u.sp(28f), fontWeight = FontWeight.ExtraBold, modifier = Modifier.weight(1f))
                    if (!waveTuning.isDefault) {
                        Box(
                            Modifier
                                .size(u(56f))
                                .hifiGlass(CircleShape)
                                .clickable(role = Role.Button) { onWaveTuningChange(WaveTuning()) },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Rounded.RestartAlt, contentDescription = stringResource(R.string.wave_tune_reset), tint = palette.textPrimary, modifier = Modifier.size(u(24f)))
                        }
                        Spacer(Modifier.width(u(10f)))
                    }
                    Box(
                        Modifier
                            .size(u(56f))
                            .hifiGlass(CircleShape)
                            .clickable(role = Role.Button) { tuneOpen = false },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.cd_zakryt), tint = palette.textPrimary, modifier = Modifier.size(u(24f)))
                    }
                }
                WaveTuneChoices(waveTuning, onWaveTuningChange, segments = segments, optionHeight = u(56f), fontSize = u.sp(15f), captionSize = u.sp(14f), gap = u(10f))
            }
        }
        // "Очередь": what plays now and what follows, in rows big enough to hit while parked; a tap plays it
        val queueCaption = listOf(sourceLabel, stringResource(R.string.car_queue_more, russianQuantityString(upcoming.size, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many)))
            .filter { it.isNotBlank() }.joinToString(" · ")
        val queuePanel: @Composable (Modifier) -> Unit = { panelModifier ->
            CarQueuePanel(
                u = u, modifier = panelModifier, caption = queueCaption, current = currentTrack, upcoming = upcoming, loading = upcomingLoading,
                onClick = { queueOpen = false; onUpcomingClick(it) }, onClose = { queueOpen = false }
            )
        }
        // "Скачанные" with the user's own music: in the queue's place
        val downloadsPanel: @Composable (Modifier) -> Unit = { panelModifier ->
            deviceMusic?.let { music ->
                CarDownloadsPanel(
                    u = u, modifier = panelModifier, music = music,
                    onPlayDownloaded = { downloadsOpen = false; onPlayDownloaded() },
                    onPlayDevice = { key -> downloadsOpen = false; onPlayDevice(key) },
                    onClose = { downloadsOpen = false }
                )
            }
        }
        val queueCount = russianQuantityString(upcoming.size, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many)
        // The wave's buttons: in the header on a wide screen, in a row under it on a tall one
        val onWave = active == CarSource.WAVE
        val wavePills: @Composable (Modifier) -> Unit = { pill ->
            val pillHeight = u(56f)
            val pillFont = u.sp(18f)
            // Standing on a phone three pills and more go without icons: each says its whole name
            val pills = (if (trackWaveSeed != null && onWave) 2 else listOf(currentTrack?.let { !it.isRadio && !it.isLocal } == true, onWave).count { it }) +
                listOf(lyrics?.offered == true).count { it }
            val icons = lyingShape || pills < 3 || maxWidth.value / u.factor >= WIDE_STANDING_ROW
            if (trackWaveSeed != null && onWave) {
                WavePill(Icons.Rounded.Waves, stringResource(R.string.wave_back_to_mine), modifier = pill, showIcon = icons, active = false, height = pillHeight, fontSize = pillFont, onClick = onBackToMyWave)
                WavePill(Icons.Rounded.Tune, stringResource(R.string.wave_tune_short), modifier = pill, showIcon = icons, active = !waveTuning.isDefault, height = pillHeight, fontSize = pillFont,
                    onClick = openTune, description = stringResource(R.string.wave_tune_title))
            } else {
                currentTrack?.takeIf { !it.isRadio && !it.isLocal }?.let { track ->
                    WavePill(Icons.Rounded.Waves, stringResource(R.string.wave_by_track), modifier = pill, showIcon = icons, active = false, height = pillHeight, fontSize = pillFont, onClick = { onTrackWave(track) })
                }
                if (onWave) {
                    val summary = waveTuningSummary(waveTuning)
                    WavePill(Icons.Rounded.Tune, summary ?: stringResource(R.string.wave_tune_short), modifier = pill, showIcon = icons, active = summary != null, height = pillHeight, fontSize = pillFont,
                        onClick = openTune, description = summary?.let { stringResource(R.string.wave_tune_cd, it) } ?: stringResource(R.string.wave_tune_title))
                    if (!waveTuning.isDefault) {
                        CarHeaderIconPill(
                            icon = Icons.Rounded.RestartAlt,
                            description = stringResource(R.string.wave_tune_reset),
                            active = false,
                            size = pillHeight,
                            onClick = { onWaveTuningChange(WaveTuning()) }
                        )
                    }
                }
            }
            if (lyrics?.offered == true) {
                WavePill(
                    Icons.Rounded.Lyrics, stringResource(R.string.lyrics_short), modifier = pill, showIcon = icons, active = lyricsOpen, height = pillHeight, fontSize = pillFont,
                    description = stringResource(if (lyricsOpen) R.string.lyrics_hide else R.string.lyrics_show),
                    onClick = {
                        val opening = !lyricsOpen
                        closeAllPanels()
                        lyricsOpen = opening
                    }
                )
            }
        }
        val compactWaveIcons: @Composable () -> Unit = {
            val iconBtnSize = u(46f)
            if (trackWaveSeed != null && onWave) {
                CarHeaderIconPill(
                    icon = Icons.Rounded.Waves,
                    description = stringResource(R.string.wave_back_to_mine),
                    active = true,
                    size = iconBtnSize,
                    onClick = onBackToMyWave
                )
            } else {
                currentTrack?.takeIf { !it.isRadio && !it.isLocal }?.let { track ->
                    CarHeaderIconPill(
                        icon = Icons.Rounded.Waves,
                        description = stringResource(R.string.wave_by_track),
                        active = false,
                        size = iconBtnSize,
                        onClick = { onTrackWave(track) }
                    )
                }
            }
            if (onWave) {
                val summary = waveTuningSummary(waveTuning)
                CarHeaderIconPill(
                    icon = Icons.Rounded.Tune,
                    description = summary?.let { stringResource(R.string.wave_tune_cd, it) } ?: stringResource(R.string.wave_tune_title),
                    active = summary != null,
                    size = iconBtnSize,
                    onClick = openTune
                )
                if (!waveTuning.isDefault) {
                    CarHeaderIconPill(
                        icon = Icons.Rounded.RestartAlt,
                        description = stringResource(R.string.wave_tune_reset),
                        active = false,
                        size = iconBtnSize,
                        onClick = { onWaveTuningChange(WaveTuning()) }
                    )
                }
            }
            if (lyrics?.offered == true) {
                CarHeaderIconPill(
                    icon = Icons.Rounded.Lyrics,
                    description = stringResource(if (lyricsOpen) R.string.lyrics_hide else R.string.lyrics_show),
                    active = lyricsOpen,
                    size = iconBtnSize,
                    onClick = {
                        val opening = !lyricsOpen
                        closeAllPanels()
                        lyricsOpen = opening
                    }
                )
            }
        }
        if (autoplayer) {
            val simplifiedSources = listOfNotNull(
                searchItem.takeIf { onOpenSearch != null },
                libraryItem.takeIf { onOpenLibrary != null },
                DockItem(CarSource.WAVE, Icons.Rounded.Waves, stringResource(R.string.car_source_wave), onClick = onSelectMyWave),
                DockItem(CarSource.LIKED, Icons.Rounded.Favorite, stringResource(R.string.car_source_liked), onClick = onPlayFavorites),
                DockItem(CarSource.RADIO, Icons.Rounded.Radio, stringResource(R.string.car_source_radio), onClick = onPlayRadio),
                DockItem(CarSource.HITS, Icons.AutoMirrored.Rounded.TrendingUp, stringResource(R.string.car_source_hits), onClick = onPlayHits),
                DockItem(CarSource.DOWNLOADED, Icons.Rounded.DownloadDone, stringResource(R.string.car_source_downloaded)) {
                    if (deviceMusic?.opensPanel == true) {
                        playlistBrowserOpen = false
                        tuneOpen = false
                        queueOpen = false
                        lyricsOpen = false
                        downloadsOpen = true
                    } else {
                        onPlayDownloaded()
                    }
                }
            )
            val panel: (@Composable (Modifier) -> Unit)? = when {
                tuneOpen -> { modifier -> tunePanel(modifier, true) }
                queueOpen -> queuePanel
                downloadsOpen -> downloadsPanel
                stationsOpen && radio != null -> { modifier ->
                    CarStationsPanel(u, radio, modifier, onClose = { stationsOpen = false })
                }
                playlistsOpen && playlists != null && currentTrack != null -> { modifier ->
                    CarPlaylistsPanel(u, playlists, currentTrack, modifier, onClose = { playlistsOpen = false })
                }
                playlistBrowserOpen && playlistBrowser != null -> { modifier ->
                    CarPlaylistBrowserPanel(u, playlistBrowser, modifier, onClose = { playlistBrowserOpen = false })
                }
                else -> null
            }
            AutoPlayerScreen(
                landscape = lyingShape,
                track = currentTrack,
                isPlaying = isPlaying,
                isBuffering = isBuffering,
                progress = displayedProgress,
                durationMs = durationMs,
                onSeek = onSeek,
                onPlayPause = playPause,
                onPrev = onPrevClick,
                onNext = onNextClick,
                onLike = currentTrack?.takeUnless { it.isLocal }?.let { track -> { onToggleLike(track) } },
                isLiked = isLiked,
                onDislike = currentTrack?.takeUnless { it.isLocal || it.isRadio }?.let { track -> { onDislikeClick(track) } },
                onAddToPlaylist = togglePlaylists.takeIf { canAdd },
                onOpenPlaylists = openPlaylistBrowser.takeIf { canBrowsePlaylists },
                onOpenQueue = openQueue.takeUnless { isRadio || currentTrack == null },
                onOpenStations = openStations.takeIf { isRadio && radio != null },
                onOpenSettings = onOpenSettings,
                onExit = onExit,
                sources = simplifiedSources,
                onTuneWave = openTune.takeIf { onWave },
                onShuffle = onToggleShuffle.takeIf { currentTrack != null && showRepeatAndShuffle },
                shuffled = shuffled,
                repeatMode = repeatMode,
                onSetRepeatMode = onSetRepeatMode.takeIf { currentTrack != null && !isRadio },
                panel = panel,
                onClosePanel = {
                    tuneOpen = false
                    queueOpen = false
                    downloadsOpen = false
                    stationsOpen = false
                    playlistsOpen = false
                    playlistBrowserOpen = false
                }
            )
            return@CompositionLocalProvider
        }
        Box(Modifier.fillMaxSize().hiddenUnder(tuneOpen)) {
        if (strip) CarStrip(
            u = u, track = currentTrack, sourceLabel = sourceLabel, isPlaying = isPlaying, isLiked = isLiked,
            ringMode = ringMode, fraction = fraction, progress = displayedProgress, durationMs = durationMs, isRadio = isRadio,
            onPlayPause = playPause, onPrev = onPrevClick, onNext = onNextClick,
            onLike = { currentTrack?.let(onToggleLike) }, onDislike = { currentTrack?.let(onDislikeClick) },
            sources = sources, active = active, onSeek = onSeek,
            onOpenSettings = onOpenSettings, onVoiceSearch = onVoiceSearch, steeringWheelOnLeft = steeringWheelOnLeft,
            onCoverClick = { if (isRadio && radio != null) openStations() else if (!isRadio) openQueue() },
            coverDescription = stringResource(if (isRadio) R.string.car_stations else R.string.cd_ochered),
            onAddToPlaylist = togglePlaylists.takeIf { canAdd }, playlistsOpen = playlistsOpen,
            repeatMode = repeatMode, onCycleRepeat = onCycleRepeat,
            shuffled = shuffled, onToggleShuffle = onToggleShuffle,
            showRepeatAndShuffle = showRepeatAndShuffle,
            onShare = currentTrack?.takeIf { !it.isRadio && !it.isLocal }?.let { tr -> onShareClick?.let { share -> { share(tr) } } },
            onQualityClick = onQualityClick,
            panelOpen = queueOpen || downloadsOpen || stationsOpen || playlistsOpen
        ) else Column(Modifier.fillMaxSize().windowInsetsPadding(carBarInsets)) {
            // Standing/split compacts wave controls into row 1 so cover keeps height and bottom dock never clips
            CarHeader(
                u, showClock,
                pills = if (lyingShape) ({ wavePills(Modifier) }) else compactWaveIcons,
                onOpenSettings = onOpenSettings, onVoiceSearch = onVoiceSearch, grow = headerGrow,
                showCaption = lyingShape || (onOpenSettings == null && onVoiceSearch == null),
                compact = !lyingShape,
                showLinkBadge = lyingShape || usableWidth >= 420.dp,
                showClockDate = lyingShape || usableWidth >= 400.dp
            )
            if (lyingShape) BoxWithConstraints(
                Modifier
                    .fillMaxSize()
                    .padding(start = u(48f), end = u(40f), bottom = u(28f))
            ) {
                val roomWidth = maxWidth.value / u.factor
                val roomHeight = maxHeight.value / u.factor
                // The layout is chosen for a room that held for a moment. Another app coming over and going, a bar
                // showing for an instant, left a room just too small for an instant: the screen switched to two
                // columns and stayed so (1.14.10, a head unit with a panel on the left). Manual layout toggles settle
                // immediately without waiting for resize hysteresis.
                LaunchedEffect(roomWidth, roomHeight, layout) {
                    val layoutChanged = wideShown.lastLayout != null && wideShown.lastLayout != layout
                    val nextWide = CarWide.layout(roomWidth, roomHeight, layout, wideShown.wide) != null
                    val expanding = wideShown.wide == false && nextWide
                    if (wideShown.wide != null && !layoutChanged && !expanding) delay(CarWide.SETTLE_MS)
                    wideShown.lastLayout = layout
                    wideShown.wide = nextWide
                }
                val wide = when (wideShown.wide) {
                    null -> CarWide.layout(roomWidth, roomHeight, layout, null)
                    // Three columns while a new room settles: as the room allows, squeezed if need be
                    true -> CarWide.layout(roomWidth, roomHeight, layout, true) ?: CarWide.layout(roomWidth, roomHeight, CarLayout.THREE)
                    false -> null
                }
                LaunchedEffect(wide != null) { if (wide != null) queueOpen = false }
                val twoColDriverWidth = carDriverWidth(roomWidth, controlsGrow)
                val lyingPanelWidth = (wide?.let { u(it.cover) } ?: androidx.compose.ui.unit.min(u(500f), (maxWidth - u(twoColDriverWidth + LYING_GAP)).coerceAtLeast(0.dp))).coerceAtLeast(minOf(u(360f), maxWidth))
                if (wide != null) {
                    // A flat head unit: the player, the next tracks with the sources, the cover as tall as the row
                    val big = Scale(u.factor * wide.driverScale)
                    val driver: @Composable () -> Unit = {
                        DriverPanel(
                            u = big, track = currentTrack, sourceLabel = sourceLabel, isPlaying = isPlaying, isLiked = isLiked,
                            ringMode = ringMode, fraction = fraction, progress = displayedProgress, durationMs = durationMs, isRadio = isRadio,
                            onPlayPause = playPause, onPrev = onPrevClick, onNext = onNextClick,
                            onLike = { currentTrack?.let(onToggleLike) }, onDislike = { currentTrack?.let(onDislikeClick) },
                            sources = sources, active = active, onSeek = onSeek,
                            modifier = Modifier.width(big(CarWide.DRIVER_WIDTH)).fillMaxHeight(),
                            showDock = false,
                            onAddToPlaylist = togglePlaylists.takeIf { canAdd }, playlistsOpen = playlistsOpen, controlsGrow = controlsGrow,
                            repeatMode = repeatMode, onCycleRepeat = onCycleRepeat,
                            shuffled = shuffled, onToggleShuffle = onToggleShuffle,
                            showRepeatAndShuffle = showRepeatAndShuffle,
                            onShare = currentTrack?.takeIf { !it.isRadio && !it.isLocal }?.let { tr -> onShareClick?.let { share -> { share(tr) } } },
                            onQualityClick = onQualityClick
                        )
                    }
                    val middle: @Composable () -> Unit = {
                        Column(Modifier.width(u(wide.middle)).fillMaxHeight()) {
                            if (isRadio && radio != null) {
                                CarStationsList(u, radio, Modifier.weight(1f).fillMaxWidth())
                            } else if (isRadio) {
                                Spacer(Modifier.weight(1f))
                            } else {
                                CarNextList(
                                    u = u, modifier = Modifier.weight(1f).fillMaxWidth(), caption = nextCaption, count = queueCount,
                                    current = currentTrack, upcoming = upcoming, loading = upcomingLoading, onClick = onUpcomingClick
                                )
                            }
                            Spacer(Modifier.height(u(14f)))
                            Dock(u, sources, active, compact = false, narrow = true)
                        }
                    }
                    val cover: @Composable () -> Unit = {
                        val farAlpha by androidx.compose.animation.core.animateFloatAsState(if (panelOpen && !queueOpen) 0f else 1f, HiFiMotion.standard(), label = "car_far_wide")
                        // Faded under a panel: out of reach for touch and for the screen reader too
                        CarCover(u, currentTrack, Modifier.size(u(wide.cover)).graphicsLayer { alpha = farAlpha }.hiddenUnder(panelOpen && !queueOpen))
                    }
                    Row(
                        Modifier.fillMaxSize(),
                        horizontalArrangement = Arrangement.spacedBy(u(CarWide.GAP)),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (steeringWheelOnLeft) { driver(); middle(); cover() } else { cover(); middle(); driver() }
                    }
                } else Row(
                    Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(u(40f))
                ) {
                    val driver: @Composable () -> Unit = {
                        DriverPanel(
                            u = u, track = currentTrack, sourceLabel = sourceLabel, isPlaying = isPlaying, isLiked = isLiked,
                            ringMode = ringMode, fraction = fraction, progress = displayedProgress, durationMs = durationMs, isRadio = isRadio,
                            onPlayPause = playPause, onPrev = onPrevClick, onNext = onNextClick,
                            onLike = { currentTrack?.let(onToggleLike) }, onDislike = { currentTrack?.let(onDislikeClick) },
                            sources = sources, active = active, onSeek = onSeek,
                            // Keep driver column width stable when opening panels so Lixiang / wide head units never jump
                            modifier = Modifier.width(u(twoColDriverWidth)).fillMaxHeight(),
                            onAddToPlaylist = togglePlaylists.takeIf { canAdd }, playlistsOpen = playlistsOpen, controlsGrow = controlsGrow,
                            repeatMode = repeatMode, onCycleRepeat = onCycleRepeat,
                            shuffled = shuffled, onToggleShuffle = onToggleShuffle,
                            showRepeatAndShuffle = showRepeatAndShuffle,
                            onShare = currentTrack?.takeIf { !it.isRadio && !it.isLocal }?.let { tr -> onShareClick?.let { share -> { share(tr) } } },
                            onQualityClick = onQualityClick
                        )
                    }
                    // The cover alone, and under it the covers of what comes next: nothing lies on the cover
                    val far: @Composable () -> Unit = {
                        // "Настроить волну" opens over this column: it fades away, so nothing peeks from under the panel
                        val farAlpha by androidx.compose.animation.core.animateFloatAsState(if (panelOpen) 0f else 1f, HiFiMotion.standard(), label = "car_far")
                        // Faded under a panel: its «Очередь» or «Станции» out of reach for touch and the screen reader
                        Box(Modifier.weight(1f).fillMaxHeight().graphicsLayer { alpha = farAlpha }.hiddenUnder(panelOpen), contentAlignment = Alignment.Center) {
                            if (isRadio && radio != null) {
                                Column(
                                    Modifier.fillMaxSize(),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(u(18f), Alignment.CenterVertically)
                                ) {
                                    CarCover(
                                        u, currentTrack,
                                        Modifier
                                            .weight(1f, fill = false)
                                            .sizeIn(maxWidth = u(500f), maxHeight = u(500f))
                                            .aspectRatio(1f, matchHeightConstraintsFirst = true)
                                    )
                                    StationsPill(u, radio.favourites.size, onClick = openStations)
                                }
                            } else if (isRadio) {
                                CarCover(
                                    u, currentTrack,
                                    Modifier.sizeIn(maxWidth = u(500f), maxHeight = u(500f)).aspectRatio(1f, matchHeightConstraintsFirst = true)
                                )
                            } else if (withQueue) {
                                Column(
                                    Modifier.fillMaxSize(),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(u(18f), Alignment.CenterVertically)
                                ) {
                                    // As big as the column allows (500), less only when the button would not fit
                                    CarCover(
                                        u, currentTrack,
                                        Modifier
                                            .weight(1f, fill = false)
                                            .sizeIn(maxWidth = u(500f), maxHeight = u(500f))
                                            .aspectRatio(1f, matchHeightConstraintsFirst = true)
                                    )
                                    QueuePill(u, queueCount, onClick = openQueue)
                                }
                            } else {
                                Column(
                                    Modifier.fillMaxSize(),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(u(18f), Alignment.CenterVertically)
                                ) {
                                    // Gets what the row leaves, never more than 400: the row is measured first
                                    CarCover(
                                        u, currentTrack,
                                        Modifier
                                            .weight(1f, fill = false)
                                            .sizeIn(maxWidth = u(400f), maxHeight = u(400f))
                                            .aspectRatio(1f, matchHeightConstraintsFirst = true)
                                    )
                                    // Four small covers exactly as wide as the cover at its full size
                                    NextRow(u, nextCaption, upcoming, upcomingLoading, maxCard = u(88f), gap = u(16f), maxWidth = u(400f), onClick = onUpcomingClick, onCaptionClick = openQueue)
                                }
                            }
                        }
                    }
                    if (steeringWheelOnLeft) { driver(); far() } else { far(); driver() }
                }
                val lyingPanelModifier = Modifier
                    .align(if (steeringWheelOnLeft) Alignment.CenterEnd else Alignment.CenterStart)
                    .padding(vertical = u(8f))
                    .width(lyingPanelWidth)
                    .wrapContentHeight()
                    .heightIn(max = (maxHeight - u(16f)).coerceAtLeast(0.dp))
                    .onGloballyPositioned { activePanelCoords = it }
                when {
                    queueOpen && lying && wide == null -> queuePanel(lyingPanelModifier)
                    downloadsOpen && lying -> downloadsPanel(lyingPanelModifier)
                    playlists != null && playlistsOpen && lying && currentTrack != null ->
                        CarPlaylistsPanel(u, playlists, currentTrack, lyingPanelModifier, onClose = { playlistsOpen = false })
                    stationsOpen && lying && radio != null ->
                        CarStationsPanel(u, radio, lyingPanelModifier, onClose = { stationsOpen = false })
                }
            } else if (panelOpen) {
                Column(
                    Modifier.fillMaxSize().padding(horizontal = u(24f)).padding(bottom = u(20f)),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // An open panel fits its content cleanly in the middle of the room above the controls
                    val overlay = true
                    Crossfade(
                        targetState = when {
                            queueOpen -> 2
                            downloadsOpen -> 3
                            stationsOpen -> 5
                            playlistsOpen -> 6
                            else -> 0
                        },
                        modifier = Modifier.widthIn(max = u(600f)).fillMaxWidth().weight(1f),
                        label = "car_panel"
                    ) { open ->
                        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            val standingPanelMod = Modifier
                                .fillMaxWidth()
                                .wrapContentHeight()
                                .heightIn(max = maxHeight)
                                .onGloballyPositioned { activePanelCoords = it }
                            when (open) {
                                2 -> queuePanel(standingPanelMod)
                                3 -> downloadsPanel(standingPanelMod)
                                5 -> radio?.let { CarStationsPanel(u, it, standingPanelMod, onClose = { stationsOpen = false }) }
                                6 -> if (playlists != null && currentTrack != null) {
                                    CarPlaylistsPanel(u, playlists, currentTrack, standingPanelMod, onClose = { playlistsOpen = false })
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(u(14f)))
                    DriverPanel(
                        u = u, track = currentTrack, sourceLabel = sourceLabel, isPlaying = isPlaying, isLiked = isLiked,
                        ringMode = ringMode, fraction = fraction, progress = displayedProgress, durationMs = durationMs, isRadio = isRadio,
                        onPlayPause = playPause, onPrev = onPrevClick, onNext = onNextClick,
                        onLike = { currentTrack?.let(onToggleLike) }, onDislike = { currentTrack?.let(onDislikeClick) },
                        sources = sources, active = active, onSeek = onSeek,
                        modifier = Modifier.widthIn(max = u(560f * controlsGrow)).fillMaxWidth(),
                        showUpper = !overlay,
                        compactDock = true,
                        onAddToPlaylist = togglePlaylists.takeIf { canAdd }, playlistsOpen = playlistsOpen, controlsGrow = controlsGrow,
                        repeatMode = repeatMode, onCycleRepeat = onCycleRepeat,
                        shuffled = shuffled, onToggleShuffle = onToggleShuffle,
                        showRepeatAndShuffle = showRepeatAndShuffle,
                        onShare = currentTrack?.takeIf { !it.isRadio && !it.isLocal }?.let { tr -> onShareClick?.let { share -> { share(tr) } } },
                        onQualityClick = onQualityClick,
                        beforeDock = when {
                            isRadio && radio != null && !stationsOpen -> { { Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { StationsPill(u, radio.favourites.size, onClick = openStations) } } }
                            else -> null
                        }
                    )
                }
            } else {
                // Measure DriverPanel first at natural unshrunk height (prevents GaugeFirst scaleX/Y layer clipping on buttons
                // and preserves two-row reaction fallback on narrow scaled splits), then give remaining room up to 48% to CarCover (#6).
                val capCoverDp = carStandingMaxCoverDp(usableWidth, usableHeight)
                val minCoverDp = u(STANDING_MIN_COVER)
                val spacerDp = u(14f)
                val driverMaxW = u(560f * controlsGrow)
                val beforeDockSlot: (@Composable () -> Unit)? = when {
                    isRadio && radio != null -> { { Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { StationsPill(u, radio.favourites.size, onClick = openStations) } } }
                    isRadio -> null
                    withQueue || usableWidth < 340.dp || standingShort > 120f -> { { Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { QueuePill(u, queueCount, onClick = openQueue) } } }
                    else -> { { NextRow(u, nextCaption, upcoming, upcomingLoading, maxCard = u(124f), gap = u(16f), onClick = onUpcomingClick, onCaptionClick = openQueue) } }
                }
                val standingDriver: @Composable (Boolean) -> Unit = { fitBounds ->
                    DriverPanel(
                        u = u, track = currentTrack, sourceLabel = sourceLabel, isPlaying = isPlaying, isLiked = isLiked,
                        ringMode = ringMode, fraction = fraction, progress = progress, durationMs = durationMs, isRadio = isRadio,
                        onPlayPause = playPause, onPrev = onPrevClick, onNext = onNextClick,
                        onLike = { currentTrack?.let(onToggleLike) }, onDislike = { currentTrack?.let(onDislikeClick) },
                        sources = sources, active = active, onSeek = onSeek,
                        modifier = Modifier.fillMaxWidth(),
                        showUpper = true,
                        stretchUpper = false,
                        fitUpperToBounds = fitBounds,
                        compactDock = true,
                        onAddToPlaylist = togglePlaylists.takeIf { canAdd }, playlistsOpen = playlistsOpen, controlsGrow = controlsGrow,
                        repeatMode = repeatMode, onCycleRepeat = onCycleRepeat,
                        shuffled = shuffled, onToggleShuffle = onToggleShuffle,
                        showRepeatAndShuffle = showRepeatAndShuffle,
                        onShare = currentTrack?.takeIf { !it.isRadio && !it.isLocal }?.let { tr -> onShareClick?.let { share -> { share(tr) } } },
                        onQualityClick = onQualityClick,
                        beforeDock = beforeDockSlot
                    )
                }
                SubcomposeLayout(
                    Modifier.fillMaxSize().padding(horizontal = u(28f)).padding(bottom = u(24f))
                ) { constraints ->
                    val maxW = constraints.maxWidth
                    val maxH = constraints.maxHeight
                    val driverW = minOf(maxW, driverMaxW.roundToPx()).coerceAtLeast(0)
                    val bounded = maxH > 0 && constraints.hasBoundedHeight
                    val driverMeasureConstraints = Constraints(
                        minWidth = driverW,
                        maxWidth = driverW,
                        minHeight = 0,
                        maxHeight = if (bounded) maxH else Constraints.Infinity
                    )
                    val driverPlaceables = subcompose("driver") { standingDriver(bounded) }.map { it.measure(driverMeasureConstraints) }
                    val driverH = driverPlaceables.sumOf { it.height }
                    val spacerPx = spacerDp.roundToPx()
                    val availForCoverPx = (maxH - driverH - spacerPx).coerceAtLeast(0)
                    val capCoverPx = capCoverDp.roundToPx()
                    val minCoverPx = minCoverDp.roundToPx()
                    val finalCoverPx = minOf(capCoverPx, availForCoverPx).let { if (it < minCoverPx) 0 else it }
                    val coverPlaceables = if (finalCoverPx > 0) {
                        val coverConstraints = Constraints.fixed(finalCoverPx, finalCoverPx)
                        subcompose("cover") {
                            CarCover(u, currentTrack, Modifier.fillMaxSize())
                        }.map { it.measure(coverConstraints) }
                    } else {
                        emptyList()
                    }
                    layout(maxW, maxH) {
                        val driverX = (maxW - driverW) / 2
                        val driverY = (maxH - driverH).coerceAtLeast(0)
                        if (finalCoverPx > 0) {
                            val topZoneH = (driverY - spacerPx).coerceAtLeast(finalCoverPx)
                            val coverX = (maxW - finalCoverPx) / 2
                            val coverY = (topZoneH - finalCoverPx) / 2
                            coverPlaceables.forEach { it.placeRelative(coverX, coverY) }
                        }
                        var y = driverY
                        driverPlaceables.forEach {
                            it.placeRelative(driverX, y)
                            y += it.height
                        }
                    }
                }
            }
        }
        // The strip: a panel over the title and the cover, the controls beside it stay free
        if (stripPanel) {
            BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(carBarInsets).padding(horizontal = u(STRIP_SIDE), vertical = u(16f))) {
                val panelWidth = (maxWidth - u(56f + 28f + STRIP_CONTROLS + 28f)).coerceIn(0.dp, maxWidth)
                val contentH = u(STRIP_ROW + 20f + 96f)
                val topOffset = ((maxHeight - contentH) / 2f).coerceAtLeast(0.dp)
                val maxPanelH = (maxHeight - u(20f + 96f)).coerceAtLeast(0.dp)
                // The row's height only, aligned with CarStrip's centered upper row so the dock underneath stays free
                val panelModifier = Modifier
                    .align(if (steeringWheelOnLeft) Alignment.TopEnd else Alignment.TopStart)
                    .padding(top = topOffset)
                    .width(panelWidth)
                    .height(minOf(u(STRIP_ROW), maxPanelH))
                    .onGloballyPositioned { activePanelCoords = it }
                when {
                    queueOpen -> queuePanel(panelModifier)
                    downloadsOpen -> downloadsPanel(panelModifier)
                    stationsOpen && radio != null -> CarStationsPanel(u, radio, panelModifier, onClose = { stationsOpen = false })
                    playlistsOpen && playlists != null && currentTrack != null ->
                        CarPlaylistsPanel(u, playlists, currentTrack, panelModifier, onClose = { playlistsOpen = false })
                }
            }
        }
        }
        // Uniform centered compact modal window for "Настроить волну" across portrait, landscape, and splits
        if (tuneOpen) {
            val tuneVisible = remember { MutableTransitionState(false).apply { targetState = true } }
            BoxWithConstraints(
                Modifier
                    .fillMaxSize()
                    .background(palette.scrim)
                    .windowInsetsPadding(carBarInsets),
                contentAlignment = Alignment.Center
            ) {
                val veryNarrow = maxWidth < 380.dp
                val hPad = if (veryNarrow) u(8f) else u(20f)
                val vPad = if (veryNarrow) u(8f) else u(16f)
                val maxTuneHeight = ((maxHeight - vPad * 2) * 0.94f).coerceAtLeast(200.dp)
                val availW = (maxWidth - hPad * 2).coerceAtLeast(180.dp)
                val cardMaxWidth = if (veryNarrow) availW else minOf(availW * 0.92f, u(560f))
                AnimatedVisibility(
                    visibleState = tuneVisible,
                    enter = HiFiMotion.windowEnter(),
                    modifier = Modifier.padding(horizontal = hPad, vertical = vPad)
                ) {
                    tunePanel(
                        Modifier
                            .testTag("car_tune_window")
                            .widthIn(max = cardMaxWidth)
                            .fillMaxWidth()
                            .wrapContentHeight()
                            .heightIn(max = maxTuneHeight)
                            .animateContentSize(HiFiMotion.windowSize())
                            .onGloballyPositioned { activePanelCoords = it },
                        cardMaxWidth >= u(460f)
                    )
                }
            }
        }
        }
    }
}

/**
 * Whether «В авто» can have three columns on a screen of [width] × [height] dp lying (the settings offer the
 * choice only then): the header and the margins taken off as on the car screen.
 */
fun carWidePossible(width: Dp, height: Dp): Boolean {
    val s = carScaleOf(width, height, isLandscape = true)
    return CarWide.possible(width.value / s - CAR_SIDE_MARGINS, height.value / s - CAR_HEADER_AND_BOTTOM)
}

/** Lying: 48 + 40 at the sides; the header (22 + 58 + 10) and 28 at the bottom. */
private const val CAR_SIDE_MARGINS = 88f
private const val CAR_HEADER_AND_BOTTOM = 118f

/** The cover column under an open panel: no semantics, no touches (the panel lies over it, faded out). */
private fun Modifier.hiddenUnder(panel: Boolean): Modifier =
    if (panel) clearAndSetSemantics { }.pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() } } }
    else this

/** What the screen showed last, wide or not: «Авто» holds it near the edge ([CarWide.HOLD]). */
/** Whether three columns are on screen (null before the first choice): changed only for a room that held. */
private class WideShown {
    var wide by mutableStateOf<Boolean?>(null)
    var lastLayout by mutableStateOf<CarLayout?>(null)
}

/**
 * The player's column lying in two columns, in the design's units: the controls' [grow] times its 652, as far as the
 * room ([roomWidth]) leaves the cover's column its least ([LYING_MIN_FAR]). Pure; unit-tested.
 */
internal fun carDriverWidth(roomWidth: Float, grow: Float): Float =
    (DRIVER_COLUMN * grow).coerceAtMost(roomWidth - LYING_GAP - LYING_MIN_FAR).coerceAtLeast(DRIVER_COLUMN)

/**
 * The height the standing controls take beyond their design's in a window [widthUnits] wide, grown up to [grow]: in
 * one row of five as the width allows, or in two (the three over like and dislike) where that makes them clearly
 * bigger — as [GaugeCluster] lays them out. The cover gives it. Pure; unit-tested.
 */
internal fun carStandingGaugeExtra(widthUnits: Float, grow: Float): Float {
    val room = widthUnits - 2 * STANDING_SIDE
    val five = (room / STANDING_GAUGE_WIDTH).coerceIn(1f, maxOf(1f, grow))
    val three = (room / STANDING_THREE_WIDTH).coerceIn(1f, maxOf(1f, grow))
    return if (three >= five * GAUGE_TWO_ROWS_GAIN) STANDING_GAUGE_HEIGHT * (three - 1f) + STANDING_SECOND_ROW * three
    else STANDING_GAUGE_HEIGHT * (five - 1f)
}

internal const val DRIVER_COLUMN = 652f
private const val LYING_GAP = 40f
private const val LYING_MIN_FAR = 400f
private const val STANDING_SIDE = 28f

/** The five standing at their least gaps (60 + 80 + 196 + 80 + 60 + 4 × 12), the three (80 + 196 + 80 + 2 × 12), their row's height, and the second row (like and dislike) with its gap. */
private const val STANDING_GAUGE_WIDTH = 524f
private const val STANDING_THREE_WIDTH = 380f
private const val STANDING_SECOND_ROW = 72f
internal const val STANDING_GAUGE_HEIGHT = 200f

/**
 * Lying in «В авто»: a lying window at least [CAR_LYING_MIN_ASPECT] times as wide as high, holding the lying
 * layout down to [CAR_LYING_LEAVE_ASPECT] so dragging a split divider near the edge does not flicker. Pure; unit-tested.
 */
internal fun carLyingShape(
    windowLying: Boolean,
    usableWidth: Dp,
    usableHeight: Dp,
    wasLying: Boolean = false
): Boolean {
    if (usableWidth <= 0.dp || usableHeight <= 0.dp) return windowLying
    val threshold = if (wasLying) CAR_LYING_LEAVE_ASPECT else CAR_LYING_MIN_ASPECT
    return usableWidth / usableHeight >= threshold
}

/** Enter lying 2-column mode from 1.15:1 (60/40 Changan, 50/50 1920×720); leave below 1.08:1. */
internal const val CAR_LYING_MIN_ASPECT = 1.15f
internal const val CAR_LYING_LEAVE_ASPECT = 1.08f

/** Caps header button growth so the header row never clips or overwhelms a compact split window. */
internal fun carHeaderGrow(controlsGrow: Float, usableHeight: Dp, factor: Float): Float {
    val clamped = controlsGrow.coerceIn(1f, HEADER_MAX_GROW)
    if (factor <= 0f || usableHeight <= 0.dp) return clamped
    val maxUnits = usableHeight.value * CAR_HEADER_MAX_HEIGHT_SHARE / factor
    val byHeight = ((maxUnits - CAR_HEADER_VERTICAL_PADDING) / CAR_HEADER_BUTTON_SIZE).coerceIn(1f, HEADER_MAX_GROW)
    return minOf(clamped, byHeight)
}

private const val CAR_HEADER_MAX_HEIGHT_SHARE = 0.24f
private const val CAR_HEADER_VERTICAL_PADDING = 32f
private const val CAR_HEADER_BUTTON_SIZE = 56f

/**
 * The scale of the 1280×720 (lying) or 600×1200 (standing) design on this screen: by what the system bars leave on
 * every side ([usableWidth] and [usableHeight]). Lying, it used the whole height: a head unit's own status bar above
 * the app left the design short, and the source dock at the bottom got squeezed. Pure; unit-tested.
 */
internal fun carScaleOf(usableWidth: Dp, usableHeight: Dp, isLandscape: Boolean, interfaceScale: Float = 1f): Float {
    val s = if (isLandscape) minOf(usableWidth / 1280.dp, usableHeight / 720.dp) else carStandingScaleOf(usableWidth, usableHeight, interfaceScale)
    // No floor above what fits: «В авто» is as big as its window, whatever the interface scale. A floor of 0.55 (in
    // dp) held the design bigger than a window that the scale had made small in dp; the title and the controls
    // were then squeezed to fit while the sources kept their size — the higher the scale, the smaller the buttons
    // (Geely Monjaro at 150 %, Carlinkit, 1.14.12)
    return s.coerceIn(CAR_MIN_SCALE, 2f)
}

/**
 * Standing: the whole design while it comes out big enough to hit at a glance. In a window much less tall than the
 * design (half of a lying 1024×600 unit beside a navigator: 507×600, a phone's half in split screen) it came out
 * at half size, the buttons 32 dp and over each other; there the cover gives up its height (down to none) and the
 * panels theirs (down to two rows) for bigger controls, up to [STANDING_COMFORT].
 */
internal fun carStandingScaleOf(usableWidth: Dp, usableHeight: Dp, interfaceScale: Float = 1f): Float {
    // Comfortable by the screen's own dp: the interface scale makes the window's dp fewer, not the screen smaller,
    // and «В авто» stays the same whatever the scale
    val comfort = STANDING_COMFORT / interfaceScale.coerceAtLeast(0.1f)
    val whole = minOf(usableWidth / 600.dp, usableHeight / STANDING_DESIGN_HEIGHT.dp)
    if (whole >= comfort) return whole
    // The cover gives up all its height: everything else as big as the window lets it, capped at comfort
    val squeezed = minOf(comfort, minOf(usableWidth / 600.dp, usableHeight / STANDING_SQUEEZED_HEIGHT.dp))
    return maxOf(whole, squeezed)
}

/** The interface scale the app put over the system's density (Settings → «Масштаб интерфейса»), 1 — none. */
@Composable
internal fun currentInterfaceScale(): Float = com.korenskoy.yandexmusic.utils.LocalInterfaceScale.current

/** The scale at which the standing controls are big enough (the header's 56-unit buttons 42 dp): no squeezing above. */
private const val STANDING_COMFORT = 0.75f

/** The standing design with its cover given up (400 less); a panel opened in its place takes from the controls. */
private const val STANDING_SQUEEZED_HEIGHT = 800f

/** Only a guard against a window of nothing: anything real fits by [carScaleOf] itself. */
private const val CAR_MIN_SCALE = 0.15f

/**
 * How high the source dock reaches from the bottom of the car screen above the navigation bar, plus a gap:
 * a message placed over this never covers the sources. Lying: 28 + 96 + 12; standing: 24 + 88 + 12.
 */
fun carDockClearance(usableWidth: Dp, usableHeight: Dp, isLandscape: Boolean, interfaceScale: Float = 1f): Dp {
    val lying = carLyingShape(isLandscape, usableWidth, usableHeight)
    // The strip: its dock at the bottom, 16 under it
    if (lying && carStripOf(usableWidth, usableHeight, wasStrip = false)) return ((16f + 96f + 12f) * carStripScaleOf(usableWidth, usableHeight)).dp
    val s = carScaleOf(usableWidth, usableHeight, lying, interfaceScale)
    return ((if (lying) 136f else 124f) * s).dp
}

/** The standing design's height, in its units: matches Stage 0 layout_math.js so split windows keep a rich cover. */
private const val STANDING_DESIGN_HEIGHT = 1040f

/** Below this a cover is a smudge, not a picture: it is left out and the room goes to the controls. */
private const val STANDING_MIN_COVER = 110f

/** A panel standing keeps at least this height: two of its rows and its caption. */
private const val STANDING_MIN_PANEL = 260f

/** How many design units a standing screen lacks at the scale it got (0 when the design fits). */
internal fun carStandingShortfall(usableHeight: Dp, factor: Float): Float =
    (STANDING_DESIGN_HEIGHT - usableHeight.value / factor).coerceAtLeast(0f)

/** The standing cover of [target] units, smaller by what the screen lacks; 0 — no room for a cover at all. */
internal fun carStandingCover(target: Float, shortfall: Float): Float =
    (target - shortfall).let { if (it < STANDING_MIN_COVER) 0f else it }

/** A standing panel of [target] units in the cover's place, smaller by what the screen lacks, never under two rows. */
internal fun carStandingPanel(target: Float, shortfall: Float): Float = (target - shortfall).coerceAtLeast(STANDING_MIN_PANEL)

/** Maximum square cover size in standing/split layout so 1/4 Voyah splits get a prominent cover (#6). Pure; unit-tested. */
internal fun carStandingMaxCoverDp(usableWidth: Dp, usableHeight: Dp): Dp =
    minOf((usableWidth.value - 24f).coerceAtLeast(0f), usableHeight.value * 0.48f).dp

/** dp sizes of the 1280×720 design, scaled to the screen. */
internal class Scale(val factor: Float) {
    operator fun invoke(v: Float): Dp = (v * factor).dp
    fun sp(v: Float): TextUnit = (v * factor).sp
}

internal data class DockItem(
    val source: CarSource?,
    val icon: ImageVector,
    val label: String,
    val contentDescription: String = label,
    val onClick: () -> Unit
)

@Composable
private fun CarHeader(
    u0: Scale,
    showClock: Boolean,
    pills: (@Composable () -> Unit)? = null,
    onOpenSettings: (() -> Unit)? = null,
    onVoiceSearch: (() -> Unit)? = null,
    showCaption: Boolean = true,
    /** The controls' growth: the round buttons here grow with them, up to [HEADER_MAX_GROW]. */
    grow: Float = 1f,
    compact: Boolean = false,
    showLinkBadge: Boolean = true,
    showClockDate: Boolean = true
) {
    val palette = HiFi.palette
    val u = u0
    val big = Scale(u0.factor * grow.coerceIn(1f, HEADER_MAX_GROW))
    val gap = u(if (compact) 10f else 16f)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(
                start = u(if (compact) 24f else 48f),
                end = u(if (compact) 24f else 40f),
                top = u(if (compact) 14f else 22f),
                bottom = u(10f)
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        var hasLeading = false
        // The same settings button as on "Моя музыка", hit without aiming
        if (onOpenSettings != null) {
            HiFiWellButton(
                onClick = onOpenSettings,
                contentDescription = stringResource(R.string.library_settings),
                size = big(56f)
            ) {
                Icon(Icons.Rounded.Settings, contentDescription = null, tint = palette.textPrimary.copy(alpha = 0.86f), modifier = Modifier.size(big(26f)))
            }
            hasLeading = true
        }
        // The microphone beside it, the same well: one tap, then say what to play
        if (onVoiceSearch != null) {
            if (hasLeading) Spacer(Modifier.width(gap))
            HiFiWellButton(
                onClick = onVoiceSearch,
                contentDescription = stringResource(R.string.voice_search),
                size = big(56f)
            ) {
                Icon(Icons.Rounded.Mic, contentDescription = null, tint = palette.textPrimary.copy(alpha = 0.86f), modifier = Modifier.size(big(26f)))
            }
            hasLeading = true
        }
        if (showCaption) {
            if (hasLeading) Spacer(Modifier.width(gap))
            Text(stringResource(R.string.car_label), color = palette.textSecondary, fontSize = u.sp(14f), fontWeight = FontWeight.ExtraBold, letterSpacing = 0.16.em)
            hasLeading = true
        }
        if (showLinkBadge) {
            if (hasLeading) Spacer(Modifier.width(gap))
            HiFiLinkBadge(height = u(32f), fontSize = u.sp(14f))
        }
        if (pills != null) {
            Spacer(Modifier.width(u(if (compact) 10f else 24f)))
            // Never over the clock: the buttons get what is left and their names shorten first
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(u(if (compact) 8f else 12f)), verticalAlignment = Alignment.CenterVertically) { pills() }
        } else {
            Spacer(Modifier.weight(1f))
        }
        if (showClock) {
            Spacer(Modifier.width(u(if (compact) 10f else 16f)))
            CarClock(u, compact = compact, showDate = showClockDate)
        }
    }
}

@Composable
private fun CarHeaderIconPill(
    icon: ImageVector,
    description: String,
    active: Boolean,
    size: Dp,
    onClick: () -> Unit
) {
    val palette = HiFi.palette
    Box(
        Modifier
            .size(size)
            .then(
                if (active) Modifier.hifiAnodized(CircleShape)
                else Modifier.hifiGlass(CircleShape, fill = palette.pillFill, border = palette.glassBorder)
            )
            .clickable(role = Role.Button, onClickLabel = description, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(size * 0.48f))
    }
}

/** Large bold time over a small-caps date, right-aligned like a dashboard; refreshes once a minute. */
@Composable
private fun CarClock(u: Scale, compact: Boolean = false, showDate: Boolean = true) {
    val clock = LocalCarClock.current
    var time by remember { mutableStateOf("") }
    var date by remember { mutableStateOf("") }
    LaunchedEffect(clock) {
        val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
        val dateFormat = SimpleDateFormat("EEEE · d MMMM", Locale.forLanguageTag("ru"))
        while (true) {
            val tz = java.util.TimeZone.getDefault()
            timeFormat.timeZone = tz
            dateFormat.timeZone = tz
            val now = clock()
            val calendar = Calendar.getInstance().apply { timeInMillis = now }
            time = timeFormat.format(calendar.time)
            date = dateFormat.format(calendar.time).uppercase(Locale.forLanguageTag("ru"))
            delay((60_000L - now % 60_000L).coerceIn(1_000L, 60_000L))
        }
    }
    Column(horizontalAlignment = Alignment.End) {
        val palette = HiFi.palette
        Text(time, color = palette.textPrimary, fontSize = u.sp(if (compact) 34f else 40f), lineHeight = u.sp(if (compact) 36f else 42f), fontWeight = FontWeight.Bold, letterSpacing = (-0.02).em, style = Tabular, maxLines = 1)
        if (showDate) {
            Text(date, color = palette.textTertiary, fontSize = u.sp(if (compact) 11f else 12f), fontWeight = FontWeight.ExtraBold, letterSpacing = if (compact) 0.10.em else 0.16.em, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Tabular digits: the clock and the readout don't jump as numbers change. */
private val Tabular = TextStyle(fontFeatureSettings = "tnum")

@Composable
private fun DriverPanel(
    u: Scale,
    track: TrackDetailsDto?,
    sourceLabel: String,
    isPlaying: Boolean,
    isLiked: Boolean,
    ringMode: RingMode,
    fraction: () -> Float,
    progress: () -> Long,
    durationMs: Long,
    isRadio: Boolean,
    onPlayPause: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onLike: () -> Unit,
    onDislike: () -> Unit,
    sources: List<DockItem>,
    active: CarSource?,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
    compactDock: Boolean = false,
    beforeDock: (@Composable () -> Unit)? = null,
    /** False on a flat head unit: the sources live beside, and the gauge takes the height they leave. */
    showDock: Boolean = true,
    /** «В плейлист» beside the title; null — not for this track. */
    onAddToPlaylist: (() -> Unit)? = null,
    playlistsOpen: Boolean = false,
    /** How much bigger than the design the controls may grow where the height allows (see [carControlsGrow]). */
    controlsGrow: Float = 1f,
    /** The title, the controls and the timeline; false while a panel takes their room on a short window. */
    showUpper: Boolean = true,
    repeatMode: RepeatMode = RepeatMode.OFF,
    onCycleRepeat: () -> Unit = {},
    shuffled: Boolean = false,
    onToggleShuffle: () -> Unit = {},
    showRepeatAndShuffle: Boolean = false,
    onShare: (() -> Unit)? = null,
    stretchUpper: Boolean = showDock,
    fitUpperToBounds: Boolean = false,
    onQualityClick: (() -> Unit)? = null
) {
    val palette = HiFi.palette
    val quality = if (!isRadio && track != null) com.korenskoy.yandexmusic.utils.LocalStreamQuality.current else null
    Column(modifier) {
        // The sources are laid out first and keep their size; the title, the gauge and the timeline take what they
        // leave. A head unit with a status bar of its own above the app squeezed the sources before
        // The title and the timeline keep their size; the controls take the height they leave, up to
        // [controlsGrow] times their own (the buttons first: «в авто мелочь», 1.15 feedback). Never the title squeezed
        val head: @Composable () -> Unit = {
            Column(Modifier.fillMaxWidth()) {
                if (sourceLabel.isNotEmpty() || quality != null) {
                    // One line always: a long track name in "Волна по треку «…»" must not push the title down
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(u(10f))
                    ) {
                        if (sourceLabel.isNotEmpty()) {
                            Text(
                                sourceLabel.uppercase(),
                                color = palette.textSecondary,
                                fontSize = u.sp(14f),
                                fontWeight = FontWeight.ExtraBold,
                                letterSpacing = 0.12.em,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                        }
                        if (quality != null) {
                            CarQualityChip(u = u, text = quality, onClick = onQualityClick)
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                AnimatedContent(
                    targetState = track,
                    contentKey = { it?.idString },
                    transitionSpec = { (fadeIn(HiFiMotion.large()) + slideInVertically(HiFiMotion.large()) { it / 10 }) togetherWith fadeOut(HiFiMotion.quick()) },
                    label = "car_title",
                    modifier = Modifier.weight(1f)
                ) { shown ->
                    Column {
                        // Calmer than before (56 → 46; compact split → 32): read at a glance, not shouted
                        TrackHeadline(
                            title = shown?.title ?: stringResource(R.string.car_source_wave),
                            fontSize = u.sp(if (compactDock) 32f else 46f),
                            explicit = shown?.showsExplicit == true,
                            color = palette.textPrimary,
                            // As in the player: the title leads to the album, the artist to the artist's page
                            modifier = Modifier.padding(top = u(6f)).then(if (shown != null) Modifier.toAlbum(shown) else Modifier)
                        )
                        val aiMark = rememberAiMark(shown)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (shown?.isRadio == true) stringResource(R.string.mini_player_live) else shown?.artists?.joinToString { it.name ?: "" }.orEmpty(),
                                color = palette.textSecondary,
                                fontSize = u.sp(if (compactDock) 21f else 26f),
                                lineHeight = u.sp(if (compactDock) 26f else 32f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false).then(if (shown != null) Modifier.toArtist(shown) else Modifier)
                            )
                            if (aiMark != null) AiChip(Modifier.padding(start = u(12f)), fontSize = u.sp(15f), height = u(28f), horizontal = u(10f))
                        }
                    }
                }
                if (onShare != null || onAddToPlaylist != null || showRepeatAndShuffle) {
                    Spacer(Modifier.width(u(14f)))
                    val btnSize = u(if (compactDock) 52f else 66f)
                    Row(horizontalArrangement = Arrangement.spacedBy(u(if (compactDock) 8f else 10f)), verticalAlignment = Alignment.CenterVertically) {
                        if (onShare != null) {
                            CarShareButton(btnSize, onClick = onShare)
                        }
                        if (onAddToPlaylist != null) {
                            AddToPlaylistButton(btnSize, open = playlistsOpen, onClick = onAddToPlaylist)
                        }
                        if (showRepeatAndShuffle) {
                            CarRepeatButton(btnSize, repeatMode = repeatMode, onClick = onCycleRepeat)
                            CarShuffleButton(btnSize, shuffled = shuffled, onClick = onToggleShuffle)
                        }
                    }
                }
                }
            }
        }
        val tail: @Composable () -> Unit = {
            Column(Modifier.fillMaxWidth()) {
                // A timeline without digits under the gauge; radio is live and shows the on-air line
                if (isRadio) CarLiveLine(u, Modifier.padding(top = u(10f)), isPlaying = isPlaying)
                else CarTimeline(u, progress, durationMs, isPlaying, onSeek, Modifier.padding(top = u(10f)))
                // Level with the middle of the sources beside
                if (!showDock) Spacer(Modifier.height(u(30f)))
            }
        }
        val gauge: @Composable (Dp?) -> Unit = { roomDp ->
            GaugeCluster(
                u, compactDock, track, isPlaying, isLiked, ringMode, fraction, onPlayPause, onPrev, onNext, onLike, onDislike,
                Modifier.fillMaxWidth(), grow = controlsGrow, availableHeight = roomDp
            )
        }
        if (showUpper) GaugeFirst(
            head, gauge, tail,
            when {
                stretchUpper -> Modifier.weight(1f).fillMaxWidth()
                fitUpperToBounds -> Modifier.weight(1f, fill = false).fillMaxWidth()
                showDock -> Modifier.fillMaxWidth()
                else -> Modifier.fillMaxSize()
            },
            fillHeight = stretchUpper || !fitUpperToBounds
        )
        if (!showDock) return@Column
        if (beforeDock != null) {
            beforeDock()
            Spacer(Modifier.height(u(18f)))
        }
        Dock(u, sources, active, compact = compactDock)
    }
}

/** Dislike, back, the knob in its spectrum ring, forward, like: the same cluster lying, standing and in the strip. */
@Composable
private fun GaugeCluster(
    u: Scale,
    compactDock: Boolean,
    track: TrackDetailsDto?,
    isPlaying: Boolean,
    isLiked: Boolean,
    ringMode: RingMode,
    fraction: () -> Float,
    onPlayPause: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onLike: () -> Unit,
    onDislike: () -> Unit,
    modifier: Modifier = Modifier,
    /** Bigger than the design by this, as far as the row's width allows. */
    grow: Float = 1f,
    /** Available height budget when measured inside [GaugeFirst] (preserves [GAUGE_LEAST] before global shrink). */
    availableHeight: Dp? = null
) {
    // The gauge cluster. Standing (544 wide) all of it is smaller, so the five never touch:
    // 60 + 80 + 196 + 80 + 60 = 476, about 17 between neighbours; lying (652 wide) 19 between them
    val sideSize = if (compactDock) 60f else 72f
    val skipSize = if (compactDock) 80f else 96f
    val ringSize = if (compactDock) 196f else 240f
    val knobSize = if (compactDock) 144f else 176f
    val sideIcon = if (compactDock) 24f else 28f
    val skipIcon = if (compactDock) 32f else 38f
    // The five side by side at their least gaps, and the three alone: what a row must hold
    val five = 2 * sideSize + 2 * skipSize + ringSize + 4 * GAUGE_MIN_GAP
    val three = 2 * skipSize + ringSize + 2 * GAUGE_MIN_GAP
    // The user's own file: nothing to like or dislike, the knobs keep their places
    val canReact = track?.isLocal != true
    BoxWithConstraints(modifier) {
        val wide = constraints.hasBoundedWidth
        val tall = availableHeight != null || constraints.hasBoundedHeight
        val heightBudget = availableHeight ?: if (constraints.hasBoundedHeight) maxHeight else Dp.Infinity
        // As big as the width and the height given allow, in one row of five or in two (the three over like and
        // dislike): a narrow window (a third or two fifths of a unit beside a navigator) gets the two, where back,
        // play and forward alone take the width — in one row the five came out at 9 mm (1.15 feedback)
        val oneRowUnits = if (canReact) five else three
        val oneRow = minOf(grow, if (wide) maxWidth / u(oneRowUnits) else grow, if (tall) heightBudget / u(ringSize + 4f) else grow)
        val twoRowsGrow = minOf(grow, if (wide) maxWidth / u(three) else grow, if (tall) heightBudget / u(ringSize + 4f + GAUGE_MIN_GAP + sideSize) else grow)
        val twoRows = canReact && twoRowsGrow >= oneRow * GAUGE_TWO_ROWS_GAIN
        val g = (if (twoRows) twoRowsGrow else oneRow).coerceAtLeast(GAUGE_LEAST)
        val k = Scale(u.factor * g)
        val palette = HiFi.palette
        val dislike: @Composable () -> Unit = {
            if (canReact) {
                GlassRound(k(sideSize), stringResource(R.string.cd_ne_nravitsya), onDislike) {
                    Icon(Icons.Rounded.HeartBroken, contentDescription = null, tint = palette.textPrimary.copy(alpha = 0.88f), modifier = Modifier.size(k(sideIcon)))
                }
            } else {
                Spacer(Modifier.size(k(sideSize)))
            }
        }
        val like: @Composable () -> Unit = {
            if (canReact) {
                GlassRound(k(sideSize), stringResource(R.string.cd_nravitsya), onLike) {
                    Icon(
                        if (isLiked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                        contentDescription = null,
                        tint = if (isLiked) palette.love else palette.textPrimary.copy(alpha = 0.88f),
                        modifier = Modifier.size(k(sideIcon))
                    )
                }
            } else {
                Spacer(Modifier.size(k(sideSize)))
            }
        }
        val transport: @Composable () -> Unit = {
            HiFiKnob(onClick = onPrev, contentDescription = stringResource(R.string.cd_predyduschiy_trek), size = k(skipSize)) {
                Icon(Icons.Rounded.SkipPrevious, contentDescription = null, tint = palette.onMetal, modifier = Modifier.size(k(skipIcon)))
            }
            // The ring's bars end inside its own square: inner radius + the longest bar < half of it
            Box(Modifier.size(k(ringSize)), contentAlignment = Alignment.Center) {
                SpectrumRing(
                    mode = ringMode,
                    progress = fraction,
                    bars = if (LocalHiFiLite.current) 60 else 90,
                    innerRadius = k(if (compactDock) 80f else 98f),
                    maxLength = k(if (compactDock) 16f else 20f),
                    barWidth = k(3f),
                    modifier = Modifier.size(k(ringSize))
                )
                HiFiKnob(onClick = onPlayPause, contentDescription = stringResource(R.string.cd_vosproizvedenie_ili_pauza), size = k(knobSize)) {
                    PlayPauseGlyph(isPlaying = isPlaying, size = k(if (compactDock) 46f else 56f))
                }
            }
            HiFiKnob(onClick = onNext, contentDescription = stringResource(R.string.cd_sleduyuschiy_trek), size = k(skipSize)) {
                Icon(Icons.Rounded.SkipNext, contentDescription = null, tint = palette.onMetal, modifier = Modifier.size(k(skipIcon)))
            }
        }
        if (twoRows) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(
                    Modifier.fillMaxWidth().height(k(ringSize + 4f)),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) { transport() }
                Spacer(Modifier.height(k(GAUGE_MIN_GAP)))
                Row(horizontalArrangement = Arrangement.spacedBy(k(skipSize)), verticalAlignment = Alignment.CenterVertically) {
                    dislike()
                    like()
                }
            }
        } else {
            val tightGap = ((maxWidth - k((if (canReact) 2 * sideSize else 0f) + 2 * skipSize + ringSize)) / (if (canReact) 4f else 2f)).coerceIn(k(6f), k(14f))
            Row(
                Modifier.fillMaxWidth().height(k(ringSize + 4f)),
                horizontalArrangement = if (compactDock || !canReact) Arrangement.spacedBy(tightGap, Alignment.CenterHorizontally) else Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (canReact) dislike()
                transport()
                if (canReact) like()
            }
        }
    }
}

/**
 * [head] (the title), the controls and [tail] (the timeline) one under another: the head and the tail at their own
 * size, the controls given the height they leave to grow into (they size themselves in it, see [GaugeCluster]); the
 * room left over goes evenly above and below the controls. Short of room even for the controls at three quarters,
 * the whole is made smaller together, as before (a small phone lying).
 */
@Composable
private fun GaugeFirst(
    head: @Composable () -> Unit,
    gauge: @Composable (Dp?) -> Unit,
    tail: @Composable () -> Unit,
    modifier: Modifier,
    fillHeight: Boolean = true
) {
    SubcomposeLayout(modifier) { constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0, maxHeight = Constraints.Infinity)
        val headP = subcompose(GaugeSlot.HEAD, head).map { it.measure(loose) }
        val tailP = subcompose(GaugeSlot.TAIL, tail).map { it.measure(loose) }
        val headH = headP.sumOf { it.height }
        val tailH = tailP.sumOf { it.height }
        val bounded = constraints.hasBoundedHeight
        // Pass room to GaugeCluster so it observes GAUGE_LEAST, while measuring unconstrained so total > height triggers shrink
        val room = if (bounded) (constraints.maxHeight - headH - tailH).coerceAtLeast(0) else Constraints.Infinity
        val roomDp = if (bounded && fillHeight) room.toDp() else null
        val gaugeP = subcompose(GaugeSlot.GAUGE) { gauge(roomDp) }.map { it.measure(loose) }
        val gaugeH = gaugeP.sumOf { it.height }
        val total = headH + gaugeH + tailH
        val height = when {
            !bounded -> total
            fillHeight -> constraints.maxHeight
            else -> minOf(total, constraints.maxHeight)
        }
        val shrink = if (bounded && total > height && total > 0) (height.toFloat() / total).coerceIn(0.35f, 1f) else 1f
        val spare = ((height - total * shrink) / 2f).coerceAtLeast(0f).toInt()
        layout(constraints.maxWidth, height) {
            var y = 0f
            fun place(list: List<androidx.compose.ui.layout.Placeable>, gap: Int) {
                y += gap
                for (p in list) {
                    if (shrink < 1f) {
                        p.placeRelativeWithLayer(0, y.toInt()) {
                            scaleX = shrink; scaleY = shrink
                            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 0f)
                        }
                    } else {
                        p.placeRelative(0, y.toInt())
                    }
                    y += p.height * shrink
                }
            }
            place(headP, 0)
            place(gaugeP, spare)
            place(tailP, spare)
        }
    }
}

private enum class GaugeSlot { HEAD, GAUGE, TAIL }

/** The controls never smaller than this share of their own size before the whole panel is made smaller. */
private const val GAUGE_LEAST = 0.75f

/** The header's round buttons grow with the controls, at most this much. */
private const val HEADER_MAX_GROW = 1.5f

/** Two rows (the three over like and dislike) where the three grow at least this much more than the five in one. */
private const val GAUGE_TWO_ROWS_GAIN = 1.1f

/** The least room between two of the five, in the design's units. */
private const val GAUGE_MIN_GAP = 12f

/**
 * How much bigger than the design the controls of «В авто» may grow where there is room: a little bigger than the
 * design always (the buttons were 16 mm on a 10″ unit, 9 mm in a split), and as much more as the interface scale
 * asks (150 % — half as big again): the scale works in «В авто» too, by growing the controls into the room the
 * cover and the gaps give, not by pushing anything off the screen. Pure; unit-tested.
 */
internal fun carControlsGrow(interfaceScale: Float): Float =
    (CAR_CONTROLS_BOOST * interfaceScale.coerceAtLeast(1f)).coerceIn(1f, CAR_CONTROLS_MAX)

internal const val CAR_CONTROLS_BOOST = 1.0f
internal const val CAR_CONTROLS_MAX = 2.4f

/**
 * «В авто» in a low wide window (a launcher's lower 40 %, a split on its side): everything in one row — the controls
 * beside the title instead of under it, so they get the whole height — and the sources under it. Lying, such a
 * window squeezed the title and the controls to a sliver while the sources kept their size (Carlinkit Ultra2,
 * 1.14.12). The 1600×420 design.
 */
@Composable
private fun CarStrip(
    u: Scale,
    track: TrackDetailsDto?,
    sourceLabel: String,
    isPlaying: Boolean,
    isLiked: Boolean,
    ringMode: RingMode,
    fraction: () -> Float,
    progress: () -> Long,
    durationMs: Long,
    isRadio: Boolean,
    onPlayPause: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onLike: () -> Unit,
    onDislike: () -> Unit,
    sources: List<DockItem>,
    active: CarSource?,
    onSeek: (Long) -> Unit,
    onOpenSettings: (() -> Unit)?,
    onVoiceSearch: (() -> Unit)?,
    steeringWheelOnLeft: Boolean,
    onCoverClick: () -> Unit,
    coverDescription: String,
    onAddToPlaylist: (() -> Unit)?,
    playlistsOpen: Boolean,
    /** A panel lies over the title and the cover: they fade away under it, out of reach for touch and the reader. */
    panelOpen: Boolean,
    repeatMode: RepeatMode = RepeatMode.OFF,
    onCycleRepeat: () -> Unit = {},
    shuffled: Boolean = false,
    onToggleShuffle: () -> Unit = {},
    showRepeatAndShuffle: Boolean = false,
    onShare: (() -> Unit)? = null,
    onQualityClick: (() -> Unit)? = null
) {
    val palette = HiFi.palette
    val quality = if (!isRadio && track != null) com.korenskoy.yandexmusic.utils.LocalStreamQuality.current else null
    val underAlpha by androidx.compose.animation.core.animateFloatAsState(if (panelOpen) 0f else 1f, HiFiMotion.standard(), label = "car_strip_under")
    Column(
        Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout)).padding(horizontal = u(STRIP_SIDE), vertical = u(16f)),
        // Fitted by the width, the strip is lower than its window: in the middle, not stuck to the top
        verticalArrangement = Arrangement.spacedBy(u(20f), Alignment.CenterVertically)
    ) {
        val buttons: @Composable () -> Unit = {
            Column(Modifier.width(u(56f)), verticalArrangement = Arrangement.spacedBy(u(12f), Alignment.CenterVertically)) {
                if (onOpenSettings != null) {
                    HiFiWellButton(onClick = onOpenSettings, contentDescription = stringResource(R.string.library_settings), size = u(56f)) {
                        Icon(Icons.Rounded.Settings, contentDescription = null, tint = palette.textPrimary.copy(alpha = 0.86f), modifier = Modifier.size(u(26f)))
                    }
                }
                if (onVoiceSearch != null) {
                    HiFiWellButton(onClick = onVoiceSearch, contentDescription = stringResource(R.string.voice_search), size = u(56f)) {
                        Icon(Icons.Rounded.Mic, contentDescription = null, tint = palette.textPrimary.copy(alpha = 0.86f), modifier = Modifier.size(u(26f)))
                    }
                }
            }
        }
        val controls: @Composable () -> Unit = {
            GaugeCluster(
                u, compactDock = false, track = track, isPlaying = isPlaying, isLiked = isLiked, ringMode = ringMode, fraction = fraction,
                onPlayPause = onPlayPause, onPrev = onPrev, onNext = onNext, onLike = onLike, onDislike = onDislike,
                modifier = Modifier.width(u(STRIP_CONTROLS))
            )
        }
        val info: @Composable RowScope.() -> Unit = {
            Column(
                Modifier.weight(1f).graphicsLayer { alpha = underAlpha }.hiddenUnder(panelOpen),
                verticalArrangement = Arrangement.spacedBy(u(6f), Alignment.CenterVertically)
            ) {
                if (sourceLabel.isNotEmpty() || quality != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(u(10f))
                    ) {
                        if (sourceLabel.isNotEmpty()) {
                            Text(
                                sourceLabel.uppercase(),
                                color = palette.textSecondary,
                                fontSize = u.sp(14f),
                                fontWeight = FontWeight.ExtraBold,
                                letterSpacing = 0.12.em,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                        }
                        if (quality != null) {
                            CarQualityChip(u = u, text = quality, onClick = onQualityClick)
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TrackHeadline(
                        title = track?.title ?: stringResource(R.string.car_source_wave),
                        fontSize = u.sp(38f),
                        explicit = track?.showsExplicit == true,
                        color = palette.textPrimary,
                        modifier = Modifier.weight(1f).then(if (track != null) Modifier.toAlbum(track) else Modifier)
                    )
                    if (onShare != null || onAddToPlaylist != null || showRepeatAndShuffle) {
                        Spacer(Modifier.width(u(10f)))
                        Row(horizontalArrangement = Arrangement.spacedBy(u(8f)), verticalAlignment = Alignment.CenterVertically) {
                            if (onShare != null) {
                                CarShareButton(u(52f), onClick = onShare)
                            }
                            if (onAddToPlaylist != null) {
                                AddToPlaylistButton(u(52f), open = playlistsOpen, onClick = onAddToPlaylist)
                            }
                            if (showRepeatAndShuffle) {
                                CarRepeatButton(u(52f), repeatMode = repeatMode, onClick = onCycleRepeat)
                                CarShuffleButton(u(52f), shuffled = shuffled, onClick = onToggleShuffle)
                            }
                        }
                    }
                }
                Text(
                    if (track?.isRadio == true) stringResource(R.string.mini_player_live) else track?.artists?.joinToString { it.name ?: "" }.orEmpty(),
                    color = palette.textSecondary, fontSize = u.sp(22f), lineHeight = u.sp(28f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = if (track != null) Modifier.toArtist(track) else Modifier
                )
                if (isRadio) CarLiveLine(u, Modifier.padding(top = u(6f)), isPlaying = isPlaying)
                else CarTimeline(u, progress, durationMs, isPlaying, onSeek, Modifier.padding(top = u(6f)))
            }
        }
        val cover: @Composable () -> Unit = {
            // A tap on the cover opens «Очередь» (or «Станции» on the radio): no room for their buttons here
            CarCover(
                u, track,
                Modifier
                    .size(u(STRIP_ROW))
                    .graphicsLayer { alpha = underAlpha }
                    .hiddenUnder(panelOpen)
                    .clip(RoundedCornerShape(u(22f)))
                    .clickable(role = Role.Button, onClickLabel = coverDescription, onClick = onCoverClick)
            )
        }
        Row(
            Modifier.fillMaxWidth().height(u(STRIP_ROW)),
            horizontalArrangement = Arrangement.spacedBy(u(28f)),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (steeringWheelOnLeft) { buttons(); controls(); info(); cover() } else { cover(); info(); controls(); buttons() }
        }
        Dock(u, sources, active, compact = false)
    }
}

/** The strip's row (cover, controls, title) and its parts across, in design units. */
private const val STRIP_ROW = 260f
private const val STRIP_CONTROLS = 600f
private const val STRIP_SIDE = 32f
private const val STRIP_DESIGN_WIDTH = 1600f
private const val STRIP_DESIGN_HEIGHT = 420f

/**
 * The strip takes over where its controls are at least this much bigger than lying (a launcher's lower 40 %: ×1.5,
 * a half of a lying unit: ×1.4), and gives way below LEAVE, so a few pixels do not flip it. A flat unit keeps its
 * columns (×1.1–1.29).
 */
private const val STRIP_ENTER_GAIN = 1.3f
private const val STRIP_LEAVE_GAIN = 1.22f

/**
 * Whether «В авто» lies as one strip in a window of [usableWidth] × [usableHeight]: where its controls come out at
 * least [STRIP_ENTER_GAIN] times bigger than lying; [wasStrip] holds the choice near the edge. Pure; unit-tested.
 */
internal fun carStripOf(usableWidth: Dp, usableHeight: Dp, wasStrip: Boolean): Boolean {
    if (usableHeight <= 0.dp || usableWidth <= 0.dp) return false
    // The controls' size lying (in three columns where they fit, grown as there) against the strip's: the strip only
    // where it makes them clearly bigger. By the shape alone a flat unit with its own bars (1760×550 left by them, a
    // 1920×720 with a bar below) turned into a strip and lost its three columns. Ratios only: the interface scale
    // and the density do not change the choice
    val lying = carScaleOf(usableWidth, usableHeight, isLandscape = true)
    val wide = CarWide.layout(usableWidth.value / lying - CAR_SIDE_MARGINS, usableHeight.value / lying - CAR_HEADER_AND_BOTTOM)
    val controls = lying * (wide?.driverScale ?: 1f)
    val gain = carStripScaleOf(usableWidth, usableHeight) / controls
    return gain >= if (wasStrip) STRIP_LEAVE_GAIN else STRIP_ENTER_GAIN
}

/** The strip's scale: its 1600×420 design fitted to the window. Pure; unit-tested. */
internal fun carStripScaleOf(usableWidth: Dp, usableHeight: Dp): Float =
    minOf(usableWidth / STRIP_DESIGN_WIDTH.dp, usableHeight / STRIP_DESIGN_HEIGHT.dp).coerceIn(CAR_MIN_SCALE, 2f)

/** Whether the strip is on screen: the choice is held near the edge. */
private class StripShown {
    var strip = false
}

/** Whether the lying 2-column layout is on screen: held near the 1.15/1.08 aspect boundary. */
private class LyingShown {
    var lying = false
}

@Composable
private fun CarShareButton(size: Dp, onClick: () -> Unit) {
    val palette = HiFi.palette
    val description = stringResource(R.string.cd_share)
    Box(
        Modifier
            .size(size)
            .hifiGlass(CircleShape, fill = palette.pillFill, border = palette.glassBorder)
            .clickable(role = Role.Button, onClickLabel = description, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = Icons.Rounded.Share,
            contentDescription = null,
            tint = palette.textPrimary,
            modifier = Modifier.size(size * 0.42f)
        )
    }
}

@Composable
private fun CarRepeatButton(size: Dp, repeatMode: RepeatMode, onClick: () -> Unit) {
    val palette = HiFi.palette
    val active = repeatMode != RepeatMode.OFF
    val description = stringResource(R.string.cd_repeat)
    Box(
        Modifier
            .size(size)
            .hifiGlass(
                CircleShape,
                fill = if (active) palette.textPrimary.copy(alpha = 0.92f) else palette.pillFill,
                border = if (active) palette.textPrimary.copy(alpha = 0.92f) else palette.glassBorder
            )
            .clickable(role = Role.Button, onClickLabel = description, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = if (repeatMode == RepeatMode.ONE) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat,
            contentDescription = null,
            tint = if (active) palette.ground else palette.textPrimary,
            modifier = Modifier.size(size * 0.42f)
        )
    }
}

@Composable
private fun CarShuffleButton(size: Dp, shuffled: Boolean, onClick: () -> Unit) {
    val palette = HiFi.palette
    val description = stringResource(R.string.cd_shuffle)
    Box(
        Modifier
            .size(size)
            .hifiGlass(
                CircleShape,
                fill = if (shuffled) palette.textPrimary.copy(alpha = 0.92f) else palette.pillFill,
                border = if (shuffled) palette.textPrimary.copy(alpha = 0.92f) else palette.glassBorder
            )
            .clickable(role = Role.Button, onClickLabel = description, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = Icons.Rounded.Shuffle,
            contentDescription = null,
            tint = if (shuffled) palette.ground else palette.textPrimary,
            modifier = Modifier.size(size * 0.42f)
        )
    }
}

@Composable
private fun GlassRound(size: Dp, description: String, onClick: () -> Unit, content: @Composable () -> Unit) {
    val palette = HiFi.palette
    Box(
        Modifier
            .size(size)
            .hifiGlass(CircleShape, fill = palette.pillFill, border = palette.glassBorder)
            .clickable(role = Role.Button, onClickLabel = description, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center
    ) { content() }
}

@Composable
private fun CarQualityChip(u: Scale, text: String, onClick: (() -> Unit)?) {
    val palette = HiFi.palette
    val description = stringResource(R.string.quality_details_title)
    Box(
        modifier = Modifier
            .height(u(26f))
            .clip(CircleShape)
            .background(if (palette.isDark) Color.Black.copy(alpha = 0.28f) else palette.pillFill)
            .border(1.dp, palette.glassBorder, CircleShape)
            .then(
                if (onClick != null) Modifier.clickable(role = Role.Button, onClickLabel = description, onClick = onClick)
                else Modifier
            )
            .padding(horizontal = u(10f)),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text.uppercase(),
            color = palette.textPrimary.copy(alpha = 0.84f),
            fontSize = u.sp(11f),
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 0.08.em,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** Five big source tiles; the playing one is dark metal with a steel rim. */
@Composable
private fun Dock(u: Scale, items: List<DockItem>, active: CarSource?, compact: Boolean, narrow: Boolean = false) {
    val palette = HiFi.palette
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(u(if (narrow) 8f else 12f))) {
        items.forEach { item ->
            val selected = item.source != null && (item.source == active || (item.source == CarSource.LIKED && active == CarSource.DOWNLOADED))
            val shape = RoundedCornerShape(u(22f))
            val labelTint = if (selected) palette.onMetal else palette.textPrimary.copy(alpha = 0.86f)
            Column(
                Modifier
                    .weight(1f)
                    .height(u(if (compact) 88f else 96f))
                    .then(
                        if (selected) Modifier.hifiSoftShadow(shape, u(14f)).hifiAnodized(shape)
                        else Modifier.hifiGlass(shape, fill = palette.pillFill, border = palette.glassBorder)
                    )
                    .clickable(role = Role.Button, onClickLabel = item.contentDescription, onClick = item.onClick)
                    .semantics { contentDescription = item.contentDescription },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(item.icon, contentDescription = null, tint = labelTint, modifier = Modifier.size(u(28f)))
                Spacer(Modifier.height(u(8f)))
                Text(
                    item.label,
                    color = labelTint,
                    fontSize = u.sp(if (narrow) 14f else 16f),
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** The cover with a gloss and a coloured shadow. Nothing lies on it: what comes next has its own row. */
@Composable
internal fun CarCover(u: Scale, track: TrackDetailsDto?, modifier: Modifier) {
    val context = LocalContext.current
    val tint: ArtworkTint = LocalArtworkTint.current
    val shape = RoundedCornerShape(u(30f))
    Box(
        modifier
            .aspectRatio(1f)
            .hifiSoftShadow(shape, u(44f), tint.primary.copy(alpha = 0.45f))
            .clip(shape)
            .background(Brush.linearGradient(listOf(tint.primary, tint.secondary)))
    ) {
        AnimatedContent(
            targetState = track?.coverUri to (track?.isRadio == true),
            transitionSpec = { fadeIn(HiFiMotion.large()) togetherWith fadeOut(HiFiMotion.large()) },
            label = "car_cover"
        ) { (uri, isRadioCover) ->
            AsyncImage(
                model = ImageRequest.Builder(context)
                    .cover(uri, CoverSize.Large)
                    .crossfade(true)
                    .apply { if (isRadioCover) browserUserAgent() }
                    .build(),
                contentDescription = track?.title,
                contentScale = if (isRadioCover) ContentScale.Fit else ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (isRadioCover) Modifier.background(Color.White).padding(u(60f)) else Modifier)
            )
        }
        // Gloss
        Box(
            Modifier
                .fillMaxSize()
                .drawWithCache {
                    val gloss = Brush.linearGradient(listOf(Color.White.copy(alpha = 0.18f), Color.Transparent), start = Offset.Zero, end = Offset(size.width * 0.55f, size.height * 0.55f))
                    val foot = Brush.verticalGradient(0.6f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.35f))
                    onDrawBehind {
                        drawRect(gloss)
                        drawRect(foot)
                    }
                }
        )
        // The words over the darkened cover, as the player shows them; a tap on them closes them
        val words = LocalCoverWords.current
        AnimatedVisibility(visible = words.lyrics != null, enter = fadeIn(HiFiMotion.quick()), exit = fadeOut(HiFiMotion.quick())) {
            // Kept while it fades out, after the words were closed (a plain holder: no state written while composing)
            val kept = remember { arrayOfNulls<TrackLyrics>(1) }
            words.lyrics?.let { kept[0] = it }
            val lyricsGrow = carControlsGrow(currentInterfaceScale()).coerceAtMost(1.45f)
            kept[0]?.let {
                LyricsPanel(
                    lyrics = it,
                    onClose = words.onClose,
                    progress = words.progress,
                    onSeek = words.onSeek,
                    fontSize = u.sp(26f * lyricsGrow),
                    lineHeight = u.sp(38f * lyricsGrow),
                    padding = u(28f),
                    veil = Color.Black.copy(alpha = 0.72f)
                )
            }
        }
    }
}

/** The words a car cover shows over itself, and what closes or seeks them; none — the cover alone. */
internal class CoverWords(
    val lyrics: TrackLyrics?,
    val progress: () -> Long = { 0L },
    val onSeek: (Long) -> Unit = {},
    val onClose: () -> Unit
)

internal val LocalCoverWords = compositionLocalOf { CoverWords(null) {} }

/** Standing, a screen at least this wide (in the car's design units) keeps the icons on a row of three pills and more. */
private const val WIDE_STANDING_ROW = 820f
