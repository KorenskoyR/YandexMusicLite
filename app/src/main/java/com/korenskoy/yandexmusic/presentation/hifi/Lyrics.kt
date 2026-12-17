package com.korenskoy.yandexmusic.presentation.hifi

import android.os.SystemClock
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.lyrics.LyricLine
import com.korenskoy.yandexmusic.data.lyrics.LyricsAnswer
import com.korenskoy.yandexmusic.data.lyrics.LyricsRules
import kotlinx.coroutines.delay
import kotlin.math.abs

/** Where the words of tracks come from; the default knows none (previews, screenshots). */
@Immutable
class LyricsUi(
    val known: (String) -> LyricsAnswer? = { null },
    val load: suspend (String) -> LyricsAnswer = { LyricsAnswer.None },
    val hasOverride: (String) -> Boolean = { false },
    val isOnline: () -> Boolean = { true }
)

val LocalLyrics = compositionLocalOf { LyricsUi() }

/** The words of one track as the screen sees them. */
@Immutable
class TrackLyrics(
    /** The words, "none", "failed", or null while asked. */
    val answer: LyricsAnswer?,
    /** Whether the "Текст" button is shown: only once the words have come, so it never shows and then goes. */
    val offered: Boolean,
    val retry: () -> Unit
)

/**
 * The words of [track]: asked when it is shown, if Yandex did not say it has none. Null for a track that can
 * have no words (a station, the user's own file).
 */
@Composable
fun rememberLyrics(track: TrackDetailsDto?, autoRetry: Boolean = false): TrackLyrics? {
    val ui = LocalLyrics.current
    val id = track?.takeIf { LyricsRules.canHave(it) || (!it.isRadio && !it.isLocal && ui.hasOverride(it.idString)) }?.idString ?: return null
    var attempt by remember(id) { mutableIntStateOf(0) }
    // One state per track: a new track starts from what is known about it in the same frame, never from the last one's words
    val state = remember(id) { mutableStateOf(ui.known(id)) }
    LaunchedEffect(id, attempt, autoRetry) {
        if (state.value != null && state.value != LyricsAnswer.Failed) return@LaunchedEffect
        if (state.value == LyricsAnswer.Failed && !autoRetry && attempt == 0) return@LaunchedEffect
        state.value = null
        // Retry only when the lyrics panel is open and the device is online; closed panel/offline does a single lookup (cache/one shot).
        val maxTries = if (autoRetry && ui.isOnline()) LOAD_TRIES else 1
        for (n in 1..maxTries) {
            val got = ui.load(id)
            state.value = got
            if (got != LyricsAnswer.Failed || !autoRetry || !ui.isOnline()) break
            if (n < maxTries) delay(RETRY_MS * n)
        }
    }
    val answer = state.value
    val offered = answer is LyricsAnswer.Synced || answer is LyricsAnswer.Text
    return TrackLyrics(answer, offered) { attempt++ }
}

/**
 * Whether open words close: the track cannot have any (a station, a file of the user's own) or Yandex has none for
 * it. While the next track's words are asked for, or the asking failed for a moment, they stay open.
 */
fun lyricsClose(lyrics: TrackLyrics?): Boolean = lyrics == null || lyrics.answer == LyricsAnswer.None

/** Asking for the words: this many times at most, the pauses growing from [RETRY_MS]. */
private const val LOAD_TRIES = 3
private const val RETRY_MS = 4_000L

/** The words get about this many letters' width per line at their largest; below [MIN_TYPE] sp they do not go. */
private const val FIT_LETTERS = 17f
private const val MIN_TYPE = 13f

/** Lead the audio position slightly so the line lights up as singing begins. */
private const val LEAD_MS = 250L

/** Manual scrolling pauses automatic lyric following for this long. */
private const val USER_SCROLL_PAUSE_MS = 3_500L

/** A jump of more lines than this (a seek, a long pause) is made at once, not animated through every line. */
private const val FAR_LINES = 3

/**
 * The words over a cover: darkened background, smooth scrolling, softly faded edges.
 * For synced lyrics, lines highlight dynamically in rhythm with [progress], and tapping a line calls [onSeek].
 */
