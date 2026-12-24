package com.korenskoy.yandexmusic.presentation.main

import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.rounded.SearchOff
import com.korenskoy.yandexmusic.presentation.hifi.appearOnce
import com.korenskoy.yandexmusic.presentation.hifi.rememberAppearance
import com.korenskoy.yandexmusic.presentation.hifi.HiFiEmptyState
import com.korenskoy.yandexmusic.presentation.hifi.hifiPress
import com.korenskoy.yandexmusic.presentation.hifi.HiFiSkeletonRows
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Podcasts
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.korenskoy.yandexmusic.presentation.hifi.hifiSoftShadow
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.dto.AlbumDto
import com.korenskoy.yandexmusic.data.dto.AlbumKind
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.repository.SearchRepository
import com.korenskoy.yandexmusic.presentation.catalog.Cover
import com.korenskoy.yandexmusic.presentation.hifi.HiFi
import com.korenskoy.yandexmusic.presentation.hifi.GlassCircleButton
import com.korenskoy.yandexmusic.presentation.hifi.HiFiFilterPill
import com.korenskoy.yandexmusic.presentation.hifi.HiFiKnob
import com.korenskoy.yandexmusic.presentation.hifi.HiFiSectionHeader
import com.korenskoy.yandexmusic.presentation.hifi.HiFiTextAction
import com.korenskoy.yandexmusic.presentation.hifi.HiFiType
import com.korenskoy.yandexmusic.presentation.hifi.LocalArtworkTint
import com.korenskoy.yandexmusic.presentation.hifi.hifiGlass
import com.korenskoy.yandexmusic.presentation.main.components.TrackItem

// The parts of the search page: recent queries, the discover lists and the results.

