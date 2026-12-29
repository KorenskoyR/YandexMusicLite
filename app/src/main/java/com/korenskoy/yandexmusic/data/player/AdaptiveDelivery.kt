package com.korenskoy.yandexmusic.data.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Independent of authentication and offline eligibility. CHECKING has no signal bars. */
enum class DeliveryLevel(val bars: Int, val ahead: Int) {
    CHECKING(-1, 0), NONE(0, 0), WEAK(1, 0), MEDIUM(2, 2), GOOD(3, 3), EXCELLENT(4, 4)
}

enum class DeliveryTransport { WIFI, CELLULAR, ETHERNET, OTHER, NONE }
enum class DeliverySource { CACHE, DOWNLOAD, STREAM, LOCAL, RADIO, UNKNOWN }

enum class DeliveryWarning { NETWORK_ERROR, SLOW, BUFFER, RECOVERING }

internal data class DeliveryMeasurement(
    val level: DeliveryLevel,
    val transport: DeliveryTransport,
    val speedKbps: Long?,
    val ageMs: Long?,
    val warning: DeliveryWarning?
)

data class DeliverySnapshot(
    val level: DeliveryLevel,
    val transport: DeliveryTransport,
    val speedKbps: Long?,
    val quality: SoundQuality,
    val format: String?,
    val source: DeliverySource,
    val readyTracks: Int,
    val speedAgeMs: Long? = null,
    val warning: DeliveryWarning? = null
)

internal enum class StreamTarget { MINIMUM, BALANCED, HIGH, BEST }

internal fun streamTarget(quality: SoundQuality, level: DeliveryLevel): StreamTarget = when (quality) {
    SoundQuality.EXCELLENT -> StreamTarget.BEST
    SoundQuality.OPTIMAL -> StreamTarget.BALANCED
    SoundQuality.ECONOMY -> StreamTarget.MINIMUM
    SoundQuality.AUTO -> when (level) {
        DeliveryLevel.WEAK, DeliveryLevel.NONE -> StreamTarget.MINIMUM
        DeliveryLevel.CHECKING, DeliveryLevel.MEDIUM -> StreamTarget.BALANCED
        DeliveryLevel.GOOD -> StreamTarget.HIGH
        DeliveryLevel.EXCELLENT -> StreamTarget.BEST
    }
}

internal data class DeliveryRoute(
    val network: Long = 0, val metered: Boolean = true, val restricted: Boolean = false,
    val validated: Boolean = false,
    val transport: DeliveryTransport = DeliveryTransport.NONE
)

/** Only time actually reading audio over HTTP counts. Player sleeps and disk reads are excluded. */
internal class AdaptiveDelivery(private val now: () -> Long = { android.os.SystemClock.elapsedRealtime() }) {
    private val current = MutableStateFlow(DeliveryLevel.CHECKING)
    val level = current.asStateFlow()
    @Volatile var route = DeliveryRoute()
        private set
    @Volatile var receivedBytes = 0L
        private set
    @Volatile var speedKbps = 0L
        private set
    @Volatile var firstByteMs = 0L
        private set
    private var link = LinkState.GOOD
    private var lastSample: Long? = null
    private var stableSince: Long? = null
    private var bufferMs = 0L
    private var starving = false
    private var stablePlayback = false
    private var rate = 0
    private var weakUntil = 0L
    private var fastSince: Long? = null
    private var fastBytes = 0L
    private var fastSamples = 0
    private var fastCeiling = DeliveryLevel.EXCELLENT
    private var recovering = false
    private var suspended = false

    private fun resetWindow() {
        fastSince = null
        fastBytes = 0L
        fastSamples = 0
        fastCeiling = DeliveryLevel.EXCELLENT
        stableSince = null
    }

    private fun resetMeasurement() {
        resetWindow()
        lastSample = null
        firstByteMs = 0
        speedKbps = 0
        weakUntil = 0
        bufferMs = 0
        stablePlayback = false
        starving = false
        recovering = false
        rate = 0
    }

