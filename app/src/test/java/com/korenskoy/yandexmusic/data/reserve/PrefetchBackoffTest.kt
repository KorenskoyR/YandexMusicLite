package com.korenskoy.yandexmusic.data.reserve

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrefetchBackoffTest {
    private var now = 0L
    private val retries = PrefetchBackoff { now }

    @Test fun onlyTwoQuickRetriesForAnInterruptedTransferThenAnOrdinaryCooldown() {
        for (pause in listOf(5_000L, 30_000L, 900_000L, 5_000L)) {
            retries.interrupted("1")
            assertFalse(retries.waiting("2"))
            now += pause - 1
            assertTrue(retries.waiting("1"))
            now++
            assertFalse(retries.waiting("1"))
        }
    }

    @Test fun completingAnInterruptedTrackRestoresItsRetryAllowance() {
        retries.interrupted("1")
        now += 5_000L
        retries.complete("1")
        retries.interrupted("1")
        now += 5_000L
        assertFalse(retries.waiting("1"))
    }

    @Test fun serverDelayIsALowerBoundAndSurvivesALocalCacheReset() {
        retries.defer("1", 1_200_000L)
        retries.defer("2", 900L)
        retries.interrupted("3")
        retries.clearLocal()
        assertFalse(retries.waiting("3"))
        now = 899_999L
        assertTrue(retries.waiting("2"))
        now++
        assertFalse(retries.waiting("2"))
        now = 1_199_999L
        assertTrue(retries.waiting("1"))
        now++
        assertFalse(retries.waiting("1"))
    }

    @Test fun anExtremeRetryAfterCannotWrapTheDeadline() {
        now = 1_234L
        retries.defer("1", Long.MAX_VALUE)
        now += 900_000L
        assertTrue(retries.waiting("1"))
    }
}
