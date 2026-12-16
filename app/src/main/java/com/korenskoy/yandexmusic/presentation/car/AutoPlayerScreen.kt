package com.korenskoy.yandexmusic.presentation.car

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.ThumbDown
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit

import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.domain.model.RepeatMode
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.hifi.HiFiKnob
import com.korenskoy.yandexmusic.presentation.hifi.HiFiTimeline
import com.korenskoy.yandexmusic.presentation.hifi.HiFiType
import com.korenskoy.yandexmusic.presentation.hifi.PlayPauseGlyph
import com.korenskoy.yandexmusic.presentation.hifi.TimelineMath
import com.korenskoy.yandexmusic.presentation.hifi.hifiAnodized
import com.korenskoy.yandexmusic.presentation.hifi.hifiGlass

@Composable
internal fun AutoPlayerScreen(
    landscape: Boolean,
    track: TrackDetailsDto?,
    isPlaying: Boolean,
    isBuffering: Boolean,
    progress: () -> Long,
    durationMs: Long,
    onSeek: (Long) -> Unit,
    onPlayPause: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onLike: (() -> Unit)?,
    isLiked: Boolean,
    onDislike: (() -> Unit)?,
    onAddToPlaylist: (() -> Unit)?,
    onOpenQueue: (() -> Unit)?,
    onOpenPlaylists: (() -> Unit)?,
    onOpenStations: (() -> Unit)?,
    onOpenSettings: (() -> Unit)?,
    onExit: () -> Unit,
    sources: List<DockItem>,
    onTuneWave: (() -> Unit)?,
    onShuffle: (() -> Unit)?,
    shuffled: Boolean,
    repeatMode: RepeatMode,
    onSetRepeatMode: ((RepeatMode) -> Unit)?,
    panel: (@Composable (Modifier) -> Unit)?,
    onClosePanel: () -> Unit
) {
    val palette = HiFi.palette
    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
        val compact = maxWidth < 480.dp
        val short = maxHeight < 320.dp
        val wideTransport = landscape && !compact && !short
        val splitControls = landscape && maxWidth >= 560.dp
        val largerButtons = landscape && maxWidth >= 360.dp
        val buttonSize = when {
            wideTransport -> 54.dp
            largerButtons -> 52.dp
            else -> 48.dp
        }
        val transportSize = if (wideTransport) 66.dp else buttonSize
        val transportWidth = if (wideTransport) 80.dp else buttonSize
        val playSize = when {
            wideTransport -> 84.dp
            largerButtons -> 60.dp
            else -> 56.dp
        }
        val margin = when {
            maxWidth < 336.dp -> 6.dp
            compact || short -> 12.dp
            else -> 24.dp
        }
        Column(
            Modifier.fillMaxSize().padding(horizontal = margin, vertical = if (short) 2.dp else 8.dp),
            verticalArrangement = Arrangement.spacedBy(if (short) 0.dp else 8.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stringResource(R.string.autoplayer_now_playing),
                    color = palette.textSecondary,
                    style = HiFiType.SectionCaps,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                SourcesMenu(sources, onTuneWave, buttonSize)
                onOpenPlaylists?.let {
                    PlayerButton(
                        Icons.AutoMirrored.Rounded.PlaylistPlay,
                        stringResource(R.string.library_playlists_row),
                        it,
                        size = buttonSize
                    )
                }
                onOpenQueue?.let {
                    PlayerButton(Icons.AutoMirrored.Rounded.QueueMusic, stringResource(R.string.cd_ochered), it, size = buttonSize)
                }
                onOpenStations?.let {
                    PlayerButton(Icons.Rounded.Radio, stringResource(R.string.car_stations), it, size = buttonSize)
                }
                onOpenSettings?.let {
                    PlayerButton(Icons.Rounded.Settings, stringResource(R.string.settings_title), it, size = buttonSize)
                }
                PlayerButton(Icons.Rounded.Close, stringResource(R.string.car_exit), onExit, size = buttonSize)
            }

            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                if (landscape) {
                    val cover = minOf(maxHeight, maxWidth / 3, 240.dp)
                    Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                        TrackTitle(track, onAddToPlaylist, buttonSize, Modifier.weight(1f), short = short)
                        if (cover >= 48.dp) {
                            Spacer(Modifier.width(16.dp))
                            CarCover(Scale(cover / 240.dp), track, Modifier.size(cover))
                        }
                    }
                } else {
                    val cover = minOf((maxHeight - 80.dp).coerceAtLeast(0.dp), maxWidth, 300.dp)
                    Column(
                        Modifier.fillMaxSize(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        if (cover >= 48.dp) CarCover(Scale(cover / 240.dp), track, Modifier.size(cover))
                        TrackTitle(track, onAddToPlaylist, buttonSize, short = short, centered = true)
                    }
                }
            }

            val playbackMode: @Composable () -> Unit = {
                PlaybackModeButton(buttonSize, shuffled, repeatMode, onShuffle, onSetRepeatMode)
            }
            val transport: @Composable () -> Unit = {
                PlayerButton(Icons.Rounded.SkipPrevious, stringResource(R.string.cd_predyduschiy_trek), onPrev, size = transportSize, width = transportWidth)
                HiFiKnob(
                    onClick = onPlayPause,
                    contentDescription = stringResource(R.string.cd_vosproizvedenie_ili_pauza),
                    size = playSize
                ) {
                    if (isBuffering) {
                        CircularProgressIndicator(Modifier.size(24.dp), color = palette.onMetal, strokeWidth = 2.dp)
                    } else {
                        PlayPauseGlyph(isPlaying, size = when {
                            wideTransport -> 36.dp
                            largerButtons -> 28.dp
                            else -> 26.dp
                        })
                    }
                }
                PlayerButton(Icons.Rounded.SkipNext, stringResource(R.string.cd_sleduyuschiy_trek), onNext, size = transportSize, width = transportWidth)
            }
            val reactions: @Composable () -> Unit = {
                onDislike?.let {
                    PlayerButton(Icons.Rounded.ThumbDown, stringResource(R.string.cd_ne_nravitsya), it, size = buttonSize)
                }
                onLike?.let {
                    PlayerButton(
                        if (isLiked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                        stringResource(if (isLiked) R.string.track_menu_unlike else R.string.cd_nravitsya),
                        it,
                        size = buttonSize,
                        active = isLiked
                    )
                }
            }
            val gap = when {
                compact -> 2.dp
                landscape && !splitControls -> 4.dp
                else -> 8.dp
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(gap, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (splitControls) {
                    Box(Modifier.weight(1f)) { playbackMode() }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(gap),
                        verticalAlignment = Alignment.CenterVertically
                    ) { transport() }
                    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(gap, Alignment.End)) { reactions() }
                } else {
                    playbackMode()
                    transport()
                    reactions()
                }
            }

            if (track?.isRadio == true) {
                CarLiveLine(Scale(1f))
            } else if (track != null && durationMs > 0) {
                AutoPlayerTimeline(track.idString, progress, durationMs, isPlaying, onSeek)
            }
        }

        if (panel != null) {
            Box(
                Modifier.matchParentSize().background(palette.scrim).clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClickLabel = stringResource(R.string.cd_zakryt),
                    onClick = onClosePanel
                )
            )
        }
        AnimatedVisibility(
            visible = panel != null,
            modifier = Modifier.align(Alignment.CenterEnd),
            enter = slideInHorizontally { it }
        ) {
            val width = if (landscape) (maxWidth * 0.5f).coerceIn(minOf(maxWidth, 300.dp), 540.dp) else maxWidth
            panel?.invoke(Modifier.width(width).fillMaxHeight().padding(margin))
        }
    }
}

