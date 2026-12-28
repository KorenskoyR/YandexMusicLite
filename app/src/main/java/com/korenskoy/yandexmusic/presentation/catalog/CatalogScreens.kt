package com.korenskoy.yandexmusic.presentation.catalog

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import com.korenskoy.yandexmusic.presentation.main.components.RemoveOfflineDialog
import com.korenskoy.yandexmusic.presentation.main.components.OfflineCaption
import com.korenskoy.yandexmusic.presentation.main.components.OfflineButton
import com.korenskoy.yandexmusic.data.download.OfflineState
import com.korenskoy.yandexmusic.presentation.hifi.HiFiWideHeader
import androidx.compose.ui.platform.LocalContext
import coil3.request.ImageRequest
import com.korenskoy.yandexmusic.utils.cover
import com.korenskoy.yandexmusic.utils.CoverSize
import com.korenskoy.yandexmusic.presentation.hifi.HiFiSectionHeader
import androidx.compose.ui.semantics.Role
import com.korenskoy.yandexmusic.presentation.hifi.hifiPress
import androidx.compose.foundation.lazy.itemsIndexed
import com.korenskoy.yandexmusic.presentation.hifi.HiFiType
import com.korenskoy.yandexmusic.presentation.hifi.GlassCircleButton
import com.korenskoy.yandexmusic.presentation.hifi.HiFiErrorState
import com.korenskoy.yandexmusic.presentation.hifi.HiFiSkeletonRows
import com.korenskoy.yandexmusic.presentation.hifi.appearOnce
import com.korenskoy.yandexmusic.presentation.hifi.rememberAppearance
import com.korenskoy.yandexmusic.presentation.hifi.predictiveBack
import com.korenskoy.yandexmusic.presentation.hifi.rememberPredictiveBack
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.korenskoy.yandexmusic.presentation.hifi.GlassPillButton
import com.korenskoy.yandexmusic.presentation.hifi.MetalPillButton
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.dto.AlbumDto
import com.korenskoy.yandexmusic.data.dto.AlbumKind
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.presentation.main.components.TrackItem
import com.korenskoy.yandexmusic.utils.russianQuantityString

/** What every catalog page needs from the main screen. */
class CatalogActions(
    val onBack: () -> Unit,
    val onRetry: () -> Unit,
    val onOpenArtist: (id: String, name: String) -> Unit,
    val onOpenAlbum: (id: String, title: String) -> Unit,
    val onPlay: (tracks: List<TrackDetailsDto>, trackId: String?, shuffle: Boolean) -> Unit,
    val onToggleLike: (TrackDetailsDto) -> Unit,
    val onDownloadAlbum: (AlbumDto) -> Unit = {},
    val onRemoveAlbum: (albumId: String) -> Unit = {},
    /** The heart: the album into the collection or out of it (the same as in the official app). */
    val onToggleAlbumLike: (AlbumDto) -> Unit = {},
    /** The heart on an artist page (#12). */
    val onToggleArtistLike: (ArtistDto) -> Unit = {}
)

