package com.korenskoy.yandexmusic.presentation.podcast

import com.korenskoy.yandexmusic.data.podcast.PodcastDirectoryShow
import com.korenskoy.yandexmusic.data.podcast.PodcastStorefront
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PodcastLiveSearchTest {
    private val ru = PodcastStorefront.RUSSIA
    private val us = PodcastStorefront.INTERNATIONAL
    private fun row(name: String) = PodcastDirectoryShow(
        name, "Издатель", "https://publisher.example/rss", "https://podcasts.apple.com/us/podcast/example/id1"
    )

    @Test fun rapidEditsProduceOneRequestAfterAQuietInterval() = runTest {
        val calls = mutableListOf<String>()
        val states = mutableListOf<Pair<String, Boolean>>()
        val search = PodcastCatalogSearch(this, { q, _ -> calls += q; listOf(row(q)) },
            { q, _, loading -> states += q to loading }, { assertTrue(it.isSuccess) })
        search.submit("к", ru, live = true)
        advanceTimeBy(600)
        assertTrue(calls.isEmpty())
        assertEquals(listOf("к" to false), states)
        search.submit("ко", ru, live = true)
        advanceTimeBy(330)
        search.submit("космос", ru, live = true)
        advanceTimeBy(PODCAST_SEARCH_DELAY_MS - 1)
        assertTrue(calls.isEmpty())
        search.submit("космос ", ru, live = true)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("космос"), calls)
    }

    @Test fun explicitSubmitRunsPendingQueryImmediatelyAndNeverTwice() = runTest {
        val calls = mutableListOf<String>()
        val search = PodcastCatalogSearch(this, { q, _ -> calls += q; emptyList() }, { _, _, _ -> }, {})
        search.submit("новости", ru, live = true)
        advanceTimeBy(100)
        search.submit("новости", ru)
        runCurrent()
        assertEquals(listOf("новости"), calls)
        advanceTimeBy(600)
        assertEquals(listOf("новости"), calls)
    }

    @Test fun clearingCancelsInFlightSearchAndRestoresDiscovery() = runTest {
        var canceled = false
        val calls = mutableListOf<String>()
        val results = mutableListOf<String>()
        val search = PodcastCatalogSearch(this, { q, _ ->
            calls += q
            if (q.isEmpty()) listOf(row("Каталог")) else try { awaitCancellation() } finally { canceled = true }
        }, { _, _, _ -> }, { results += it.getOrThrow().single().title })
        search.submit("история", ru, live = true)
        advanceTimeBy(PODCAST_SEARCH_DELAY_MS)
        runCurrent()
        search.submit("", ru, live = true)
        runCurrent()
        assertTrue(canceled)
        assertEquals(listOf("история", ""), calls)
        assertEquals(listOf("Каталог"), results)
    }

    @Test fun storefrontChangeNeverPublishesLateResultsFromOldRegion() = runTest {
        val release = CompletableDeferred<Unit>()
        val results = mutableListOf<String>()
        val search = PodcastCatalogSearch(this, { _, region ->
            if (region == ru) withContext(NonCancellable) {
                release.await()
                listOf(row("Старый ответ"))
            } else listOf(row("США"))
        }, { _, _, _ -> }, { results += it.getOrThrow().single().title })
        search.submit("наука", ru, live = true)
        advanceTimeBy(PODCAST_SEARCH_DELAY_MS)
        runCurrent()
        search.submit("", us)
        runCurrent()
        assertEquals(listOf("США"), results)
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf("США"), results)
    }
}