@Composable
private fun TrackTitle(
    track: TrackDetailsDto?,
    onAddToPlaylist: (() -> Unit)?,
    buttonSize: Dp,
    modifier: Modifier = Modifier,
    short: Boolean,
    centered: Boolean = false
) {
    val palette = HiFi.palette
    Column(modifier, horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                track?.title ?: stringResource(R.string.autoplayer_no_track),
                color = palette.textPrimary,
                style = HiFiType.LargeTitle.copy(lineHeight = TextUnit.Unspecified),
                fontSize = when {
                    short -> 22.sp
                    centered -> 32.sp
                    else -> 38.sp
                },
                fontWeight = FontWeight.ExtraBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            onAddToPlaylist?.let {
                PlayerButton(Icons.Rounded.Add, stringResource(R.string.car_playlist_add_cd), it, size = buttonSize)
            }
        }
        val artist = track?.artists.orEmpty().mapNotNull { it.name }.joinToString()
        if (artist.isNotBlank()) {
            Text(artist, color = palette.textSecondary, style = HiFiType.Body, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun SourcesMenu(sources: List<DockItem>, onTuneWave: (() -> Unit)?, buttonSize: Dp) {
    val palette = HiFi.palette
    var expanded by remember { mutableStateOf(false) }
    Box {
        PlayerButton(Icons.Rounded.LibraryMusic, stringResource(R.string.autoplayer_sources), onClick = { expanded = true }, size = buttonSize)
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            shape = RoundedCornerShape(20.dp),
            containerColor = palette.sheetFill,
            border = BorderStroke(1.dp, palette.glassBorder)
        ) {
            sources.forEach { source ->
                DropdownMenuItem(
                    text = { Text(source.label, color = palette.textPrimary) },
                    leadingIcon = { Icon(source.icon, contentDescription = null, tint = palette.textSecondary) },
                    onClick = {
                        expanded = false
                        source.onClick()
                    }
                )
            }
            onTuneWave?.let {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.wave_tune_title), color = palette.textPrimary) },
                    onClick = {
                        expanded = false
                        it()
                    }
                )
            }
        }
    }
}

