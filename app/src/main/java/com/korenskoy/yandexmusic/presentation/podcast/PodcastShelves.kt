package com.korenskoy.yandexmusic.presentation.podcast

import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.korenskoy.yandexmusic.data.podcast.*
import com.korenskoy.yandexmusic.presentation.hifi.*
import java.util.Locale

private val ArtShape = RoundedCornerShape(15.dp)
private val PanelShape = RoundedCornerShape(22.dp)
private val Themes = listOf("Наука", "История", "Технологии", "Культура", "Психология")
private val InternationalThemes = listOf("Science", "History", "Technology", "Arts", "Psychology")
private val Storefronts = listOf(PodcastStorefront.RUSSIA, PodcastStorefront.INTERNATIONAL)
private const val Catalog = "catalog"
private const val Library = "library"

@Composable
internal fun PodcastShelves(
    state: PodcastUiState, onAction: (PodcastAction) -> Unit, modifier: Modifier, contentBottom: Dp,
    showPlayer: () -> Unit, playerOpen: Boolean, modalOpen: Boolean,
    editFeed: (String?) -> Unit, removeFeed: (String) -> Unit,
    showCurrentRow: Boolean = true,
) {
    var library by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable(state.storefront) { mutableStateOf(state.catalogQuery) }
    val focus = LocalFocusManager.current
    LaunchedEffect(library, state.selectedUrl, state.catalogStarted) {
        if (!library && state.selectedUrl == null && !state.catalogStarted) {
            onAction(if (state.catalogQuery.isBlank()) PodcastAction.Discover else PodcastAction.Search(state.catalogQuery))
        }
    }
    fun search(s: String) {
        focus.clearFocus()
        query = s.take(100)
        onAction(if (query.isBlank()) PodcastAction.Discover else PodcastAction.Search(query.trim()))
    }
    val key = state.selectedUrl ?: if (library) Library else Catalog
    val back = rememberPredictiveBack(state.selectedUrl != null && !modalOpen && !playerOpen) { onAction(PodcastAction.Back) }
    val catalogList = rememberLazyListState()
    val libraryList = rememberLazyListState()
    val canAutoPage = !library && state.selectedUrl == null && state.catalogHasMore &&
        !state.catalogNeedsManual && !state.catalogPageLoading && !state.catalogLoading
    LaunchedEffect(canAutoPage, catalogList) {
        if (canAutoPage) snapshotFlow {
            val layout = catalogList.layoutInfo
            catalogList.isScrollInProgress && layout.totalItemsCount >= 6 &&
                (layout.visibleItemsInfo.lastOrNull()?.index ?: -1) >= layout.totalItemsCount - 3
        }.collect { closeToBottom -> if (closeToBottom) onAction(PodcastAction.MoreCatalog) }
    }
    val unfinished = remember(state.history) { state.history.filter { !it.completed && it.positionMs > 0L } }
    val completed = remember(state.history) { state.history.filter { it.completed } }
    val ink = HiFi.palette
    BoxWithConstraints(modifier.fillMaxSize().background(ink.ground).windowInsetsPadding(
        WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
        val columns = Adaptive.gridColumns((maxWidth - 40.dp).value.toInt())
        val mastheadArtSize = (maxWidth * .30f).coerceIn(76.dp, 160.dp)
        val fromSearch = state.catalogQuery.isNotBlank()
        val featured = state.personalized?.takeUnless { fromSearch }?.takeIf { suggestion ->
            state.catalogProofs.containsKey(suggestion.feedUrl)
        }
        val featureId = remember(featured) { featured?.feedUrl?.let(::podcastIdentity) }
        val radioId = remember { podcastIdentity(RadioTOfficial.RSS) }
        val radioFeatured = featured != null && (RadioTOfficial.existingFeed(featured.feedUrl) ||
            featureId != null && featureId == radioId)
        val showRadioT = state.radioCatalogProof != null
        val catalogRows = remember(state.shows, featured, featureId, radioId, showRadioT, columns) {
            state.shows.filterNot { show ->
                val id = podcastIdentity(show.feedUrl)
                val officialDuplicate = showRadioT && (RadioTOfficial.existingFeed(show.feedUrl) ||
                    radioId != null && id == radioId)
                val featuredDuplicate = featured != null && (show.feedUrl == featured.feedUrl ||
                    featureId != null && id == featureId)
                officialDuplicate || featuredDuplicate
            }.chunked(columns)
        }
        val featureArt = remember(featured, featureId, radioFeatured, state.shows) {
            featured?.artworkUrl ?: (if (radioFeatured) RadioTOfficial.SERIES_ART else null)
                ?: featured?.let { show ->
                    state.shows.firstOrNull {
                        it.feedUrl == show.feedUrl || featureId != null && podcastIdentity(it.feedUrl) == featureId
                    }?.artworkUrl
                }
        }
        val subscriptionRows = remember(state.feeds, columns) { state.feeds.chunked(columns) }
        AnimatedContent(targetState = key, transitionSpec = {
            (fadeIn(HiFiMotion.standard()) + slideInVertically(HiFiMotion.standard()) { it / 40 }) togetherWith fadeOut(HiFiMotion.quick())
        }, label = "podcast_section") { page ->
            val isFeed = page != Catalog && page != Library
            val list = when (page) { Catalog -> catalogList; Library -> libraryList; else -> rememberLazyListState() }
            val collapse by rememberHeaderCollapse(list)
            val density = LocalDensity.current
            val entry = rememberAppearance(page, if (page == Catalog) state.catalogQuery else "", state.storefront)
            val feed = state.feed?.takeIf { it.url == page }
            val series = state.shows.firstOrNull { it.feedUrl == page }
            val sub = state.feeds.firstOrNull { it.url == page }
            val seriesArt = feed?.artworkUrl ?: sub?.artworkUrl ?: series?.artworkUrl
            Box(Modifier.fillMaxSize().then(if (isFeed) Modifier.predictiveBack(back) else Modifier)) {
                LazyColumn(
                    state = list,
                    modifier = Modifier.fillMaxSize().fadeUnderHeader({ with(density) { 52.dp.toPx() } }, with(density) { 15.dp.toPx() }),
                    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 72.dp, bottom = contentBottom + 18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (!isFeed) item("tabs") {
                        HiFiSegmented(listOf("Каталог", "Медиатека"), if (page == Library) 1 else 0,
                            { library = it == 1 }, Modifier.fillMaxWidth())
                    }
                    val current = state.now
                    if (showCurrentRow && current != null) item("current") {
                        MediaRow(current.episode.title, "В плеере · " + current.feedTitle, current.artworkUrl, onOpen = showPlayer) {
                            if (current.hasPrevious) GlassCircleButton({ onAction(PodcastAction.Previous) }, "Предыдущий выпуск", size = 44.dp) {
                                Icon(Icons.Rounded.SkipPrevious, null, tint = ink.textPrimary)
                            }
                            GlassCircleButton({ onAction(PodcastAction.Toggle) }, if (current.playing) "Пауза" else "Воспроизвести", size = 44.dp) {
                                Icon(if (current.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, null, tint = ink.textPrimary)
                            }
                            if (current.hasNext) GlassCircleButton({ onAction(PodcastAction.Next) }, "Следующий выпуск", size = 44.dp) {
                                Icon(Icons.Rounded.SkipNext, null, tint = ink.textPrimary)
                            }
                        }
                    }
                    if (isFeed && state.feedNotice != null) item("feed_notice") {
                        Text(state.feedNotice, color = ink.textSecondary, style = HiFiType.Caption)
                    }
                    if (!state.error.isNullOrBlank()) item("feed_error") {
                        Text(state.error, color = ink.danger, style = HiFiType.Body)
                        if (isFeed) HiFiTextAction("Повторить", { onAction(PodcastAction.Refresh) })
                    }
                    if (!isFeed && unfinished.isNotEmpty()) item("continue") {
                        ShelfHeading("Продолжить")
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            items(unfinished, key = { it.feedUrl + "|" + it.episodeKey }) { h ->
                                ResumeCard(h, state.feeds.firstOrNull { it.url == h.feedUrl }?.artworkUrl) {
                                    onAction(PodcastAction.Resume(h)); showPlayer()
                                }
                            }
                        }
                    }
                    when (page) {
                        Catalog -> {
                            val international = state.storefront == PodcastStorefront.INTERNATIONAL
                            item("storefront") {
                                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Storefronts.forEach { region ->
                                        HiFiFilterPill(
                                            if (region == PodcastStorefront.RUSSIA) "Россия" else "Международные",
                                            state.storefront == region,
                                            {
                                                if (state.storefront != region) {
                                                    focus.clearFocus()
                                                    query = ""
                                                    onAction(PodcastAction.Storefront(region))
                                                }
                                            },
                                            icon = if (region == PodcastStorefront.INTERNATIONAL) Icons.Rounded.Public else null
                                        )
                                    }
                                }
                            }
                            item("search") {
                                OutlinedTextField(
                                    value = query,
                                    onValueChange = { value ->
                                        query = value.take(100)
                                        onAction(PodcastAction.SearchEdit(query))
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    singleLine = true,
                                    shape = ArtShape,
                                    label = { Text("Найти подкаст") },
                                    placeholder = { Text("Название или автор") },
                                    trailingIcon = {
                                        Row {
                                            if (query.isNotEmpty()) IconButton(onClick = {
                                                query = ""
                                                onAction(PodcastAction.SearchEdit(""))
                                            }) { Icon(Icons.Rounded.Close, "Очистить поиск", tint = ink.textSecondary) }
                                            IconButton(onClick = { search(query) }, enabled = query.trim().length >= MIN_PODCAST_SEARCH) {
                                                Icon(Icons.Rounded.Search, "Искать", tint = ink.textPrimary)
                                            }
                                        }
                                    },
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                    keyboardActions = KeyboardActions(onSearch = {
                                        if (query.trim().length >= MIN_PODCAST_SEARCH) search(query)
                                    }),
                                )
                            }
                            item("topics") {
                                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Themes.forEachIndexed { index, display ->
                                        val term = if (international) InternationalThemes[index] else display
                                        HiFiFilterPill(display, state.catalogQuery.equals(term, true) ||
                                            (!international && state.catalogQuery.isBlank() && index == 0), { search(term) })
                                    }
                                }
                            }
                            if (featured != null) item("feature:" + featured.feedUrl) {
                                Column {
                                    HeroShow(featured, featureArt) { onAction(PodcastAction.Open(featured.feedUrl)) }
                                    state.catalogProofs[featured.feedUrl]?.episode?.let { episode ->
                                        TextButton(onClick = { onAction(PodcastAction.PlayCatalogEpisode(featured.feedUrl)); showPlayer() }) {
                                            Text("Проверен: " + episode.title, maxLines = 2)
                                        }
                                    }
                                }
                            }
                            if (showRadioT) item("official_radio_t") {
                                val feedUrl = (state.feeds.asSequence().map { it.url } +
                                    state.history.asSequence().map { it.feedUrl } +
                                    state.favorites.asSequence().map { it.feedUrl } +
                                    state.downloads.values.asSequence().map { it.entry.feedUrl })
                                    .firstOrNull(RadioTOfficial::existingFeed) ?: RadioTOfficial.RSS
                                val checked = state.radioCatalogProof?.episode ?: return@item
                                MediaRow("Радио-Т", "Проверен: " + checked.title, RadioTOfficial.SERIES_ART,
                                    { onAction(PodcastAction.Open(feedUrl, fromSearch = fromSearch)) }, accessory = {
                                        GlassCircleButton({ onAction(PodcastAction.PlayCatalogEpisode(feedUrl)); showPlayer() },
                                            "Включить проверенный выпуск", size = 44.dp) {
                                            Icon(Icons.Rounded.PlayArrow, null, tint = ink.textPrimary)
                                        }
                                    })
                            }
                            if (state.catalogLoading) item("loading") { HiFiSkeletonRows(count = 3) }
                            state.catalogError?.let { problem ->
                                item("catalog_error") {
                                    HiFiEmptyState(Icons.Rounded.Search, "Каталог недоступен", message = problem,
                                        actionLabel = "Повторить поиск", onAction = { search(state.catalogQuery) })
                                }
                            }
                            if (catalogRows.isNotEmpty()) {
                                item("catalog_header") {
                                    ShelfHeading(when {
                                        state.catalogQuery.isNotBlank() -> "Поиск: " + state.catalogQuery
                                        international -> "Топ США · Apple Podcasts"
                                        else -> "Подборка · Наука"
                                    })
                                    if (international && state.catalogQuery.isBlank())
                                        Text("Только передачи с открытой RSS-лентой", style = HiFiType.Caption)
                                }
                                itemsIndexed(catalogRows, key = { _, row -> "shows:" + row.first().feedUrl }) { i, row ->
                                    CoverGridRow(row, columns, Modifier.appearOnce(entry, row.first().feedUrl, i)) { show ->
                                        val checked = state.catalogProofs[show.feedUrl]?.episode ?: return@CoverGridRow
                                        val subtitle = show.chartRank?.let { "#$it · " + show.author } ?: show.author
                                        ArtTile(show.artworkUrl, show.title, subtitle, {
                                            onAction(PodcastAction.Open(show.feedUrl, fromSearch = fromSearch))
                                        }, menu = {
                                            TextButton(onClick = { onAction(PodcastAction.PlayCatalogEpisode(show.feedUrl)); showPlayer() }) {
                                                Text("Проверен: " + checked.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                            }
                                        })
                                    }
                                }
                            }
                            val shortQuery = state.catalogQuery.isNotBlank() && state.catalogQuery.length < MIN_PODCAST_SEARCH
                            if (shortQuery) item("short_query") {
                                Text("Введите хотя бы 2 символа", style = HiFiType.Caption)
                            }
                            if (!showRadioT && !shortQuery && state.catalogStarted && !state.catalogLoading && !state.catalogPageLoading && state.catalogError == null && state.shows.isEmpty())
                                item("empty") {
                                    HiFiEmptyState(Icons.Rounded.Search, "Нет подтверждённых выпусков", message =
                                        "Не удалось проверить начало аудио на текущей сети. Подписки и скачанное остались в медиатеке.",
                                        actionLabel = if (state.catalogHasMore) "Проверить ещё" else "Проверить снова",
                                        onAction = { if (state.catalogHasMore) onAction(PodcastAction.MoreCatalog) else search(state.catalogQuery) })
                                }
                            if (state.catalogPageLoading) item("checking_more") {
                                Text("Проверяем следующие передачи…", style = HiFiType.Caption)
                            }
                            if (state.catalogHasMore && !state.catalogLoading && !state.catalogPageLoading)
                                item("more_verified") { HiFiTextAction("Проверить ещё передачи", { onAction(PodcastAction.MoreCatalog) }) }
                            item("credit") { Text("Каталог Apple Podcasts · Проверяется только начало публичного аудио", style = HiFiType.Caption) }
                        }
                        Library -> {
                            item("favorites_title") { ShelfHeading("Избранное") }
                            state.favoriteError?.let { issue -> item("favorite_error") {
                                Column {
                                    Text(issue, style = HiFiType.Caption, color = ink.danger)
                                    HiFiTextAction("Понятно", { onAction(PodcastAction.ClearFavoriteError) })
                                }
                            } }
                            if (state.favorites.isEmpty()) item("favorites_empty") {
                                Text("Нажмите сердечко в плеере, чтобы сохранить выпуск здесь.",
                                    style = HiFiType.Caption, color = ink.textSecondary)
                            }
                            items(state.favorites, key = { "favorite:" + it.feedUrl + "|" + it.episodeKey }) { h ->
                                MediaRow(h.episode.title, h.feedTitle, h.episode.artworkUrl, {
                                    onAction(PodcastAction.Resume(h)); showPlayer()
                                }, listening = state.history.firstOrNull(h::matches), accessory = {
                                    PodcastFavoriteButton(true, { onAction(PodcastAction.ToggleFavorite(h)) }, 44.dp)
                                })
                            }
                            item("downloads_title") { ShelfHeading("Подкасты скачанное") }
                            if (state.downloads.isEmpty()) item("downloads_empty") {
                                Text("Нажмите значок загрузки у нужного выпуска.", style = HiFiType.Caption, color = ink.textSecondary)
                            }
                            state.downloadError?.let { error -> item("downloads_error") {
                                Column { PodcastDownloadIssueRow(error, state.downloadErrorEntry, onAction) }
                            } }
                            items(state.downloads.values.toList(), key = { "download:" + PodcastDownloads.keyFor(it.entry) }) { d ->
                                val h = d.entry
                                MediaRow(h.episode.title, downloadCaption(d) ?: (h.feedTitle + " · Офлайн"), h.episode.artworkUrl, {
                                    if (d.ready) { onAction(PodcastAction.Resume(h)); showPlayer() }
                                }, listening = state.history.firstOrNull(h::matches), accessory = { PodcastDownloadControl(h, d, onAction) })
                            }
                            item("following") {
                                ShelfHeading("Мои подписки")
                                HiFiTextAction("Добавить по RSS-ссылке", { editFeed(null) })
                            }
                            if (state.loading) item("loading") { HiFiSkeletonRows(count = 2) }
                            if (state.feeds.isEmpty()) item("empty") {
                                HiFiEmptyState(Icons.Rounded.Mic, "Здесь будут ваши подкасты",
                                    message = "Откройте передачу в каталоге и нажмите «Подписаться».",
                                    actionLabel = "В каталог", onAction = { library = false })
                            }
                            itemsIndexed(subscriptionRows, key = { _, row -> "subs:" + row.first().url }) { i, row ->
                                CoverGridRow(row, columns, Modifier.appearOnce(entry, row.first().url, i)) { s ->
                                    var menu by rememberSaveable(s.url) { mutableStateOf(false) }
                                    ArtTile(s.artworkUrl ?: state.shows.firstOrNull { it.feedUrl == s.url }?.artworkUrl,
                                        s.title, "", { onAction(PodcastAction.Open(s.url)) }) {
                                        Box {
                                            IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, "Настройки ленты: " + s.title, tint = ink.textPrimary) }
                                            DropdownMenu(menu, { menu = false }) {
                                                DropdownMenuItem(text = { Text("Изменить ссылку") }, onClick = { menu = false; editFeed(s.url) })
                                                DropdownMenuItem(text = { Text("Убрать из подписок") }, onClick = { menu = false; removeFeed(s.url) })
                                            }
                                        }
                                    }
                                }
                            }
                            if (completed.isNotEmpty()) {
                                item("completed") { ShelfHeading("Прослушано") }
                                items(completed, key = { "done:" + it.feedUrl + "|" + it.episodeKey }) { h ->
                                    MediaRow(h.episode.title, h.feedTitle + " · С начала", h.episode.artworkUrl, {
                                        onAction(PodcastAction.Resume(h)); showPlayer()
                                    }, listening = h)
                                }
                            }
                        }
                        else -> {
                            if (feed == null && (state.loading || state.error == null)) item("loading") { HiFiSkeletonRows(count = 4) }
                            if (feed != null) {
                                item("masthead") {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                        PodcastCover(seriesArt, feed.title, Modifier.width(mastheadArtSize).aspectRatio(1f).clip(ArtShape))
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                            Text(
                                                if (feed.fromPublisherApi) "У ИЗДАТЕЛЯ · ПОСЛЕДНИЕ ВЫПУСКИ" else "ПОДКАСТ",
                                                style = HiFiType.SectionCaps
                                            )
                                            Text(feed.title, style = HiFiType.RowTitle, maxLines = 4, overflow = TextOverflow.Ellipsis)
                                            series?.author?.takeIf { it.isNotBlank() }?.let { Text(it, style = HiFiType.Caption, maxLines = 2,
                                                overflow = TextOverflow.Ellipsis) }
                                        }
                                    }
                                }
                                item("actions") {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        MetalPillButton(if (sub != null) "В подписках" else "Подписаться", {
                                            if (sub != null) removeFeed(feed.url) else onAction(PodcastAction.FollowCurrent)
                                        }, Modifier.weight(1f), if (sub != null) Icons.Rounded.Check else Icons.Rounded.Add, height = 46.dp)
                                        val link = series?.appleUrl
                                        if (link != null) AppleButton(link)
                                    }
                                }
                                item("episodes") { ShelfHeading("Выпуски") }
                                state.downloadError?.let { error -> item("download_problem") {
                                    Column { PodcastDownloadIssueRow(error, state.downloadErrorEntry, onAction) }
                                } }
                                if (feed.episodes.isEmpty()) item("empty") {
                                    HiFiEmptyState(Icons.Rounded.Mic, "Пока нет выпусков", message = "В ленте нет выпусков с поддерживаемой публичной HTTPS-ссылкой на аудио.")
                                }
                                itemsIndexed(feed.episodes) { i, ep ->
                                    val downloadEntry = PodcastHistoryEntry(ep.copy(artworkUrl = ep.artworkUrl ?: seriesArt), feed.url, feed.title)
                                    val downloaded = PodcastDownloads.find(state.downloads, downloadEntry)
                                    val peek = state.sizePreviews[ep.audioUrl]
                                    val size = current?.sizeBytes?.takeIf { current.episode.audioUrl == ep.audioUrl }
                                        ?: peek?.bytes ?: ep.enclosureBytes
                                    val status = when {
                                        downloaded != null -> downloadCaption(downloaded)
                                        ep.audioUrl == current?.episode?.audioUrl -> "В плеере"
                                        else -> downloadCaption(null, size)
                                    }
                                    Column(Modifier.appearOnce(entry, ep.audioUrl, i)) {
                                        val episodeMeta = listOfNotNull(PodcastPublishedDate.label(ep.publishedDate), status).joinToString(" · ")
                                        MediaRow(ep.title, episodeMeta, ep.artworkUrl, { onAction(PodcastAction.Play(ep)); showPlayer() },
                                            fallbackArt = seriesArt, listening = state.history.firstOrNull(downloadEntry::matches), accessory = {
                                                PodcastDownloadControl(downloadEntry, downloaded, onAction, expectedBytes = size,
                                                    isSizeLoading = peek?.loading == true)
                                            })
                                        HorizontalDivider(Modifier.padding(start = 68.dp), color = ink.hairline)
                                    }
                                }
                                if (feed.hasMore && !state.loading) item("more_episodes") {
                                    HiFiTextAction(if (feed.fromPublisherApi) "Архив RSS · ещё выпуски" else "Показать ещё выпуски",
                                        { onAction(PodcastAction.MoreEpisodes) })
                                }
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp).height(54.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (isFeed) HiFiWellButton({ onAction(PodcastAction.Back) }, "Назад", size = 44.dp) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, null, tint = ink.textPrimary)
                    }
                    HiFiCollapsingTitle(if (isFeed) "Передача" else "Подкасты", { collapse }, Modifier.weight(1f).semantics { heading() })
                    if (isFeed && !state.loading) HiFiWellButton({ onAction(PodcastAction.Refresh) }, "Обновить ленту", size = 44.dp) {
                        Icon(Icons.Rounded.Refresh, null, tint = ink.textPrimary)
                    }
                }
            }
        }
    }
}

