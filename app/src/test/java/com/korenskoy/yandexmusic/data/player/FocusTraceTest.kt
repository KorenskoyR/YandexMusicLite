package com.korenskoy.yandexmusic.data.player

import org.junit.Assert.*
import org.junit.Test

class FocusTraceTest {
    private var time = 3_600_001L
    private var wall = time
    private val trace = FocusTrace({ wall }, { time }) {}
    private val frame = FocusFrame(
        want = true, running = true, ready = true, state = 3, position = 42_000, suppression = 0,
        volume = 99, duck = 100, stream = 12, maxStream = 15, mode = 0, sco = false,
        waitingNetwork = false, outputs = 2, slot = 1, moved = true
    )

    @Test
    fun twoPausesSharingATimestampCannotTradeAttributions() {
        val journal = PlaybackJournal({ time })
        fun pause(): PlaybackJournal.PauseTicket {
            val ticket = journal.expectPause(StopCause.FOCUS_TRANSIENT)
            journal.onPaused("same")
            return ticket
        }
        val first = pause()
        journal.onPlaying("same")
        val second = pause()
        time += 700
        journal.amendPause(first, "assistant")
        journal.amendPause(first, "overwrite")
        journal.amendPause(second, "app")
        val pauses = journal.state.value.events.filter { it.kind == PlaybackJournal.Kind.PAUSED }
        assertEquals(listOf("assistant", "app"), pauses.map { it.detail })
    }

    @Test
    fun missingCancelledOutputExpiredAndClearedEventsIgnoreLateCallbacks() {
        val journal = PlaybackJournal({ time })
        val cancelled = journal.expectPause(StopCause.FOCUS_TRANSIENT)
        val output = journal.expectPause(StopCause.FOCUS_LOST)
        journal.onPaused(null, outputGone = true)
        val expired = journal.expectPause(StopCause.FOCUS_LOST)
        time += PlaybackJournal.EXPECT_MS + 1
        journal.onPaused(null)
        val old = journal.expectPause(StopCause.FOCUS_LOST)
        journal.onPaused(null)
        time += 9_000
        for (ticket in listOf(cancelled, output, expired, old)) journal.amendPause(ticket, "wrong")
        assertTrue(journal.state.value.events.all { it.detail == null })
        val cleared = journal.expectPause(StopCause.FOCUS_LOST)
        journal.onPaused(null)
        journal.clear()
        journal.expectPause(StopCause.FOCUS_LOST)
        journal.onPaused(null)
        journal.amendPause(cleared, "wrong")
        assertNull(journal.state.value.events.single().detail)
    }

    @Test
    fun noEpisodeForOrdinaryPlaybackAndNoMetadataInRestoredReport() {
        val journal = PlaybackJournal({ time })
        val events = journal.focusTrace
        events.signal(FocusEvent.REQUEST, frame, 1)
        events.note(FocusEvent.PREPARE)
        events.note(FocusEvent.TRACK)
        assertTrue(journal.focusReport().isEmpty())
        events.signal(FocusEvent.TRANSIENT, frame)
        journal.expectPause(StopCause.USER_DEVICE, "app.private.name")
        journal.onPaused("Private title")
        val report = journal.focusReport()
        assertFalse(report.contains("Private"))
        assertFalse(report.contains("app.private"))
        assertTrue(report.contains("pos=42000"))
        val file = journal.encode()
        val store = object : JournalStore {
            override fun load() = file
            override fun requestSave(urgent: Boolean, text: () -> String) = Unit
        }
        val restored = PlaybackJournal({ time }, store)
        assertEquals(report, restored.focusReport())
        restored.focusTrace.note(FocusEvent.READY)
        assertEquals(report, restored.focusReport())
        restored.clear()
        assertEquals("", restored.focusReport())
        assertFalse(restored.encode().contains("F1\t"))
    }

    @Test
    fun noGainAfterPermanentLossIsExpectedAndCannotTriggerOldProbe() {
        trace.signal(FocusEvent.TRANSIENT, frame)
        trace.signal(FocusEvent.GAIN)
        val token = requireNotNull(trace.start(frame))
        time += 200
        trace.signal(FocusEvent.LOSS, frame)
        trace.decision(FocusDecision.PERMANENT_LOSS)
        trace.check(token, frame, final = true)
        val report = trace.report()
        assertFalse(report.contains("CHECK"))
        assertFalse(report.contains("STILL"))
        assertTrue(report.lines()[1].contains("автовозврата не будет"))
    }

