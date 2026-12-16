package com.korenskoy.yandexmusic.presentation.car

import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.dto.UserPlaylistDto
import com.korenskoy.yandexmusic.data.repository.UserPlaylistsRepository.ListStatus
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.hifi.HiFiActivityIndicator
import com.korenskoy.yandexmusic.presentation.hifi.MetalPillButton
import com.korenskoy.yandexmusic.presentation.hifi.hifiAnodized
import com.korenskoy.yandexmusic.presentation.hifi.hifiGlass
import com.korenskoy.yandexmusic.presentation.main.QuickAdd
import com.korenskoy.yandexmusic.presentation.main.QuickMark
import com.korenskoy.yandexmusic.presentation.main.components.PlaylistNameDialog
import com.korenskoy.yandexmusic.utils.CoverSize
import com.korenskoy.yandexmusic.utils.cover
import com.korenskoy.yandexmusic.utils.russianQuantityString
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The user's own playlists as «В плейлист» in the car shows them, and what a tap does. */
class CarPlaylists(
    val playlists: List<UserPlaylistDto>,
    val state: QuickAdd,
    /** The panel opened for this track: playlists that have it get their mark. */
    val onOpen: (TrackDetailsDto) -> Unit,
    val onAdd: (UserPlaylistDto, TrackDetailsDto) -> Unit,
    val onCreate: (String, TrackDetailsDto) -> Unit
) {
    fun markOf(playlist: UserPlaylistDto, track: TrackDetailsDto): QuickMark? =
        state.marks[playlist.kindString].takeIf { state.trackId == track.idString }
}

class CarPlaylistBrowser(
    val own: List<UserPlaylistDto>,
    val saved: List<UserPlaylistDto>,
    val status: ListStatus,
    val onOpen: () -> Unit,
    val onRetry: () -> Unit,
    val onPlay: suspend (UserPlaylistDto) -> Int?
)

/** Only a track of the catalogue goes into a playlist: not a station, not a file of the user's own. */
internal fun canAddToPlaylist(track: TrackDetailsDto?): Boolean = track != null && !track.isRadio && !track.isLocal

/** The round «В плейлист» beside the track's title; metal while its panel is open. */
@Composable
internal fun AddToPlaylistButton(size: androidx.compose.ui.unit.Dp, open: Boolean, onClick: () -> Unit) {
    val palette = HiFi.palette
    val description = stringResource(R.string.car_playlist_add_cd)
    Box(
        Modifier
            .size(size)
            .then(
                if (open) Modifier.hifiAnodized(CircleShape)
                else Modifier.hifiGlass(CircleShape, fill = palette.pillFill, border = palette.glassBorder)
            )
            .clickable(role = Role.Button, onClickLabel = description, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center
    ) {
        Icon(Icons.AutoMirrored.Rounded.PlaylistAdd, contentDescription = null, tint = if (open) palette.onMetal else palette.textPrimary, modifier = Modifier.size(size * 0.42f))
    }
}

/**
 * «В плейлист» over the cover's place: «Новый плейлист» first, then the user's playlists. A tap adds the track and
 * the row says so; the panel stays open, so the track can go to several playlists. A line at the bottom (never
 * over a row) says what happened last.
 */
@Composable
internal fun CarPlaylistsPanel(u: Scale, playlists: CarPlaylists, track: TrackDetailsDto, modifier: Modifier, onClose: () -> Unit) {
    val palette = HiFi.palette
    var naming by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(track.idString) { playlists.onOpen(track) }
    val subtitle = listOfNotNull(track.title, track.artists.joinToString { it.name.orEmpty() }.ifBlank { null }).joinToString(" · ")
    PlaylistPanel(u, modifier, stringResource(R.string.car_playlists_title), onClose, subtitle) {
        LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(u(4f))) {
            item(key = "new") { NewPlaylistRow(u) { naming = true } }
            if (playlists.playlists.isEmpty()) {
                item(key = "none") {
                    Text(
                        stringResource(R.string.car_playlists_none),
                        color = palette.textSecondary, fontSize = u.sp(18f), lineHeight = u.sp(26f), textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = u(16f), vertical = u(20f))
                    )
                }
            }
            items(playlists.playlists, key = { "p:" + it.kindString }) { playlist ->
                AddPlaylistRow(u, playlist, playlists.markOf(playlist, track)) { playlists.onAdd(playlist, track) }
            }
        }
        NoteLine(u, playlists.state.note?.takeIf { playlists.state.trackId == track.idString })
    }
    if (naming) {
        PlaylistNameDialog(
            title = stringResource(R.string.playlist_new),
            confirmLabel = stringResource(R.string.playlist_create),
            onConfirm = { name -> naming = false; playlists.onCreate(name, track) },
            onDismiss = { naming = false }
        )
    }
}

