package com.korenskoy.yandexmusic.data.player

import com.korenskoy.yandexmusic.data.player.PodcastProgressWatchdog.Decision.*
import org.junit.Assert.*
import org.junit.Test

class PodcastProgressWatchdogTest {
    @Test fun focusSuppressedBufferingStillReachesBoundedFailure() {
        val watch = PodcastProgressWatchdog()
        assertTrue(PodcastRecoveryRules.shouldWatch(requested = true, failed = false,
            buffering = true, ready = false, suppressed = true))
        assertFalse(PodcastRecoveryRules.shouldWatch(requested = true, failed = false,
            buffering = false, ready = true, suppressed = true))
        assertEquals(WAIT, watch.sample(0L, 0L, 1f))
        assertEquals(RETRY, watch.sample(14_000L, 0L, 1f))
        assertEquals(STOP, watch.sample(24_000L, 0L, 1f))
    }

    @Test fun systemPlayAfterFailureStartsAFreshBoundedRequestWithoutTogglingHealthyPlay() {
        val watch = PodcastProgressWatchdog()
        watch.sample(0L, 0L, 1f)
        assertEquals(RETRY, watch.sample(14_000L, 0L, 1f))
        assertEquals(STOP, watch.sample(24_000L, 0L, 1f))
        assertFalse(PodcastRecoveryRules.hasActiveRequest(requested = true, failed = true,
            buffering = true, ready = false, suppressed = false))
        assertTrue(PodcastRecoveryRules.hasActiveRequest(requested = true, failed = false,
            buffering = true, ready = false, suppressed = false))
        assertFalse(PodcastRecoveryRules.shouldWatch(requested = false, failed = false,
            buffering = true, ready = false, suppressed = true))
        watch.newRequest()
        assertEquals(WAIT, watch.sample(28_000L, 0L, 1f))
        assertEquals(RETRY, watch.sample(42_000L, 0L, 1f))
    }

    @Test fun smallRepeatedBurstsDoNotExtendTheDeadline() {
        val watch = PodcastProgressWatchdog()
        assertEquals(WAIT, watch.sample(0, 0, 1f))
        (1..13).forEach { s -> assertEquals(WAIT, watch.sample(s * 1000L, s * 100L, 1f)) }
        assertEquals(RETRY, watch.sample(14_000, 1_800, 1f))
        assertEquals(WAIT, watch.sample(18_000, 1_800, 1f))
        assertEquals(STOP, watch.sample(24_000, 3_900, 1f))
    }

    @Test fun stableNormalOrSlowedPlaybackNeverRetries() {
        for (speed in listOf(.5f, .75f, 1f, 2f)) {
            val watch = PodcastProgressWatchdog()
            for (s in 0..120) assertEquals(WAIT, watch.sample(s * 1000L, (s * 1000L * speed).toLong(), speed))
        }
    }

    @Test fun seekAndPauseDoNotConsumeTheBudgetOrCountAsProgress() {
        val watch = PodcastProgressWatchdog()
        assertEquals(WAIT, watch.sample(0, 20_000, 1f))
        watch.resetWindow()
        assertEquals(WAIT, watch.sample(120_000, 90_000, 1f))
        assertEquals(RETRY, watch.sample(134_000, 90_000, 1f))
        watch.resetWindow()
        assertEquals(WAIT, watch.sample(135_000, 40_000, 1f))
        assertEquals(STOP, watch.sample(145_000, 40_000, 1f))
        watch.newRequest()
        assertEquals(WAIT, watch.sample(150_000, 40_000, 1f))
        assertEquals(RETRY, watch.sample(164_000, 40_000, 1f))
    }
}
