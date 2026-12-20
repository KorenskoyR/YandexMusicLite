package com.korenskoy.yandexmusic.presentation.podcast

import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.korenskoy.yandexmusic.data.player.PodcastPlayback
import com.korenskoy.yandexmusic.data.podcast.PodcastChapter
import com.korenskoy.yandexmusic.data.podcast.PodcastDownloads
import com.korenskoy.yandexmusic.data.podcast.PodcastFavorites
import com.korenskoy.yandexmusic.data.podcast.PodcastStorefront
import com.korenskoy.yandexmusic.data.podcast.PodcastDirectory
import com.korenskoy.yandexmusic.data.podcast.PodcastCatalogAvailability
import com.korenskoy.yandexmusic.data.podcast.PodcastCatalogProof
import com.korenskoy.yandexmusic.data.podcast.PodcastCatalogQueue
import com.korenskoy.yandexmusic.data.podcast.PodcastDirectoryShow
import com.korenskoy.yandexmusic.data.podcast.PROOF_AGE_MS
import com.korenskoy.yandexmusic.data.podcast.PodcastCue
import com.korenskoy.yandexmusic.data.podcast.PodcastRepository
import com.korenskoy.yandexmusic.data.podcast.RadioTOfficial
import com.korenskoy.yandexmusic.data.podcast.PodcastHistoryEntry
import com.korenskoy.yandexmusic.data.podcast.PodcastPersonalShow
import com.korenskoy.yandexmusic.data.podcast.PodcastVisits
import com.korenskoy.yandexmusic.data.podcast.audioEpisodesOnly
import com.korenskoy.yandexmusic.data.podcast.isPodcastAudio
import com.korenskoy.yandexmusic.data.podcast.podcastIdentity
import com.korenskoy.yandexmusic.data.podcast.choosePodcastPersonalShow
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject

