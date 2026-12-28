package com.korenskoy.yandexmusic.presentation.player

import androidx.compose.material.icons.rounded.Share
import com.korenskoy.yandexmusic.presentation.hifi.LocalTrackLinks
import com.korenskoy.yandexmusic.presentation.hifi.hasArtistPage
import com.korenskoy.yandexmusic.presentation.hifi.showsExplicit
import com.korenskoy.yandexmusic.presentation.hifi.TrackHeadline
import com.korenskoy.yandexmusic.presentation.hifi.toArtist
import com.korenskoy.yandexmusic.presentation.hifi.toAlbum
import com.korenskoy.yandexmusic.presentation.hifi.remoteOpener
import androidx.compose.ui.unit.TextUnit
import com.korenskoy.yandexmusic.presentation.hifi.rememberAiMark
import com.korenskoy.yandexmusic.presentation.hifi.AiChip
import androidx.compose.ui.unit.Dp
import androidx.compose.material.icons.rounded.MoreVert
import android.os.SystemClock
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import com.korenskoy.yandexmusic.utils.cover
import com.korenskoy.yandexmusic.utils.CoverSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import coil3.request.crossfade
import com.korenskoy.yandexmusic.presentation.hifi.hifiRecessed
import com.korenskoy.yandexmusic.presentation.hifi.hifiSoftShadow
import com.korenskoy.yandexmusic.utils.toCoverUrl
import androidx.compose.animation.togetherWith
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode as AnimRepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material3.Icon
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.min
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.SleepTimerState
import com.korenskoy.yandexmusic.presentation.hifi.GlassCircleButton
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.hifi.HiFiMotion
import com.korenskoy.yandexmusic.presentation.hifi.HiFiTimeline
import com.korenskoy.yandexmusic.presentation.hifi.LocalHiFiLite
import com.korenskoy.yandexmusic.presentation.hifi.TimelineMath
import com.korenskoy.yandexmusic.presentation.player.components.RadioCoverCard

internal val CoverShape = RoundedCornerShape(24.dp)
private val PlateFill = Color(0x6B080A14)

/** A new track slides a quarter of the way in from the side it came from and fades in; instant in lite mode. */
internal fun trackChange(direction: Int, lite: Boolean): ContentTransform =
    if (lite) {
        EnterTransition.None togetherWith ExitTransition.None
    } else {
        (slideInHorizontally(HiFiMotion.large()) { it * direction / 4 } + fadeIn(HiFiMotion.standard())) togetherWith
            (slideOutHorizontally(HiFiMotion.standard()) { -it * direction / 4 } + fadeOut(HiFiMotion.quick()))
    }

// --- Header -----------------------------------------------------------------------------------------

