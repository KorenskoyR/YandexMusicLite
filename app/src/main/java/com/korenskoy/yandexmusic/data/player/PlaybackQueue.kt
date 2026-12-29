package com.korenskoy.yandexmusic.data.player

import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.domain.model.RepeatMode

/** Where the current queue came from. */
enum class PlaylistSource {
    LIBRARY, VIBE, SEARCH, TRENDS, RADIO, NONE,
    /** The user's own music on the device ("Музыка с устройства"). */
    DEVICE,
    /** Catalogue files explicitly started from Downloads. Network and road-reserve fallback are forbidden. */
    DOWNLOADS
}

/** Sleep timer: either a moment in [android.os.SystemClock.elapsedRealtime] time or "at the end of this track". */
data class SleepTimerState(val endsAtElapsedMs: Long?, val atEndOfTrack: Boolean)

/** What to do when the stream of the current track fails. */
enum class Recovery {
    /** The stream does not get through, but the road reserve has this track: go on from the same second. */
    RESUME_FROM_COPY,
    /** No connection and the track is not on the device: go on with what is. */
    CONTINUE_OFFLINE,
    /** First failure of this track: fetch a fresh link and resume where it stopped (links expire). */
    RETRY,
    /** A station, or several tracks in a row: stop and tell the user. */
    STOP,
    /** This track is broken: the next one. */
    SKIP
}

enum class OnlineRetryStep {
    CDN_MIRROR,
    DEGRADE_HQ,
    DEGRADE_LIGHT
}

/** What "next" should do for a queue position. Pure logic, unit-tested in PlaybackQueueTest. */
sealed interface NextAction {
    data class PlayIndex(val index: Int) : NextAction
    /** End of My Wave: fetch more tracks and continue. */
    data object FetchMoreWave : NextAction
    /** End of a finite playlist under [RepeatMode.OFF] on natural completion: stop instead of wrapping. */
    data object Stop : NextAction
    /** Nothing to continue from: fall back to the liked tracks. */
    data object FallbackLibrary : NextAction
}

object PlaybackQueue {
    /** Narration must reach the actual end of the chapter before advancing to the next one. */
    fun crossfadeMs(seconds: Int, track: TrackDetailsDto?): Long =
        if (track?.isSpoken == true) 0L else seconds * 1000L

    /** Preserve music preferences when opening an ordered book or show. */
    fun applyPinnedShuffle(source: PlaylistSource, track: TrackDetailsDto, pinned: Boolean): Boolean =
        pinned && !track.isSpoken && supportsRepeatAndShuffle(source, track.isRadio)

    /**
     * "Перемешать": the current track stays and plays on, every other track follows it in a random order.
     * Without [currentId] in [queue] the queue is shuffled whole.
     */
    fun <T> shuffledAround(
        queue: List<T>,
        currentId: String,
        id: (T) -> String,
        random: kotlin.random.Random = kotlin.random.Random,
        currentIndex: Int = -1
    ): List<T> {
        val index = currentIndex.takeIf { it in queue.indices && id(queue[it]) == currentId }
            ?: queue.indexOfFirst { id(it) == currentId }
        val result = queue.toMutableList()
        if (index >= 0) result.add(0, result.removeAt(index))
        result.subList(if (index >= 0) 1 else 0, result.size).shuffle(random)
        return result
    }

    /**
     * Back to the order before "Перемешать": the tracks still in [queue], in [original]'s order; tracks added
     * since (not in [original]) go at the end, in the order they have.
     */
    fun <T> restored(queue: List<T>, original: List<T>, id: (T) -> String): List<T> =
        restoredByIds(queue, original.map(id), id)