private enum class PlaybackMode(val label: Int, val icon: ImageVector) {
    IN_ORDER(R.string.car_playback_in_order, Icons.AutoMirrored.Rounded.PlaylistPlay),
    SHUFFLED(R.string.car_playback_shuffled, Icons.Rounded.Shuffle),
    REPEAT_TRACK(R.string.car_repeat_track, Icons.Rounded.RepeatOne)
}

@Composable
private fun PlaybackModeButton(
    size: Dp,
    shuffled: Boolean,
    repeatMode: RepeatMode,
    onShuffle: (() -> Unit)?,
    onSetRepeatMode: ((RepeatMode) -> Unit)?
) {
    val repeatTrack = repeatMode == RepeatMode.ONE
    if (onShuffle == null) {
        PlayerButton(
            if (repeatTrack) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat,
            stringResource(R.string.car_repeat_track),
            onSetRepeatMode?.let { setMode -> { setMode(if (repeatTrack) RepeatMode.OFF else RepeatMode.ONE) } },
            size = size,
            active = repeatTrack,
            stateLabel = stringResource(if (repeatTrack) R.string.car_repeat_on else R.string.car_repeat_off)
        )
        return
    }

    val palette = HiFi.palette
    val currentMode = when {
        repeatTrack -> PlaybackMode.REPEAT_TRACK
        shuffled -> PlaybackMode.SHUFFLED
        else -> PlaybackMode.IN_ORDER
    }
    var expanded by remember { mutableStateOf(false) }
    Box {
        PlayerButton(
            currentMode.icon,
            stringResource(R.string.car_playback_mode),
            onClick = { expanded = true },
            size = size,
            active = currentMode != PlaybackMode.IN_ORDER,
            stateLabel = stringResource(currentMode.label)
        )
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            shape = RoundedCornerShape(20.dp),
            containerColor = palette.sheetFill,
            border = BorderStroke(1.dp, palette.glassBorder)
        ) {
            PlaybackMode.entries.forEach { mode ->
                val isSelected = mode == currentMode
                DropdownMenuItem(
                    text = { Text(stringResource(mode.label), color = palette.textPrimary) },
                    leadingIcon = { Icon(mode.icon, contentDescription = null, tint = palette.textSecondary) },
                    trailingIcon = {
                        if (isSelected) Icon(Icons.Rounded.Check, contentDescription = null, tint = palette.textPrimary)
                    },
                    modifier = Modifier.semantics { selected = isSelected },
                    onClick = {
                        expanded = false
                        if (mode == PlaybackMode.REPEAT_TRACK) {
                            onSetRepeatMode?.invoke(RepeatMode.ONE)
                        } else {
                            onSetRepeatMode?.invoke(RepeatMode.OFF)
                            if (shuffled != (mode == PlaybackMode.SHUFFLED)) onShuffle()
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun PlayerButton(
    icon: ImageVector,
    label: String,
    onClick: (() -> Unit)?,
    size: Dp,
    width: Dp = size,
    active: Boolean? = null,
    stateLabel: String? = null
) {
    val palette = HiFi.palette
    Box(
        Modifier
            .sizeIn(minWidth = width, minHeight = size)
            .then(
                if (active == true) Modifier.hifiAnodized(CircleShape)
                else Modifier.hifiGlass(CircleShape, fill = palette.pillFill, border = palette.glassBorder)
            )
            .clickable(enabled = onClick != null, role = Role.Button) { onClick?.invoke() }
            .semantics {
                contentDescription = label
                active?.let { selected = it }
                stateLabel?.let { stateDescription = it }
            },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = when {
                onClick == null -> palette.textTertiary
                active == true -> palette.onMetal
                else -> palette.textPrimary
            },
            modifier = Modifier.size(minOf(size / 2, 28.dp))
        )
    }
}

@Composable
private fun AutoPlayerTimeline(
    trackId: String,
    progress: () -> Long,
    durationMs: Long,
    isPlaying: Boolean,
    onSeek: (Long) -> Unit
) {
    val palette = HiFi.palette
    key(trackId, durationMs) {
        var drag by remember { mutableStateOf<Float?>(null) }
        val position = drag?.let { TimelineMath.seekPosition(it, durationMs) } ?: progress()
        Column {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(TimelineMath.clock(position), color = palette.textPrimary, style = HiFiType.Caption)
                Text(TimelineMath.clock(durationMs), color = palette.textSecondary, style = HiFiType.Caption)
            }
            HiFiTimeline(progress, durationMs, isPlaying, onSeek, height = 48f, onScrub = { drag = it })
        }
    }
}
