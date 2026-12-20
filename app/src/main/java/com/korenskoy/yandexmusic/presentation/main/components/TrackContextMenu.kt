package com.korenskoy.yandexmusic.presentation.main.components

import com.korenskoy.yandexmusic.presentation.hifi.showsExplicit
import com.korenskoy.yandexmusic.presentation.hifi.TrackTitleLine
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.foundation.layout.height
import com.korenskoy.yandexmusic.presentation.hifi.AppDialog
import com.korenskoy.yandexmusic.presentation.hifi.HiFiMotion
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import com.korenskoy.yandexmusic.presentation.hifi.rememberAiMark
import com.korenskoy.yandexmusic.presentation.hifi.AiChip
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Share
import com.korenskoy.yandexmusic.data.download.TrackOfflineState
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import com.korenskoy.yandexmusic.presentation.hifi.AppScale
import com.korenskoy.yandexmusic.presentation.hifi.HiFiDialogDefaults
import androidx.compose.material.icons.rounded.Waves
import androidx.compose.ui.platform.LocalContext
import coil3.request.ImageRequest
import com.korenskoy.yandexmusic.utils.cover
import com.korenskoy.yandexmusic.utils.CoverSize
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.shape.CircleShape
import androidx.activity.compose.BackHandler
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.PlaylistRemove
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.dto.UserPlaylistDto
import com.korenskoy.yandexmusic.utils.russianQuantityString

/** Opens the track menu. MainScreen provides it, so every [TrackItem] shows the "⋮" button. */
fun interface TrackMenuLauncher {
    fun open(track: TrackDetailsDto, playlist: UserPlaylistDto?)
}

val LocalTrackMenu = staticCompositionLocalOf<TrackMenuLauncher?> { null }

/** The playlist whose tracks are listed, so the menu can offer "remove from playlist". */
val LocalTrackMenuPlaylist = staticCompositionLocalOf<UserPlaylistDto?> { null }

/**
 * Track actions, and the "add to playlist" picker ([startWithPlaylists] opens it directly, as the
 * player's button does). "New playlist" asks for a name and adds the track to the new playlist.
 */