    @Test
    fun twoCallsWithOppositeRouteOrderAreTwoIndependentEpisodes() {
        trace.signal(FocusEvent.TRANSIENT, frame)
        time += 5
        trace.signal(FocusEvent.CALL_OBSERVED)
        trace.signal(FocusEvent.GAIN)
        trace.decision(FocusDecision.WAIT_CALL_END)
        trace.signal(FocusEvent.CALL_END)
        trace.decision(FocusDecision.RESUME)
        time += 20
        trace.signal(FocusEvent.CALL_OBSERVED, frame)
        trace.signal(FocusEvent.TRANSIENT)
        trace.signal(FocusEvent.CALL_END)
        trace.decision(FocusDecision.WAIT_FOCUS)
        trace.signal(FocusEvent.GAIN)
        trace.decision(FocusDecision.RESUME)
        val block = trace.report().split("Эпизод №")
        assertEquals(3, block.size)
        assertTrue(block[1].contains("WAIT_FOCUS"))
        assertTrue(block[2].contains("WAIT_CALL_END"))
        assertTrue(block[2].contains("+5 мс"))
    }

    @Test
    fun bufferedPlayerCanRecoverAfterBothProbesWithoutInventingMotion() {
        trace.signal(FocusEvent.TRANSIENT)
        trace.signal(FocusEvent.GAIN)
        val waiting = frame.copy(state = 2, running = false, moved = false, waitingNetwork = true)
        val ticket = requireNotNull(trace.start(waiting))
        time += 1_000
        trace.check(ticket, waiting, false)
        time += 2_000
        trace.check(ticket, waiting, true)
        assertEquals(2, trace.report().lines().count { " STILL " in it })
        assertTrue(trace.report().contains("waitNet=1"))
        trace.position(1, 142, time)
        trace.position(1, 142, time + 100)
        assertFalse(trace.report().contains(" MOVING "))
        time += 400
        trace.position(1, 321, time)
        assertTrue(trace.report().contains(" MOVING "))
        assertTrue(trace.movedRecently(1))
        assertFalse(trace.movedRecently(0))
    }

    @Test
    fun seekSwapNewCommandAndClearNeverCountAsProgressOrResurrectAnOldProbe() {
        for (event in listOf(FocusEvent.SWITCH, FocusEvent.TRACK, FocusEvent.PAUSE, FocusEvent.DISCONTINUITY, FocusEvent.ENDED)) {
            trace.signal(FocusEvent.LOSS)
            val token = requireNotNull(trace.start(frame))
            trace.position(0, 0, time)
            trace.note(event)
            trace.position(0, 99_000, time + 100)
            assertFalse(trace.matches(token))
            trace.check(token, frame, final = false)
            assertFalse(trace.report().contains(" MOVING "))
            assertFalse(trace.report().contains(" CHECK "))
        }
        val token = requireNotNull(trace.start(frame))
        trace.clear()
        trace.check(token, frame, final = true)
        assertEquals("", trace.report())
    }

    @Test
    fun boundedStorageSurvivesTruncationAndRejectsInjectedStrings() {
        repeat(13) {
            time += 100
            wall += 100
            trace.signal(FocusEvent.LOSS, frame)
            repeat(80) { i -> trace.note(FocusEvent.ERROR, i) }
        }
        val text = trace.encode()
        assertTrue(text.toByteArray().size <= 64 * 1024)
        assertTrue(trace.report().toByteArray().size <= 64 * 1024)
        assertEquals(10, text.lines().count { it.startsWith("F1\t") })
        assertTrue(trace.report().contains("Пропущено событий"))
        val lines = text.trimEnd().lines()
        val restored = FocusTrace({ wall }, { time }) {}
        restored.restore(lines + listOf(lines.last().dropLast(1), lines.first().replace("LOSS", "private.example")))
        assertEquals(trace.report(), restored.report())
        restored.clear()
        restored.restore(listOf(lines.first().dropLast(1), lines.first().replace("ERROR", "private.example")))
        assertTrue(restored.report().isEmpty())
    }

    @Test
    fun wallClockAdjustmentNeverChangesElapsedTimesOrRestartsOldEpisode() {
        trace.signal(FocusEvent.DUCK, frame)
        wall -= 7_200_000
        time += 1_345
        trace.signal(FocusEvent.GAIN)
        assertTrue(trace.report().contains("+1345 мс"))
        time += 65_000
        assertNull(trace.start(frame))
        time += PlaybackJournal.WINDOW_MS
        assertTrue(trace.report().isEmpty())
    }

