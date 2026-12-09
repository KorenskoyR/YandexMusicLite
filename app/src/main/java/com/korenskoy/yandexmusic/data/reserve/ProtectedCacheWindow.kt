package com.korenskoy.yandexmusic.data.reserve

import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Lock-free bridge holding the current track protection window (`current` + `2–3` previous tracks + next tracks),
 * reserve byte quota and track metadata for [ReadThroughCacheDataSourceFactory] without creating Hilt cycles.
 */
@Singleton
class ProtectedCacheWindow @Inject constructor() {
    @Volatile
    var hardKeepIds: Set<String> = emptySet()
        private set

    @Volatile
    var softKeepIds: Set<String> = emptySet()
        private set

    @Volatile
    var limitBytes: Long = 0L

    private val metaById = ConcurrentHashMap<String, TrackDetailsDto>()

    fun updateWindow(
        playlist: List<TrackDetailsDto>,
        currentTrack: TrackDetailsDto?,
        recentTrackIds: List<String>
    ) {
        val currentId = currentTrack?.idString
        currentTrack?.let(::recordMeta)
        playlist.forEach(::recordMeta)

        val hard = if (currentId != null) setOf(currentId) else emptySet()
        val soft = LinkedHashSet<String>()

        collectAdjacentIds(playlist, currentId, soft)
        // Fallback/cross-queue recent tracks (up to 3 back)
        recentTrackIds.takeLast(PREV_WINDOW + 1)
            .filter { it != currentId && !it.startsWith("radio_") && !it.startsWith("local_") }
            .forEach { soft += it }

        hardKeepIds = hard
        softKeepIds = soft
    }

    private fun recordMeta(track: TrackDetailsDto) {
        if (track.isLocal || track.isRadio) return
        if (metaById.size >= MAX_META_CACHE && !metaById.containsKey(track.idString)) return
        metaById[track.idString] = track
    }

    private fun collectAdjacentIds(
        playlist: List<TrackDetailsDto>,
        currentId: String?,
        out: MutableSet<String>
    ) {
        if (currentId == null || playlist.isEmpty()) return
        val idx = playlist.indexOfFirst { it.idString == currentId }
        if (idx < 0) return
        val fromPrev = (idx - PREV_WINDOW).coerceAtLeast(0)
        val toNext = (idx + NEXT_WINDOW).coerceAtMost(playlist.size - 1)
        for (i in fromPrev..toNext) {
            if (i == idx) continue
            val candidate = playlist[i]
            if (!candidate.isLocal && !candidate.isRadio) out += candidate.idString
        }
    }

    fun trackMeta(trackId: String): TrackDetailsDto? = metaById[trackId]

    fun clear() {
        hardKeepIds = emptySet()
        softKeepIds = emptySet()
        metaById.clear()
    }

    companion object {
        const val PREV_WINDOW = 3
        const val NEXT_WINDOW = 2
        private const val MAX_META_CACHE = 200
    }
}