@HiltViewModel
class PodcastViewModel @Inject constructor(
    @ApplicationContext context: Context,
    private val player: PodcastPlayback,
    private val downloads: PodcastDownloads,
    private val visits: PodcastVisits
) : ViewModel() {
    private val feedCache = com.korenskoy.yandexmusic.data.podcast.PodcastFeedCache(java.io.File(context.cacheDir, "podcast-feeds-v1"))
    private val favorites = PodcastFavorites(context, viewModelScope)
    private val store = context.getSharedPreferences("podcast_subscriptions", Context.MODE_PRIVATE)
    private val screen = MutableStateFlow(PodcastUiState(feeds = subscriptions(), storefront = readStorefront()))
    private var feedJob: Job? = null
    private val catalogAvailability = PodcastCatalogAvailability(context)
    private var catalogNetwork = catalogAvailability.currentConnection()
    private var catalogQueue = PodcastCatalogQueue(emptyList())
    private var catalogScan: Job? = null
    private var proofExpiry: Job? = null
    private var catalogGeneration = 0
    private val catalogSearch = PodcastCatalogSearch(
        scope = viewModelScope,
        load = { query, region ->
            if (catalogAvailability.currentNetwork() == null) throw java.io.IOException("Нет активной сети")
            when {
                query.isBlank() -> PodcastDirectory.discover(region)
                RadioTOfficial.matchesQuery(query) -> emptyList() // The direct publisher shortcut renders locally.
                else -> PodcastDirectory.search(query, region)
            }
        },
        started = { query, region, loading ->
            resetCatalogScan()
            screen.update { it.copy(catalogStarted = true, catalogLoading = loading, catalogQuery = query,
                storefront = region, catalogError = null, shows = emptyList(), catalogHasMore = false,
                catalogPageLoading = false, catalogNeedsManual = false, catalogProofs = emptyMap(), radioCatalogProof = null) }
        },
        finished = { result ->
            result.fold(
                onSuccess = { shows ->
                    val current = screen.value
                    val radio = RadioTOfficial.matchesQuery(current.catalogQuery) ||
                        (current.catalogQuery.isBlank() && current.storefront == PodcastStorefront.RUSSIA)
                    val shortcut = if (radio) listOf(PodcastDirectoryShow("Радио-Т", "Радио-Т", RadioTOfficial.RSS,
                        appleUrl = "", artworkUrl = RadioTOfficial.SERIES_ART)) else emptyList()
                    catalogQueue = PodcastCatalogQueue(shortcut + shows)
                    scanCatalogPage(initial = true)
                },
                onFailure = { error ->
                    val hint = if (error is com.korenskoy.yandexmusic.data.podcast.PodcastDirectoryRateLimit)
                        "Слишком много запросов. Повторите поиск через минуту."
                    else if (catalogAvailability.currentNetwork() == null) "Нет сети. Подписки и скачанное остались в медиатеке."
                    else "Каталог сейчас недоступен. Подписки и история остались в медиатеке."
                    screen.update { it.copy(catalogLoading = false, catalogError = hint) }
                },
            )
        },
    )

    private fun resetCatalogScan() {
        catalogGeneration++
        catalogScan?.cancel()
        catalogScan = null
        proofExpiry?.cancel()
        proofExpiry = null
        catalogQueue = PodcastCatalogQueue(emptyList())
    }

    private fun scanCatalogPage(initial: Boolean = false) {
        if (catalogScan?.isActive == true) return
        val network = catalogAvailability.currentConnection()
        if (network.handle == null) {
            screen.update { it.copy(catalogLoading = false, catalogPageLoading = false, catalogHasMore = false,
                catalogError = "Нет сети для проверки выпусков.") }
            return
        }
        val page = catalogQueue.takePage()
        if (page.isEmpty()) {
            screen.update { it.copy(catalogLoading = false, catalogPageLoading = false, catalogHasMore = false) }
            return
        }
        val generation = catalogGeneration
        screen.update { it.copy(catalogPageLoading = !initial, catalogNeedsManual = false) }
        catalogScan = viewModelScope.launch {
            val verified = page.chunked(2).flatMap { pair ->
                coroutineScope {
                    pair.map { show -> async { catalogAvailability.check(show, network)?.let { show to it } } }
                        .awaitAll().filterNotNull()
                }
            }
            if (generation != catalogGeneration || catalogAvailability.currentConnection() != network) return@launch
            val radio = verified.firstOrNull { (show, _) -> RadioTOfficial.existingFeed(show.feedUrl) }?.second
            val others = verified.filterNot { (show, _) -> RadioTOfficial.existingFeed(show.feedUrl) }
            screen.update { old ->
                old.copy(shows = (old.shows + others.map { (show, proof) -> show.copy(artworkUrl = proof.artworkUrl) })
                    .distinctBy { it.feedUrl },
                    radioCatalogProof = radio ?: old.radioCatalogProof,
                    catalogProofs = old.catalogProofs + others.associate { (show, proof) -> show.feedUrl to proof },
                    catalogLoading = false, catalogPageLoading = false, catalogHasMore = catalogQueue.hasMore,
                    catalogNeedsManual = verified.isEmpty() && catalogQueue.hasMore)
            }
            expireCatalogProofs()
        }
    }

    private fun expireCatalogProofs() {
        proofExpiry?.cancel()
        val generation = catalogGeneration
        proofExpiry = viewModelScope.launch {
            while (generation == catalogGeneration) {
                val current = screen.value
                val first = (current.catalogProofs.values + listOfNotNull(current.radioCatalogProof))
                    .minOfOrNull { it.checkedAtMs + PROOF_AGE_MS } ?: return@launch
                delay((first - SystemClock.elapsedRealtime()).coerceAtLeast(1))
                val now = SystemClock.elapsedRealtime()
                val network = catalogAvailability.currentNetwork()
                screen.update { old ->
                    val live = old.catalogProofs.filterValues { it.isFresh(network, now) }
                    old.copy(shows = old.shows.filter { it.feedUrl in live }, catalogProofs = live,
                        radioCatalogProof = old.radioCatalogProof?.takeIf { it.isFresh(network, now) })
                }
            }
        }
    }

    private data class Extras(
        val key: String? = null,
        val chapters: List<PodcastChapter> = emptyList(),
        val captions: List<PodcastCue> = emptyList(),
        val chaptersStatus: String? = null,
        val captionsStatus: String? = null
    )

    private val extras = MutableStateFlow(Extras())

    private val shelfPreferences = screen.map { it.feeds }.distinctUntilChanged()
    private val audible = player.state.map { it.entry?.takeIf { _ -> it.playing } }.distinctUntilChanged()
    private val personalized = combine(visits.entries, player.history, favorites.entries, shelfPreferences, audible) {
            openings, listened, favorites, followed, playing ->
        val recent = sequenceOf(playing).filterNotNull() +
            listened.asSequence().filter { it.positionMs > 0L || it.completed } + favorites.asSequence()
        val bootstrap = recent.map { record -> personalShow(record, followed) }.toList()
        choosePodcastPersonalShow(openings, bootstrap, System.currentTimeMillis())
    }

    private val withDownloads = combine(screen, downloads.entries, downloads.problem, favorites.entries, personalized) {
            state, entries, issue, liked, shelf ->
        state.copy(downloads = entries.filterValues { it.entry.episode.isPodcastAudio() }, downloadError = issue?.text,
            favorites = liked.filter { it.episode.isPodcastAudio() },
            downloadErrorEntry = issue?.entry, personalized = shelf)
    }

    private fun personalShow(record: PodcastHistoryEntry, followed: List<PodcastSubscription>): PodcastPersonalShow {
        val key = podcastIdentity(record.feedUrl)
        val subscription = key?.let { followed.firstOrNull { candidate -> podcastIdentity(candidate.url) == key } }
        return PodcastPersonalShow(subscription?.title ?: record.feedTitle, subscription?.url ?: record.feedUrl,
            if (key == RadioTOfficial.RSS) RadioTOfficial.SERIES_ART else subscription?.artworkUrl ?: record.episode.artworkUrl)
    }

    // The global dock observes UI state even on a music tab; don't tick an idle/superseded podcast.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val sessionPositions = player.sessionPlayer.flatMapLatest { session ->
        if (session == null) flowOf(0L) else player.positions
    }

    private val currentEpisode = combine(player.state, player.transportNeighbors, player.sessionPlayer) { state, neighbors, session ->
        state to neighbors.takeIf { session != null }
    }

    val state = combine(withDownloads, currentEpisode, sessionPositions, extras, player.history) { base, selection, position, notes, history ->
        val (playback, neighbors) = selection
        val ui = base.copy(history = history.filter { it.episode.isPodcastAudio() })
        val episode = playback.episode?.takeIf { it.isPodcastAudio() } ?: return@combine ui
        val matching = notes.takeIf { it.key == episode.audioUrl }
        val cue = matching?.captions?.lastOrNull { it.startMs <= position && position < it.endMs }?.text
        ui.copy(
            now = PodcastNow(
                episode = episode,
                artworkUrl = episode.artworkUrl,
                seriesArtworkUrl = playback.entry?.feedUrl?.let { url ->
                    base.feed?.takeIf { it.url == url }?.artworkUrl
                        ?: base.feeds.firstOrNull { it.url == url }?.artworkUrl
                        ?: base.shows.firstOrNull { it.feedUrl == url }?.artworkUrl
                        ?: runCatching { com.korenskoy.yandexmusic.data.podcast.PodcastNetwork.checked(url) }.getOrNull()
                            ?.takeIf { com.korenskoy.yandexmusic.data.podcast.RadioTOfficial.supports(it) }
                            ?.let { com.korenskoy.yandexmusic.data.podcast.RadioTOfficial.SERIES_ART }
                },
                feedTitle = playback.feedTitle,
                entry = playback.entry,
                download = playback.entry?.let { PodcastDownloads.find(base.downloads, it) },
                sizeBytes = playback.mediaSizeBytes ?: base.sizePreviews[episode.audioUrl]?.bytes ?: episode.enclosureBytes,
                sizeLoading = playback.mediaSizeBytes == null && base.sizePreviews[episode.audioUrl]?.loading == true,
                favorite = playback.entry?.let { current -> base.favorites.any(current::matches) } == true,
                favoriteError = base.favoriteError,
                offline = playback.offline,
                downloadError = base.downloadError?.takeIf { base.downloadErrorEntry?.let { failed ->
                    playback.entry?.matches(failed)
                } == true },
                playing = playback.playing || playback.buffering,
                hasPrevious = neighbors?.previous == true,
                hasNext = neighbors?.next == true,
                positionMs = position,
                durationMs = playback.durationMs,
                speed = playback.speed,
                quality = playback.quality,
                chapters = matching?.chapters ?: episode.inlineChapters,
                caption = cue,
                chapterStatus = matching?.chaptersStatus,
                captionStatus = matching?.captionsStatus ?: if (matching?.captions?.isNotEmpty() == true) "На этой отметке нет реплики" else null,
                canRetry = playback.error != null,
                recovering = playback.recovering,
                playerStatus = when {
                    playback.error != null -> playback.error
                    playback.recovering -> "Переподключаемся с сохранённой позиции…"
                    playback.buffering -> "Подключаем поток подкаста…"
                    else -> null
                }
            )
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(1_000), screen.value)

    // The podcast player keeps its episode when music takes over. Only the session's owner gets the dock.
    internal val ownsSession = player.sessionPlayer.map { it != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, player.sessionPlayer.value != null)

    init {
        viewModelScope.launch {
            catalogAvailability.networks().collect { network ->
                if (network == catalogNetwork) return@collect
                catalogNetwork = network
                catalogSearch.invalidate()
                resetCatalogScan()
                screen.update { it.copy(catalogStarted = false, catalogLoading = false, catalogPageLoading = false,
                    catalogHasMore = false, catalogNeedsManual = false, catalogError = null, shows = emptyList(),
                    catalogProofs = emptyMap(), radioCatalogProof = null) }
            }
        }
        viewModelScope.launch {
            var previous: Pair<String, Boolean>? = null
            var load: Job? = null
            player.state.collect { snapshot ->
                val episode = snapshot.episode
                val key = episode?.audioUrl
                val sourceKey = key?.let { it to snapshot.offline }
                if (sourceKey == previous) return@collect
                previous = sourceKey
                load?.cancel()
                if (episode == null || key == null) {
                    extras.value = Extras()
                    return@collect
                }
                if (snapshot.offline) {
                    extras.value = Extras(key = key, chapters = episode.inlineChapters,
                        chaptersStatus = if (episode.chaptersUrl != null) "Главы издателя доступны онлайн" else null,
                        captionsStatus = if (episode.transcriptUrl != null) "Субтитры издателя доступны онлайн" else null)
                    return@collect
                }
                extras.value = Extras(
                    key = key,
                    chapters = episode.inlineChapters,
                    chaptersStatus = if (episode.chaptersUrl != null) "Загружаем темы…" else null,
                    captionsStatus = if (episode.transcriptUrl != null) "Загружаем субтитры…" else null
                )
                load = launch {
                    if (episode.chaptersUrl != null) launch {
                        try {
                            val chapters = PodcastRepository.loadChapters(episode)
                            extras.update { if (it.key == key) it.copy(chapters = chapters, chaptersStatus = null) else it }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            extras.update { if (it.key == key) it.copy(chaptersStatus = "Не удалось загрузить темы выпуска") else it }
                        }
                    }
                    if (episode.transcriptUrl != null) launch {
                        try {
                            val captions = PodcastRepository.loadTranscript(episode)
                            extras.update { if (it.key == key) it.copy(captions = captions, captionsStatus = if (captions.isEmpty()) "Нет субтитров в поддерживаемом формате" else null) else it }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            extras.update { if (it.key == key) it.copy(captionsStatus = "Не удалось загрузить субтитры") else it }
                        }
                    }
                }
            }
        }
    }

    private fun lookupSize(episode: com.korenskoy.yandexmusic.data.podcast.PodcastEpisode) {
        val key = episode.audioUrl
        val previews = screen.value.sizePreviews
        if (episode.enclosureBytes != null || key in previews || previews.values.count { it.loading } >= 2) return
        val eviction = if (previews.size >= 48) previews.entries.firstOrNull { !it.value.loading }?.key else null
        screen.update { it.copy(sizePreviews = (if (eviction == null) it.sizePreviews else it.sizePreviews - eviction) +
            (key to PodcastSizePreview(loading = true))) }
        viewModelScope.launch {
            val size = try { PodcastRepository.loadAudioSize(episode) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: java.io.IOException) { null }
            screen.update { it.copy(sizePreviews = it.sizePreviews + (key to PodcastSizePreview(bytes = size))) }
        }
    }

    fun action(action: PodcastAction) {
        when (action) {
            PodcastAction.Discover -> catalogSearch.submit("", screen.value.storefront)
            PodcastAction.MoreCatalog -> scanCatalogPage()
            is PodcastAction.PlayCatalogEpisode -> {
                val current = screen.value
                val radio = RadioTOfficial.existingFeed(action.feedUrl)
                val proof = if (radio) current.radioCatalogProof else current.catalogProofs[action.feedUrl]
                if (proof == null || catalogAvailability.currentConnection() != catalogNetwork ||
                    !proof.isFresh(catalogAvailability.currentNetwork(), SystemClock.elapsedRealtime())) {
                    screen.update { it.copy(catalogError = "Проверка выпуска устарела. Повторите поиск.") }
                    return
                }
                val show = current.shows.firstOrNull { it.feedUrl == action.feedUrl }
                val title = if (radio) "Радио-Т" else show?.title ?: return
                val episode = proof.episode.copy(artworkUrl = proof.episode.artworkUrl ?: proof.artworkUrl)
                // A discovery card proves one episode, not all other entries in the feed.
                player.play(episode, action.feedUrl, title, listOf(episode))
            }
            is PodcastAction.Search -> catalogSearch.submit(action.query, screen.value.storefront)
            is PodcastAction.SearchEdit -> catalogSearch.submit(action.query, screen.value.storefront, live = true)
            is PodcastAction.Storefront -> {
                store.edit().putString("storefront", action.value.name).apply()
                catalogSearch.submit("", action.value)
            }
            is PodcastAction.LookupSize -> lookupSize(action.entry.episode)
            is PodcastAction.Download -> downloads.toggle(action.entry)
            is PodcastAction.ToggleFavorite -> {
                viewModelScope.launch {
                    val error = when (favorites.toggle(action.entry)) {
                        PodcastFavorites.Result.Added, PodcastFavorites.Result.Removed -> null
                        PodcastFavorites.Result.Limit -> "Избранное заполнено. Уберите один выпуск, чтобы добавить новый."
                        PodcastFavorites.Result.StorageError -> "Не удалось записать избранное на устройстве."
                    }
                    screen.update { it.copy(favoriteError = error) }
                }
            }
            PodcastAction.ClearFavoriteError -> screen.update { it.copy(favoriteError = null) }
            is PodcastAction.RemoveDownload -> downloads.remove(action.entry)
            PodcastAction.ClearDownloadError -> downloads.clearError()
            PodcastAction.FollowCurrent -> {
                val feed = screen.value.feed ?: return
                if (screen.value.feeds.any { it.url == feed.url }) return
                if (screen.value.feeds.size >= MAX_FEEDS) {
                    screen.update { it.copy(error = "Можно сохранить до $MAX_FEEDS подписок") }; return
                }
                val entries = listOf(PodcastSubscription(feed.url, feed.title, feed.artworkUrl,
                    publicCatalog = RadioTOfficial.existingFeed(feed.url) || screen.value.shows.any { it.feedUrl == feed.url })) + screen.value.feeds
                save(entries); screen.update { it.copy(feeds = entries, error = null) }
            }
            is PodcastAction.Resume -> action.entry.let { entry ->
                val latest = screen.value.feed?.takeIf { it.url == entry.feedUrl }?.episodes?.firstOrNull {
                    it.audioUrl == entry.episode.audioUrl || !entry.episode.guid.isNullOrBlank() && it.guid == entry.episode.guid
                } ?: entry.episode
                val art = latest.artworkUrl ?: entry.episode.artworkUrl
                    ?: screen.value.feeds.firstOrNull { it.url == entry.feedUrl }?.artworkUrl
                    ?: screen.value.shows.firstOrNull { it.feedUrl == entry.feedUrl }?.artworkUrl
                val siblings = screen.value.feed?.takeIf { it.url == entry.feedUrl }?.let { feed ->
                    feed.episodes.map { it.copy(artworkUrl = it.artworkUrl ?: feed.artworkUrl) }
                }
                player.play(latest.copy(artworkUrl = art), entry.feedUrl, entry.feedTitle, siblings)
            }
            is PodcastAction.Subscribe -> load(action.url.trim(), save = true, replacing = action.replaces)
            is PodcastAction.Open -> load(action.url, openedFromSearch = action.fromSearch)
            is PodcastAction.Remove -> {
                if (screen.value.selectedUrl == action.url) back()
                val remaining = screen.value.feeds.filterNot { it.url == action.url }
                save(remaining)
                screen.update { it.copy(feeds = remaining) }
            }
            PodcastAction.Refresh -> screen.value.selectedUrl?.let { load(it, limit = (screen.value.feed?.episodes?.size ?: 20).coerceIn(20,300)) }
            PodcastAction.MoreEpisodes -> screen.value.feed?.takeIf { it.hasMore }?.let {
                load(it.url, limit = (it.episodes.size * 3).coerceIn(40,300))
            }
            PodcastAction.Back -> back()
            is PodcastAction.Play -> screen.value.feed?.let { feed ->
                player.play(action.episode.copy(artworkUrl = action.episode.artworkUrl ?: feed.artworkUrl),
                    feed.url, feed.title, feed.episodes.map { it.copy(artworkUrl = it.artworkUrl ?: feed.artworkUrl) })
            }
            PodcastAction.Toggle -> player.toggle()
            PodcastAction.Previous -> player.skipEpisode(-1)
            PodcastAction.Next -> player.skipEpisode(1)
            is PodcastAction.Seek -> player.seek(action.ms)
            is PodcastAction.Speed -> player.speed(action.value)
        }
    }

    private fun readStorefront(): PodcastStorefront =
        runCatching { PodcastStorefront.valueOf(store.getString("storefront", null).orEmpty()) }
            .getOrDefault(PodcastStorefront.RUSSIA)

    private fun load(requestedUrl: String, save: Boolean = false, replacing: String? = null, openedFromSearch: Boolean? = null, limit: Int = 20) {
        // Both discovery and saved shortcuts should open the *saved* identity, not create
        // another progress/download namespace just because the directory used an RSS alias.
        val url = if (!save && RadioTOfficial.existingFeed(requestedUrl))
            screen.value.feeds.firstOrNull { it.url == requestedUrl }?.url
                ?: screen.value.feeds.firstOrNull { RadioTOfficial.existingFeed(it.url) }?.url ?: requestedUrl
            else requestedUrl
        if (save && replacing == null && screen.value.feeds.size >= MAX_FEEDS && screen.value.feeds.none { it.url == url }) {
            screen.update { it.copy(error = "Можно сохранить до $MAX_FEEDS RSS-лент") }
            return
        }
        feedJob?.cancel()
        screen.update { it.copy(loading = true, error = null, feedNotice = null, selectedUrl = if (save) it.selectedUrl else url, feed = it.feed?.takeIf { old -> old.url == url }) }
        // Never send manually entered feeds, subscription credentials or private RSS URLs to an index.
        val knownPublic = !save && (RadioTOfficial.existingFeed(url) || screen.value.shows.any { it.feedUrl == url } ||
            screen.value.feeds.any { it.url == url && it.publicCatalog })
        feedJob = viewModelScope.launch {
            try {
                if (!save && screen.value.feed == null) {
                    val cached = feedCache.read(url)
                    val subscription = screen.value.feeds.firstOrNull { it.url == url }
                    val local = cached ?: subscription?.let { sub ->
                        // History/favourites/downloads still belong to this phone if the
                        // publisher is unavailable or Android has evicted the disposable cache.
                        val records = listOfNotNull(player.state.value.entry) + player.history.value +
                            downloads.entries.value.values.filter { it.ready }.map { it.entry } + favorites.entries.value
                        localSubscriptionFeed(sub, records)?.audioEpisodesOnly()?.takeIf { it.episodes.isNotEmpty() }
                    }
                    if (local != null) screen.update { it.copy(feed = local,
                        feedNotice = if (cached != null) "Сохранённый список · проверяем обновления…"
                            else "Выпуски на этом устройстве · проверяем обновления…") }
                }
                var viaIndex = false
                val radioT = RadioTOfficial.existingFeed(url)
                val loaded = com.korenskoy.yandexmusic.data.podcast.resilientPodcastList(url, knownPublic && !radioT,
                    publisher = { PodcastRepository.loadFeed(url, limit, timeoutSeconds = if (knownPublic && limit <= 20) 6 else 12) },
                    index = { com.korenskoy.yandexmusic.data.podcast.publicEpisodes(it)?.also { viaIndex = true } })
                val source = (if (radioT) RadioTOfficial.withRecentMetadata(loaded, screen.value.feed, limit <= 20) else loaded).audioEpisodesOnly()

                if (!save && source.episodes.isEmpty() && screen.value.feed?.episodes?.isNotEmpty() == true) {
                    screen.update { it.copy(loading = false, feedNotice = "Издатель не вернул выпуски. Показан сохранённый список.") }
                    return@launch
                }
                val feed = source.copy(artworkUrl = source.artworkUrl
                    ?: screen.value.shows.firstOrNull { it.feedUrl == source.url }?.artworkUrl
                    ?: screen.value.feeds.firstOrNull { it.url == source.url }?.artworkUrl)
                val entries = if (save) {
                    listOf(PodcastSubscription(feed.url, feed.title, feed.artworkUrl)) +
                        screen.value.feeds.filterNot { it.url == feed.url || it.url == replacing }
                } else screen.value.feeds.map { old ->
                    if (old.url == feed.url && old.artworkUrl != feed.artworkUrl) old.copy(artworkUrl = feed.artworkUrl) else old
                }
                if (save || entries != screen.value.feeds) save(entries)
                screen.update { it.copy(feeds = entries, selectedUrl = feed.url, feed = feed, loading = false,
                    feedNotice = when {
                        viaIndex -> "До 20 выпусков из каталога fyyd · аудио от издателя"
                        radioT && source.fromPublisherApi && limit > 20 -> "Архив RSS недоступен · показан список издателя"
                        radioT && source.fromPublisherApi -> "Список от Радио-Т · аудио с CDN издателя"
                        else -> null
                    }) }
                if (!viaIndex) feedCache.put(feed) // The public index responds no-store; cache publisher snapshots only.
                if (openedFromSearch != null) {
                    visits.opened(PodcastPersonalShow(feed.title, feed.url, feed.artworkUrl), openedFromSearch)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val detail = podcastFeedError(e)
                screen.update {
                    if (!save && it.feed?.url == url) it.copy(loading = false, error = null, feedNotice = "Показан сохранённый список. " + detail)
                    else it.copy(loading = false, error = detail, feedNotice = null)
                }
            }
        }
    }

    private fun podcastFeedError(error: Exception): String = when (error) {
        is com.korenskoy.yandexmusic.data.podcast.PodcastFakeIp ->
            "RSS-лента: сеть вернула подменный DNS-адрес. Попробуйте другую сеть."
        is com.korenskoy.yandexmusic.data.podcast.PodcastDocumentHttpError ->
            "RSS-лента: сервер издателя отклонил запрос (HTTP ${error.status}). Это не ошибка воспроизведения."
        is java.net.SocketTimeoutException ->
            "RSS-лента: сервер не успел передать список выпусков. Попробуйте обновить позже."
        is java.net.UnknownHostException ->
            "RSS-лента: сеть не вернула доступный публичный адрес издателя."
        is javax.net.ssl.SSLException ->
            "RSS-лента: не удалось подтвердить защищённое соединение с издателем."
        else -> "Не удалось открыть RSS-ленту: проверьте HTTPS-ссылку на ленту или повторите позже."
    }

    private fun back() {
        feedJob?.cancel()
        screen.update { it.copy(selectedUrl = null, feed = null, error = null, loading = false, feedNotice = null) }
    }

    private fun subscriptions(): List<PodcastSubscription> = runCatching {
        val array = JSONArray(store.getString("feeds", "[]"))
        List(array.length().coerceAtMost(MAX_FEEDS)) {
            val item = array.getJSONObject(it)
            PodcastSubscription(item.getString("url"), item.getString("title"), item.optString("art").takeIf { it.isNotBlank() }, item.optBoolean("catalog", false))
        }
    }.getOrDefault(emptyList())

    private fun save(entries: List<PodcastSubscription>) {
        val array = JSONArray()
        entries.forEach { array.put(JSONObject().put("url", it.url).put("title", it.title).put("art", it.artworkUrl).put("catalog", it.publicCatalog)) }
        store.edit().putString("feeds", array.toString()).apply()
    }

    private companion object {
        const val MAX_FEEDS = 40
    }
}
