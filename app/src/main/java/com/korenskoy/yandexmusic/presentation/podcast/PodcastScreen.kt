package com.korenskoy.yandexmusic.presentation.podcast

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.korenskoy.yandexmusic.data.podcast.PodcastChapter
import com.korenskoy.yandexmusic.data.podcast.PodcastDownload
import com.korenskoy.yandexmusic.data.podcast.PodcastDownloads
import com.korenskoy.yandexmusic.data.podcast.PodcastStorefront
import com.korenskoy.yandexmusic.data.podcast.PodcastDirectoryShow
import com.korenskoy.yandexmusic.data.podcast.PodcastEpisode
import com.korenskoy.yandexmusic.data.podcast.PodcastFeed
import com.korenskoy.yandexmusic.data.podcast.PodcastHistoryEntry
import com.korenskoy.yandexmusic.data.podcast.PodcastPersonalShow
import java.net.URI

data class PodcastSubscription(val url: String, val title: String, val artworkUrl: String? = null,
    val publicCatalog: Boolean = false)

data class PodcastSizePreview(val bytes: Long? = null, val loading: Boolean = false)

data class PodcastUiState(
    val feeds: List<PodcastSubscription> = emptyList(),
    val history: List<PodcastHistoryEntry> = emptyList(),
    val shows: List<PodcastDirectoryShow> = emptyList(),
    val catalogStarted: Boolean = false,
    val catalogLoading: Boolean = false,
    val catalogError: String? = null,
    val catalogQuery: String = "",
    val catalogHasMore: Boolean = false,
    val catalogPageLoading: Boolean = false,
    val catalogNeedsManual: Boolean = false,
    val catalogProofs: Map<String, com.korenskoy.yandexmusic.data.podcast.PodcastCatalogProof> = emptyMap(),
    val radioCatalogProof: com.korenskoy.yandexmusic.data.podcast.PodcastCatalogProof? = null,
    val selectedUrl: String? = null,
    val feed: PodcastFeed? = null,
    val loading: Boolean = false,
    val error: String? = null,
    val feedNotice: String? = null,
    val now: PodcastNow? = null,
    val storefront: PodcastStorefront = PodcastStorefront.RUSSIA,
    val downloads: Map<String, PodcastDownload> = emptyMap(),
    val favorites: List<PodcastHistoryEntry> = emptyList(),
    val favoriteError: String? = null,
    val downloadError: String? = null,
    val downloadErrorEntry: PodcastHistoryEntry? = null,
    val sizePreviews: Map<String, PodcastSizePreview> = emptyMap(),
    val personalized: PodcastPersonalShow? = null,
)

data class PodcastNow(
    val episode: PodcastEpisode,
    val playing: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val speed: Float = 1f,
    val quality: String? = null,
    val chapters: List<PodcastChapter> = emptyList(),
    val caption: String? = null,
    val chapterStatus: String? = null,
    val captionStatus: String? = null,
    val canRetry: Boolean = false,
    val playerStatus: String? = null,
    val recovering: Boolean = false,
    val seriesArtworkUrl: String? = null,
    val feedTitle: String = "",
    val artworkUrl: String? = null,
    val entry: PodcastHistoryEntry? = null,
    val download: PodcastDownload? = null,
    val sizeBytes: Long? = null,
    val sizeLoading: Boolean = false,
    val offline: Boolean = false,
    val favorite: Boolean = false,
    val favoriteError: String? = null,
    val downloadError: String? = null,
    val hasPrevious: Boolean = false,
    val hasNext: Boolean = false,
)

sealed interface PodcastAction {
    data class Subscribe(val url: String, val replaces: String? = null) : PodcastAction
    data object Discover : PodcastAction
    data object MoreCatalog : PodcastAction
    data class PlayCatalogEpisode(val feedUrl: String) : PodcastAction
    data class Search(val query: String) : PodcastAction
    data class SearchEdit(val query: String) : PodcastAction
    data class Storefront(val value: PodcastStorefront) : PodcastAction
    data class LookupSize(val entry: PodcastHistoryEntry) : PodcastAction
    data class Download(val entry: PodcastHistoryEntry) : PodcastAction
    data class ToggleFavorite(val entry: PodcastHistoryEntry) : PodcastAction
    data object ClearFavoriteError : PodcastAction
    data class RemoveDownload(val entry: PodcastHistoryEntry) : PodcastAction
    data object ClearDownloadError : PodcastAction
    data object FollowCurrent : PodcastAction
    data class Resume(val entry: PodcastHistoryEntry) : PodcastAction
    data class Open(val url: String, val fromSearch: Boolean = false) : PodcastAction
    data class Remove(val url: String) : PodcastAction
    data object MoreEpisodes : PodcastAction
    data object Refresh : PodcastAction
    data object Back : PodcastAction
    data class Play(val episode: PodcastEpisode) : PodcastAction
    data object Toggle : PodcastAction
    data object Previous : PodcastAction
    data object Next : PodcastAction
    data class Seek(val ms: Long) : PodcastAction
    data class Speed(val value: Float) : PodcastAction
}

@Composable
fun PodcastScreen(
    state: PodcastUiState,
    onAction: (PodcastAction) -> Unit,
    modifier: Modifier = Modifier,
    contentBottom: Dp = 108.dp,
    openPlayer: (() -> Unit)? = null,
    playerOpen: Boolean = false,
) {
    var showPlayer by rememberSaveable { mutableStateOf(false) }
    var formOpen by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by rememberSaveable { mutableStateOf<String?>(null) }
    PodcastShelves(state, onAction, modifier, contentBottom,
        showPlayer = openPlayer ?: { showPlayer = true },
        playerOpen = playerOpen || (showPlayer && state.now != null),
        modalOpen = formOpen || deleting != null,
        editFeed = { editing = it; formOpen = true }, removeFeed = { deleting = it },
        showCurrentRow = openPlayer == null)
    if (openPlayer == null && showPlayer) state.now?.let { PodcastFullPlayer(it, onAction) { showPlayer = false } }
    if (formOpen) FeedEditor(editing, dismiss = { formOpen = false }) { url ->
        formOpen = false; onAction(PodcastAction.Subscribe(url, editing))
    }
    deleting?.let { url ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text("Убрать подкаст из подписок?") },
            text = { Text(state.feeds.find { it.url == url }?.title ?: "RSS-лента") },
            confirmButton = { TextButton(onClick = { deleting = null; onAction(PodcastAction.Remove(url)) }) { Text("Убрать") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Отмена") } })
    }
}

@Composable private fun FeedEditor(initial: String?, dismiss: () -> Unit, save: (String) -> Unit) {
    var text by rememberSaveable(initial) { mutableStateOf(initial.orEmpty()) }
    val url = text.trim()
    val valid = remember(url) { runCatching { URI(url).let {
        it.scheme.equals("https", true) && !it.host.isNullOrBlank() && it.userInfo == null && it.port in listOf(-1, 443)
    } }.getOrDefault(false) }
    AlertDialog(onDismissRequest = dismiss,
        title = { Text(if (initial == null) "Добавить RSS-ленту" else "Изменить RSS-ссылку") },
        text = {
            OutlinedTextField(text, { if (it.length <= 2048) text = it }, Modifier.fillMaxWidth(),
                label = { Text("Публичная ссылка HTTPS") }, singleLine = true,
                supportingText = { Text("Нужна RSS-ссылка издателя, не страница приложения.") },
                isError = text.isNotBlank() && !valid,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (valid) save(url) }))
        },
        confirmButton = { TextButton(onClick = { save(url) }, enabled = valid) { Text("Сохранить") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Отмена") } })
}