@Composable
fun TrackContextMenu(
    track: TrackDetailsDto,
    inPlaylist: UserPlaylistDto?,
    playlists: List<UserPlaylistDto>,
    isLiked: Boolean,
    startWithPlaylists: Boolean,
    onDismiss: () -> Unit,
    onPlayNext: () -> Unit,
    onToggleLike: () -> Unit,
    onAddTo: (UserPlaylistDto) -> Unit,
    onCreatePlaylist: (String) -> Unit,
    onRemoveFromPlaylist: () -> Unit,
    onOpenArtist: (() -> Unit)? = null,
    onOpenAlbum: (() -> Unit)? = null,
    onTrackWave: (() -> Unit)? = null,
    /** The track on the device; null: no download item (a station). */
    offline: TrackOfflineState? = null,
    onDownload: () -> Unit = {},
    onRemoveDownload: () -> Unit = {},
    onShare: (() -> Unit)? = null
) {
    var picking by remember { mutableStateOf(startWithPlaylists) }
    var naming by remember { mutableStateOf(false) }
    // The picker opened from the actions steps back to them; opened on its own (the player's "add to
    // playlist") it is the whole menu
    val pickerStepsBack = picking && !startWithPlaylists

    if (naming) {
        PlaylistNameDialog(
            title = stringResource(R.string.playlist_new),
            confirmLabel = stringResource(R.string.playlist_create),
            onConfirm = { name ->
                onCreatePlaylist(name)
                onDismiss()
            },
            onDismiss = { naming = false }
        )
        return
    }

    val visible = remember { MutableTransitionState(false).apply { targetState = true } }
    LaunchedEffect(visible.currentState, visible.targetState) {
        if (!visible.targetState && visible.isIdle) onDismiss()
    }
    val close: () -> Unit = { visible.targetState = false }
    val appDensity = LocalDensity.current
    val menuScroll = rememberScrollState()
    val palette = HiFi.palette
    val containerColor = HiFiDialogDefaults.containerColor()
    val menuBody: @Composable (androidx.compose.ui.unit.Dp) -> Unit = { pickerMaxHeight ->
        BackHandler {
            if (pickerStepsBack) picking = false else close()
        }
        Box {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(menuScroll)
                .padding(bottom = 10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = if (pickerStepsBack) 12.dp else 20.dp, end = 14.dp, top = 4.dp)) {
                if (pickerStepsBack) {
                    // Back to the track's actions
                    val backLabel = stringResource(R.string.cd_nazad)
                    Box(
                        Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClickLabel = backLabel) { picking = false },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = backLabel, tint = palette.textPrimary, modifier = Modifier.size(20.dp))
                    }
                    Spacer(Modifier.width(4.dp))
                }
                TrackTitleLine(
                    title = track.title ?: stringResource(R.string.bez_nazvaniya),
                    explicit = track.showsExplicit,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                val closeLabel = stringResource(R.string.cd_zakryt)
                Box(
                    Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(palette.pillFill)
                        .clickable(role = Role.Button, onClickLabel = closeLabel, onClick = close),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = closeLabel, tint = palette.textPrimary, modifier = Modifier.size(18.dp))
                }
            }
            Text(
                text = if (picking) stringResource(R.string.track_context_menu_dobavit_v_pleylist)
                else track.artists.joinToString { it.name.orEmpty() },
                color = palette.textSecondary,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 6.dp)
            )
            // What Yandex says about AI in this track, word for word
            val aiMark = rememberAiMark(track)
            if (aiMark != null && !picking) {
                Row(
                    Modifier
                        .padding(start = 20.dp, end = 20.dp, bottom = 10.dp)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(palette.pillFill)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AiChip(fontSize = 11.sp, height = 22.dp, horizontal = 7.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(aiMark, color = palette.textPrimary.copy(alpha = 0.86f), fontSize = 14.sp, lineHeight = 19.sp)
                        Text(stringResource(R.string.ai_menu_source), color = palette.textTertiary, fontSize = 12.sp, lineHeight = 16.sp)
                    }
                }
            }

            AnimatedContent(
                targetState = picking,
                transitionSpec = { HiFiMotion.windowContentTransition() },
                label = "track_menu_content"
            ) { isPicking ->
                if (isPicking) {
                    LazyColumn(modifier = Modifier.heightIn(max = pickerMaxHeight)) {
                        item(key = "new") {
                            ContextMenuItem(icon = Icons.Default.Add, text = stringResource(R.string.playlist_new)) { naming = true }
                        }
                        items(playlists.filter { it.kindString != inPlaylist?.kindString }, key = { it.kindString }) { playlist ->
                            PlaylistPickerRow(playlist) {
                                onAddTo(playlist)
                                onDismiss()
                            }
                        }
                    }
                } else {
                    Column(Modifier.fillMaxWidth()) {
                        if (onTrackWave != null && !track.isRadio && !track.isLocal) {
                            ContextMenuItem(Icons.Rounded.Waves, stringResource(R.string.wave_by_track)) {
                                onTrackWave()
                                onDismiss()
                            }
                        }
                        ContextMenuItem(Icons.Default.SkipNext, stringResource(R.string.track_context_menu_igrat_sleduyuschim)) {
                            onPlayNext()
                            onDismiss()
                        }
                        // The user's own file is not in the service: it cannot go into a playlist there
                        if (!track.isLocal) {
                            ContextMenuItem(Icons.AutoMirrored.Filled.PlaylistAdd, stringResource(R.string.track_context_menu_dobavit_v_pleylist)) {
                                picking = true
                            }
                        }
                        // One track on the device, out of a long liked list: a download, stopping it, or taking it off again
                        if (offline != null && !track.isRadio && !track.isLocal) {
                            when (offline) {
                                TrackOfflineState.NONE -> ContextMenuItem(Icons.Rounded.Download, stringResource(R.string.track_download)) {
                                    onDownload()
                                    onDismiss()
                                }
                                TrackOfflineState.DOWNLOADING -> ContextMenuItem(Icons.Rounded.Close, stringResource(R.string.track_download_stop)) {
                                    onRemoveDownload()
                                    onDismiss()
                                }
                                TrackOfflineState.DONE -> ContextMenuItem(Icons.Rounded.DownloadDone, stringResource(R.string.track_remove_from_device)) {
                                    onRemoveDownload()
                                    onDismiss()
                                }
                            }
                        }
                        if (inPlaylist != null) {
                            ContextMenuItem(Icons.Default.PlaylistRemove, stringResource(R.string.track_menu_remove_from_playlist)) {
                                onRemoveFromPlaylist()
                                onDismiss()
                            }
                        }
                        if (onOpenArtist != null) {
                            ContextMenuItem(Icons.Default.Person, stringResource(R.string.track_menu_artist, (track.artists.firstOrNull { it.idString != null } ?: track.artists.firstOrNull())?.name.orEmpty())) {
                                onOpenArtist()
                                onDismiss()
                            }
                        }
                        if (onOpenAlbum != null) {
                            ContextMenuItem(Icons.Default.Album, stringResource(R.string.track_menu_album, track.albums.firstOrNull()?.title.orEmpty()).removeSuffix(": ")) {
                                onOpenAlbum()
                                onDismiss()
                            }
                        }
                        if (!track.isLocal) {
                            ContextMenuItem(
                                if (isLiked) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                                stringResource(if (isLiked) R.string.track_menu_unlike else R.string.track_menu_like),
                                iconTint = if (isLiked) palette.love else palette.textPrimary.copy(alpha = 0.75f)
                            ) {
                                onToggleLike()
                                onDismiss()
                            }
                        }
                        if (onShare != null && !track.isRadio && !track.isLocal) {
                            ContextMenuItem(Icons.Rounded.Share, stringResource(R.string.share_track_title)) {
                                onShare()
                                onDismiss()
                            }
                        }
                    }
                }
            }
        }
        // More below: a soft fade says so
        if (menuScroll.canScrollForward) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(48.dp)
                    .background(Brush.verticalGradient(listOf(Color.Transparent, containerColor)))
            )
        }
        }
    }
    AppDialog(
        onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false, dismissOnBackPress = false)
    ) {
        com.korenskoy.yandexmusic.presentation.hifi.SyncDialogWindowSystemBars()
        AppScale(appDensity) {
            Box(Modifier.fillMaxSize()) {
                AnimatedVisibility(visibleState = visible, enter = HiFiMotion.scrimEnter(), exit = HiFiMotion.scrimExit()) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.55f))
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = close)
                    )
                }
                BoxWithConstraints(
                    Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.safeDrawing),
                    contentAlignment = Alignment.Center
                ) {
                    val veryNarrow = maxWidth < 380.dp
                    val narrow = maxWidth < 440.dp
                    val maxSafeHeight = (maxHeight * if (veryNarrow) 0.95f else 0.90f).coerceAtLeast(220.dp)
                    val pickerMaxHeight = (maxSafeHeight * 0.65f).coerceIn(140.dp, 420.dp)
                    AnimatedVisibility(
                        visibleState = visible,
                        enter = HiFiMotion.windowEnter(),
                        exit = HiFiMotion.windowExit(),
                        modifier = Modifier.padding(horizontal = if (veryNarrow) 4.dp else if (narrow) 10.dp else 16.dp, vertical = if (veryNarrow) 8.dp else 14.dp)
                    ) {
                        val shape = RoundedCornerShape(28.dp)
                        Box(
                            Modifier
                                .testTag("track_menu_window")
                                .then(
                                    if (veryNarrow) Modifier.fillMaxWidth()
                                    else Modifier.widthIn(max = 460.dp).fillMaxWidth(if (narrow) 0.96f else 0.92f)
                                )
                                .wrapContentHeight()
                                .heightIn(max = maxSafeHeight)
                                .animateContentSize(HiFiMotion.windowSize())
                                .clip(shape)
                                .background(containerColor)
                                .border(1.dp, palette.glassBorder, shape)
                                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }
                                .padding(top = 14.dp, bottom = 6.dp)
                        ) { menuBody(pickerMaxHeight) }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaylistPickerRow(playlist: UserPlaylistDto, onClick: () -> Unit) {
    val palette = HiFi.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(palette.steelLight),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.AutoMirrored.Filled.QueueMusic, contentDescription = null, tint = palette.textPrimary.copy(alpha = 0.35f), modifier = Modifier.size(22.dp))
            AsyncImage(
                model = ImageRequest.Builder(LocalContext.current).cover(playlist.coverUri, CoverSize.Small).build(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }
        Spacer(modifier = Modifier.width(16.dp))
        Column {
            Text(playlist.title.orEmpty(), color = palette.textPrimary, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                russianQuantityString(playlist.trackCount, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many),
                color = palette.textSecondary,
                fontSize = 12.sp
            )
        }
    }
}

@Composable
private fun ContextMenuItem(
    icon: ImageVector,
    text: String,
    iconTint: Color = HiFi.palette.textPrimary.copy(alpha = 0.75f),
    onClick: () -> Unit
) {
    val palette = HiFi.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = iconTint
        )
        Spacer(modifier = Modifier.width(16.dp))
        Text(
            text = text,
            fontSize = 16.sp,
            color = palette.textPrimary
        )
    }
}
