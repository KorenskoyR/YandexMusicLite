package com.korenskoy.yandexmusic.data.player

import org.junit.Assert.assertEquals
import org.junit.Test

class SourceAlignmentTest {
    private val output = Any()

    private fun observed(offset: Long, elapsed: Long = 256L): SourceAlignment.Check =
        SourceAlignment.Check().apply {
            accept(500L, 10_000L + offset, 10_000L, output)
            accept(500L + elapsed, 10_000L + offset + elapsed, 10_000L + elapsed, output)
        }

    @Test
    fun aFastLocalSeekMustWaitForTheSecondClockReading() {
        val samples = SourceAlignment.Check()
        assertEquals(true, samples.pending)
        samples.accept(1_000L, 110_696L, 109_315L, output)
        assertEquals(true, samples.pending)
        assertEquals(0L, samples.offset(1_150L))
        samples.accept(1_250L, 110_946L, 109_565L, output)
        assertEquals(false, samples.pending)
        assertEquals(1_381L, samples.offset(1_250L))
    }

    @Test
    fun ordinaryLatencyAndIneligibleRoutesDoNotWaitForConfirmation() {
        val samples = SourceAlignment.Check()
        samples.accept(1_000L, 5_075L, 5_000L, output)
        assertEquals(false, samples.pending)
        samples.accept(1_150L, 6_550L, 5_150L, output)
        assertEquals(true, samples.pending)
        samples.reset()
        assertEquals(false, samples.pending)
        assertEquals(0L, samples.offset(1_180L))
    }

    @Test
    fun aSingleLateGapNeedsConfirmationEvenAfterTheInitialSeek() {
        val samples = SourceAlignment.Check()
        assertEquals(false, samples.confirming)
        samples.accept(553L, 16_734L, 14_880L, output)
        assertEquals(true, samples.confirming)
        assertEquals(0L, samples.offset(700L))
        samples.accept(808L, 16_989L, 15_135L, output)
        assertEquals(false, samples.confirming)
        assertEquals(1_854L, samples.offset(809L))
        samples.accept(900L, 17_081L, 15_227L, Any())
        assertEquals(true, samples.confirming)
        samples.reset()
        assertEquals(false, samples.confirming)
    }

    @Test
    fun accountsForLargeMixerGapOnlyWhenBothClocksAdvance() {
        val samples = SourceAlignment.Check()
        samples.accept(1_048_669L, 16_213L, 13_546L, output)
        assertEquals(0L, samples.offset(1_048_880L))
        samples.accept(1_048_923L, 16_455L, 13_800L, output)
        assertEquals(2_655L, samples.offset(1_049_061L))
        assertEquals(0L, samples.offset(1_049_324L))
    }

    @Test
    fun ignoresNormalLatencyAndImplausibleOrReverseOffsets() {
        for (lag in listOf(-1500L, 0L, 98L, 324L, 699L, 4501L)) {
            assertEquals(0L, observed(lag).offset(756L))
        }
        for (lag in listOf(700L, 2200L, 4500L)) {
            assertEquals(lag, observed(lag).offset(756L))
        }
    }

    @Test
    fun rejectsBurstsAndExpiredSamples() {
        assertEquals(0L, observed(2000L, 54L).offset(554L))
        assertEquals(0L, observed(2000L, 601L).offset(1101L))
        assertEquals(0L, observed(2000L).offset(755L))
        assertEquals(0L, observed(2000L).offset(1157L))
        assertEquals(2000L, observed(2000L).offset(1156L))
    }

    @Test
    fun rejectsStoppedHeadFrozenClockAndDiscontinuities() {
        for ((head, position) in listOf(12256L to 10512L, 12512L to 10256L, 12800L to 10800L, 12495L to 12200L)) {
            val check = observed(2000L)
            check.accept(1012L, head, position, output)
            assertEquals(0L, check.offset(1020L))
        }
    }

    @Test
    fun discardsMeasurementsFromPreviousOutput() {
        val check = observed(2000L)
        check.accept(1012L, 12512L, 10512L, Any())
        assertEquals(0L, check.offset(1012L))
        check.reset()
        check.accept(1268L, 12768L, 10768L, output)
        assertEquals(0L, check.offset(1268L))
    }
}
