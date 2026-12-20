package com.korenskoy.yandexmusic.data.podcast

import java.io.IOException
import javax.net.ssl.SSLException

/** Preserve the actual error. Only look up requests that were known public listings. */
internal suspend fun resilientPodcastList(url: String, knownPublic: Boolean,
    publisher: suspend () -> PodcastFeed, index: suspend (String) -> PodcastFeed?): PodcastFeed {
    val endpoint = PodcastNetwork.checked(url)
    val eligible = knownPublic && endpoint.query == null
    return try {
        val feed = publisher()
        if (eligible && feed.episodes.isEmpty()) index(url) ?: feed else feed
    } catch (error: IOException) {
        if (!eligible || error is SSLException ||
            error is PodcastDocumentHttpError && error.status !in 500..599) throw error
        index(url) ?: throw error
    }
}