@Composable
private fun ShelfHeading(s: String) {
    Text(s, style = HiFiType.RowTitle, modifier = Modifier.padding(top = 12.dp, bottom = 5.dp).semantics { heading() })
}

@Composable
private fun HeroShow(show: PodcastPersonalShow, artworkUrl: String?, open: () -> Unit) {
    val ink = HiFi.palette
    Row(Modifier.fillMaxWidth().hifiPress(open).hifiGlass(PanelShape).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        PodcastCover(artworkUrl, show.title, Modifier.widthIn(max = 172.dp).fillMaxWidth(.86f).aspectRatio(1f).clip(ArtShape))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(if (show.frequent) "ЧАСТО ОТКРЫВАЕШЬ" else "ТВОЙ ВЫБОР", style = HiFiType.SectionCaps, color = ink.live)
            Text(show.title, style = HiFiType.RowTitle, maxLines = 3, overflow = TextOverflow.Ellipsis)
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = ink.textSecondary, modifier = Modifier.size(19.dp))
        }
    }
}

@Composable
private fun AppleButton(link: String) {
    val uri = LocalUriHandler.current
    var failed by remember(link) { mutableStateOf(false) }
    Box {
        HiFiWellButton({ failed = runCatching { uri.openUri(link) }.isFailure }, "Открыть в Apple Podcasts", size = 46.dp) {
            Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, tint = HiFi.palette.textPrimary)
        }
        if (failed) AlertDialog(onDismissRequest = { failed = false }, text = { Text("Не удалось открыть ссылку.") },
            confirmButton = { TextButton({ failed = false }) { Text("Понятно") } })
    }
}