@Composable
internal fun CarPlaylistBrowserPanel(u: Scale, browser: CarPlaylistBrowser, modifier: Modifier, onClose: () -> Unit) {
    val palette = HiFi.palette
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(Unit) { browser.onOpen() }

    fun play(playlist: UserPlaylistDto, key: String) {
        if (loading != null) return
        loading = key
        error = null
        scope.launch {
            try {
                val result = browser.onPlay(playlist)
                if (result == null) onClose() else error = result
            } finally {
                loading = null
            }
        }
    }

    val sections = listOf(
        R.string.library_playlists_mine to browser.own,
        R.string.library_playlists_saved to browser.saved
    ).filter { (_, entries) -> entries.isNotEmpty() }
    PlaylistPanel(u, modifier, stringResource(R.string.library_playlists_row), onClose) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(u(4f))) {
            if (browser.status == ListStatus.FAILED) {
                item(key = "list_error") {
                    Column(
                        Modifier.fillMaxWidth().padding(u(12f)).semantics { liveRegion = LiveRegionMode.Polite },
                        verticalArrangement = Arrangement.spacedBy(u(8f)),
                        horizontalAlignment = Alignment.Start
                    ) {
                        Text(stringResource(R.string.car_playlist_list_failed), color = palette.textPrimary, fontSize = u.sp(18f))
                        MetalPillButton(stringResource(R.string.state_retry), browser.onRetry, height = u(56f))
                    }
                }
            } else if (sections.isEmpty()) {
                item(key = "list_status") {
                    val message = if (browser.status == ListStatus.READY) {
                        R.string.car_playlist_browser_empty
                    } else {
                        R.string.car_playlist_list_loading
                    }
                    Text(
                        stringResource(message),
                        color = palette.textSecondary, fontSize = u.sp(18f), lineHeight = u.sp(26f),
                        modifier = Modifier.padding(u(12f)).semantics { liveRegion = LiveRegionMode.Polite }
                    )
                }
            }
            sections.forEach { (title, entries) ->
                item(key = title) {
                    Text(
                        stringResource(title), color = palette.textSecondary, fontSize = u.sp(16f),
                        fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = u(12f), vertical = u(6f))
                    )
                }
                items(entries, key = { "$title:${it.ownerUid}:${it.kindString}" }) { playlist ->
                    val key = "$title:${playlist.ownerUid}:${playlist.kindString}"
                    val playLabel = stringResource(R.string.car_playlist_play_cd, playlist.title.orEmpty())
                    val onPlay: (() -> Unit)? = if (loading == null) { { play(playlist, key) } } else null
                    PlaylistRow(u, playlist, playLabel, onClick = onPlay) {
                        Box(Modifier.size(u(56f)), contentAlignment = Alignment.Center) {
                            if (loading == key) HiFiActivityIndicator(size = u(24f))
                            else Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(u(26f)))
                        }
                    }
                }
            }
        }
        error?.let {
            Text(
                stringResource(it), color = palette.textPrimary, fontSize = u.sp(16f),
                modifier = Modifier.padding(u(12f)).semantics { liveRegion = LiveRegionMode.Polite }
            )
        }
    }
}

@Composable
private fun PlaylistPanel(
    u: Scale,
    modifier: Modifier,
    title: String,
    onClose: () -> Unit,
    subtitle: String? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val palette = HiFi.palette
    Column(
        modifier
            .clip(RoundedCornerShape(u(30f)))
            .background(palette.sheetFill.copy(alpha = 0.97f))
            .border(1.dp, palette.glassBorder, RoundedCornerShape(u(30f)))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }
            .padding(start = u(12f), end = u(16f), top = u(18f), bottom = u(12f))
    ) {
        Row(Modifier.padding(start = u(12f), end = u(2f), bottom = u(8f)), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, color = palette.textPrimary, fontSize = u.sp(28f), lineHeight = u.sp(34f), fontWeight = FontWeight.ExtraBold, maxLines = 1)
                subtitle?.let {
                    Text(
                        it, color = palette.textSecondary, fontSize = u.sp(15f), lineHeight = u.sp(20f),
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(Modifier.width(u(12f)))
            Box(
                Modifier.size(u(56f)).hifiGlass(CircleShape).clickable(role = Role.Button, onClick = onClose),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.cd_zakryt), tint = palette.textPrimary, modifier = Modifier.size(u(24f)))
            }
        }
        content()
    }
}