    fun <T> restoredByIds(queue: List<T>, originalIds: List<String>, id: (T) -> String): List<T> {
        val slots = mutableMapOf<String, ArrayDeque<Int>>()
        queue.forEachIndexed { index, track -> slots.getOrPut(id(track)) { ArrayDeque() }.addLast(index) }
        val used = BooleanArray(queue.size)
        return buildList(queue.size) {
            for (key in originalIds) {
                val index = slots[key]?.removeFirstOrNull() ?: continue
                used[index] = true
                add(queue[index])
            }
            queue.forEachIndexed { index, track -> if (!used[index]) add(track) }
        }
    }

    /** Apple Music behaviour: "previous" after this much playback restarts the current track. */
    const val RESTART_ON_PREV_THRESHOLD_MS = 3_000L
    /** Queue window persisted around the current track to keep the session file small. */
    const val SNAPSHOT_BEFORE = 50
    const val SNAPSHOT_AFTER = 150

    /**
     * A content filter applies to every automatic transition. An explicit row selection is handled separately.
     */
    fun <T> nextAction(queue: List<T>, currentIndex: Int, source: PlaylistSource, skip: (T) -> Boolean): NextAction {
        if (queue.isEmpty()) return nextAction(0, currentIndex, source)
        for (index in (currentIndex + 1) until queue.size) {
            if (!skip(queue[index])) return NextAction.PlayIndex(index)
        }
        if (source == PlaylistSource.VIBE) return NextAction.FetchMoreWave
        val first = queue.indexOfFirst { !skip(it) }
        return if (first >= 0) NextAction.PlayIndex(first) else NextAction.Stop
    }

    fun nextAction(queueSize: Int, currentIndex: Int, source: PlaylistSource): NextAction = when {
        currentIndex != -1 && currentIndex + 1 < queueSize -> NextAction.PlayIndex(currentIndex + 1)
        source == PlaylistSource.VIBE -> NextAction.FetchMoreWave
        // Regular playlists loop back to the start so playback never silently stops.
        queueSize > 0 -> NextAction.PlayIndex(0)
        else -> NextAction.FallbackLibrary
    }

    /** Repeat/shuffle controls apply to all finite collections (liked/downloaded, device, playlists/albums/search/trends), not live Radio or infinite Wave. */
    fun supportsRepeatAndShuffle(source: PlaylistSource, isRadio: Boolean): Boolean =
        !isRadio && source != PlaylistSource.VIBE && source != PlaylistSource.RADIO && source != PlaylistSource.NONE

    /**
     * Resolves next track under [repeatMode]:
     * - [RepeatMode.ONE] repeats the current track on natural completion ([isAuto] = true); manual skip advances normally.
     * - [RepeatMode.OFF] stops at the end of a finite playlist on natural completion ([NextAction.Stop]).
     * - [RepeatMode.ALL] loops finite playlists back to the first playable track.
     */
    fun <T> nextActionForRepeat(
        queue: List<T>,
        currentIndex: Int,
        source: PlaylistSource,
        repeatMode: RepeatMode,
        isAuto: Boolean,
        skip: (T) -> Boolean
    ): NextAction {
        val repeatCurrent = isAuto && repeatMode == RepeatMode.ONE
        if (repeatCurrent && currentIndex in queue.indices && !skip(queue[currentIndex])) {
            return NextAction.PlayIndex(currentIndex)
        }
        val stopAtEnd = isAuto && repeatMode == RepeatMode.OFF && source != PlaylistSource.VIBE
        if (stopAtEnd && currentIndex in queue.indices) {
            val nextIdx = nextMatching(queue, currentIndex) { !skip(it) }
            return if (nextIdx != null) NextAction.PlayIndex(nextIdx) else NextAction.Stop
        }
        return nextAction(queue, currentIndex, source, skip)
    }

