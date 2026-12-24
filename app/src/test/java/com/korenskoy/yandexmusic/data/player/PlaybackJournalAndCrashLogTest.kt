package com.korenskoy.yandexmusic.data.player

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.crash.CrashLog
import com.korenskoy.yandexmusic.presentation.main.components.journalText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.text.SimpleDateFormat
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PlaybackJournalAndCrashLogTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private var now = 1_780_000_000_000L

    private class MemoryStore(var text: String? = null) : JournalStore {
        override fun load(): String? = text
        override fun requestSave(urgent: Boolean, text: () -> String) {
            this.text = text()
        }
    }

    @Before
    fun setUp() {
        CrashLog.clear(app)
        CrashLog.nonFatalSink = null
        CrashLog.lastStopSummary = { null }
    }

    @After
    fun tearDown() {
        CrashLog.clear(app)
        CrashLog.nonFatalSink = null
        CrashLog.lastStopSummary = { null }
    }

    @Test
    fun newDiagnosticKindsAndExplicitStopAreRecordedAndShownInRecentForCrash() {
        val journal = PlaybackJournal(now = { now })
        journal.record(PlaybackJournal.Kind.FOCUS, detail = "CAN_DUCK · mode=NORMAL nav=true")
        now += 1_000L
        journal.record(PlaybackJournal.Kind.SERVICE, detail = "FGS promise ok")
        now += 1_000L
        journal.record(PlaybackJournal.Kind.SUPPRESSED, title = "Track", count = 1, detail = "TRANSIENT_AUDIO_FOCUS_LOSS")
        now += 1_000L
        journal.recordExplicitStop(StopCause.NO_PLUS, title = "Track", detail = "grace_expired")

        val recent = journal.recentForCrash()
        assertTrue(recent.contains("FOCUS"))
        assertTrue(recent.contains("SERVICE"))
        assertTrue(recent.contains("SUPPRESSED"))
        assertTrue(recent.contains("PAUSED"))
        assertTrue(recent.contains("NO_PLUS"))
        assertTrue(recent.contains("grace_expired"))
    }

    @Test
    fun crashLogDoesNotLabelWaveCountsAndLinkReasonsAsDurations() {
        val journal = PlaybackJournal(now = { now })
        journal.record(PlaybackJournal.Kind.WAVE_BATCH, valueMs = 5, count = 2)
        journal.record(PlaybackJournal.Kind.LINK_NONE, valueMs = LinkReason.NETWORK_GONE.ordinal.toLong())
        journal.record(PlaybackJournal.Kind.LINK_BACK, valueMs = LinkReason.NETWORK_BACK.ordinal.toLong())
        journal.record(PlaybackJournal.Kind.SLOW_START, valueMs = 1200)
        val recent = journal.recentForCrash()
        assertTrue(recent.contains("WAVE_BATCH offered=5 heard=2"))
        assertTrue(recent.contains("LINK_NONE NETWORK_GONE"))
        assertTrue(recent.contains("LINK_BACK NETWORK_BACK"))
        assertTrue(recent.contains("SLOW_START 1200 мс"))
    }

    @Test
    fun recentForCrashKeepsUpToThirtyEvents() {
        val journal = PlaybackJournal(now = { now })
        repeat(35) { idx ->
            now += 1_000L
            journal.record(PlaybackJournal.Kind.SERVICE, detail = "evt_$idx")
        }
        val lines = journal.recentForCrash().lines()
        assertEquals(30, lines.size)
        assertFalse(lines.first().contains("evt_4"))
        assertTrue(lines.first().contains("evt_5"))
        assertTrue(lines.last().contains("evt_34"))
    }

    @Test
    fun journalFormatIsBackwardCompatibleAcrossRestoresAndExportsWithSeconds() {
        val store = MemoryStore()
        val first = PlaybackJournal(now = { now }, store = store)
        first.record(PlaybackJournal.Kind.FOCUS, detail = "GAIN · mode=NORMAL")
        first.record(PlaybackJournal.Kind.NON_FATAL, detail = "MusicService: test")

        val restored = PlaybackJournal(now = { now + 5_000L }, store = store)
        val events = restored.state.value.events
        assertEquals(2, events.size)
        assertEquals(PlaybackJournal.Kind.FOCUS, events[0].kind)
        assertEquals(PlaybackJournal.Kind.NON_FATAL, events[1].kind)

        val exported = journalText(app.resources, restored.state.value, SimpleDateFormat("HH:mm:ss", Locale.US))
        assertTrue(exported.contains(Regex("\\d{2}:\\d{2}:\\d{2}")))
        assertTrue(exported.contains("GAIN · mode=NORMAL"))
        assertTrue(exported.contains("MusicService: test"))
    }

    @Test
    fun crashLogRecordIncludesServiceAndAudioModeAndNonFatalRedactsTokens() {
        val journal = PlaybackJournal(now = { now })
        CrashLog.nonFatalSink = { tag, summary ->
            journal.record(PlaybackJournal.Kind.NON_FATAL, detail = "$tag: $summary")
        }
        CrashLog.lastStopSummary = { StopCause.NO_PLUS.name }
        AppPresence.playerServiceRunning = true
        AppPresence.foregroundPromiseActive = true

        CrashLog.recordNonFatal("Sync", RuntimeException("Auth failed OAuth y0_secret_token_123"))
        val nonFatal = journal.state.value.events.last()
        assertEquals(PlaybackJournal.Kind.NON_FATAL, nonFatal.kind)
        assertFalse(nonFatal.detail.orEmpty().contains("y0_secret_token_123"))
        assertTrue(nonFatal.detail.orEmpty().contains("OAuth ***"))

        CrashLog.record(app, Thread.currentThread(), IllegalStateException("Test crash"))
        val full = CrashLog.fullText(app)
        assertTrue(full.contains("Сервис: running=true, fgsPromise=true"))
        assertTrue(full.contains("Режим звука:"))
        assertTrue(full.contains("Последняя пауза: NO_PLUS"))
    }
}
