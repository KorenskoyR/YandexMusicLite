package com.korenskoy.yandexmusic.data.podcast

import kotlinx.serialization.Serializable
import java.io.IOException
import kotlin.math.abs
import kotlin.math.pow

data class PodcastPersonalShow(
    val title: String,
    val feedUrl: String,
    val artworkUrl: String? = null,
    val frequent: Boolean = false,
)

@Serializable
internal data class PodcastVisit(
    val title: String,
    val feedUrl: String,
    val artworkUrl: String? = null,
    val score: Double,
    val openings: Int,
    val lastOpenedMs: Long,
)

private const val MAX_SHOWS = 64
private const val MAX_SCORE = 64.0
private const val MAX_OPENINGS = 4096
private const val REOPEN_WINDOW_MS = 30_000L
private const val HALF_LIFE_MS = 14.0 * 24 * 60 * 60 * 1000

private fun safeUrl(url: String?): String? = try {
    url?.let { PodcastNetwork.checked(it).toString() }
} catch (_: IOException) {
    null
}

/** Identity for ranking only. Never rewrite a saved podcast's subscription/history key. */
internal fun podcastIdentity(url: String): String? = try {
    val accepted = PodcastNetwork.checked(url)
    if (RadioTOfficial.supports(accepted)) RadioTOfficial.RSS else accepted.toString()
} catch (_: IOException) {
    null
}

private fun PodcastVisit.weight(now: Long): Double =
    score * 0.5.pow((now - lastOpenedMs).coerceAtLeast(0L) / HALF_LIFE_MS)

private fun rank(now: Long): Comparator<Map.Entry<String, PodcastVisit>> =
    compareByDescending<Map.Entry<String, PodcastVisit>> { it.value.weight(now) }
        .thenByDescending { it.value.lastOpenedMs }
        .thenByDescending { it.value.openings }
        .thenBy { it.key }

/** Coalescing exact aliases does not count the same stored visit twice. */
private fun normalized(previous: List<PodcastVisit>, now: Long): MutableMap<String, PodcastVisit> {
    val unique = linkedMapOf<String, PodcastVisit>()
    for (visit in previous) {
        if (!visit.score.isFinite() || visit.score <= 0.0 || visit.openings <= 0 || visit.lastOpenedMs < 0L) continue
        val id = podcastIdentity(visit.feedUrl) ?: continue
        val title = visit.title.trim().take(240).takeIf { it.isNotBlank() } ?: continue
        val valid = visit.copy(title = title, artworkUrl = safeUrl(visit.artworkUrl),
            score = visit.score.coerceAtMost(MAX_SCORE), openings = visit.openings.coerceAtMost(MAX_OPENINGS))
        val old = unique[id]
        if (old == null) unique[id] = valid
        else {
            val current = if (valid.weight(now) > old.weight(now) ||
                valid.weight(now) == old.weight(now) && valid.lastOpenedMs > old.lastOpenedMs) valid else old
            val other = if (current === valid) old else valid
            unique[id] = current.copy(artworkUrl = current.artworkUrl ?: other.artworkUrl)
        }
    }
    return unique
}

internal fun recordPodcastVisit(
    previous: List<PodcastVisit>,
    show: PodcastPersonalShow,
    fromSearch: Boolean,
    now: Long,
): List<PodcastVisit> {
    val entries = normalized(previous, now.coerceAtLeast(0L))
    val id = podcastIdentity(show.feedUrl)
    val title = show.title.trim().take(240)
    if (id == null || now < 0L || title.isBlank()) return entries.entries.sortedWith(rank(now.coerceAtLeast(0L)))
        .take(MAX_SHOWS).map { it.value }

    val before = entries.remove(id)
    val art = safeUrl(show.artworkUrl) ?: before?.artworkUrl
    val current = if (before != null && abs(now - before.lastOpenedMs) < REOPEN_WINDOW_MS) {
        before.copy(title = title, artworkUrl = art)
    } else {
        val increment = if (fromSearch) 3.0 else 1.0
        PodcastVisit(title, before?.feedUrl ?: show.feedUrl, art,
            score = ((before?.weight(now) ?: 0.0) + increment).coerceAtMost(MAX_SCORE),
            openings = ((before?.openings ?: 0) + 1).coerceAtMost(MAX_OPENINGS),
            lastOpenedMs = now)
    }
    return listOf(current) + entries.entries.sortedWith(rank(now)).take(MAX_SHOWS - 1).map { it.value }
}

internal fun choosePodcastPersonalShow(
    visits: List<PodcastVisit>,
    bootstrap: List<PodcastPersonalShow>,
    now: Long,
): PodcastPersonalShow? {
    val timestamp = now.coerceAtLeast(0L)
    val eligible = bootstrap.mapNotNull { show ->
        val id = podcastIdentity(show.feedUrl) ?: return@mapNotNull null
        val title = show.title.trim().take(240).takeIf { it.isNotBlank() } ?: return@mapNotNull null
        id to show.copy(title = title, artworkUrl = safeUrl(show.artworkUrl), frequent = false)
    }
    val winner = normalized(visits, timestamp).entries.minWithOrNull(rank(timestamp))
        ?: return eligible.firstOrNull()?.second
    val saved = winner.value
    val local = eligible.firstOrNull { it.first == winner.key }?.second
    return PodcastPersonalShow(
        title = local?.title ?: saved.title,
        feedUrl = local?.feedUrl ?: saved.feedUrl,
        artworkUrl = local?.artworkUrl ?: saved.artworkUrl,
        frequent = saved.openings >= 2,
    )
}