    /**
     * What will really play after [currentIndex], by the same rule as "next": tracks [skip] rejects are
     * passed over, [RepeatMode.OFF] stops at the end of a finite playlist, [RepeatMode.ALL] wraps to start,
     * and the wave stops at what it has fetched. At most [limit] tracks, never the current one, never one twice.
     */
    fun <T> upcoming(
        queue: List<T>,
        currentIndex: Int,
        source: PlaylistSource,
        limit: Int,
        repeatMode: RepeatMode = RepeatMode.ALL,
        skip: (T) -> Boolean
    ): List<T> {
        if (currentIndex !in queue.indices) return emptyList()
        val result = mutableListOf<T>()
        val seen = mutableSetOf(currentIndex)
        var index = currentIndex
        val effectiveMode = if (repeatMode == RepeatMode.ONE) RepeatMode.ALL else repeatMode
        while (result.size < limit) {
            val next = nextActionForRepeat(queue, index, source, effectiveMode, isAuto = true, skip = skip) as? NextAction.PlayIndex ?: break
            if (!seen.add(next.index)) break
            result += queue[next.index]
            index = next.index
        }
        return result
    }

    /** After the wave fetched more at the end of its queue: what plays next. */
    sealed interface AfterWaveFetch {
        data class Play(val index: Int) : AfterWaveFetch
        /** Nothing new: the wave does not start over (what is on the device plays meanwhile). */
        data object Stuck : AfterWaveFetch
        /** No wave at all: the liked tracks. */
        data object Nothing : AfterWaveFetch
    }

    /** [following] — the next track to play after the fetch, if any. Never the queue's first track again. Pure. */
    fun afterWaveFetch(following: Int?, queueSize: Int): AfterWaveFetch = when {
        following != null -> AfterWaveFetch.Play(following)
        queueSize > 0 -> AfterWaveFetch.Stuck
        else -> AfterWaveFetch.Nothing
    }

    /**
     * A failure of the link, not of the track: the player's network errors and the app's own wait for data that never
     * came. Not ERROR_CODE_TIMEOUT: that is media3 finding the player stuck (the output took no sound for 10 s, a
     * Bluetooth headset with the screen off); counted as the network it lit "Слабая связь" on a good Wi-Fi (1.14.10). Pure.
     */
    fun isNetworkFailure(reason: String): Boolean =
        reason.startsWith("ERROR_CODE_IO_NETWORK") || reason == "ERROR_CODE_IO_UNSPECIFIED" || reason == "BUFFERING_TIMEOUT"

    /** Skip inaccessible media without seeking the same item again under repeat-one. */
    internal fun nextAvailable(
        queue: List<TrackDetailsDto>,
        currentIndex: Int,
        repeat: RepeatMode,
        failed: Set<String>,
        eligible: (TrackDetailsDto) -> Boolean
    ): Int? {
        if (currentIndex !in queue.indices) return null
        val last = if (repeat == RepeatMode.ALL) queue.size - 1 else queue.lastIndex - currentIndex
        for (offset in 1..last) {
            val index = (currentIndex + offset) % queue.size
            val track = queue[index]
            if (track.idString !in failed && eligible(track)) return index
        }
        return null
    }

    /** Index of the previous track, or null when "previous" should restart the current one. */
    fun previousIndex(currentIndex: Int, progressMs: Long): Int? =
        if (progressMs > RESTART_ON_PREV_THRESHOLD_MS || currentIndex <= 0) null else currentIndex - 1

    /**
     * Index of the first item after [currentIndex] that satisfies [accept], or null. Used without a
     * connection to jump to the next track on the device; what was already heard is not gone back to.
     */
    fun <T> nextMatching(queue: List<T>, currentIndex: Int, accept: (T) -> Boolean): Int? {
        for (index in (currentIndex + 1) until queue.size) {
            if (accept(queue[index])) return index
        }
        return null
    }

    /** Broken tracks in a row after which playback stops instead of skipping on. */
    const val MAX_FAILED_TRACKS = 3
    /** Maximum reconnect attempts for live radio streams before stopping playback. */
    const val MAX_RADIO_RETRIES = 4

