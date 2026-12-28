package com.korenskoy.yandexmusic.presentation.main

import com.korenskoy.yandexmusic.data.player.FocusEvent
import com.korenskoy.yandexmusic.data.player.PlaybackJournal
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class JournalExportsTest {
    @get:Rule val folder = TemporaryFolder()
    private val exports = JournalExports()
    private val legacy = "Журнал воспроизведения\nОстановок: 2\n\nСобытие\n\nУстройство\nРежим аудио: NORMAL"

    private suspend fun send(ordinary: String = legacy, focus: String = ""): Pair<String, File> {
        var result: Pair<String, File>? = null
        exports.share(exports.current, { folder.root }, ordinary, focus) { message, file ->
            result = message to requireNotNull(file)
            true
        }
        return requireNotNull(result)
    }

    @Test fun focusSummaryLeadsMessageAndAllEpisodesPrecedeOriginalReport() = runBlocking {
        val headline = "Аудиофокус\nПоследнее прерывание: возврат подтверждён"
        val focus = headline + "\n" + "Детали нового эпизода\n".repeat(900) + "Старый эпизод"
        val (message, attachment) = send(focus = focus)
        assertEquals("$headline\n\n$legacy", message)
        assertEquals("$focus\n\n$legacy", attachment.readText())
        assertEquals("playback_journal.txt", attachment.name)
    }

    @Test fun realTraceAndOrdinaryTrackMetadataStayInSeparateBlocksAndClearTogether() = runBlocking {
        val journal = PlaybackJournal()
        journal.focusTrace.signal(FocusEvent.LOSS)
        journal.focusTrace.signal(FocusEvent.MUTE)
        val ordinary = "$legacy\nНазвание трека: syntheticTrack"
        val (message, file) = send(ordinary, journal.focusReport())
        val focus = file.readText().substringBefore("\n\n$ordinary")
        assertEquals(journal.focusReport(), focus)
        assertFalse(focus.contains("syntheticTrack"))
        assertTrue(focus.lines()[1].contains("MUTE"))
        assertEquals(focus.lines().take(2).joinToString("\n") + "\n\n$ordinary", message)
        exports.clear(journal::clear)
        exports.removeCleared { folder.root }
        assertEquals("", journal.focusReport())
        assertFalse(file.exists())
    }

    @Test fun noFocusReportLeavesTheOldFormatAlone() = runBlocking {
        for (focus in listOf("", "  \n")) {
            val (message, attachment) = send(focus = focus)
            assertEquals(legacy, message)
            assertEquals(legacy, attachment.readText())
        }
    }

    @Test fun messageKeepsOrdinarySummaryAndDoesNotSplitEmojiAtBinderLimit() = runBlocking {
        val prefix = "Фокус\nПоследний эпизод"
        val ordinary = legacy.padEnd(3_499 - prefix.length - 2, 'я') + "🎧" + "Далее".repeat(999)
        val (message, file) = send(ordinary, prefix + "\nДетали")
        assertTrue(message.startsWith("$prefix\n\n$legacy"))
        assertEquals(3_499, message.length)
        assertFalse(message.last().isHighSurrogate())
        assertTrue(file.readText().endsWith(ordinary))
    }

    @Test fun noStorageStillDeliversTheSummaryOnce() = runBlocking {
        var sends = 0
        exports.share(exports.current, { throw IOException() }, legacy, "Фокус\nИтог\nДетали") { message, file ->
            sends++
            assertNull(file)
            assertEquals("Фокус\nИтог\n\n$legacy", message)
            true
        }
        assertEquals(1, sends)
    }

    @Test fun clearingRemovesOldAndNewExportsWithoutTouchingOtherFiles() = runBlocking {
        val updates = folder.newFolder("updates")
        val apk = File(updates, "update.apk").apply { writeText("APK") }
        val crash = File(updates, "crash_report.txt").apply { writeText("Отчёт сбоя") }
        val other = File(folder.root, "playback_journal.txt").apply { writeText("Другой файл") }
        val current = send().second
        val old = File(updates, "playback_journal.txt").apply { writeText("Прежний отчёт") }
        assertTrue(current.isFile)
        assertTrue(old.isFile)
        var cleared = false
        exports.clear { cleared = true }
        assertTrue(cleared)
        exports.removeCleared { folder.root }
        assertFalse(old.exists())
        assertFalse(current.exists())
        assertEquals("APK", apk.readText())
        assertEquals("Отчёт сбоя", crash.readText())
        assertEquals("Другой файл", other.readText())
    }

    @Test fun delayedShareCannotRestoreClearedJournalOrOpenChooser() = runBlocking {
        val stale = exports.current
        exports.clear {}
        exports.removeCleared { folder.root }
        exports.share(stale, { folder.root }, legacy, "Фокус\nУстаревший итог") { _, _ ->
            throw AssertionError("Offered stale report")
        }
        assertFalse(folder.root.walk().any { it.isFile })
    }

    @Test fun laterCleanupCannotDeleteAPostClearReport() = runBlocking {
        val before = send("Прежняя запись").second
        exports.clear {}
        val after = send("Новая запись").second
        exports.removeCleared { folder.root }
        assertFalse(before.exists())
        assertEquals("Новая запись", after.readText())
    }

    @Test fun clearDuringDeliveryInvalidatesFileBeforeANewRequest() = runBlocking {
        val ready = CompletableDeferred<File>()
        val resume = CompletableDeferred<Unit>()
        val old = exports.current
        val inFlight = async {
            exports.share(old, { folder.root }, legacy, "") { _, file ->
                ready.complete(requireNotNull(file))
                resume.await()
                old === exports.current
            }
        }
        val before = ready.await()
        exports.clear {}
        val cleanup = async { exports.removeCleared { folder.root } }
        resume.complete(Unit)
        inFlight.await()
        cleanup.await()
        assertFalse(before.exists())
        assertEquals("Новая запись", send("Новая запись").second.readText())
    }

    @Test fun concurrentSharesDoNotReuseOneUriAndExportsStayBounded() = runBlocking {
        val (one, two) = listOf("Один", "Два").map { async(Dispatchers.IO) { send(it).second } }.awaitAll()
        assertNotEquals(one, two)
        assertEquals("Один", one.readText())
        assertEquals("Два", two.readText())
        repeat(13) { send("Запись $it") }
        assertTrue(folder.root.walk().count { it.isFile } <= 10)
    }

    @Test fun failedClearIsRetriedBeforeWritingTheNextExport() = runBlocking {
        val old = send("Прежняя запись").second
        exports.clear {}
        exports.removeCleared { throw IOException() }
        val fresh = send("Новая запись").second
        assertFalse(old.exists())
        assertEquals("Новая запись", fresh.readText())
    }

    @Test fun reportReadFromPreviousProcessAndLegacyFileAreRemovedEvenWithoutANewShare() = runBlocking {
        val report = send().second
        val old = File(folder.root, "updates/playback_journal.txt").apply { writeText(legacy) }
        val restarted = JournalExports()
        restarted.clear {}
        restarted.removeCleared { folder.root }
        assertFalse(report.exists())
        assertFalse(old.exists())
    }

    @Test fun unavailableChooserDoesNotLeaveAnAttachment() = runBlocking {
        exports.share(exports.current, { folder.root }, legacy, "") { _, file ->
            assertTrue(requireNotNull(file).exists())
            false
        }
        assertFalse(folder.root.walk().any { it.isFile })
    }
}