/** The page on top of the catalog stack: an artist or an album. Back returns to the previous page. */
@Composable
fun CatalogPageScreen(
    state: CatalogPageState,
    currentTrackId: String?,
    isPlaying: Boolean,
    likedTrackIds: Set<String>,
    contentBottom: Dp,
    actions: CatalogActions,
    downloadedTrackIds: Set<String> = emptySet(),
    offline: OfflineState = OfflineState.None,
    albumLiked: Boolean = false,
    artistLiked: Boolean = false
) {
    val back = rememberPredictiveBack(enabled = true, onBack = actions.onBack)
    val isArtist = state.page is CatalogPage.Artist
    val tracks = state.artist?.popularTracks ?: state.album?.tracks.orEmpty()
    val appearance = rememberAppearance(state.page)
    val album = state.album
    val playLabel = state.positionMs?.let {
        val seconds = it / 1000
        val time = "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
        stringResource(R.string.listen_spoken_resume, time)
    } ?: stringResource(R.string.cd_slushat)
    val artist = state.artist?.artist
    var askRemoveDownload by remember { mutableStateOf(false) }
    if (askRemoveDownload && album != null) {
        RemoveOfflineDialog(
            title = album.title.orEmpty(),
            onConfirm = { album.idString?.let(actions.onRemoveAlbum); askRemoveDownload = false },
            onDismiss = { askRemoveDownload = false }
        )
    }
    // An album is kept on the device like a playlist; an artist's page offers a like heart
    val offlineButton: @Composable () -> Unit = {
        if (isArtist && artist != null) {
            ArtistHeart(artistLiked) { actions.onToggleArtistLike(artist) }
        } else if (album != null) {
            AlbumHeart(albumLiked, album.kind) { actions.onToggleAlbumLike(album) }
            if (tracks.isNotEmpty() || offline != OfflineState.None) {
                OfflineButton(
                    offline,
                    onDownload = { actions.onDownloadAlbum(album) },
                    onStop = { album.idString?.let(actions.onRemoveAlbum) },
                    onAskRemove = { askRemoveDownload = true }
                )
            }
        }
    }
    val isLandscape = com.korenskoy.yandexmusic.utils.isLandscapeWindow()
    val palette = HiFi.palette
    val topBarInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top)
    val bottomBarInsets = WindowInsets.navigationBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Bottom)

    LazyColumn(
        contentPadding = PaddingValues(bottom = contentBottom),
        modifier = Modifier
            .fillMaxSize()
            .predictiveBack(back)
            .windowInsetsPadding(bottomBarInsets)
    ) {
        item(key = "header") {
            if (isLandscape) {
                HiFiWideHeader(
                    title = state.artist?.artist?.name ?: state.album?.title ?: state.page.title,
                    modifier = Modifier
                        .windowInsetsPadding(topBarInsets)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    back = {
                        GlassCircleButton(onClick = actions.onBack, contentDescription = stringResource(R.string.cd_nazad)) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(22.dp))
                        }
                    },
                    cover = { size ->
                        Cover(
                            uri = if (isArtist) state.artist?.artist?.coverUri else state.album?.coverUri,
                            placeholder = if (isArtist) Icons.Default.Person else Icons.Default.Album,
                            shape = if (isArtist) CircleShape else RoundedCornerShape(12.dp),
                            size = size
                        )
                    },
                    details = { state.album?.let { album -> AlbumSubtitle(album, actions); OfflineCaption(offline) } },
                    actions = {
                        if (tracks.isNotEmpty()) {
                            PlayButton(Icons.Default.PlayArrow, playLabel, primary = true, Modifier.weight(1f)) {
                                actions.onPlay(tracks, null, false)
                            }
                            if (album == null || album.kind == AlbumKind.MUSIC) {
                                PlayButton(Icons.Default.Shuffle, stringResource(R.string.cd_peremeshat), primary = false, Modifier.weight(1f)) {
                                    actions.onPlay(tracks, null, true)
                                }
                            }
                        }
                    },
                    trailing = {
                        val canOfflineArtist = isArtist && artist != null
                        val canOfflineAlbum = album != null
                        if (canOfflineArtist || canOfflineAlbum) {
                            Spacer(Modifier.width(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                offlineButton()
                            }
                        }
                    }
                )
            } else Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(topBarInsets)
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    GlassCircleButton(onClick = actions.onBack, contentDescription = stringResource(R.string.cd_nazad)) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, tint = palette.textPrimary, modifier = Modifier.size(22.dp))
                    }
                    Spacer(Modifier.weight(1f))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        offlineButton()
                    }
                }
                Spacer(Modifier.height(12.dp))
                val isUltraNarrow = com.korenskoy.yandexmusic.utils.currentWindowSizeDp().widthDp < 260
                if (isUltraNarrow) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Cover(
                            uri = if (isArtist) state.artist?.artist?.coverUri else state.album?.coverUri,
                            placeholder = if (isArtist) Icons.Default.Person else Icons.Default.Album,
                            shape = if (isArtist) CircleShape else RoundedCornerShape(12.dp),
                            size = 84.dp
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = state.artist?.artist?.name ?: state.album?.title ?: state.page.title,
                            style = HiFiType.LargeTitle.copy(fontSize = 20.sp, lineHeight = 25.sp),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        state.album?.let { album -> AlbumSubtitle(album, actions); OfflineCaption(offline) }
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Cover(
                            uri = if (isArtist) state.artist?.artist?.coverUri else state.album?.coverUri,
                            placeholder = if (isArtist) Icons.Default.Person else Icons.Default.Album,
                            shape = if (isArtist) CircleShape else RoundedCornerShape(12.dp),
                            size = 112.dp
                        )
                        Spacer(Modifier.width(16.dp))
                        Column {
                            Text(
                                text = state.artist?.artist?.name ?: state.album?.title ?: state.page.title,
                                style = HiFiType.LargeTitle.copy(fontSize = 26.sp, lineHeight = 32.sp),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            state.album?.let { album -> AlbumSubtitle(album, actions); OfflineCaption(offline) }
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
                if (tracks.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        PlayButton(Icons.Default.PlayArrow, playLabel, primary = true, Modifier.weight(1f)) {
                            actions.onPlay(tracks, null, false)
                        }
                        if (album == null || album.kind == AlbumKind.MUSIC) {
                            PlayButton(Icons.Default.Shuffle, stringResource(R.string.cd_peremeshat), primary = false, Modifier.weight(1f)) {
                                actions.onPlay(tracks, null, true)
                            }
                        }
                    }
                }
            }
        }

        when {
            state.isLoading -> item(key = "loading") { HiFiSkeletonRows(Modifier.padding(top = 20.dp), count = 6) }
            state.failed -> item(key = "failed") {
                HiFiErrorState(onRetry = actions.onRetry, message = stringResource(R.string.catalog_load_failed))
            }
            else -> {
                if (isArtist && tracks.isNotEmpty()) {
                    item(key = "popular_title") { SectionTitle(stringResource(R.string.catalog_popular_tracks)) }
                }
                itemsIndexed(tracks, key = { idx, t -> "t_${idx}_${t.idString}" }, contentType = { _, _ -> "track" }) { index, track ->
                    Box(Modifier.padding(horizontal = 8.dp).appearOnce(appearance, track.idString, index)) {
                        TrackItem(
                            track = track,
                            isPlaying = isPlaying && track.idString == currentTrackId,
                            isLiked = track.likeKey in likedTrackIds,
                            isDownloaded = track.idString in downloadedTrackIds,
                            isDownloading = (offline as? OfflineState.Downloading)?.currentTrackId == track.idString,
                            onToggleLike = { actions.onToggleLike(track) },
                            onClick = { actions.onPlay(tracks, track.idString, false) }
                        )
                    }
                }
                val albums = state.artist?.albums.orEmpty().filter { it.idString != null }
                if (albums.isNotEmpty()) {
                    item(key = "albums") {
                        Column {
                            SectionTitle(stringResource(R.string.catalog_albums))
                            AlbumsRow(albums, onOpen = { album -> album.idString?.let { actions.onOpenAlbum(it, album.title.orEmpty()) } })
                        }
                    }
                }
            }
        }
    }
}

