package com.korenskoy.yandexmusic.presentation.podcast

import com.korenskoy.yandexmusic.data.podcast.PodcastDirectoryShow
import com.korenskoy.yandexmusic.data.podcast.PodcastStorefront
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal const val MIN_PODCAST_SEARCH = 2
internal const val PODCAST_SEARCH_DELAY_MS = 450L

/** Called by the catalog UI on the main thread. Different queries/regions cancel the transport too. */
internal class PodcastCatalogSearch(
    private val scope: CoroutineScope,
    private val load: suspend (String, PodcastStorefront) -> List<PodcastDirectoryShow>,
    private val started: (query: String, region: PodcastStorefront, loading: Boolean) -> Unit,
    private val finished: (Result<List<PodcastDirectoryShow>>) -> Unit,
) {
    private data class Input(val query: String, val region: PodcastStorefront)
    private var current: Input? = null
    private var running: Job? = null
    private var generation = 0L
    private var waiting = false

    fun invalidate() {
        generation++
        running?.cancel()
        current = null
        waiting = false
    }

    fun submit(value: String, region: PodcastStorefront, live: Boolean = false) {
        val input = Input(value.trim().take(100), region)
        // Equivalent edits (trailing spaces) don't cancel valid work. Explicit submit skips any delay.
        if (input == current && (live || (running?.isActive == true && !waiting))) return
        val requestId = ++generation
        running?.cancel()
        current = input
        val canSearch = input.query.isEmpty() || input.query.length >= MIN_PODCAST_SEARCH
        val debounce = live && canSearch && input.query.isNotEmpty()
        waiting = debounce
        started(input.query, region, canSearch)
        if (!canSearch) return
        running = scope.launch {
            if (debounce) delay(PODCAST_SEARCH_DELAY_MS)
            if (requestId != generation) return@launch
            waiting = false
            val result = try {
                Result.success(load(input.query, region))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            ensureActive()
            if (requestId == generation) finished(result)
        }
    }
}
