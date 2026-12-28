package com.korenskoy.yandexmusic.presentation.main

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class JournalShareIntentTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val message = "Аудиофокус\nПоследнее прерывание\n\nЖурнал"

    // Robolectric creates a different cacheDir per test, but AndroidX caches roots by authority.
    // Reattach the provider from the manifest to refresh only this authority, also on teardown.
    @Before
    @After
    fun attachToCurrentSandbox() {
        val authority = "${app.packageName}.update_provider"
        val provider = requireNotNull(app.packageManager.resolveContentProvider(authority, PackageManager.GET_META_DATA))
        FileProvider().attachInfo(app, provider)
    }

    // FileProvider compares against the configured canonical root followed by a literal '/'.
    // On Windows Robolectric uses '\\' for descendants, unlike Android. Keep the actual root
    // resolved from the manifest and represent only its child path using Android separators.
    private fun androidFile(file: File): File {
        if (File.separatorChar == '/') return file
        val root = File(app.cacheDir, "updates").canonicalFile
        val child = file.canonicalFile.relativeTo(root)
        require(!child.startsWith(".."))
        return object : File(file.path) {
            override fun getCanonicalPath() = root.path + "/" + child.invariantSeparatorsPath
        }
    }

    @Test fun chooserGrantsReadOnlyAccessToOneAttachment() {
        val dir = File(app.cacheDir, "updates/playback-journals/test").apply { mkdirs() }
        val file = androidFile(File(dir, "playback_journal.txt").apply { writeText("Полный отчёт") })
        val expected = FileProvider.getUriForFile(app, "${app.packageName}.update_provider", file)
        val chooser = journalChooser(app, message, file)
        val send = requireNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("text/plain", send.type)
        assertEquals(message, send.getStringExtra(Intent.EXTRA_TEXT))
        val uri = requireNotNull(send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        assertEquals(expected, uri)
        assertEquals("${app.packageName}.update_provider", uri.authority)
        assertEquals(listOf("updates", "playback-journals", "test", "playback_journal.txt"), uri.pathSegments)
        for (intent in listOf(chooser, send)) {
            assertEquals(1, intent.clipData?.itemCount)
            assertEquals(uri, intent.clipData?.getItemAt(0)?.uri)
            assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertEquals(0, intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
    }

    @Test fun missingAttachmentHasNoUriOrGrants() {
        val chooser = journalChooser(app, message, null)
        val send = requireNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(message, send.getStringExtra(Intent.EXTRA_TEXT))
        assertFalse(send.hasExtra(Intent.EXTRA_STREAM))
        assertNull(send.clipData)
        assertEquals(0, send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    @Test fun failedChooserDoesNotPutDiagnosticsOnClipboard() {
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("before", "unchanged"))
        val context = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) {
                throw ActivityNotFoundException()
            }
        }
        assertFalse(openJournalChooser(context, journalChooser(context, message, null)))
        assertEquals("unchanged", clipboard.primaryClip?.getItemAt(0)?.text)
    }
}
