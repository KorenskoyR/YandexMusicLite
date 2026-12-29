package com.korenskoy.yandexmusic.presentation.player

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import com.korenskoy.yandexmusic.utils.LocalStreamQuality
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import com.korenskoy.yandexmusic.presentation.hifi.lyricsClose
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.AnimatedVisibility
import com.korenskoy.yandexmusic.presentation.hifi.LyricsPanel
import com.korenskoy.yandexmusic.presentation.hifi.rememberLyrics
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import androidx.compose.material3.Text
import com.korenskoy.yandexmusic.presentation.hifi.HiFiDialogActionKind
import com.korenskoy.yandexmusic.presentation.hifi.HiFiDialogAction
import com.korenskoy.yandexmusic.presentation.hifi.HiFiAlertDialog
import com.korenskoy.yandexmusic.data.download.TrackOfflineState
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.data.player.SleepTimerState
import com.korenskoy.yandexmusic.domain.model.RepeatMode
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.voice.VoiceDestination
import com.korenskoy.yandexmusic.presentation.voice.VoiceDestinationEffect
import com.korenskoy.yandexmusic.presentation.hifi.HiFiBackdrop
import com.korenskoy.yandexmusic.presentation.hifi.HiFiLiveLine
import com.korenskoy.yandexmusic.presentation.hifi.HiFiMotion
import com.korenskoy.yandexmusic.presentation.hifi.rememberPredictiveBack
import com.korenskoy.yandexmusic.presentation.hifi.remoteLayer
import com.korenskoy.yandexmusic.utils.CoverSize
import com.korenskoy.yandexmusic.utils.toCoverUrl
import kotlinx.coroutines.launch

/** The queue around the current track: what plays now and what follows it. */
data class QueueSplit(val current: TrackDetailsDto?, val next: List<TrackDetailsDto>)

/** Pure; unit-tested. A current track missing from the queue leaves the whole queue as "next". */
fun queueSplitOf(
    queue: List<TrackDetailsDto>,
    currentId: String,
    currentIndex: Int = -1,
    source: PlaylistSource = PlaylistSource.VIBE,
    repeatMode: RepeatMode = RepeatMode.OFF,
    passOver: (TrackDetailsDto) -> Boolean = { false }
): QueueSplit {
    val i = currentIndex.takeIf { it in queue.indices && queue[it].idString == currentId }
        ?: queue.indexOfFirst { it.idString == currentId }
    if (i == -1) return QueueSplit(null, queue.filterNot(passOver))
    val next = com.korenskoy.yandexmusic.data.player.PlaybackQueue.upcoming(
        queue = queue,
        currentIndex = i,
        source = source,
        limit = queue.size,
        repeatMode = repeatMode,
        skip = passOver
    )
    return QueueSplit(queue[i], next)
}

/** The source name under "СЕЙЧАС ИГРАЕТ"; null where it would be vague (search, catalog pages). */
fun playerSourceLabelRes(source: PlaylistSource, isRadio: Boolean): Int? = when {
    isRadio || source == PlaylistSource.RADIO -> R.string.car_source_radio
    source == PlaylistSource.VIBE -> R.string.car_source_wave
    source == PlaylistSource.TRENDS -> R.string.car_source_hits
    source == PlaylistSource.LIBRARY -> R.string.library_title
    source == PlaylistSource.DOWNLOADS -> R.string.library_downloaded
    source == PlaylistSource.DEVICE -> R.string.local_title
    else -> null
}

/** When a pull-down closes the player. Pure; unit-tested. */
object PlayerGesture {
    /** Share of the player's height it must be pulled down by. */
    const val CLOSE_FRACTION = 0.22f
    /** A downward fling this fast (px/s at xxhdpi) closes it from anywhere; an upward one keeps it open. */
    const val CLOSE_VELOCITY = 1800f
    /** Density-independent downward fling threshold (dp/s) used at runtime. */
    const val CLOSE_VELOCITY_DP = 600f