@Composable
internal fun PlayerHeader(
    sourceLabel: String,
    isRadio: Boolean,
    onCollapse: () -> Unit,
    onQueue: () -> Unit,
    queueOpen: Boolean,
    onMenu: () -> Unit,
    menuOpen: Boolean,
    onShare: (() -> Unit)? = null
) {
    val palette = HiFi.palette
    BoxWithConstraints(Modifier.fillMaxWidth()) {
    // On a narrow phone (360 dp) the balancing space would leave the caption too little room for both words
        val balanced = maxWidth >= 350.dp
        val buttonSize = ((maxWidth - 36.dp) / 4).coerceIn(28.dp, 44.dp)
        val buttonGap = if (maxWidth < 245.dp) 4.dp else 8.dp
    Row(
        modifier = Modifier.fillMaxWidth().height(44.dp),
        verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(buttonGap)
    ) {
        GlassCircleButton(onClick = onCollapse, contentDescription = stringResource(R.string.cd_svernut_pleer), size = buttonSize) {
            Icon(Icons.Default.KeyboardArrowDown, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(28.dp))
        }
        // Share button beside Collapse (or balancing spacer when Share is unavailable)
        if (onShare != null) {
            GlassCircleButton(onClick = onShare, contentDescription = stringResource(R.string.cd_share), size = buttonSize) {
                Icon(Icons.Rounded.Share, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(20.dp))
            }
        } else if (balanced) {
            Spacer(Modifier.width(44.dp))
        }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            // A narrow window (a split screen, a player lying in 480 dp): the caption shrinks rather than gets cut
            androidx.compose.foundation.text.BasicText(
                text = stringResource(R.string.full_player_seychas_igraet),
                style = androidx.compose.ui.text.TextStyle(
                    color = palette.textSecondary,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.14.em
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(minFontSize = 8.sp, maxFontSize = 12.sp, stepSize = 0.5.sp)
            )
            if (sourceLabel.isNotEmpty()) {
                Text(
                    text = sourceLabel,
                    color = palette.textPrimary.copy(alpha = 0.88f),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
            if (isRadio) {
                if (balanced) Spacer(Modifier.width(buttonSize))
        } else {
            GlassCircleButton(
                onClick = onQueue,
                contentDescription = stringResource(R.string.cd_ochered),
                modifier = Modifier.remoteOpener(queueOpen),
                    size = buttonSize
            ) {
                Icon(Icons.AutoMirrored.Filled.QueueMusic, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(21.dp))
            }
            }
            GlassCircleButton(
                onClick = onMenu,
                contentDescription = stringResource(R.string.interface_menu),
                modifier = Modifier.remoteOpener(menuOpen),
                size = buttonSize
            ) {
                Icon(Icons.Rounded.MoreVert, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(22.dp))
            }
    }
    }
}


/** "Сон через 12 мин" / "Сон в конце трека"; refreshes every 15 s while a timer runs. */
@Composable
internal fun SleepTimerCaption(state: SleepTimerState?) {
    if (state == null) return
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(state) {
        while (true) {
            now = SystemClock.elapsedRealtime()
            kotlinx.coroutines.delay(15_000L)
        }
    }
    val text = if (state.atEndOfTrack || state.endsAtElapsedMs == null) {
        stringResource(R.string.sleep_caption_end_of_track)
    } else {
        val minutes = ((state.endsAtElapsedMs - now + 59_999L) / 60_000L).coerceAtLeast(1L).toInt()
        stringResource(R.string.sleep_caption_minutes, minutes)
    }
    Text(
        text = text,
        color = HiFi.palette.textPrimary.copy(alpha = 0.80f),
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
    )
}

// --- Cover ------------------------------------------------------------------------------------------

/** The cover, as large as fits; swipe it left / right for the next / previous track. */
@Suppress("ModifierParameter")
@Composable
internal fun PlayerCover(
    track: TrackDetailsDto,
    direction: Int,
    isPlaying: Boolean,
    coverModifier: Modifier,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier,
    swipeEnabled: Boolean = true,
    /** Drawn over the cover inside its frame: the words of the track. */
    overlay: @Composable () -> Unit = {}
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val lite = LocalHiFiLite.current
    // Subtle "breathing" while music plays; read in the layer, never recomposes
    val breath: State<Float>? = if (isPlaying && !lite && !track.isRadio) {
        rememberInfiniteTransition(label = "cover_breath").animateFloat(
            initialValue = 1f,
            targetValue = 1.035f,
            animationSpec = infiniteRepeatable(tween(6000, easing = LinearEasing), AnimRepeatMode.Reverse),
            label = "cover_scale"
        )
    } else null
    var swipe by remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    val shownSwipe by animateFloatAsState(swipe, spring(stiffness = Spring.StiffnessMedium), label = "swipe_offset")
    val prev by rememberUpdatedState(onPrev)
    val next by rememberUpdatedState(onNext)
    val swipeThresholdPx = with(density) { 72.dp.toPx() }
    val swipeLimitPx = with(density) { 140.dp.toPx() }

    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        // As big as its place: the standing column and the lying share already size it to the screen (a phone's
        // 440 was a ceiling on a tablet too)
        val side = min(min(maxWidth, maxHeight), 720.dp).coerceAtLeast(0.dp)
        Box(
            Modifier
                .size(side)
                .graphicsLayer { translationX = shownSwipe }
                .pointerInput(swipeEnabled, swipeThresholdPx, swipeLimitPx) {
                    if (!swipeEnabled) {
                        swipe = 0f
                        return@pointerInput
                    }
                    detectHorizontalDragGestures(
                        onDragEnd = {
                            if (swipe > swipeThresholdPx) prev() else if (swipe < -swipeThresholdPx) next()
                            swipe = 0f
                        },
                        onDragCancel = { swipe = 0f }
                    ) { change, dragAmount ->
                        change.consume()
                        swipe = (swipe + dragAmount).coerceIn(-swipeLimitPx, swipeLimitPx)
                    }
                }
        ) {
            if (track.isRadio) {
                RadioCoverCard(
                    coverUrl = track.coverUri.toCoverUrl(CoverSize.Large) ?: "",
                    stationName = track.title.orEmpty(),
                    showLiveBadge = isPlaying,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Box(
                    Modifier
                        .fillMaxSize()
                        .then(coverModifier)
                        .hifiSoftShadow(CoverShape, 30.dp, if (HiFi.palette.isDark) Color.Black.copy(alpha = 0.55f) else Color(0xFF11141C).copy(alpha = 0.22f))
                        .clip(CoverShape)
                        .background(HiFi.palette.placeholder)
                ) {
                    // A new track's cover slides in from the side it came from, inside the same frame
                    AnimatedContent(
                        targetState = track,
                        contentKey = { it.idString },
                        transitionSpec = { trackChange(direction, lite) },
                        label = "cover_change"
                    ) { shown ->
                        AsyncImage(
                            model = ImageRequest.Builder(context).cover(shown.coverUri, CoverSize.Large).crossfade(true).build(),
                            contentDescription = stringResource(R.string.cd_oblozhka),
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    val s = breath?.value ?: 1f
                                    scaleX = s
                                    scaleY = s
                                }
                        )
                    }
                    // Gloss from the top-left and a hairline rim
                    Spacer(
                        Modifier
                            .fillMaxSize()
                            .drawWithCache {
                                val gloss = Brush.linearGradient(
                                    0f to Color.White.copy(alpha = 0.20f),
                                    0.4f to Color.Transparent,
                                    start = Offset(size.width * 0.33f, 0f),
                                    end = Offset(size.width * 0.67f, size.height)
                                )
                                val r = CornerRadius(24.dp.toPx())
                                onDrawBehind {
                                    drawRect(gloss)
                                    drawRoundRect(Color.White.copy(alpha = 0.10f), cornerRadius = r, style = Stroke(1.dp.toPx()))
                                }
                            }
                    )
                    overlay()
                }
            }
        }
    }
}

// --- Title, quality, timeline ------------------------------------------------------------------------

/**
 * Resolves the quality + original badges for a track without duplicating "Оригинал".
 * Returns (streamQualityToShow, showOriginalBadge).
 */
internal fun resolveOriginalChips(
    streamQuality: String?,
    isOriginalVersion: Boolean,
    isRadio: Boolean,
    isLocal: Boolean,
    originalLabel: String
): Pair<String?, Boolean> {
    if (!isOriginalVersion || isRadio || isLocal) return streamQuality to false
    val hasRealQuality = !streamQuality.isNullOrBlank() && !streamQuality.equals(originalLabel, ignoreCase = true)
    return if (hasRealQuality) streamQuality to true else null to true
}

@Composable
internal fun TitleRow(
    track: TrackDetailsDto,
    direction: Int,
    compact: Boolean
) {
    val palette = HiFi.palette
    val lite = LocalHiFiLite.current
    AnimatedContent(
        targetState = track,
        contentKey = { it.idString },
        transitionSpec = { trackChange(direction, lite) },
        label = "title_change",
        modifier = Modifier.fillMaxWidth()
    ) { t ->
        Column(Modifier.fillMaxWidth()) {
            TrackHeadline(
                title = t.title ?: stringResource(R.string.bez_nazvaniya),
                fontSize = if (compact) 22.sp else 26.sp,
                explicit = t.showsExplicit,
                color = palette.textPrimary,
                modifier = Modifier.toAlbum(t)
            )
            val aiMark = rememberAiMark(t)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = t.artists.joinToString(", ") { it.name ?: "" }.ifEmpty { stringResource(if (t.isRadio) R.string.car_source_radio else R.string.player_unknown_artist) },
                    color = palette.textSecondary,
                    fontSize = if (compact) 15.sp else 17.sp,
                    lineHeight = 22.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false).playerArtist(t)
                )
                if (aiMark != null) AiChip(Modifier.padding(start = 8.dp), fontSize = 11.sp, height = 20.dp, horizontal = 7.dp)
            }
        }
    }
}