@Composable
private fun <T> CoverGridRow(items: List<T>, columns: Int, modifier: Modifier = Modifier, tile: @Composable (T) -> Unit) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        items.forEach { item -> Box(Modifier.weight(1f)) { tile(item) } }
        repeat((columns - items.size).coerceAtLeast(0)) { Spacer(Modifier.weight(1f)) }
    }
}

@Composable
private fun ArtTile(art: String?, title: String, subtitle: String, open: () -> Unit, menu: (@Composable () -> Unit)? = null) {
    Column(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().hifiPress(open, onClickLabel = "Открыть выпуски")) {
            PodcastCover(art, title, Modifier.fillMaxWidth().aspectRatio(1f).clip(ArtShape))
            Spacer(Modifier.height(7.dp))
            Text(title, style = HiFiType.CardTitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotBlank()) Text(subtitle, style = HiFiType.Caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (menu != null) Box(Modifier.align(Alignment.End)) { menu() }
    }
}

@Composable
private fun ResumeCard(h: PodcastHistoryEntry, feedArt: String?, open: () -> Unit) {
    val ink = HiFi.palette
    Column(Modifier.width(268.dp).hifiPress(open).hifiGlass(PanelShape).padding(13.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            PodcastCover(h.episode.artworkUrl, h.feedTitle, Modifier.size(58.dp).clip(ArtShape), fallbackArtworkUrl = feedArt)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(h.episode.title, style = HiFiType.CardTitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(h.feedTitle + " · С " + shelfClock(h.positionMs), style = HiFiType.Caption, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (h.durationMs > 0) {
            Spacer(Modifier.height(10.dp))
            val progress = (h.positionMs.toFloat() / h.durationMs).coerceIn(0f, 1f)
            Box(Modifier.fillMaxWidth().height(3.dp).clip(CircleShape).background(ink.hairline)) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(progress).background(ink.live))
            }
        }
    }
}

@Composable
private fun MediaRow(title: String, subtitle: String, art: String?, onOpen: () -> Unit,
    fallbackArt: String? = null, listening: PodcastHistoryEntry? = null, accessory: (@Composable () -> Unit)? = null) {
    val ink = HiFi.palette
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).hifiPress(onOpen).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PodcastCover(art, title, Modifier.size(54.dp).clip(RoundedCornerShape(11.dp)), fallbackArtworkUrl = fallbackArt)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = HiFiType.RowTitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (subtitle.isNotBlank()) Text(subtitle, style = HiFiType.Caption, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (listening != null) ListeningProgress(listening)
            }
            if (accessory == null) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = ink.textSecondary)
        }
        accessory?.invoke()
    }
}

/** Unlike a download, listening ends only when the player records the end of the episode. */
@Composable
private fun ListeningProgress(entry: PodcastHistoryEntry) {
    if (!entry.completed && entry.positionMs <= 0L) return
    if (!entry.completed && entry.durationMs <= 0L) {
        Text("Остановились на " + shelfClock(entry.positionMs), style = HiFiType.Caption)
        return
    }
    val percent = if (entry.completed) 100.0 else
        (entry.positionMs.toDouble() * 100.0 / entry.durationMs).coerceIn(0.0, 99.0)
    val caption = when {
        entry.completed -> "Прослушано"
        percent < 1.0 -> "Прослушано <1%"
        else -> "Прослушано ${percent.toInt()}%"
    }
    Text(caption, style = HiFiType.Caption)
    val fraction = (percent / 100.0).toFloat()
    Box(Modifier.fillMaxWidth().height(3.dp).progressSemantics(fraction).clip(CircleShape).background(HiFi.palette.hairline)) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(HiFi.palette.live))
    }
}

private fun shelfClock(ms: Long): String {
    val s = ms.coerceAtLeast(0) / 1000
    return if (s >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
    else String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
}