@Composable
private fun NewPlaylistRow(u: Scale, onClick: () -> Unit) {
    val palette = HiFi.palette
    val shape = RoundedCornerShape(u(22f))
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = u(80f))
            .clip(shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = u(12f)),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val dash = palette.textPrimary.copy(alpha = 0.34f)
        Box(
            Modifier
                .size(u(56f))
                .drawBehind {
                    val stroke = 1.dp.toPx()
                    drawRoundRect(
                        dash, cornerRadius = CornerRadius(14.dp.toPx() * u.factor),
                        style = Stroke(width = stroke, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())))
                    )
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Rounded.Add, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(u(26f)))
        }
        Spacer(Modifier.width(u(16f)))
        Text(stringResource(R.string.car_playlist_new), color = palette.textPrimary, fontSize = u.sp(22f), lineHeight = u.sp(28f), fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun AddPlaylistRow(u: Scale, playlist: UserPlaylistDto, mark: QuickMark?, onAdd: () -> Unit) {
    val palette = HiFi.palette
    val addLabel = stringResource(R.string.car_playlist_add_to_cd, playlist.title.orEmpty())
    // Marked rows report the outcome of an add and cannot add the same track twice.
    PlaylistRow(u, playlist, addLabel, onClick = onAdd.takeIf { mark == null }) {
        when (mark) {
            null -> Box(
                Modifier
                    .size(u(56f))
                    .hifiGlass(CircleShape, fill = palette.pillFill, border = palette.glassBorder)
                    .semantics { contentDescription = addLabel },
                contentAlignment = Alignment.Center
            ) { Icon(Icons.Rounded.Add, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(u(26f))) }
            QuickMark.ADDING -> Box(Modifier.size(u(56f)), contentAlignment = Alignment.Center) { HiFiActivityIndicator(size = u(24f)) }
            QuickMark.ADDED -> MarkPill(u, Icons.Rounded.Check, stringResource(R.string.car_playlist_added))
            QuickMark.ALREADY -> MarkPill(u, Icons.Rounded.Check, stringResource(R.string.car_playlist_already))
            QuickMark.WAITING -> MarkPill(u, Icons.Rounded.Schedule, stringResource(R.string.car_playlist_waiting))
        }
    }
}

@Composable
private fun PlaylistRow(
    u: Scale,
    playlist: UserPlaylistDto,
    clickLabel: String,
    onClick: (() -> Unit)?,
    trailing: @Composable () -> Unit
) {
    val palette = HiFi.palette
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = u(80f))
            .clip(RoundedCornerShape(u(22f)))
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClickLabel = clickLabel, onClick = onClick) else Modifier)
            .padding(start = u(12f), end = u(8f)),
        verticalAlignment = Alignment.CenterVertically
    ) {
        PlaylistCover(u, playlist)
        Spacer(Modifier.width(u(16f)))
        Column(Modifier.weight(1f)) {
            Text(playlist.title.orEmpty(), color = palette.textPrimary, fontSize = u.sp(22f), lineHeight = u.sp(28f), fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                russianQuantityString(playlist.trackCount, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many),
                color = palette.textSecondary, fontSize = u.sp(15f), lineHeight = u.sp(20f), maxLines = 1
            )
        }
        Spacer(Modifier.width(u(12f)))
        trailing()
    }
}

@Composable
private fun MarkPill(u: Scale, icon: androidx.compose.ui.graphics.vector.ImageVector, text: String) {
    val palette = HiFi.palette
    Row(
        Modifier
            .heightIn(min = u(40f))
            .clip(CircleShape)
            .background(palette.pillFill)
            .padding(horizontal = u(14f), vertical = u(6f)),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(u(20f)))
        Spacer(Modifier.width(u(6f)))
        Text(text, color = palette.textPrimary, fontSize = u.sp(15f), lineHeight = u.sp(20f), fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

@Composable
private fun PlaylistCover(u: Scale, playlist: UserPlaylistDto) {
    val palette = HiFi.palette
    val shape = RoundedCornerShape(u(14f))
    Box(
        Modifier
            .size(u(56f))
            .clip(shape)
            .background(palette.placeholder),
        contentAlignment = Alignment.Center
    ) {
        val uri = playlist.coverUri
        if (uri != null) {
            AsyncImage(
                model = ImageRequest.Builder(LocalContext.current).cover(uri, CoverSize.Small).crossfade(true).build(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(Icons.AutoMirrored.Rounded.QueueMusic, contentDescription = null, tint = palette.textPrimary.copy(alpha = 0.5f), modifier = Modifier.size(u(26f)))
        }
    }
}

/** What happened last, under the list (the list gives it room): it fades after a few seconds. */
@Composable
private fun NoteLine(u: Scale, note: com.korenskoy.yandexmusic.presentation.main.QuickNote?) {
    var shown by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(note?.id) {
        shown = note?.text ?: return@LaunchedEffect
        delay(NOTE_MS)
        shown = null
    }
    AnimatedVisibility(visible = shown != null, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
        Box(
            Modifier
                .fillMaxWidth()
                .padding(top = u(8f))
                .heightIn(min = u(52f))
                .clip(CircleShape)
                .background(HiFi.Paper)
                .padding(horizontal = u(20f), vertical = u(10f))
                .semantics { liveRegion = LiveRegionMode.Polite },
            contentAlignment = Alignment.Center
        ) {
            Text(
                shown.orEmpty(), color = Color(0xFF0B0D12), fontSize = u.sp(17f), lineHeight = u.sp(22f), fontWeight = FontWeight.Bold,
                maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center
            )
        }
    }
}

private const val NOTE_MS = 3_000L