/** The album in the collection: a red heart, like a liked track. */
@Composable
private fun AlbumHeart(liked: Boolean, kind: AlbumKind, onClick: () -> Unit) {
    val palette = HiFi.palette
    val label = when (kind) {
        AlbumKind.MUSIC -> if (liked) R.string.album_unlike else R.string.album_like
        AlbumKind.BOOK -> if (liked) R.string.unlike_whole_book else R.string.like_whole_book
        AlbumKind.PODCAST -> if (liked) R.string.unlike_whole_show else R.string.like_whole_show
    }
    GlassCircleButton(
        onClick = onClick,
        contentDescription = stringResource(label),
        size = 48.dp
    ) {
        Icon(
            if (liked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
            contentDescription = null,
            tint = if (liked) palette.love else palette.textPrimary,
            modifier = Modifier.size(22.dp)
        )
    }
}

/** The artist in the collection: a red heart (#12). */
@Composable
private fun ArtistHeart(liked: Boolean, onClick: () -> Unit) {
    val palette = HiFi.palette
    GlassCircleButton(
        onClick = onClick,
        contentDescription = stringResource(if (liked) R.string.artist_unlike else R.string.artist_like),
        size = 48.dp
    ) {
        Icon(
            if (liked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
            contentDescription = null,
            tint = if (liked) palette.love else palette.textPrimary,
            modifier = Modifier.size(22.dp)
        )
    }
}

@Composable
private fun AlbumSubtitle(album: AlbumDto, actions: CatalogActions) {
    val palette = HiFi.palette
    val artist = album.artists.firstOrNull { it.idString != null }
    if (artist != null) {
        androidx.compose.foundation.text.BasicText(
            text = album.artists.joinToString { it.name.orEmpty() },
            style = androidx.compose.ui.text.TextStyle(
                color = palette.textPrimary.copy(alpha = 0.88f),
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = 14.sp, stepSize = 0.5.sp),
            modifier = Modifier.clickable(role = Role.Button) { artist.idString?.let { actions.onOpenArtist(it, artist.name.orEmpty()) } }
        )
    }
    val count = album.tracks.size.takeIf { it > 0 } ?: album.trackCount
    val length = when (album.kind) {
        AlbumKind.MUSIC -> russianQuantityString(count, R.string.tracks_count_one, R.string.tracks_count_few, R.string.tracks_count_many)
        AlbumKind.PODCAST -> russianQuantityString(count, R.string.episodes_count_one, R.string.episodes_count_few, R.string.episodes_count_many)
        AlbumKind.BOOK -> russianQuantityString(count, R.string.chapters_count_one, R.string.chapters_count_few, R.string.chapters_count_many)
    }
    Text(
        text = listOfNotNull(album.year?.toString(), length).joinToString(" · "),
        color = palette.textSecondary,
        fontSize = 13.sp
    )
}

/** A horizontal row of album covers, used on artist pages and in search results. */
@Composable
fun AlbumsRow(albums: List<AlbumDto>, onOpen: (AlbumDto) -> Unit, contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp)) {
    val palette = HiFi.palette
    LazyRow(contentPadding = contentPadding, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        itemsIndexed(albums, key = { idx, a -> "a_${idx}_${a.idString ?: a.title.orEmpty()}" }) { _, album ->
            Column(
                modifier = Modifier
                    .width(120.dp)
                    .hifiPress({ onOpen(album) })
            ) {
                Cover(album.coverUri, Icons.Default.Album, RoundedCornerShape(12.dp), 120.dp)
                Spacer(Modifier.height(6.dp))
                Text(album.title.orEmpty(), color = palette.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    text = album.year?.toString() ?: album.artists.joinToString { it.name.orEmpty() },
                    color = palette.textTertiary,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    // The section caps of every other page
    HiFiSectionHeader(text, Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 8.dp))
}

@Composable
internal fun Cover(uri: String?, placeholder: ImageVector, shape: Shape, size: Dp) {
    val palette = HiFi.palette
    Box(
        modifier = Modifier
            .size(size)
            .clip(shape)
            .background(Brush.linearGradient(listOf(palette.steelLight, palette.steelDark))),
        contentAlignment = Alignment.Center
    ) {
        Icon(placeholder, contentDescription = null, tint = palette.onMetal.copy(alpha = 0.45f), modifier = Modifier.size(size / 3))
        val tier = with(androidx.compose.ui.platform.LocalDensity.current) { CoverSize.forPixels(size.roundToPx()) }
        AsyncImage(
            model = ImageRequest.Builder(LocalContext.current).cover(uri, tier).build(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )
    }
}

/** "Слушать" is the Hi-Fi metal capsule, "Перемешать" glass — the same pair as on "Моя музыка". */
@Composable
private fun PlayButton(icon: ImageVector, label: String, primary: Boolean, modifier: Modifier, onClick: () -> Unit) {
    if (primary) MetalPillButton(label, onClick, modifier, icon = icon, height = 48.dp)
    else GlassPillButton(label, onClick, modifier, icon = icon, height = 48.dp)
}