@Composable
fun LyricsPanel(
    lyrics: TrackLyrics,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    progress: () -> Long = { 0L },
    onSeek: (Long) -> Unit = {},
    fontSize: TextUnit = 19.sp,
    lineHeight: TextUnit = 28.sp,
    padding: Dp = 22.dp,
    veil: Color = Color.Black.copy(alpha = 0.74f)
) {
    val answer = lyrics.answer
    BoxWithConstraints(
        modifier
            .fillMaxSize()
            .background(veil)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClickLabel = stringResource(if (answer == LyricsAnswer.Failed) R.string.lyrics_failed else R.string.lyrics_hide)
            ) { if (answer == LyricsAnswer.Failed) lyrics.retry() else onClose() },
        contentAlignment = Alignment.Center
    ) {
        // LocalDensity is already scaled by uiScale in MainActivity; do not multiply a second time.
        val lite = LocalHiFiLite.current
        val desiredFont = fontSize
        val desiredLine = lineHeight
        val fit = with(LocalDensity.current) { (maxWidth / FIT_LETTERS).toSp() }
        // A type already under the least (a small car screen) is not grown, and the range never turns empty
        val shrink = if (desiredFont.value > 0f) {
            (fit.value / desiredFont.value).coerceIn(minOf(MIN_TYPE / desiredFont.value, 1f), 1f)
        } else 1f
        val scaledFontSize = desiredFont * shrink
        val scaledLineHeight = desiredLine * shrink

        when (answer) {
            null -> HiFiActivityIndicator(
                color = Color.White.copy(alpha = 0.8f),
                size = 36.dp
            )
            is LyricsAnswer.Synced -> SyncedLyricsView(
                lines = answer.lines,
                progress = progress,
                onSeek = onSeek,
                fontSize = scaledFontSize,
                lineHeight = scaledLineHeight,
                padding = padding,
                modifier = Modifier.fillMaxSize()
            )
            is LyricsAnswer.Text -> {
                val scroll = rememberScrollState()
                val fadeMod = if (lite) Modifier else Modifier
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                    .drawWithContent {
                        drawContent()
                        val edge = padding.toPx()
                        if (scroll.canScrollBackward && edge > 0f) {
                            drawRect(Brush.verticalGradient(0f to Color.Transparent, 1f to Color.Black, endY = edge), blendMode = BlendMode.DstIn)
                        }
                        if (scroll.canScrollForward && edge > 0f) {
                            drawRect(
                                Brush.verticalGradient(0f to Color.Black, 1f to Color.Transparent, startY = size.height - edge, endY = size.height),
                                blendMode = BlendMode.DstIn
                            )
                        }
                    }
                Column(
                    Modifier
                        .fillMaxSize()
                        .then(fadeMod)
                        .verticalScroll(scroll)
                        .padding(padding)
                ) {
                    Text(answer.text, color = Color.White, fontSize = scaledFontSize, lineHeight = scaledLineHeight, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(padding))
                    Text(stringResource(R.string.lyrics_source), color = Color.White.copy(alpha = 0.55f), fontSize = scaledFontSize * 0.62f, lineHeight = scaledFontSize * 0.86f)
                }
            }
            else -> Text(
                stringResource(if (answer == LyricsAnswer.Failed) R.string.lyrics_failed else R.string.lyrics_none),
                color = Color.White.copy(alpha = 0.82f),
                fontSize = scaledFontSize * 0.84f,
                lineHeight = scaledLineHeight * 0.84f,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(padding)
            )
        }
    }
}

