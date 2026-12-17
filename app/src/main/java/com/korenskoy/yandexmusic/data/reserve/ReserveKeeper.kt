package com.korenskoy.yandexmusic.data.reserve

import android.util.Log
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.ResolvedStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Fills the road reserve along the way: one track at a time, while the music plays and the link is good.
 * Head units are on only on the road, so waiting for a night on Wi-Fi would never fill it. What comes next
 * in the queue goes first, then more of the wave.
 */
internal class ReserveKeeper(
    private val scope: CoroutineScope,
    private val reserve: RoadReserve,
    private val limitMb: Flow<Int>,
    private val mayFill: Flow<Boolean>,
    private val resolve: suspend (String) -> ResolvedStream?,
    private val streamNeedsTheLine: () -> Boolean,
    private val upcoming: () -> List<TrackDetailsDto>,
    private val moreTracks: () -> List<TrackDetailsDto>,
    private val isDownloaded: (String) -> Boolean,
    private val fetchMore: suspend () -> Boolean,
    private val onStored: (TrackDetailsDto) -> Unit,
    private val resolveTrack: (suspend (TrackDetailsDto) -> ResolvedStream?)? = null,
    private val protectedWindow: () -> Pair<Set<String>, Set<String>> = { emptySet<String>() to emptySet() },
    private val isCompatibleSound: () -> Boolean = { false },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val isScreenInteractive: () -> Boolean = { true },
    private val hasHealthyPlaybackBuffer: () -> Boolean = { true },
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    private var filling: Job? = null
    private val failedUntilMs = ConcurrentHashMap<String, Long>()
    @Volatile
    private var lastFetchMoreAtMs = 0L

    fun start() {
        scope.launch {
            limitMb.distinctUntilChanged().collectLatest { mb ->
                // A smaller limit applies at once, except to what is about to play and protected history window
                val (hard, soft) = keepSetsFor(mb)
                withContext(ioDispatcher) {
                    reserve.makeRoomWithWindow(mb.toBytes(), 0L, hard, soft, allowEvictSoft = false)
                    if (mb <= 0) {
                        failedUntilMs.clear()
                        reserve.clear()
                    }
                }
            }
        }
        scope.launch {
            combine(limitMb, mayFill) { mb, may -> if (may && mb > 0) mb else 0 }
                .distinctUntilChanged()
                .collectLatest { mb ->
                    if (mb > 0) {
                        filling?.cancel()
                        filling = scope.launch(ioDispatcher) { fill(mb.toBytes()) }
                    } else {
                        // Track changes flicker the playing state: a download in progress is worth keeping
                        delay(STOP_GRACE_MS)
                        filling?.cancel()
                    }
                }
        }
    }

    private suspend fun fill(limitBytes: Long) = withContext(ioDispatcher) {
        while (true) {
            val firstUpcoming = upcoming().firstOrNull()
            val nextReady = firstUpcoming == null || isDownloaded(firstUpcoming.idString) || reserve.has(firstUpcoming.idString)
            if (!isScreenInteractive() && hasHealthyPlaybackBuffer() && nextReady) {
                delay(IDLE_MS)
                continue
            }
            val now = nowMs()
            pruneExpiredFailures(now)
            val estBytes = estimatedTrackBytes()
            val track = nextTrack()
            if (track == null) {
                val underHorizon = plannedAheadCount() < MAX_PREFETCH_AHEAD
                val cooldownElapsed = lastFetchMoreAtMs == 0L || (now - lastFetchMoreAtMs) >= FETCH_MORE_COOLDOWN_MS
                if (underHorizon && cooldownElapsed && reserve.usedBytes.value + estBytes <= limitBytes) {
                    lastFetchMoreAtMs = now
                    val added = try {
                        fetchMore()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                        Log.w(TAG, "fetchMore failed", e)
                        false
                    }
                    if (added) continue
                }
                delay(IDLE_MS)
                continue
            }
            val minFree = if (reserve.onDrive) MIN_FREE_DRIVE_BYTES else MIN_FREE_BYTES
            val free = reserve.freeBytes()
            val (hardKeep, softKeep) = keepWindow()
            if ((free in 1L until minFree) ||
                !reserve.makeRoomWithWindow(limitBytes, estBytes, hardKeep, softKeep, allowEvictSoft = false)
            ) {
                delay(IDLE_MS)
                continue
            }
            val stream = resolveTrack?.invoke(track) ?: resolve(track.idString)
            val stored = stream != null && reserve.store(
                track = track,
                stream = stream,
                yieldTo = streamNeedsTheLine,
                canAcceptSize = { expected ->
                    val (h, s) = keepWindow()
                    reserve.canFit(limitBytes, expected, h, s, allowEvictSoft = false)
                }
            )
            if (stored) {
                // Re-check quota keeping current + 2-3 tracks back + upcoming intact
                val (postHard, postSoft) = keepWindow()
                if (!reserve.makeRoomWithWindow(limitBytes, 0L, postHard, postSoft, allowEvictSoft = false)) {
                    reserve.remove(track.idString)
                    failedUntilMs[track.idString] = nowMs() + FAILED_TTL_MS
                } else {
                    onStored(track)
                }
                delay(BETWEEN_TRACKS_MS)
            } else {
                Log.w(TAG, "No copy of ${track.idString} this time")
                failedUntilMs[track.idString] = nowMs() + FAILED_TTL_MS
                delay(AFTER_FAILURE_MS)
            }
        }
    }

    private fun pruneExpiredFailures(now: Long) {
        failedUntilMs.entries.removeIf { it.value <= now }
    }

    private fun estimatedTrackBytes(): Long =
        if (isCompatibleSound()) COMPATIBLE_ESTIMATE_BYTES else FLAC_ESTIMATE_BYTES

    private fun plannedCandidates(): Sequence<TrackDetailsDto> =
        (upcoming().asSequence() + moreTracks().asSequence())
            .filter { !it.isRadio && it.idString.isNotEmpty() && !isDownloaded(it.idString) }
            .distinctBy { it.idString }
            .take(MAX_PREFETCH_AHEAD)

    private fun plannedAheadCount(): Int = plannedCandidates().count()

    private fun nextTrack(): TrackDetailsDto? =
        plannedCandidates().firstOrNull { track ->
            val id = track.idString
            !failedUntilMs.containsKey(id) && !reserve.has(id)
        }

    private fun upcomingIds(): Set<String> = upcoming().take(UPCOMING_KEEP_COUNT).mapTo(mutableSetOf()) { it.idString }

    private fun keepWindow(): Pair<Set<String>, Set<String>> {
        val (hard, prevAndNext) = protectedWindow()
        val combinedSoft = prevAndNext + upcomingIds()
        return hard to combinedSoft
    }

    private fun keepSetsFor(mb: Int): Pair<Set<String>, Set<String>> =
        if (mb > 0) keepWindow() else (emptySet<String>() to emptySet())

    private fun Int.toBytes(): Long = this * 1024L * 1024L

    private companion object {
        const val TAG = "ReserveKeeper"
        const val STOP_GRACE_MS = 10_000L
        const val IDLE_MS = 60_000L
        const val BETWEEN_TRACKS_MS = 1_000L
        const val AFTER_FAILURE_MS = 30_000L
        const val MIN_FREE_BYTES = 128L * 1024L * 1024L
        const val MIN_FREE_DRIVE_BYTES = 64L * 1024L * 1024L
        const val UPCOMING_KEEP_COUNT = 2
        const val FLAC_ESTIMATE_BYTES = 30L * 1024L * 1024L
        const val COMPATIBLE_ESTIMATE_BYTES = 6L * 1024L * 1024L
        const val MAX_PREFETCH_AHEAD = 8
        const val FETCH_MORE_COOLDOWN_MS = 5 * 60_000L
        const val FAILED_TTL_MS = 15 * 60_000L
    }
}
