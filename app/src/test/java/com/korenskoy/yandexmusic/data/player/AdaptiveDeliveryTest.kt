package com.korenskoy.yandexmusic.data.player

import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.reserve.AheadBudget
import com.korenskoy.yandexmusic.data.reserve.LookAhead
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class AdaptiveDeliveryTest {
    private var time = 0L
    private val delivery = AdaptiveDelivery { time }
    private val wifi = DeliveryRoute(1, metered = false, validated = true)

    @Test fun weakConnectionDistinguishesARecentFastSampleFromLiveThroughput() {
        delivery.changeRoute(wifi)
        delivery.sample(1L, 1_248_750, 100_000_000L, 192, 50)
        time = 120_000L
        delivery.trouble()
        assertEquals(DeliveryLevel.WEAK, delivery.level.value)
        assertEquals(99_900L, delivery.recentSpeed())
        val measured = delivery.measurement()
        assertEquals(120_000L, measured.ageMs)
        assertEquals(99_900L, measured.speedKbps)
        assertEquals(DeliveryWarning.NETWORK_ERROR, measured.warning)
        time = 300_000L
        assertNull(delivery.measurement().ageMs)
        assertNull(delivery.measurement().speedKbps)
        assertEquals(DeliveryLevel.WEAK, delivery.level.value)
    }

    @Test fun diagnosticReasonClearsOnRouteChangeAndDoesNotInventThroughput() {
        delivery.changeRoute(wifi)
        assertNull(delivery.measurement().speedKbps)
        delivery.sample(1L, 20_000, 1_000_000_000L, 320, 100)
        assertEquals(DeliveryWarning.SLOW, delivery.measurement().warning)
        delivery.changeRoute(wifi.copy(network = 2L))
        val after = delivery.measurement()
        assertNull(after.speedKbps)
        assertNull(after.ageMs)
        assertNull(after.warning)
        assertEquals(DeliveryLevel.CHECKING, after.level)
        delivery.sample(1L, 10_000, 1_000_000_000L, 320, 100)
        assertNull(delivery.measurement().speedKbps)
        delivery.sample(2L, 60_000, 1_000_000_000L, 900, 200)
        assertNull(delivery.measurement().warning)
        assertEquals(DeliveryLevel.MEDIUM, delivery.measurement().level)
        delivery.buffer(100, true)
        assertEquals(DeliveryWarning.BUFFER, delivery.measurement().warning)
        assertEquals(DeliveryLevel.WEAK, delivery.measurement().level)
    }

    @Test fun startupAndHandoffDiscardStaleSpeed() {
        assertEquals(DeliveryLevel.CHECKING, delivery.level.value)
        delivery.changeRoute(wifi)
        assertEquals(DeliveryLevel.MEDIUM, delivery.level.value)
        delivery.buffer(25_000, false)
        delivery.sample(1, 500_000, 1_000_000_000, 192, 100)
        assertEquals(4000L, delivery.speedKbps)
        time += 19_999
        delivery.buffer(24_000, false)
        assertEquals(DeliveryLevel.MEDIUM, delivery.level.value)
        time++
        delivery.buffer(Long.MAX_VALUE, false)
        assertEquals(DeliveryLevel.GOOD, delivery.level.value)
        time++
        delivery.buffer(Long.MAX_VALUE, false)
        time += 20_000
        delivery.buffer(Long.MAX_VALUE, false)
        assertEquals(DeliveryLevel.EXCELLENT, delivery.level.value)
        delivery.changeRoute(DeliveryRoute(2, validated = true))
        delivery.sample(1, 100_000, 10_000_000, 320, 50)
        assertEquals(0L, delivery.speedKbps)
        assertEquals(DeliveryLevel.MEDIUM, delivery.level.value)
        delivery.sample(2, 20_000, 1_000_000_000, 320, 500)
        assertEquals(DeliveryLevel.WEAK, delivery.level.value)
        delivery.connection(LinkState.NONE)
        assertEquals(DeliveryLevel.NONE, delivery.level.value)
    }

    @Test fun goodWifiUsesBestBeforeStartingNextReservation() {
        delivery.changeRoute(wifi)
        delivery.buffer(25_000, false)
        repeat(4) {
            time += 200
            delivery.sample(1, 200_000, 200_000_000, 192, 100)
        }
        assertEquals(DeliveryLevel.MEDIUM, delivery.level.value)
        time = 4_000
        delivery.buffer(Long.MAX_VALUE, false)
        assertEquals(StreamTarget.BEST, streamTarget(SoundQuality.AUTO, delivery.level.value))
        assertEquals(DeliveryLevel.EXCELLENT, delivery.level.value)
    }

    @Test fun aTrackBoundaryAndALocalSongDoNotResetAnExcellentMeasurement() {
        delivery.changeRoute(wifi)
        delivery.buffer(25_000, false)
        repeat(48) {
            time += 1_000
            delivery.sample(1, 512_000, 500_000_000, 192, 100)
        }
        assertEquals(DeliveryLevel.EXCELLENT, delivery.level.value)
        delivery.buffer(0L, false)
        assertEquals(DeliveryLevel.EXCELLENT, delivery.level.value)
        time += 190_000
        delivery.buffer(Long.MAX_VALUE, false)
        assertEquals(DeliveryLevel.EXCELLENT, delivery.level.value)
    }

    private fun fastWifi() {
        delivery.changeRoute(wifi)
        delivery.buffer(25_000, false)
        repeat(4) {
            time += 200
            delivery.sample(1, 200_000, 200_000_000, 192, 100)
        }
    }

    @Test fun reserveWaitsForFastMeasurementsAndUsesTheNewTarget() {
        fastWifi()
        assertTrue(delivery.waitForEstimate())
        time = 3_200
        assertFalse(delivery.waitForEstimate())
        assertEquals(StreamTarget.BEST, streamTarget(SoundQuality.AUTO, delivery.level.value))
        assertEquals(8_000L, delivery.recentSpeed())
    }

    @Test fun pausedTimeAndOneShortBurstCannotEnableLossless() {
        fastWifi()
        delivery.suspendMeasurement(true)
        time += 12_000
        delivery.sample(1, 2_000_000, 10_000_000, 192, 20)
        delivery.suspendMeasurement(false)
        delivery.buffer(Long.MAX_VALUE, false)
        assertEquals(DeliveryLevel.MEDIUM, delivery.level.value)
        assertEquals(8_000L, delivery.recentSpeed())
        delivery.sample(1, 200_000, 200_000_000, 192, 20)
        time += 5_000
        assertFalse(delivery.waitForEstimate())
        assertEquals(DeliveryLevel.MEDIUM, delivery.level.value)
    }

    @Test fun cachedListeningAgesOutInStepsButNetworkChangeIsImmediate() {
        fastWifi()
        time += 4_000
        delivery.buffer(Long.MAX_VALUE, false)
        assertEquals(DeliveryLevel.EXCELLENT, delivery.level.value)
        time += 301_000
        delivery.buffer(Long.MAX_VALUE, false)
        assertEquals(DeliveryLevel.GOOD, delivery.level.value)
        assertNull(delivery.recentSpeed())
        time += 301_000
        delivery.buffer(Long.MAX_VALUE, false)
        assertEquals(DeliveryLevel.MEDIUM, delivery.level.value)
        fastWifi()
        time += 4_000
        delivery.buffer(24_000, false)
        assertEquals(DeliveryLevel.EXCELLENT, delivery.level.value)
        delivery.changeRoute(wifi.copy(metered = true))
        assertEquals(DeliveryLevel.MEDIUM, delivery.level.value)
        assertNull(delivery.recentSpeed())
    }

    @Test fun strongReadingsCannotOverrideAStallOrARecentlyLostConnection() {
        fastWifi()
        delivery.trouble()
        time += 4_000
        fastWifi()
        assertEquals(DeliveryLevel.WEAK, delivery.level.value)
        delivery.connection(LinkState.NONE)
        assertNull(delivery.recentSpeed())
        delivery.connection(LinkState.GOOD)
        assertEquals(DeliveryLevel.MEDIUM, delivery.level.value)
    }

    @Test fun stableCompressedLinkChooses320BeforePreparingTheNextTrack() {
        delivery.changeRoute(wifi)
        delivery.buffer(25_000, false)
        repeat(3) {
            time += 1_000
            delivery.sample(1, 150_000, 1_000_000_000, 192, 100)
        }
        time = 4_000
        assertFalse(delivery.waitForEstimate())
        assertEquals(DeliveryLevel.GOOD, delivery.level.value)
        assertEquals(StreamTarget.HIGH, streamTarget(SoundQuality.AUTO, delivery.level.value))
    }

    @Test fun variantBCombinesAllCaps() {
        val levels = DeliveryLevel.entries
        assertEquals(listOf(0, 0, 0, 2, 3, 4), levels.map { LookAhead.depth(it, SoundQuality.AUTO, false) })
        assertEquals(listOf(0, 0, 0, 2, 2, 2), levels.map { LookAhead.depth(it, SoundQuality.ECONOMY, false) })
        for (q in SoundQuality.entries) for (level in levels) {
            assertEquals(0, LookAhead.depth(level, q, true))
            if (q != SoundQuality.AUTO) assertEquals(streamTarget(q, DeliveryLevel.GOOD), streamTarget(q, level))
        }
        assertEquals(listOf(StreamTarget.BALANCED, StreamTarget.MINIMUM, StreamTarget.MINIMUM,
            StreamTarget.BALANCED, StreamTarget.HIGH, StreamTarget.BEST), levels.map { streamTarget(SoundQuality.AUTO, it) })
    }

    @Test fun countOnlyContiguousPositionsAndStopStartingAtTwelveMinutes() {
        val tracks = (1..6).map { TrackDetailsDto(id = JsonPrimitive(it), durationMs = 210_000L) }
        assertEquals(4, LookAhead.window(tracks.asSequence(), 4).size)
        assertEquals(2, LookAhead.window(tracks.asSequence().map { it.copy(durationMs = 360_000L) }, 4).size)
        val episode = tracks[1].copy(type = "podcast")
        assertTrue(episode.isSpoken)
        assertEquals(listOf(tracks[0]), LookAhead.window(sequenceOf(tracks[0], episode, tracks[2]), 4))
    }

    @Test fun budgetIncludesInterruptedReadsAndSkipsButReleasesPlayedTracks() {
        val b = AheadBudget { time }
        b.updateQueue(listOf("a", "b", "c"))
        assertTrue(b.add("a", 100_000))
        b.ready("a")
        assertTrue(b.add("b", 50_000))
        assertTrue(b.add("c", 30_000))
        b.ready("c")
        b.heard("a", 105_000)
        assertEquals(LookAhead.MOBILE_BYTES - 130_000L, b.remaining())
        b.heard("a", 105_000)
        assertEquals(LookAhead.MOBILE_BYTES - 80_000L, b.remaining())
        time = 900_000L
        assertEquals(LookAhead.MOBILE_BYTES - 30_000L, b.remaining())
        b.updateQueue(listOf("d"))
        time += 899_999L
        assertEquals(LookAhead.MOBILE_BYTES - 30_000L, b.remaining())
        time++
        assertTrue(b.add("d", LookAhead.MOBILE_BYTES.toInt()))
        assertEquals(0L, b.remaining())
    }
}
