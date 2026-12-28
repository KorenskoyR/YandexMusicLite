package com.korenskoy.yandexmusic

import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.player.FocusEvent
import com.korenskoy.yandexmusic.data.player.PlaybackJournal
import com.korenskoy.yandexmusic.presentation.main.JournalExports
import com.korenskoy.yandexmusic.presentation.main.journalChooser
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/** Real Android FileProvider and synthetic data only. The chooser intent is inspected, never launched. */
@RunWith(AndroidJUnit4::class)
class JournalShareInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val authority = "${context.packageName}.update_provider"

    private fun read(uri: Uri): String = requireNotNull(context.contentResolver.openInputStream(uri))
        .bufferedReader(Charsets.UTF_8).use { it.readText() }

    private fun assertGone(uri: Uri) {
        try {
            read(uri)
            fail("A cleared report is still readable")
        } catch (_: FileNotFoundException) {
            // Expected even for the application owning this private provider.
        }
    }

    @Test
    fun fileProviderReadsOnlyTheRequestedSnapshotAndOldUrisStayGoneAfterClear() = runBlocking(Dispatchers.IO) {
        val updates = File(context.cacheDir, "updates").apply { mkdirs() }
        val cache = File(updates, "journal-test-${UUID.randomUUID()}")
        check(cache.canonicalFile.parentFile == updates.canonicalFile && cache.mkdir())
        try {
            val provider = requireNotNull(context.packageManager.resolveContentProvider(authority, 0))
            assertFalse(provider.exported)
            assertTrue(provider.grantUriPermissions)
            val exports = JournalExports()
            val journal = PlaybackJournal()
            suspend fun export(ordinary: String): Uri {
                var attached: Uri? = null
                val focus = journal.focusReport()
                exports.share(exports.current, { cache }, ordinary, focus) { message, file ->
                    val chooser = journalChooser(context, message, requireNotNull(file))
                    val send = requireNotNull(IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java))
                    assertEquals(Intent.ACTION_CHOOSER, chooser.action)
                    assertEquals(Intent.ACTION_SEND, send.action)
                    assertEquals("text/plain", send.type)
                    assertEquals(message, send.getStringExtra(Intent.EXTRA_TEXT))
                    assertTrue(message.length <= 3_500)
                    val summary = focus.lineSequence().take(2).joinToString("\n")
                    assertTrue(message.startsWith(if (focus.isEmpty()) ordinary else "$summary\n\nЖурнал"))
                    val uri = requireNotNull(IntentCompat.getParcelableExtra(send, Intent.EXTRA_STREAM, Uri::class.java))
                    assertEquals("content", uri.scheme)
                    assertEquals(authority, uri.authority)
                    assertEquals("playback_journal.txt", uri.lastPathSegment)
                    for (intent in listOf(chooser, send)) {
                        val clip = requireNotNull(intent.clipData)
                        assertEquals(1, clip.itemCount)
                        assertEquals(uri, clip.getItemAt(0).uri)
                        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
                        val extraGrants = Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
                        assertEquals(0, intent.flags and extraGrants)
                    }
                    assertEquals(if (focus.isEmpty()) ordinary else "$focus\n\n$ordinary", read(uri))
                    attached = uri
                    true
                }
                return requireNotNull(attached)
            }

            journal.focusTrace.signal(FocusEvent.LOSS)
            val first = export("Журнал 1\n" + "Запись 🎧\n".repeat(900))
            val original = read(first)
            journal.focusTrace.signal(FocusEvent.MUTE)
            val second = export("Журнал 2")
            assertNotEquals(first, second)
            assertEquals(original, read(first))
            val legacy = File(cache, "updates/playback_journal.txt").apply { writeText("Прежняя версия") }
            val oldUri = FileProvider.getUriForFile(context, authority, legacy)
            assertEquals("Прежняя версия", read(oldUri))
            exports.clear(journal::clear)
            exports.removeCleared { cache }
            val fresh = export("Журнал 3")
            assertEquals("Журнал 3", read(fresh))
            listOf(oldUri, first, second).forEach { assertGone(it) }
        } finally {
            check(cache.deleteRecursively())
        }
    }
}