@Composable
private fun SyncedLyricsView(
    lines: List<LyricLine>,
    progress: () -> Long,
    onSeek: (Long) -> Unit,
    fontSize: TextUnit,
    lineHeight: TextUnit,
    padding: Dp,
    modifier: Modifier = Modifier
) {
    val lite = LocalHiFiLite.current
    val listState = rememberLazyListState()
    val latestProgress = androidx.compose.runtime.rememberUpdatedState(progress)
    val currentLineIndex by remember(lines) {
        derivedStateOf { LyricsRules.currentIndex(lines, latestProgress.value() + LEAD_MS) }
    }
    // Following pauses only for the user's own finger: the list's own animated scroll is a scroll in progress too, and
    // counting it as the user's paused following after every line — the current line ran off the bottom (1.14.8)
    var userScrolledUntilMs by remember { mutableLongStateOf(0L) }
    var dragging by remember { mutableStateOf(false) }
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> dragging = true
                is DragInteraction.Stop, is DragInteraction.Cancel -> {
                    dragging = false
                    userScrolledUntilMs = SystemClock.elapsedRealtime() + USER_SCROLL_PAUSE_MS
                }
            }
        }
    }
    // When the pause runs out the words come back to the current line by themselves, not at the next line only
    var resumed by remember { mutableIntStateOf(0) }
    LaunchedEffect(userScrolledUntilMs) {
        val wait = userScrolledUntilMs - SystemClock.elapsedRealtime()
        if (wait > 0) {
            delay(wait)
            resumed++
        }
    }

    var lastScrolledIndex by remember { mutableIntStateOf(-1) }
    var lastLines by remember { mutableStateOf<List<LyricLine>?>(null) }

    BoxWithConstraints(modifier = modifier) {
        LaunchedEffect(lines, currentLineIndex, resumed, dragging) {
            val linesChanged = lastLines !== lines
            if (linesChanged) {
                lastLines = lines
                lastScrolledIndex = -1
            }
            if (dragging || SystemClock.elapsedRealtime() < userScrolledUntilMs) return@LaunchedEffect
            if (lines.isEmpty()) return@LaunchedEffect
            if (currentLineIndex < 0) {
                if (linesChanged) listState.scrollToItem(0)
                return@LaunchedEffect
            }
            val target = currentLineIndex.coerceIn(0, lines.lastIndex)
            val jumped = lite || linesChanged || lastScrolledIndex == -1
            val far = jumped || abs(target - lastScrolledIndex) > FAR_LINES ||
                listState.layoutInfo.visibleItemsInfo.none { it.index == target }
            lastScrolledIndex = target
            // The current line at the top padding: about a third down the panel, the next lines in view under it
            if (far) listState.scrollToItem(target) else listState.animateScrollToItem(target)
        }

        LazyColumn(
            state = listState,
            userScrollEnabled = true,
            contentPadding = PaddingValues(
                top = maxHeight * 0.28f,
                bottom = maxHeight * 0.55f,
                start = padding,
                end = padding
            ),
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (lite) Modifier else Modifier
                        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                        .drawWithContent {
                            drawContent()
                            val edge = padding.toPx()
                            if (listState.canScrollBackward && edge > 0f) {
                                drawRect(
                                    Brush.verticalGradient(0f to Color.Transparent, 1f to Color.Black, endY = edge),
                                    blendMode = BlendMode.DstIn
                                )
                            }
                            if (listState.canScrollForward && edge > 0f) {
                                drawRect(
                                    Brush.verticalGradient(
                                        0f to Color.Black,
                                        1f to Color.Transparent,
                                        startY = size.height - edge,
                                        endY = size.height
                                    ),
                                    blendMode = BlendMode.DstIn
                                )
                            }
                        }
                )
        ) {
            itemsIndexed(
                items = lines,
                key = { i, line -> "${i}_${line.timeMs}" }
            ) { index, line ->
                val isCurrent = index == currentLineIndex
                val isPast = index < currentLineIndex
                val targetAlpha = when {
                    isCurrent -> 1f
                    isPast -> 0.35f
                    else -> 0.55f
                }
                val color by animateColorAsState(
                    targetValue = Color.White.copy(alpha = targetAlpha),
                    animationSpec = HiFiMotion.quick(),
                    label = "synced_line_color"
                )
                val targetScale = if (isCurrent) 1.03f else 1.0f
                val scale by animateFloatAsState(
                    targetValue = targetScale,
                    animationSpec = HiFiMotion.quick(),
                    label = "synced_line_scale"
                )

                Text(
                    text = line.text.ifBlank { "♪" },
                    color = color,
                    fontSize = fontSize,
                    lineHeight = lineHeight,
                    fontWeight = if (isCurrent) FontWeight.ExtraBold else FontWeight.SemiBold,
                    modifier = Modifier
                        .fillMaxWidth()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0.5f)
                        }
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            role = Role.Button,
                            onClickLabel = stringResource(R.string.lyrics_seek_line)
                        ) {
                            userScrolledUntilMs = 0L
                            resumed++
                            onSeek(line.timeMs)
                        }
                        .padding(vertical = (lineHeight.value - fontSize.value).dp.coerceIn(3.dp, 8.dp))
                )
            }

            item("source") {
                Spacer(Modifier.height(padding))
                Text(
                    text = stringResource(R.string.lyrics_source),
                    color = Color.White.copy(alpha = 0.55f),
                    fontSize = fontSize * 0.62f,
                    lineHeight = fontSize * 0.86f
                )
            }
        }
    }
}
