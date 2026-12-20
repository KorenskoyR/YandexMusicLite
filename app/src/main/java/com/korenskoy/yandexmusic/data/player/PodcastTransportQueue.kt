package com.korenskoy.yandexmusic.data.player

import com.korenskoy.yandexmusic.data.podcast.PodcastEpisode
import com.korenskoy.yandexmusic.data.podcast.PodcastHistoryEntry
import com.korenskoy.yandexmusic.data.podcast.isPodcastAudio

/** A snapshot of the selected show's visible episode order. Never hop to a different show. */
internal class PodcastTransportQueue {
    data class Neighbors(val previous: Boolean = false, val next: Boolean = false)
    private var entries: List<PodcastHistoryEntry> = emptyList()
    private var index = -1

    fun select(selected: PodcastHistoryEntry, siblings: List<PodcastEpisode>?) {
        if (siblings != null) {
            entries = siblings.filter(PodcastEpisode::isPodcastAudio).map { PodcastHistoryEntry(it, selected.feedUrl, selected.feedTitle) }
                .distinctBy { it.episodeKey }
        }
        index = entries.indexOfFirst { it.matches(selected) }
        if (index < 0) {
            entries = listOf(selected)
            index = 0
        }
    }

    fun neighbor(delta: Int): PodcastHistoryEntry? =
        if (delta == -1 || delta == 1) entries.getOrNull(index + delta) else null

    fun neighbors() = Neighbors(neighbor(-1) != null, neighbor(1) != null)

    companion object {
        const val BACK_MS = 15_000L
        const val FORWARD_MS = 30_000L
    }
}