    @Test
    fun summaryRetainsExplicitCancellationAndDoesNotCreditMotionAfterNext() {
        trace.signal(FocusEvent.TRANSIENT)
        trace.decision(FocusDecision.LISTENER_CANCELLED)
        trace.note(FocusEvent.NEXT)
        trace.note(FocusEvent.SWITCH)
        trace.start(frame, observed = true)
        trace.position(0, 100, time)
        trace.position(0, 200, time + 100)
        val report = trace.report()
        assertTrue(" MOVING " in report)
        assertTrue("отменила" in report.lines()[1])
        assertFalse("Позиция растёт" in report.lines()[1])
    }

    @Test
    fun systemMuteAndSleepDoNotLeakADelayedStartIntoTheNextEpisode() {
        trace.signal(FocusEvent.MUTE)
        trace.signal(FocusEvent.UNMUTE)
        val old = requireNotNull(trace.start(frame))
        trace.signal(FocusEvent.SLEEP)
        trace.check(old, frame, final = false)
        val text = trace.report()
        assertFalse(" CHECK " in text)
        assertTrue("SLEEP" in text.lines()[1])
        assertTrue(" UNMUTE " in text)
    }

    @Test
    fun noisyDeviceRetainsTriggersAndKeepsReportBelow64KiB() {
        repeat(15) {
            trace.signal(FocusEvent.DUCK, frame)
            trace.decision(FocusDecision.DUCK)
            repeat(40) { i ->
                time++
                trace.signal(FocusEvent.LEVEL, frame.copy(volume = i))
            }
            trace.signal(FocusEvent.GAIN)
        }
        val text = trace.report()
        assertTrue(text.toByteArray().size <= 64 * 1024)
        assertEquals(10, text.lines().count { it.startsWith("Эпизод №") })
        assertEquals(10, text.lines().count { " GAIN " in it })
    }

    @Test
    fun promptBeforeTransientIsOneEpisodeAndNextPromptStandsAlone() {
        trace.signal(FocusEvent.ASSISTANT_AUDIO, frame)
        trace.signal(FocusEvent.TRANSIENT, frame)
        trace.signal(FocusEvent.AUDIO_END, frame)
        trace.signal(FocusEvent.GAIN, frame)
        trace.signal(FocusEvent.NAV_AUDIO, frame)
        trace.signal(FocusEvent.NAV_END, frame)
        val episodes = trace.report().split("Эпизод №").drop(1)
        assertEquals(2, episodes.size)
        assertTrue(" NAV_AUDIO " in episodes.first() && " DUCK " !in episodes.first())
        assertTrue(" TRANSIENT " in episodes.last() && " ASSISTANT_AUDIO " in episodes.last())
    }

    @Test
    fun delayedStartAndRefusalCanBeDistinguishedFromACommandThatDidNotMove() {
        trace.signal(FocusEvent.REQUEST, frame, 0)
        trace.decision(FocusDecision.REQUEST_DENIED)
        trace.signal(FocusEvent.REQUEST, frame, 2)
        trace.decision(FocusDecision.REQUEST_DELAYED)
        val episodes = trace.report().split("Эпизод №").drop(1)
        assertEquals(2, episodes.size)
        assertTrue("DELAYED" in episodes.first() && "FAILED" in episodes.last())
        assertTrue(episodes.none { " PLAY " in it || " STILL " in it })
    }

    @Test
    fun positionCanHoldAfterInitialProgressWithFreshAudioBuffers() {
        trace.signal(FocusEvent.TRANSIENT, frame)
        trace.signal(FocusEvent.GAIN)
        val token = requireNotNull(trace.start(frame))
        trace.position(1, 0, time)
        time += 200
        trace.position(1, 150, time)
        time += 800
        trace.check(token, frame.copy(position = 900, feedAgeMs = 7), false)
        time += 2_000
        trace.check(token, frame.copy(position = 1_500, moved = false, feedAgeMs = 13), true)
        val text = trace.report()
        assertTrue("сначала позиция росла" in text.lines()[1])
        assertTrue(" STILL " in text && "feedAgeMs=13" in text)
        val restored = FocusTrace({ wall }, { time }) {}
        restored.restore(trace.encode().lines())
        assertEquals(text, restored.report())
    }
}
