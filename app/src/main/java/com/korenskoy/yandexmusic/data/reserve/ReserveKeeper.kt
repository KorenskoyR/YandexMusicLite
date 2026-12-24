package com.korenskoy.yandexmusic.data.reserve

import com.korenskoy.yandexmusic.data.player.DeliveryRoute
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.ResolvedStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.onEach
import com.korenskoy.yandexmusic.data.player.TransferProbe
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One sequential prefetch, scoped to the current queue, route and playback session. */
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
    private val onStored: (TrackDetailsDto) -> Unit,
    private val resolveTrack: (suspend (TrackDetailsDto) -> ResolvedStream?)? = null,
    private val protectedWindow: () -> Pair<Set<String>, Set<String>> = { emptySet<String>() to emptySet() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val depth: () -> Int = { 4 },
    private val waitingForEstimate: () -> Boolean = { false },
    private val route: () -> DeliveryRoute = { DeliveryRoute(metered = false, validated = true) },
    private val revision: Flow<Any> = flowOf(Unit),
    private val budget: AheadBudget = AheadBudget(),
    private val sample: (Long, Long, Long, Int, Long?) -> Unit = { _, _, _, _, _ -> },
    private val compressed: suspend (String) -> ResolvedStream? = { null },
    private val busy: (String) -> Boolean = { false },
    private val soundChoice: Flow<Any> = flowOf(Unit),
    private val nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() }
) {
    private val retries = PrefetchBackoff(nowMs)
    private var lastOwner: String? = null
    private var lastGeneration = -1L

    private val attempts = mutableMapOf<String, ArrayDeque<Long>>()

    private fun throttled(id: String): Boolean {
        val now = nowMs()
        attempts.entries.removeAll { (_, times) ->
            while (times.isNotEmpty() && now - times.first() >= 60_000L) times.removeFirst()
            times.isEmpty()
        }
        return (attempts[id]?.size ?: 0) >= 4
    }

    fun start() {
        scope.launch {
            var last: Any? = null
            combine(limitMb, soundChoice) { mb, choice -> mb to choice }.distinctUntilChanged().collect { (mb, choice) ->
                reserve.updatePrefetchPolicy(mb.toBytes(), last != null && choice != last)
                last = choice
            }
        }
        scope.launch {
            combine(limitMb, revision) { mb, key -> mb to if (mb > 0) key else Unit }
                .distinctUntilChanged().collectLatest { (mb, _) ->
                // Recheck after the current file is released, even while paused.
                val (hard, soft) = keepSetsFor(mb)
                withContext(ioDispatcher) {
                    reserve.awaitInitialScan()
                    if (mb > 0 && reserve.usedBytes.value > mb.toBytes()) {
                        reserve.makeRoomWithWindow(mb.toBytes(), 0L, hard, soft, allowEvictSoft = true)
                    }
                    if (mb <= 0) {
                        retries.clearLocal()
                        reserve.clear()
                    }
                }
            }
        }
        scope.launch {
            combine(limitMb, mayFill, revision) { mb, may, key ->
                (if (may && mb > 0) mb else 0) to key
            }.distinctUntilChanged().onEach { (mb, _) ->
                TransferProbe.prefetchState(if (mb == 0) "disabled_or_paused" else "queue_route_or_policy")
            }.collectLatest { (mb, _) ->
                if (mb > 0) withContext(ioDispatcher) { fill(mb.toBytes()) }
            }
        }
    }

    private suspend fun fill(limitBytes: Long) {
        var lastDriveCheck: Long? = null
        while (true) {
            if (reserve.waitingForDrive) {
                val last = lastDriveCheck
                if (last == null || nowMs() - last >= 30_000L) {
                    reserve.refreshPlace()
                    lastDriveCheck = nowMs()
                }
                delay(5_000)
                continue
            }
            val epoch = reserve.generation
            val owner = reserve.ownerTag()
            if (owner != lastOwner || epoch != lastGeneration) {
                if (owner != lastOwner) retries.clear() else retries.clearLocal()
                attempts.clear()
                lastOwner = owner
                lastGeneration = epoch
            }
            val candidates = window()
            val ids = candidates.map { it.idString }
            budget.updateQueue(ids)
            val connection = route()
            // Select *within* the original window. A deferred neighbour still consumes its position.
            val missing = candidates.filterNot { it.isLocal || isDownloaded(it.idString) || reserve.has(it.idString) }
            val track = if (missing.isEmpty() || !lineAvailable(connection)) null else {
                missing.firstOrNull { !busy(it.idString) && !retries.waiting(it.idString) && !throttled(it.idString) }
            }
            if (track == null) {
                delay(if (missing.isEmpty()) 5_000L else 1_000L)
                continue
            }
            val id = track.idString
            val position = ids.indexOf(id)
            fun remaining() = if (connection.metered) budget.remaining() else Long.MAX_VALUE
            fun valid() = epoch == reserve.generation && connection == route() && depth() > position &&
                !streamNeedsTheLine() && !busy(id) && !isDownloaded(id) && !reserve.has(id)
            // Recheck after each suspending resolver, even before a new revision arrives.
            fun stillWanted() = owner == reserve.ownerTag() && valid() && lineAvailable(connection) &&
                window().any { !it.isLocal && it.idString == id }
            val softIds = ids.toSet()
            fun limits(): Triple<Long, Set<String>, Set<String>> {
                val (hard, soft) = protectedWindow()
                return Triple(limitBytes, hard, soft + softIds) // also protect the third and fourth positions
            }
            var tooLarge = false
            var deferred = false
            suspend fun save(stream: ResolvedStream): Boolean {
                if (!stillWanted()) return false
                var bytesRead = 0L
                var readTime = 0L
                var first: Long? = null
                if (throttled(id)) return false
                attempts.getOrPut(id) { ArrayDeque() }.addLast(nowMs())
                return reserve.store(
                    track, stream,
                    canAcceptSize = { expected ->
                        val (_, hard, soft) = limits()
                        tooLarge = connection.metered && expected > LookAhead.MOBILE_BYTES
                        reserve.canFit(limitBytes, expected, hard, soft, replacingId = id)
                    },
                    putLimits = ::limits,
                    resumeOriginal = true,
                    onDeferred = { retryAfterMs ->
                        deferred = true
                        if (retryAfterMs == null) retries.interrupted(id) else retries.defer(id, retryAfterMs)
                    },
                    allowChunk = { bytes -> (!connection.metered || budget.add(id, bytes)) && valid() },
                    onRead = { bytes, ns, firstMs ->
                        bytesRead += bytes
                        readTime += ns
                        if (firstMs != null) first = firstMs
                        if (bytesRead >= 192 * 1024 || (readTime > 1_500_000_000L && bytesRead >= 16 * 1024)) {
                            sample(connection.network, bytesRead, readTime, stream.quality.bitrateKbps, first)
                            first = null
                            bytesRead = 0
                            readTime = 0
                        }
                    },
                    remainingBytes = ::remaining,
                    yieldTo = { false }
                )
            }
            var stream = if (resolveTrack != null) resolveTrack.invoke(track) else resolve(id)
            if (!stillWanted()) {
                delay(1_000L)
                continue
            }
            if (connection.metered && stream?.quality?.isLossless == true &&
                (track.durationMs ?: 0L) * 1_000L / 8 > LookAhead.MOBILE_BYTES
            ) {
                // Approximate a lossless track at 1 Mbit/s before opening a second HTTP stream.
                stream = compressed(id) ?: stream
            }
            var stored = stream != null && save(stream)
            val retryCompressed = !stored && !deferred && tooLarge && stream?.quality?.isLossless == true
            if (retryCompressed && valid()) {
                compressed(id)?.let { stored = save(it) }
            }
            if (stored) {
                retries.complete(id)
                attempts.remove(id)
                if (connection.metered) budget.ready(
                    id, reserve.entries.value[id]?.sizeBytes ?: Long.MAX_VALUE,
                    track.durationMs?.takeIf { it > 0 } ?: 210_000L
                )
                onStored(track)
            } else if (!deferred && stillWanted()) {
                retries.defer(id)
            }
            delay(1_000L)
        }
    }

    private fun lineAvailable(connection: DeliveryRoute): Boolean =
        connection.validated && !connection.restricted && !streamNeedsTheLine() && !waitingForEstimate() &&
            (!connection.metered || budget.remaining() > 0L)

    private fun window() = LookAhead.window(
        (upcoming().asSequence() + moreTracks().asSequence()).filterNot { it.isRadio || it.idString.isEmpty() },
        depth()
    )

    private fun keepWindow(): Pair<Set<String>, Set<String>> {
        val (hard, soft) = protectedWindow()
        return hard to (soft + upcoming().take(depth()).map { it.idString })
    }

    private fun keepSetsFor(mb: Int): Pair<Set<String>, Set<String>> =
        if (mb > 0) keepWindow() else (emptySet<String>() to emptySet())

    private fun Int.toBytes(): Long = this * 1024L * 1024L
}