    @Synchronized fun changeRoute(next: DeliveryRoute) {
        val connectionChanged = next.network != route.network || next.transport != route.transport
        val accessChanged = next.validated != route.validated || next.metered != route.metered
        if (connectionChanged || accessChanged) {
            resetMeasurement()
            receivedBytes = 0L
        }
        route = next
        update()
    }

    @Synchronized fun connection(value: LinkState) {
        if (value == LinkState.NONE) resetMeasurement()
        if (value == LinkState.WEAK) {
            resetWindow()
            recovering = true
        }
        link = value
        update()
    }

    @Synchronized fun trouble() {
        weakUntil = now() + RECOVERY_MS
        recovering = true
        resetWindow()
        update()
    }

    /** Ignore idle time and seeks. They may interrupt an upgrade, never prove poor throughput. */
    @Synchronized fun suspendMeasurement(value: Boolean) {
        if (suspended == value) return
        suspended = value
        if (value) {
            resetWindow()
            starving = false
            stablePlayback = false
            bufferMs = 0
        } else update()
    }

    @Synchronized fun sample(network: Long, bytes: Long, activeNs: Long, audioKbps: Int, firstMs: Long?) {
        if (network != route.network || link == LinkState.NONE) return
        if (bytes <= 0 || activeNs <= 0) return
        receivedBytes += bytes
        if (suspended) return
        val t = now()
        if (lastSample?.let { t - it >= HOLD_MS } == true) {
            speedKbps = 0
            firstByteMs = 0
            resetWindow()
        }
        val instant = (bytes * 8_000_000.0 / activeNs).toLong().coerceIn(1, 100_000)
        speedKbps = if (speedKbps == 0L || instant < speedKbps / 2) instant else (speedKbps * 3 + instant) / 4
        if (firstMs != null) firstByteMs = firstMs
        lastSample = t
        rate = audioKbps.coerceAtLeast(0)
        // Require successive chunks. A single fast CDN burst cannot overrule a slower sample.
        val sustained = minOf(instant, speedKbps)
        val ceiling = when {
            sustained >= highThroughput() && firstByteMs <= FIRST_BYTE_MS -> DeliveryLevel.EXCELLENT
            sustained >= 480 && firstByteMs <= 3_000 -> DeliveryLevel.GOOD
            else -> null
        }
        val stableLink = !recovering && link == LinkState.GOOD && route.validated
        if (stableLink && ceiling != null) {
            if (fastSince == null || fastCeiling != ceiling) {
                fastSince = t
                fastCeiling = ceiling
                fastSamples = 0
                fastBytes = 0
            }
            fastBytes += bytes
            fastSamples++
        } else {
            fastBytes = 0L
            fastSamples = 0
            fastSince = null
        }
        update()
    }

    @Synchronized fun buffer(aheadMs: Long, buffering: Boolean) {
        if (suspended) return
        if (aheadMs >= 15_000) stablePlayback = true
        if (aheadMs == 0L && !buffering) stablePlayback = false
        bufferMs = aheadMs
        starving = buffering && aheadMs < 3_000
        update()
    }

    @Synchronized fun recentSpeed(): Long? =
        speedKbps.takeIf { it > 0 && lastSample?.let { t -> now() - t < HOLD_MS } == true }