@Composable
private fun Modifier.playerArtist(track: TrackDetailsDto): Modifier {
    if (LocalTrackLinks.current == null || !track.hasArtistPage()) return this
    // Reserve the entire hit area in the title column. Otherwise Compose extends a
    // single line into the quality and network buttons below, especially in a low strip.
    return toArtist(track).minimumInteractiveComponentSize()
}

/** A measured format opens details. The station label while it is unknown remains informational. */
@Composable
internal fun QualityChip(
    onClick: (() -> Unit)?,
    text: String,
    modifier: Modifier = Modifier
) {
    val palette = HiFi.palette
    Box(
        modifier = modifier
            .height(28.dp)
            .hifiRecessed(14.dp)
            .clip(CircleShape)
            .then(if (onClick == null) Modifier else Modifier.clickable(onClickLabel = stringResource(R.string.quality_details_title), onClick = onClick))
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text.uppercase(),
            color = palette.textPrimary.copy(alpha = 0.80f),
            fontSize = 11.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 0.12.em,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
internal fun PlayerTimeline(progress: () -> Long, durationMs: Long, isPlaying: Boolean, onSeek: (Long) -> Unit, height: Float = 44f) {
    var scrub by remember(durationMs) { mutableStateOf<Float?>(null) }
    Column(Modifier.fillMaxWidth()) {
        HiFiTimeline(progress, durationMs, isPlaying, onSeek, height = height, onScrub = { scrub = it })
        TimeReadout(progress, durationMs, scrub)
    }
}

/** "1:22 … −3:24": recomposes once a second (or with the finger), not with every progress tick. */
@Composable
internal fun TimeReadout(
    progress: () -> Long,
    durationMs: Long,
    scrub: Float?,
    fontSize: TextUnit = 13.sp,
    lineHeight: TextUnit = 16.sp,
    lift: Dp = 4.dp
) {
    val palette = HiFi.palette
    val currentProgress by rememberUpdatedState(progress)
    val second by remember(durationMs, scrub) {
        derivedStateOf { (scrub?.let { TimelineMath.seekPosition(it, durationMs) } ?: currentProgress()) / 1000L }
    }
    val (elapsed, remaining) = TimelineMath.readout(second * 1000L, durationMs)
    val color by animateColorAsState(
        if (scrub != null) palette.textPrimary.copy(alpha = 0.95f) else palette.textSecondary,
        HiFiMotion.quick(),
        label = "time_color"
    )
    Row(Modifier.fillMaxWidth().offset(y = -lift), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(elapsed, color = color, fontSize = fontSize, lineHeight = lineHeight, fontWeight = FontWeight.SemiBold, style = TextStyle(fontFeatureSettings = "tnum"))
        Text(remaining, color = color, fontSize = fontSize, lineHeight = lineHeight, fontWeight = FontWeight.SemiBold, style = TextStyle(fontFeatureSettings = "tnum"))
    }
}

// --- "Далее" plate -----------------------------------------------------------------------------------

/** What plays next, on a glass plate; information only — a tap opens the queue. */
@Composable
internal fun NextPlate(next: TrackDetailsDto, queueOpen: Boolean, onClick: () -> Unit) {
    val context = LocalContext.current
    val palette = HiFi.palette
    val plateFill = if (palette.isDark) PlateFill else palette.cardFill
    val highlightColors = if (palette.isDark) {
        listOf(Color.White.copy(alpha = 0.22f), Color.White.copy(alpha = 0.12f), Color.White.copy(alpha = 0.12f))
    } else {
        listOf(palette.glassBorder, palette.glassBorder, palette.glassBorder)
    }
    val title = next.title ?: stringResource(R.string.bez_nazvaniya)
    val artist = next.artists.joinToString(", ") { it.name ?: "" }
    Row(
        modifier = Modifier
            .remoteOpener(queueOpen)
            .fillMaxWidth()
            .height(64.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(plateFill)
            .drawWithCache {
                val r = CornerRadius(20.dp.toPx())
                val highlight = Brush.verticalGradient(0f to highlightColors[0], 0.08f to highlightColors[1], 1f to highlightColors[2])
                onDrawBehind { drawRoundRect(highlight, cornerRadius = r, style = Stroke(1.dp.toPx())) }
            }
            .clickable(onClickLabel = stringResource(R.string.cd_ochered), role = Role.Button, onClick = onClick)
            .padding(start = 10.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        AsyncImage(
            model = ImageRequest.Builder(context).cover(next.coverUri, CoverSize.Small).crossfade(true).build(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(palette.placeholder)
                .border(1.dp, palette.glassBorder, RoundedCornerShape(10.dp))
        )
        Column(Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.full_player_dalee),
                color = palette.textSecondary,
                fontSize = 10.sp,
                lineHeight = 13.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 0.18.em
            )
            androidx.compose.foundation.text.BasicText(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = palette.textPrimary)) { append(title) }
                    if (artist.isNotEmpty()) {
                        withStyle(SpanStyle(fontWeight = FontWeight.Medium, color = palette.textSecondary)) { append(" · $artist") }
                    }
                },
                style = TextStyle(fontSize = 15.sp, lineHeight = 1.2.em, letterSpacing = (-0.02).em),
                autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(minFontSize = 12.sp, maxFontSize = 15.sp, stepSize = 0.5.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Icon(
            Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = palette.textTertiary,
            modifier = Modifier.size(20.dp)
        )
    }
}