    fun shouldClose(offsetPx: Float, heightPx: Float, velocity: Float, closeVelocityPx: Float = CLOSE_VELOCITY): Boolean =
        velocity > closeVelocityPx || (heightPx > 0f && offsetPx / heightPx > CLOSE_FRACTION && velocity > -closeVelocityPx)

    /** +1 when the new track is further on in the queue (or its place is unknown), −1 when it is earlier. */
    fun direction(previousIndex: Int, newIndex: Int): Int = if (previousIndex >= 0 && newIndex in 0 until previousIndex) -1 else 1
}

/**
 * The full-screen player in the Hi-Fi language: glass header, a large cover with a gloss, the shared
 * timeline with elapsed / remaining time, glass like and dislike around three metal knobs, and a glass
 * "Далее" plate that opens the queue.
 *
 * It follows the finger: pulled down, it slides away with the screen behind showing and closes past a
 * fifth of its height or on a fling; the predictive Back gesture shrinks it towards where Back leads.
 * A new track slides in from the side it came from. [progress] is read only where it is drawn.
 */
// coverModifier carries the shared cover transition; it belongs to the cover, not to the whole screen
@Suppress("ModifierParameter")
@Composable
fun FullScreenPlayer(
    track: TrackDetailsDto,
    isPlaying: Boolean,
    isLiked: Boolean,
    progress: () -> Long,
    queue: List<TrackDetailsDto>,
    onPlayPauseClick: () -> Unit,
    onToggleLike: () -> Unit,
    onNextClick: () -> Unit,
    onPrevClick: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onTrackSelect: (String) -> Unit,
    onRemoveFromQueue: (String) -> Unit,
    onCollapse: () -> Unit,
    onCloseAndClear: () -> Unit,
    onDislikeClick: () -> Unit,
    onMoveInQueue: (trackId: String, targetId: String) -> Unit = { _, _ -> },
    onLoadMoreQueue: () -> Unit = {},
    isFetchingMoreQueue: Boolean = false,
    sourceLabel: String = "",
    sleepTimer: SleepTimerState? = null,
    onSleepTimer: (Int) -> Unit = {},
    onSleepAtEndOfTrack: () -> Unit = {},
    onCancelSleepTimer: () -> Unit = {},
    onAddToPlaylist: () -> Unit = {},
    onTrackWave: (() -> Unit)? = null,
    offline: TrackOfflineState? = null,
    onDownload: () -> Unit = {},
    onRemoveDownload: () -> Unit = {},
    onQualityClick: () -> Unit = {},
    onDeliveryClick: () -> Unit = {},
    coverModifier: Modifier = Modifier,
    /** Opens with the queue sheet up (screenshots). */
    initialQueueOpen: Boolean = false,
    /** False while the player leaves the shared transition. */
    expanded: Boolean = true,
    /** Opens with the words over the cover (screenshots). */
    initialLyricsOpen: Boolean = false,
    /** Lying down, the cover is on the passenger's side ("Сторона руля"): on the right with the wheel on the left. */
    coverOnRight: Boolean = false,
    repeatMode: RepeatMode = RepeatMode.OFF,
    onCycleRepeat: () -> Unit = {},
    shuffled: Boolean = false,
    onToggleShuffle: () -> Unit = {},
    showRepeatAndShuffle: Boolean = false,
    onShareClick: (() -> Unit)? = null,
    isOriginalVersion: Boolean = false,
    currentIndex: Int = -1,
    source: PlaylistSource = PlaylistSource.VIBE,
    passOver: (TrackDetailsDto) -> Boolean = { false }
) {
    val palette = HiFi.palette
    var showQueue by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(initialQueueOpen) }
    // Actions always target the track named by the dialog. Auto-advance dismisses that menu.
    var menuOpen by remember(track.idString) { mutableStateOf(false) }
    var timerOpen by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    // Taking a downloaded track off the device is asked first; pin the track so auto-advance cannot delete the next one
    var askRemoveTrack by remember { mutableStateOf<TrackDetailsDto?>(null) }
    LaunchedEffect(track.idString) { askRemoveTrack = null }
    askRemoveTrack?.let { target ->
        HiFiAlertDialog(
            onDismissRequest = { askRemoveTrack = null },
            title = stringResource(R.string.track_remove_title),
            content = { Text(stringResource(R.string.track_remove_message, target.title.orEmpty()), color = palette.textSecondary, fontSize = 15.sp, lineHeight = 21.sp) },
            confirm = {
                HiFiDialogAction(
                    stringResource(R.string.track_remove_confirm),
                    {
                        askRemoveTrack = null
                        if (target.idString == track.idString) onRemoveDownload()
                    },
                    HiFiDialogActionKind.Danger
                )
            },
            dismiss = { HiFiDialogAction(stringResource(R.string.track_remove_cancel), { askRemoveTrack = null }, HiFiDialogActionKind.Quiet) }
        )
    }
    val onDownloadClick = {
        when (offline) {
            TrackOfflineState.NONE -> onDownload()
            TrackOfflineState.DOWNLOADING -> onRemoveDownload()
            TrackOfflineState.DONE -> askRemoveTrack = track
            null -> Unit
        }
    }
    var lyricsOpen by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(initialLyricsOpen) }
    val back = rememberPredictiveBack(enabled = !showQueue && !lyricsOpen, onBack = onCollapse)
    androidx.activity.compose.BackHandler(enabled = lyricsOpen && !showQueue) { lyricsOpen = false }

    val isLandscape = com.korenskoy.yandexmusic.utils.isLandscapeWindow()
    val resolvedIndex = currentIndex.takeIf { it in queue.indices && queue[it].idString == track.idString }
        ?: queue.indexOfFirst { it.idString == track.idString }
    val split = remember(queue, track.idString, resolvedIndex, source, repeatMode, passOver) {
        queueSplitOf(queue, track.idString, resolvedIndex, source, repeatMode, passOver)
    }
    val nextTrack = if (track.isRadio) null else split.next.firstOrNull()
    val durationMs = (track.durationMs ?: 0L).coerceAtLeast(0L)
    val direction = rememberTrackDirection(track.idString, resolvedIndex)

    // Pull-down to close, following the finger; reset on entry so a rapid re-open never keeps a stale offset
    val pull = remember { Animatable(0f) }
    LaunchedEffect(Unit) { pull.snapTo(0f) }
    val landscapeControlsScroll = rememberScrollState()
    val portraitScroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    var heightPx by remember { mutableFloatStateOf(0f) }
    val density = LocalDensity.current
    val cornerPx = with(density) { 28.dp.toPx() }
    val pullShape = remember(cornerPx) { RoundedCornerShape(cornerPx) }
    val closeVelocityPx = with(density) { PlayerGesture.CLOSE_VELOCITY_DP.dp.toPx() }

    val header = @Composable {
        PlayerHeader(
            sourceLabel = sourceLabel,
            isRadio = track.isRadio,
            onCollapse = onCollapse,
            queueOpen = showQueue,
            onQueue = { showQueue = true },
            onMenu = { menuOpen = true },
            menuOpen = menuOpen || timerOpen || askRemoveTrack != null || lyricsOpen,
            onShare = onShareClick?.takeUnless { track.isRadio || track.isLocal }
        )
        SleepTimerCaption(state = sleepTimer)
    }
    // The words of the track take the cover's place while asked for; auto-retry only while open
    val lyrics = rememberLyrics(track, autoRetry = lyricsOpen)
    LaunchedEffect(lyrics == null, lyrics?.answer) { if (lyricsClose(lyrics)) lyricsOpen = false }
    if (expanded) {
        VoiceDestinationEffect(
            VoiceDestination.MENU, VoiceDestination.QUEUE, VoiceDestination.LYRICS,
            VoiceDestination.TIMER, VoiceDestination.QUALITY, VoiceDestination.DELIVERY
        ) { target ->
            showQueue = false
            menuOpen = false
            timerOpen = false
            askRemoveTrack = null
            when (target) {
                VoiceDestination.MENU -> menuOpen = true
                VoiceDestination.QUEUE -> if (!track.isRadio) showQueue = true
                VoiceDestination.LYRICS -> if (lyrics?.offered == true) lyricsOpen = true
                VoiceDestination.TIMER -> timerOpen = true
                VoiceDestination.QUALITY -> onQualityClick()
                VoiceDestination.DELIVERY -> onDeliveryClick()
                else -> Unit
            }
        }
        if (menuOpen) {
            val catalog = !track.isRadio && !track.isLocal
            PlayerMenu(
                title = track.title ?: stringResource(R.string.bez_nazvaniya),
                offline = offline.takeIf { catalog }, onDownload = onDownloadClick,
                onAddToPlaylist = onAddToPlaylist.takeIf { catalog },
                onTrackWave = onTrackWave.takeIf { catalog },
                lyricsOpen = lyricsOpen,
                onLyrics = if (lyrics?.offered == true) ({ lyricsOpen = !lyricsOpen }) else null,
                repeatMode = repeatMode,
                onRepeat = onCycleRepeat.takeIf { showRepeatAndShuffle || (!track.isRadio && source == PlaylistSource.VIBE) },
                shuffled = shuffled,
                onShuffle = onToggleShuffle.takeIf { showRepeatAndShuffle },
                timerActive = sleepTimer != null, onTimer = { timerOpen = true },
                onClose = { menuOpen = false }
            )
        }
        if (timerOpen) {
            SleepTimerWindow(
                active = sleepTimer != null, allowEndOfTrack = !track.isRadio,
                onMinutes = onSleepTimer, onEndOfTrack = onSleepAtEndOfTrack,
                onCancel = onCancelSleepTimer, onClose = { timerOpen = false }
            )
        }
    }
    val cover = @Composable { modifier: Modifier ->
        PlayerCover(track, direction, isPlaying, coverModifier, onPrevClick, onNextClick, modifier, swipeEnabled = !lyricsOpen) {
            AnimatedVisibility(
                visible = lyricsOpen && lyrics != null,
                modifier = Modifier.remoteLayer(expanded && lyricsOpen && lyrics != null && !showQueue),
                enter = fadeIn(HiFiMotion.quick()),
                exit = fadeOut(HiFiMotion.quick())
            ) {
                if (lyrics != null) LyricsPanel(
                    lyrics = lyrics,
                    onClose = { lyricsOpen = false },
                    progress = progress,
                    onSeek = onSeekTo
                )
            }
        }
    }
    @OptIn(ExperimentalLayoutApi::class)
    val soundBadges = @Composable { mod: Modifier ->
        val originalLabel = stringResource(R.string.original_version_badge)
        val measuredQuality = LocalStreamQuality.current?.takeIf { it.isNotBlank() }
        val rawQuality = measuredQuality ?: if (track.isRadio) stringResource(R.string.radio_title) else null
        val (qualityToShow, showOriginalBadge) = resolveOriginalChips(
            streamQuality = rawQuality,
            isOriginalVersion = isOriginalVersion,
            isRadio = track.isRadio,
            isLocal = track.isLocal,
            originalLabel = originalLabel
        )
        FlowRow(
            modifier = mod,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            // Keep format and network together. Only the format shrinks in a narrow split.
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                if (qualityToShow != null) QualityChip(
                    onClick = onQualityClick.takeIf { measuredQuality != null },
                    text = qualityToShow,
                    modifier = Modifier.weight(1f, fill = false)
                )
                PlayerDeliveryButton(onDeliveryClick)
            }
            if (showOriginalBadge) {
                Box(
                    Modifier
                        .height(28.dp)
                        .clip(CircleShape)
                        .background(palette.pillFill, CircleShape)
                        .border(1.dp, palette.glassBorder, CircleShape)
                        .then(
                            if (qualityToShow == null && !track.isRadio) {
                                Modifier.clickable(
                                    onClickLabel = stringResource(R.string.quality_details_title),
                                    onClick = onQualityClick
                                )
                            } else {
                                Modifier
                            }
                        )
                        .padding(horizontal = 11.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = originalLabel,
                        color = palette.textPrimary,
                        fontSize = 11.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
    val details = @Composable { compact: Boolean, tightLandscape: Boolean ->
        TitleRow(track, direction, compact)
        Spacer(Modifier.height(if (tightLandscape) 4.dp else 10.dp))
        soundBadges(Modifier.fillMaxWidth())
        Spacer(Modifier.height(if (tightLandscape) 2.dp else if (compact) 4.dp else 12.dp))
        if (track.isRadio) {
            HiFiLiveLine(height = 44f, isPlaying = isPlaying)
            Spacer(Modifier.height(if (tightLandscape) 4.dp else 12.dp))
        } else {
            PlayerTimeline(progress, durationMs, isPlaying, onSeekTo)
        }
        Spacer(Modifier.height(if (tightLandscape) 2.dp else if (compact) 6.dp else 14.dp))
        PlayerControls(
            isPlaying = isPlaying,
            isLiked = isLiked,
            isRadio = track.isRadio,
            canReact = !track.isLocal,
            compact = compact,
            onDislike = onDislikeClick,
            onPrev = onPrevClick,
            onPlayPause = onPlayPauseClick,
            onNext = onNextClick,
            onLike = onToggleLike
        )
    }

    val canPullToCollapse by remember(isLandscape, landscapeControlsScroll, portraitScroll) {
        androidx.compose.runtime.derivedStateOf {
            val landscapeAtTop = (!isLandscape || landscapeControlsScroll.value == 0)
            val portraitAtTop = isLandscape || portraitScroll.value == 0
            landscapeAtTop && portraitAtTop
        }
    }
    val groundColor = palette.ground
    Box(
        modifier = Modifier
            .fillMaxSize()
            .remoteLayer(expanded)
            .onSizeChanged { heightPx = it.height.toFloat() }
            .graphicsLayer {
                val pulled = pull.value
                val p = back.value
                translationY = pulled
                val s = 1f - 0.08f * p - 0.05f * (pulled / size.height.coerceAtLeast(1f))
                scaleX = s
                scaleY = s
                if (pulled > 0f || p > 0f) {
                    shape = pullShape
                    clip = true
                }
            }
            .background(groundColor)
            .draggable(
                orientation = Orientation.Vertical,
                enabled = !showQueue && !lyricsOpen && canPullToCollapse,
                state = rememberDraggableState { delta ->
                    scope.launch { pull.snapTo((pull.value + delta).coerceAtLeast(0f)) }
                },
                onDragStopped = { velocity ->
                    if (PlayerGesture.shouldClose(pull.value, heightPx, velocity, closeVelocityPx)) {
                        onCollapse()
                        pull.snapTo(0f)
                    } else {
                        pull.animateTo(0f, HiFiMotion.spring())
                    }
                }
            )
    ) {
        // Living background: the app tint and (Android 12+) the cover itself, blurred; then a vignette
        // around the cover and a fade to the ground under the controls
        HiFiBackdrop(coverUrl = if (track.isRadio) null else track.coverUri.toCoverUrl(CoverSize.Small), bottomFade = false)
        Box(
            Modifier
                .fillMaxSize()
                .drawWithCache {
                    if (size.width <= 0f || size.height <= 0f) return@drawWithCache onDrawBehind {}
                    val vignette = Brush.radialGradient(
                        0.3f to Color.Transparent,
                        1f to groundColor.copy(alpha = 0.80f),
                        center = Offset(size.width / 2f, size.height * 0.3f),
                        radius = (maxOf(size.width, size.height) * 0.62f).coerceAtLeast(1f)
                    )
                    val fade = Brush.verticalGradient(
                        0f to Color.Transparent,
                        1f to groundColor,
                        startY = size.height * 0.45f,
                        endY = size.height * 0.84f
                    )
                    onDrawBehind {
                        drawRect(vignette)
                        drawRect(fade)
                    }
                }
        )

        if (isLandscape) BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .safeDrawingPadding()
        ) {
            val isStrip = maxHeight - 24.dp < PLAYER_STRIP_HEIGHT && maxWidth - 48.dp >= PLAYER_STRIP_MIN_WIDTH
            val tightLandscape = !isStrip && maxWidth < 460.dp
            val vPad = if (isStrip && maxHeight < 230.dp) 4.dp else if (tightLandscape) 6.dp else 12.dp
            val hPad = if (tightLandscape) 12.dp else 24.dp
            val colGap = if (tightLandscape) 12.dp else 28.dp
            val coverShare = if (tightLandscape) 0.34f else LANDSCAPE_COVER_SHARE
            val innerWidth = (maxWidth - hPad * 2).coerceAtLeast(0.dp)
            val innerHeight = (maxHeight - vPad * 2).coerceAtLeast(0.dp)
            Box(Modifier.fillMaxSize().padding(horizontal = hPad, vertical = vPad)) {
            // As tall as the screen, but never more than 42% of its width: on a low wide unit (800 × 480) the
            // title, its buttons and the controls keep their room beside it (narrower on < 460 dp split/free windows)
            val coverSide = minOf(innerHeight, innerWidth * coverShare).coerceAtLeast(0.dp)
            // A strip (a launcher's lower part, a low split window): one row — the cover, the title over its
            // timeline, the controls — instead of a column whose controls went under the window's edge
            if (isStrip) {
                val stripGap = if (innerWidth < 720.dp) 10.dp else 18.dp
                val stripControlsW = minOf(PLAYER_STRIP_CONTROLS, (innerWidth * 0.38f).coerceAtLeast(180.dp))
                val maxCoverForCenter = (innerWidth - stripControlsW - stripGap * 2 - 220.dp).coerceAtLeast(0.dp)
                val stripCoverSide = minOf(innerHeight, innerWidth * PLAYER_STRIP_COVER_SHARE, maxCoverForCenter).coerceAtLeast(0.dp)
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(stripGap),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val stripCover = @Composable {
                        if (stripCoverSide >= 48.dp) cover(Modifier.size(stripCoverSide))
                    }
                    if (!coverOnRight) stripCover()
                    Column(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .verticalScroll(landscapeControlsScroll),
                        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)
                    ) {
                        header()
                        TitleRow(track, direction, compact = true)
                        soundBadges(Modifier.fillMaxWidth())
                        if (track.isRadio) HiFiLiveLine(height = 34f, isPlaying = isPlaying) else {
                            PlayerTimeline(progress, durationMs, isPlaying, onSeekTo, height = 34f)
                            if (nextTrack != null) NextPlate(nextTrack, queueOpen = showQueue, onClick = { showQueue = true })
                        }
                    }
                    Box(Modifier.width(stripControlsW)) {
                        PlayerControls(
                            isPlaying = isPlaying, isLiked = isLiked, isRadio = track.isRadio, canReact = !track.isLocal, compact = true,
                            onDislike = onDislikeClick, onPrev = onPrevClick, onPlayPause = onPlayPauseClick, onNext = onNextClick, onLike = onToggleLike
                        )
                    }
                    if (coverOnRight) stripCover()
                }
            } else Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(colGap),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val tightScroll = tightLandscape && innerHeight < 360.dp
                val scrollableControls = innerHeight < PLAYER_STRIP_HEIGHT || tightScroll ||
                    (!track.isRadio && innerHeight < 455.dp)
                val controls = @Composable {
                    Column(
                        Modifier
                            .weight(1f)
                            .widthIn(max = 560.dp)
                            .then(
                                if (scrollableControls) Modifier.verticalScroll(landscapeControlsScroll)
                                else Modifier.fillMaxHeight()
                            )
                    ) {
                        header()
                        if (scrollableControls) Spacer(Modifier.height(6.dp)) else Spacer(Modifier.weight(1f))
                        details(true, tightLandscape)
                        if (!track.isRadio) {
                            Spacer(Modifier.height(10.dp))
                            if (nextTrack != null) NextPlate(nextTrack, queueOpen = showQueue, onClick = { showQueue = true })
                            else Spacer(Modifier.height(64.dp))
                        }
                    }
                }
                val coverBox = @Composable { cover(Modifier.size(coverSide)) }
                if (coverOnRight) { controls(); coverBox() } else { coverBox(); controls() }
            }
            }
        } else {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxHeight()
                    // A phone's width on a phone; wider on a tablet, so the cover grows with the screen
                    .widthIn(max = com.korenskoy.yandexmusic.presentation.hifi.Adaptive.standingColumn(com.korenskoy.yandexmusic.utils.currentWindowSizeDp().widthDp))
                    .align(Alignment.TopCenter)
                    .safeDrawingPadding()
            ) {
                val portraitCompact = maxHeight < 560.dp
                val portraitScrollable = maxHeight < 480.dp
                // Leave room for the cover on short phones without shrinking the transport controls.
                // Gradual spacing also avoids a jump when a split gains or loses a single pixel.
                val room = ((maxHeight.value - 620f) / 100f).coerceIn(0f, 1f)
                val coverGap = (10f + room * 10f).dp
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .then(if (portraitScrollable) Modifier.verticalScroll(portraitScroll) else Modifier)
                        .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = (10f + room * 6f).dp)
                ) {
                    header()
                    val coverMod = if (portraitScrollable) {
                        Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 220.dp).padding(top = 10.dp, start = 16.dp, end = 16.dp)
                    } else {
                        Modifier.weight(1f).fillMaxWidth().padding(top = coverGap, start = 22.dp, end = 22.dp)
                    }
                    cover(coverMod)
                    Spacer(Modifier.height((10f + room * 12f).dp))
                    details(portraitCompact, false)
                    if (!track.isRadio) {
                        Spacer(Modifier.height(coverGap))
                        // The plate's place is kept while the queue loads, so the controls do not jump
                        if (nextTrack != null) NextPlate(nextTrack, queueOpen = showQueue, onClick = { showQueue = true })
                        else Spacer(Modifier.height(64.dp))
                    }
                }
            }
        }

        QueueSheet(
            visible = showQueue,
            split = split,
            isPlaying = isPlaying,
            sourceLabel = sourceLabel,
            isFetchingMore = isFetchingMoreQueue,
            fullHeight = isLandscape,
            onDismiss = { showQueue = false },
            onTrackSelect = onTrackSelect,
            onRemove = onRemoveFromQueue,
            onMove = onMoveInQueue,
            onLoadMore = onLoadMoreQueue
        )
    }
}

/** Lying down, the cover takes at most this share of the width. */
private const val LANDSCAPE_COVER_SHARE = 0.42f

/** Lying lower than this (inside the bars and the margins), the player is one row: see the strip above. */
private val PLAYER_STRIP_HEIGHT = 300.dp

/** Narrower than this the row holds no title beside the controls: the column stays (a phone's third lying). */
private val PLAYER_STRIP_MIN_WIDTH = 600.dp

/** The controls' share of the strip: five round buttons at their compact size. */
private val PLAYER_STRIP_CONTROLS = 300.dp

/** The strip's cover: as tall as the strip, never more than this share of its width. */
private const val PLAYER_STRIP_COVER_SHARE = 0.25f

/** Which way the track changed (see [PlayerGesture.direction]); remembered between compositions, not state. */
@Composable
private fun rememberTrackDirection(trackId: String, queueIndex: Int): Int {
    val last = remember { IntArray(1) { queueIndex } }
    return remember(trackId) {
        val d = PlayerGesture.direction(last[0], queueIndex)
        last[0] = queueIndex
        d
    }
}