    /** One read of the monotonic clock. Rendering the dialog must not advance the quality controller. */
    @Synchronized fun measurement(): DeliveryMeasurement {
        val t = now()
        val age = lastSample?.let { t - it }?.takeIf { it in 0 until HOLD_MS && speedKbps > 0 }
        // The quality controller can hold the old route's low ceiling for another 20 s.
        // Do not attribute that route's failure to a new one with no bad samples of its own.
        val inherited = current.value == DeliveryLevel.WEAK && link == LinkState.GOOD && !recovering
        val warning = when {
            current.value != DeliveryLevel.WEAK -> null
            link == LinkState.WEAK || t < weakUntil -> DeliveryWarning.NETWORK_ERROR
            age != null && speedKbps < 288 -> DeliveryWarning.SLOW
            age != null && speedKbps < rate && (starving || (stablePlayback && bufferMs in 1L..7_999L)) ->
                DeliveryWarning.BUFFER
            inherited -> null
            else -> DeliveryWarning.RECOVERING
        }
        val reported = if (inherited && warning == null) {
            if (age == null) DeliveryLevel.CHECKING else DeliveryLevel.MEDIUM
        } else current.value
        return DeliveryMeasurement(reported, route.transport, age?.let { speedKbps }, age, warning)
    }

    /** Only defer a new request. An in-progress download must never be cancelled by this check. */
    @Synchronized fun waitForEstimate(): Boolean {
        update()
        val start = fastSince ?: return false
        return current.value == DeliveryLevel.MEDIUM && now() - start < FIRST_WINDOW_MS
    }

    private fun highThroughput() = maxOf(2_120L, rate * 3L / 2)

    private fun update() {
        val t = now()
        val age = lastSample?.let { t - it } ?: Long.MAX_VALUE
        val prior = current.value
        val candidate = when {
            link == LinkState.NONE -> DeliveryLevel.NONE
            link == LinkState.WEAK || t < weakUntil -> DeliveryLevel.WEAK
            age >= EXPIRE_MS -> if (route.validated) DeliveryLevel.MEDIUM else DeliveryLevel.CHECKING
            // Retain a confirmed estimate during a local song. Never promote on stale readings.
            age >= HOLD_MS -> if (prior == DeliveryLevel.EXCELLENT) DeliveryLevel.GOOD else prior
            speedKbps < 288 || (starving && speedKbps < rate) -> DeliveryLevel.WEAK
            bufferMs in 1L..7_999L && speedKbps < rate && stablePlayback -> DeliveryLevel.WEAK
            speedKbps < 480 || firstByteMs > 3_000 -> DeliveryLevel.MEDIUM
            // Zero is also reported at a boundary, on pause and before the first decoder frame.
            bufferMs < 15_000 || suspended -> if (prior.bars >= 2) prior else DeliveryLevel.MEDIUM
            speedKbps < highThroughput() || firstByteMs > FIRST_BYTE_MS -> DeliveryLevel.GOOD
            else -> DeliveryLevel.EXCELLENT
        }
        val needed = if (candidate == DeliveryLevel.EXCELLENT) MIN_BYTES else MIN_BYTES / 2
        val fast = fastSince?.let { t - it >= FAST_MS } == true && fastBytes >= needed && fastSamples >= 2 &&
            candidate.bars in 3..fastCeiling.bars
        when {
            candidate.bars <= prior.bars || prior.bars <= 0 -> {
                current.value = if (prior.bars <= 0 && candidate.bars > 2) DeliveryLevel.MEDIUM else candidate
                if (candidate == DeliveryLevel.WEAK && prior != candidate) {
                    recovering = true
                    resetWindow()
                }
                stableSince = null
            }
            suspended -> stableSince = null
            fast && !recovering -> {
                current.value = candidate
                stableSince = null
            }
            stableSince == null -> stableSince = t
            t - requireNotNull(stableSince) >= RECOVERY_MS -> {
                current.value = DeliveryLevel.entries.first { it.bars == prior.bars + 1 }
                stableSince = null
                if (current.value.bars >= 2) recovering = false
            }
        }
    }

    private companion object {
        const val FIRST_BYTE_MS = 1_500L
        const val RECOVERY_MS = 20_000L
        const val FAST_MS = 3_000L
        const val FIRST_WINDOW_MS = 5_000L
        const val MIN_BYTES = 512 * 1024L
        const val HOLD_MS = 5 * 60_000L
        const val EXPIRE_MS = 10 * 60_000L
    }
}
