package com.korenskoy.yandexmusic.data.player

import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import kotlin.random.Random

/** An album copy may use another release's primary id as its canonical id. */
internal fun TrackDetailsDto.matchesAny(ids: Set<String>): Boolean =
    idString in ids || realId?.takeIf(String::isNotBlank)?.let(ids::contains) == true

internal fun Iterable<TrackDetailsDto>.identitySet(): MutableSet<String> = mutableSetOf<String>().also { ids ->
    for (track in this) {
        ids.add(track.idString)
        track.realId?.takeIf(String::isNotBlank)?.let(ids::add)
    }
}

internal fun MutableSet<String>.acceptOnce(track: TrackDetailsDto): Boolean {
    if (track.idString.isBlank() || track.matchesAny(this)) return false
    add(track.idString)
    track.realId?.takeIf(String::isNotBlank)?.let(::add)
    return true
}

internal object WaveSelection {
    /** Use the *live* queue at commit. A manual addition or a natural advance can occur during the network call. */
    fun retained(
        queue: List<TrackDetailsDto>,
        index: Int,
        manual: Set<String>
    ): List<TrackDetailsDto> {
        if (index !in queue.indices) return emptyList()
        return queue.take(index + 1) + queue.drop(index + 1).filter { it.idString in manual }
    }

    /** Source breaks a tie only. Shuffle before stable sorting so equally fresh tracks rotate on each outage. */
    fun offline(
        reserved: List<TrackDetailsDto>,
        downloads: List<TrackDetailsDto>,
        previous: TrackDetailsDto?,
        random: Random = Random.Default,
        heardAge: (TrackDetailsDto) -> Int?
    ): List<TrackDetailsDto> {
        val seen = listOfNotNull(previous).identitySet()
        return (reserved.shuffled(random) + downloads.shuffled(random))
            .map { it to (heardAge(it) ?: Int.MAX_VALUE) }
            .sortedByDescending { it.second }
            .mapNotNull { (track, _) -> track.takeIf(seen::acceptOnce) }
    }
}

/** Draw one eligible song per artist and round. A duet can be offered on two pages but can play only once. */
internal object ArtistRounds {
    data class Pick(val artistId: String, val song: TrackDetailsDto)

    fun choose(
        popular: Map<String, List<TrackDetailsDto>>,
        excluded: Set<String>,
        lastArtist: String?,
        limit: Int,
        random: Random = Random.Default,
        heardAge: (TrackDetailsDto) -> Int?
    ): List<Pick> {
        val used = excluded.toMutableSet()
        val cards = popular.mapValues { (id, tracks) ->
            tracks.filter { it.available != false && !it.isSpoken && !it.isRadio && !it.isLocal &&
                it.artists.any { artist -> artist.idString == id } }
                .shuffled(random)
                .map { it to heardAge(it) }
                .sortedByDescending { it.second ?: Int.MAX_VALUE }
        }
        val picks = mutableListOf<Pick>()
        var previous = lastArtist
        fun drawRounds(repeats: Boolean) {
            while (picks.size < limit) {
                val round = cards.keys.shuffled(random).sortedWith(
                    compareBy<String> { it == previous }
                        .thenByDescending { id -> cards.getValue(id).firstOrNull { !it.first.matchesAny(used) }?.second ?: Int.MAX_VALUE }
                )
                val before = picks.size
                for (id in round) {
                    if (picks.size == limit) break
                    val choice = cards.getValue(id).firstOrNull { (track, age) ->
                        (age != null) == repeats && !track.matchesAny(used)
                    }?.first ?: continue
                    if (!used.acceptOnce(choice)) continue
                    picks += Pick(id, choice)
                    previous = id
                }
                if (before == picks.size) break
            }
        }
        // Every fresh eligible song precedes even the oldest repeat.
        drawRounds(repeats = false)
        drawRounds(repeats = true)
        return picks
    }
}