@Composable
internal fun RecentPanel(history: List<String>, onPick: (String) -> Unit, onRemove: (String) -> Unit, onClear: () -> Unit, onClose: () -> Unit) {
    val palette = HiFi.palette
    val window = com.korenskoy.yandexmusic.utils.currentWindowSizeDp()
    Column(
        Modifier
            .widthIn(max = 560.dp)
            .fillMaxWidth()
            .heightIn(max = (window.heightDp * 0.65f).dp.coerceAtLeast(160.dp))
            .verticalScroll(rememberScrollState())
            .hifiSoftShadow(
                RoundedCornerShape(24.dp),
                30.dp,
                color = if (palette.isDark) Color.Black.copy(alpha = 0.42f) else Color(0xFF11141C).copy(alpha = 0.16f)
            )
            .hifiGlass(RoundedCornerShape(24.dp), fill = palette.sheetFill, border = palette.glassBorder)
            .padding(top = 6.dp, bottom = 8.dp)
    ) {
        HiFiSectionHeader(stringResource(R.string.search_recent), Modifier.padding(start = 18.dp, end = 8.dp)) {
            HiFiTextAction(stringResource(R.string.search_clear_history), onClick = onClear)
        }
        history.take(8).forEach { q ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .clickable(role = Role.Button) { onPick(q) }
                    .padding(start = 18.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Rounded.History, contentDescription = null, tint = palette.textSecondary, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(12.dp))
                Text(q, style = HiFiType.Body.copy(color = palette.textPrimary, fontSize = 17.sp), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Box(Modifier.size(44.dp).clip(CircleShape).clickable(role = Role.Button) { onRemove(q) }, contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.cd_remove_from_history), tint = palette.textTertiary, modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

@Composable
internal fun DiscoverList(
    list: LazyListState,
    top: Dp,
    weeklyHits: List<TrackDetailsDto>,
    trendTracks: List<TrackDetailsDto>,
    contentStart: Dp,
    contentBottom: Dp,
    columns: Int,
    onTrackClick: (String, List<TrackDetailsDto>) -> Unit,
    onLoadMoreHits: () -> Unit,
    onLoadMoreTrends: () -> Unit,
    topChart: List<TrackDetailsDto> = emptyList()
) {
    val hits = weeklyHits.ifEmpty { trendTracks.take(20) }
    val chart = topChart
    val trends = trendTracks.ifEmpty { weeklyHits }
    if (hits.isEmpty() && chart.isEmpty() && trends.isEmpty()) {
        HiFiSkeletonRows(Modifier.padding(top = top), count = 6)
        return
    }
    val columnState = list
    val rowState = rememberLazyListState()
    LaunchedEffect(rowState) {
        snapshotFlow { rowState.layoutInfo.visibleItemsInfo.lastOrNull()?.index to rowState.layoutInfo.totalItemsCount }
            .collect { (last, total) -> if (last != null && total > 0 && last >= total - 3) onLoadMoreHits() }
    }
    LaunchedEffect(columnState) {
        snapshotFlow { columnState.layoutInfo.visibleItemsInfo.lastOrNull()?.index to columnState.layoutInfo.totalItemsCount }
            .collect { (last, total) -> if (last != null && total > 0 && last >= total - 2) onLoadMoreTrends() }
    }
    LazyColumn(state = columnState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(top = top, bottom = contentBottom)) {
        if (hits.isNotEmpty()) {
            item(key = "hits_title") {
                HiFiSectionHeader(stringResource(R.string.search_hity_nedeli), Modifier.padding(start = contentStart, end = 20.dp, bottom = 12.dp))
            }
            item(key = "hits") {
                LazyRow(state = rowState, contentPadding = PaddingValues(start = contentStart, end = 20.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    items(hits, key = { it.idString }, contentType = { "hit" }) { track ->
                        CoverCard(track, Modifier.width(150.dp)) { onTrackClick(track.idString, hits) }
                    }
                }
            }
        }
        if (chart.isNotEmpty()) {
            item(key = "chart_title") {
                HiFiSectionHeader(stringResource(R.string.search_top_chart), Modifier.padding(start = contentStart, end = 20.dp, top = 24.dp, bottom = 12.dp))
            }
            item(key = "chart") {
                LazyRow(contentPadding = PaddingValues(start = contentStart, end = 20.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    itemsIndexed(chart, key = { _, track -> "chart_" + track.idString }, contentType = { _, _ -> "chart_item" }) { index, track ->
                        TopChartCoverCard(rank = index + 1, track = track, modifier = Modifier.width(150.dp)) {
                            onTrackClick(track.idString, chart)
                        }
                    }
                }
            }
        }
        if (trends.isNotEmpty()) {
            item(key = "trends_title") {
                HiFiSectionHeader(stringResource(R.string.search_v_trende), Modifier.padding(start = contentStart, end = 20.dp, top = 24.dp, bottom = 12.dp))
            }
            items(trends.chunked(columns), key = { row -> "trend_" + row.joinToString("|") { it.idString } }, contentType = { "cover_row" }) { row ->
                Row(Modifier.fillMaxWidth().padding(start = contentStart, end = 20.dp, bottom = 18.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    row.forEach { track -> CoverCard(track, Modifier.weight(1f)) { onTrackClick(track.idString, trends) } }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun TopChartCoverCard(rank: Int, track: TrackDetailsDto, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val palette = HiFi.palette
    Box(modifier = modifier) {
        CoverCard(track = track, modifier = Modifier.fillMaxWidth(), onClick = onClick)
        Box(
            modifier = Modifier
                .padding(8.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (palette.isDark) Color.Black.copy(alpha = 0.72f) else palette.barFill)
                .padding(horizontal = 8.dp, vertical = 3.dp)
        ) {
            Text(
                text = "#$rank",
                color = palette.textPrimary,
                fontSize = 11.sp,
                fontWeight = FontWeight.ExtraBold
            )
        }
    }
}

/** The filters worth offering for these results; nothing found, nothing to filter. */
internal fun availableFilters(results: List<TrackDetailsDto>, artists: List<ArtistDto>, albums: List<AlbumDto>): List<SearchFilter> =
    if (results.isEmpty() && artists.isEmpty() && albums.isEmpty()) {
        emptyList()
    } else {
        buildList {
            add(SearchFilter.ALL)
            if (results.isNotEmpty()) add(SearchFilter.TRACKS)
            if (artists.isNotEmpty()) add(SearchFilter.ARTISTS)
            SearchFilter.entries.filterTo(this) { filter -> albums.any { it.kind == filter.kind } }
        }
    }

@Composable
internal fun SearchFilterRow(
    filters: List<SearchFilter>,
    selected: SearchFilter,
    onSelect: (SearchFilter) -> Unit,
    contentStart: Dp,
    modifier: Modifier = Modifier
) {
    LazyRow(
        modifier = modifier,
        contentPadding = PaddingValues(start = contentStart, end = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(filters, key = { it.name }) { f ->
            HiFiFilterPill(
                text = stringResource(f.label),
                selected = f == selected,
                onClick = { onSelect(f) }
            )
        }
    }
}

@Composable
internal fun ResultsList(
    top: Dp,
    filter: SearchFilter,
    results: List<TrackDetailsDto>,
    artists: List<ArtistDto>,
    albums: List<AlbumDto>,
    contentStart: Dp,
    contentBottom: Dp,
    isLandscape: Boolean,
    currentTrackId: String?,
    isPlaying: Boolean,
    likedTrackIds: Set<String>,
    onTrackClick: (String, List<TrackDetailsDto>) -> Unit,
    onToggleLike: (TrackDetailsDto) -> Unit,
    onArtistClick: (ArtistDto) -> Unit,
    onAlbumClick: (AlbumDto) -> Unit,
    onToggleAlbumLike: (AlbumDto) -> Unit,
    best: SearchRepository.Best? = null,
    correctedQuery: String? = null
) {
    val hasAnyContent = results.isNotEmpty() || artists.isNotEmpty() || albums.isNotEmpty() || best != null
    if (!hasAnyContent) {
        HiFiEmptyState(
            icon = Icons.Rounded.SearchOff,
            title = stringResource(R.string.search_nothing_found),
            message = stringResource(R.string.search_nothing_found_hint),
            modifier = Modifier.padding(start = contentStart - 20.dp, top = top)
        )
        return
    }
    // A new set of results rises in row by row
    val appearance = rememberAppearance(results)
    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(top = top, bottom = contentBottom)) {
        if (!correctedQuery.isNullOrBlank()) {
            item(key = "corrected_banner") {
                Text(
                    text = stringResource(R.string.search_corrected_banner, correctedQuery),
                    color = HiFi.palette.textSecondary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(start = contentStart, end = 20.dp, top = 10.dp, bottom = 2.dp)
                )
            }
        }
        val hasBestCard = best != null || artists.isNotEmpty() || results.isNotEmpty()
        if (filter == SearchFilter.ALL && hasBestCard) {
            item(key = "best_title") {
                HiFiSectionHeader(stringResource(R.string.search_best_result), Modifier.padding(start = contentStart, end = 20.dp, top = 22.dp, bottom = 12.dp))
            }
            item(key = "best") {
                Box(Modifier.padding(start = contentStart, end = 20.dp)) {
                    when (best) {
                        is SearchRepository.Best.Artist -> BestResultCard(
                            title = best.artist.name.orEmpty(),
                            subtitle = stringResource(R.string.search_artist_single),
                            coverUri = best.artist.coverUri,
                            round = true,
                            onClick = { onArtistClick(best.artist) },
                            onPlay = null
                        )
                        is SearchRepository.Best.Album -> BestResultCard(
                            title = best.album.title.orEmpty(),
                            subtitle = best.album.artists.joinToString { it.name ?: "" },
                            coverUri = best.album.coverUri,
                            round = false,
                            onClick = { onAlbumClick(best.album) },
                            onPlay = null
                        )
                        is SearchRepository.Best.Track -> {
                            val list = results.ifEmpty { listOf(best.track) }
                            BestResultCard(
                                title = best.track.title.orEmpty(),
                                subtitle = best.track.artists.joinToString { it.name ?: "" },
                                coverUri = best.track.coverUri,
                                round = false,
                                onClick = { onTrackClick(best.track.idString, list) },
                                onPlay = { onTrackClick(best.track.idString, list) }
                            )
                        }
                        null -> {
                            val artist = artists.firstOrNull()
                            val track = results.firstOrNull()
                            if (artist != null) {
                                BestResultCard(title = artist.name.orEmpty(), subtitle = stringResource(R.string.search_artist_single), coverUri = artist.coverUri, round = true, onClick = { onArtistClick(artist) }, onPlay = null)
                            } else if (track != null) {
                                BestResultCard(
                                    title = track.title.orEmpty(),
                                    subtitle = track.artists.joinToString { it.name ?: "" },
                                    coverUri = track.coverUri,
                                    round = false,
                                    onClick = { onTrackClick(track.idString, results) },
                                    onPlay = { onTrackClick(track.idString, results) }
                                )
                            }
                        }
                    }
                }
            }
        }
        if ((filter == SearchFilter.ALL || filter == SearchFilter.ARTISTS) && artists.isNotEmpty()) {
            item(key = "artists_title") {
                HiFiSectionHeader(stringResource(R.string.search_artists), Modifier.padding(start = contentStart, end = 20.dp, top = 24.dp, bottom = 12.dp))
            }
            item(key = "artists") {
                LazyRow(contentPadding = PaddingValues(start = contentStart, end = 20.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    items(artists, key = { it.idString ?: it.name.orEmpty() }) { artist ->
                        Column(
                            Modifier.width(96.dp).hifiPress({ onArtistClick(artist) }),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Box(Modifier.hifiSoftShadow(CircleShape, 14.dp)) { Cover(artist.coverUri, Icons.Rounded.Person, CircleShape, 88.dp) }
                            Spacer(Modifier.height(8.dp))
                            Text(artist.name.orEmpty(), style = HiFiType.CardTitle.copy(color = HiFi.palette.textPrimary, fontSize = 13.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
        if ((filter == SearchFilter.ALL || filter == SearchFilter.TRACKS) && results.isNotEmpty()) {
            item(key = "tracks_title") {
                HiFiSectionHeader(stringResource(R.string.search_tracks), Modifier.padding(start = contentStart, end = 20.dp, top = 24.dp, bottom = 6.dp))
            }
            val shown = if (filter == SearchFilter.ALL) results.take(6) else results
            if (isLandscape) {
                items(shown.chunked(2), key = { row -> "t_" + row.joinToString("|") { it.idString } }, contentType = { "track_row" }) { row ->
                    Row(Modifier.fillMaxWidth().padding(start = contentStart - 8.dp, end = 12.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        row.forEach { track ->
                            Box(Modifier.weight(1f)) {
                                TrackItem(track = track, isPlaying = isPlaying && track.idString == currentTrackId, isLiked = track.likeKey in likedTrackIds, onToggleLike = { onToggleLike(track) }, onClick = { onTrackClick(track.idString, results) })
                            }
                        }
                        if (row.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            } else {
                itemsIndexed(shown, key = { _, t -> "t_" + t.idString }, contentType = { _, _ -> "track" }) { index, track ->
                    Box(Modifier.padding(start = contentStart - 12.dp, end = 8.dp).appearOnce(appearance, track.idString, index)) {
                        TrackItem(track = track, isPlaying = isPlaying && track.idString == currentTrackId, isLiked = track.likeKey in likedTrackIds, onToggleLike = { onToggleLike(track) }, onClick = { onTrackClick(track.idString, results) })
                    }
                }
            }
        }
        for (category in SearchFilter.entries) {
            if (category.kind == null || (filter != SearchFilter.ALL && filter != category)) continue
            val row = albums.filter { it.kind == category.kind }
            if (row.isEmpty()) continue
            if (category.kind != AlbumKind.MUSIC) {
                val visible = if (filter == SearchFilter.ALL) row.take(2) else row
                items(visible, key = { "spoken:${it.idString}" }) { album ->
                    SpokenSearchCard(
                        album = album,
                        liked = album.likeKey in likedTrackIds,
                        modifier = Modifier.padding(start = contentStart, end = 20.dp, top = 14.dp),
                        onOpen = { onAlbumClick(album) },
                        onLike = { onToggleAlbumLike(album) }
                    )
                }
                continue
            }
            item(key = "albums_title_${category.name}") {
                HiFiSectionHeader(stringResource(category.label), Modifier.padding(start = contentStart, end = 20.dp, top = 24.dp, bottom = 12.dp))
            }
            item(key = "albums_${category.name}") {
                LazyRow(contentPadding = PaddingValues(start = contentStart, end = 20.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    items(row, key = { it.idString ?: it.title.orEmpty() }) { album ->
                        Column(Modifier.width(150.dp).hifiPress({ onAlbumClick(album) })) {
                            Box(Modifier.hifiSoftShadow(RoundedCornerShape(16.dp), 18.dp)) { Cover(album.coverUri, Icons.Rounded.Album, RoundedCornerShape(16.dp), 150.dp) }
                            Spacer(Modifier.height(9.dp))
                            Text(album.title.orEmpty(), style = HiFiType.CardTitle.copy(color = HiFi.palette.textPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(listOfNotNull(album.year?.toString(), album.artists.firstOrNull()?.name).joinToString(" · "), style = HiFiType.Caption.copy(color = HiFi.palette.textSecondary), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SpokenSearchCard(
    album: AlbumDto,
    liked: Boolean,
    modifier: Modifier,
    onOpen: () -> Unit,
    onLike: () -> Unit
) {
    val palette = HiFi.palette
    val book = album.kind == AlbumKind.BOOK
    Row(
        modifier.fillMaxWidth().hifiGlass(RoundedCornerShape(20.dp), fill = palette.cardFill, border = palette.cardBorder)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            Modifier.weight(1f).heightIn(min = 60.dp).hifiPress(onOpen).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Cover(
                album.coverUri, if (book) Icons.AutoMirrored.Rounded.MenuBook else Icons.Rounded.Podcasts,
                RoundedCornerShape(12.dp), 44.dp
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(if (book) R.string.books else R.string.podcasts).uppercase(), style = HiFiType.Caption)
                Text(album.title.orEmpty(), style = HiFiType.RowTitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        GlassCircleButton(
            onClick = onLike, size = 48.dp,
            contentDescription = stringResource(if (liked) R.string.spoken_unlike else R.string.spoken_like)
        ) {
            Icon(
                if (liked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                contentDescription = null, tint = if (liked) palette.love else palette.textPrimary
            )
        }
    }
}

/** The top match on a card tinted with the app color; a knob plays a track result right away. */
@Composable
internal fun BestResultCard(title: String, subtitle: String, coverUri: String?, round: Boolean, onClick: () -> Unit, onPlay: (() -> Unit)?) {
    val palette = HiFi.palette
    val tint = LocalArtworkTint.current
    val shape = RoundedCornerShape(24.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .height(104.dp)
            .hifiSoftShadow(shape, 16.dp)
            .clip(shape)
            .background(
                if (palette.isDark) Brush.linearGradient(listOf(tint.primary.copy(alpha = 0.55f), tint.secondary.copy(alpha = 0.55f), palette.ground))
                else Brush.linearGradient(listOf(tint.primary.copy(alpha = 0.22f), tint.secondary.copy(alpha = 0.16f), palette.cardFill))
            )
            .hifiGlass(
                shape,
                fill = if (palette.isDark) Color.Black.copy(alpha = 0.18f) else palette.cardFill,
                border = palette.glassBorder
            )
            .hifiPress(onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.hifiSoftShadow(if (round) CircleShape else RoundedCornerShape(14.dp), 14.dp)) {
            Cover(coverUri, if (round) Icons.Rounded.Person else Icons.Rounded.Album, if (round) CircleShape else RoundedCornerShape(14.dp), 76.dp)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = palette.textPrimary, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = palette.textPrimary.copy(alpha = 0.76f), fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (onPlay != null) {
            HiFiKnob(onClick = onPlay, contentDescription = stringResource(R.string.cd_slushat), size = 54.dp) {
                Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = palette.onMetal, modifier = Modifier.size(26.dp))
            }
        } else {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = palette.textPrimary.copy(alpha = 0.7f), modifier = Modifier.size(24.dp))
        }
    }
}