    /** Pure; unit-tested. [failedTracksInARow] counts this failure too. */
    fun recoveryFor(
        offline: Boolean,
        isRadio: Boolean,
        isDownloaded: Boolean,
        alreadyRetried: Boolean,
        failedTracksInARow: Int,
        hasCopy: Boolean = false,
        weakLink: Boolean = false,
        /** The stream did not come (buffering forever, a network error): not the track's fault. */
        networkFailure: Boolean = false,
        /** There is music on the device to go on with. */
        deviceHasMusic: Boolean = false,
        /** Count of consecutive reconnect attempts already performed for live radio (null for legacy callers). */
        radioRetryCount: Int? = null
    ): Recovery = when {
        offline && !isRadio && !isDownloaded -> if (hasCopy) Recovery.RESUME_FROM_COPY else Recovery.CONTINUE_OFFLINE
        // A station has its own retry budget. It never sets the per-song alreadyRetried flag.
        isRadio && radioRetryCount != null ->
            if (!offline && radioRetryCount < MAX_RADIO_RETRIES) Recovery.RETRY else Recovery.STOP
        // A stream that did not come: its own copy, else the device's music, at once. Retrying, skipping and at last
        // stopping, track after silent track, left the car in silence for hours under a hard block (1.15 report)
        networkFailure && !isRadio && !isDownloaded && hasCopy -> Recovery.RESUME_FROM_COPY
        networkFailure && !isRadio && !isDownloaded && deviceHasMusic -> Recovery.CONTINUE_OFFLINE
        !alreadyRetried -> Recovery.RETRY
        // A fresh link did not help, and this is not the track's fault when the link is weak
        hasCopy && !isRadio && !isDownloaded -> Recovery.RESUME_FROM_COPY
        weakLink && !isRadio && !isDownloaded -> Recovery.CONTINUE_OFFLINE
        isRadio || failedTracksInARow >= MAX_FAILED_TRACKS -> Recovery.STOP
        else -> Recovery.SKIP
    }

    fun nextOnlineStep(
        triedMirrorCount: Int,
        hasUnusedMirror: Boolean,
        wasLossless: Boolean,
        degradedToHq: Boolean,
        degradedToLight: Boolean
    ): OnlineRetryStep? = when {
        hasUnusedMirror && triedMirrorCount < 2 -> OnlineRetryStep.CDN_MIRROR
        wasLossless && !degradedToHq -> OnlineRetryStep.DEGRADE_HQ
        !degradedToLight -> OnlineRetryStep.DEGRADE_LIGHT
        else -> null
    }

    /** [list] with the item at [from] moved to [to]; out-of-range positions leave it unchanged. */
    fun <T> moved(list: List<T>, from: Int, to: Int): List<T> {
        if (from !in list.indices || to !in list.indices || from == to) return list
        return list.toMutableList().apply { add(to, removeAt(from)) }
    }

    /** The wave page wants at least this many tracks in its "next up" shelf. */
    const val WAVE_SHELF_MIN = 3

    /**
     * Is the wave page's "next up" shelf short of tracks? While the wave plays it shows the queue after the
     * current track; while it is idle, the saved wave without its first track (that one starts the wave).
     */
    fun waveShelfIsShort(waveActive: Boolean, currentId: String?, queue: List<String>, wave: List<String>): Boolean =
        if (waveActive) {
            val index = queue.indexOf(currentId)
            index < 0 || queue.size - index - 1 < WAVE_SHELF_MIN
        } else {
            wave.size - 1 < WAVE_SHELF_MIN
        }

    fun <T> snapshotWindow(queue: List<T>, currentIndex: Int): List<T> {
        if (currentIndex < 0) return queue.take(SNAPSHOT_AFTER)
        val from = (currentIndex - SNAPSHOT_BEFORE).coerceAtLeast(0)
        val to = (currentIndex + SNAPSHOT_AFTER).coerceAtMost(queue.size)
        return queue.subList(from, to)
    }
}
