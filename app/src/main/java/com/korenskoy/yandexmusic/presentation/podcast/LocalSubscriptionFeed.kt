package com.korenskoy.yandexmusic.presentation.podcast

import com.korenskoy.yandexmusic.data.podcast.PodcastFeed
import com.korenskoy.yandexmusic.data.podcast.PodcastHistoryEntry

/** A partial device-only shelf, never written over a complete publisher cache. Exact subscription
 * identity is required so tapping the episode keeps its existing progress and downloaded audio. */
internal fun localSubscriptionFeed(subscription: PodcastSubscription, records: List<PodcastHistoryEntry>): PodcastFeed? {
    val episodes = records.asSequence().filter { it.feedUrl == subscription.url }
        .distinctBy { it.episodeKey }.take(300).map { it.episode }.toList()
    return if (episodes.isEmpty()) null else PodcastFeed(subscription.title, subscription.url, episodes, subscription.artworkUrl)
}
