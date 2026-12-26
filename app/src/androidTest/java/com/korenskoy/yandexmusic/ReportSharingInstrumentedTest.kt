package com.korenskoy.yandexmusic

import android.content.ContextWrapper
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.presentation.crash.CrashLogViewModel
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReportSharingInstrumentedTest {
    @Suppress("DEPRECATION")
    @Test fun chooserGrantsOnlyTheRedactedAttachment() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val intents = LinkedBlockingQueue<Intent>()
        val context = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) {
                intents.add(intent)
            }
        }
        val report = File(app.filesDir, "crashes/crash_1770000000000.txt")
        check(!report.exists())
        report.parentFile!!.mkdirs()
        report.writeText("test report\nAuthorization: Bearer syntheticMarker")
        try {
            instrumentation.runOnMainSync { CrashLogViewModel(context).send() }
            val shown = checkNotNull(intents.poll(15, TimeUnit.SECONDS))
            val send = checkNotNull(shown.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))
            assertEquals(Intent.ACTION_SEND, send.action)
            assertFalse(send.getStringExtra(Intent.EXTRA_TEXT)!!.contains("syntheticMarker"))
            assertEquals(1, send.clipData!!.itemCount)
            val uri = send.clipData!!.getItemAt(0).uri
            assertEquals(uri, shown.clipData!!.getItemAt(0).uri)
            assertTrue(uri.path!!.startsWith("/reports/"))
            assertEquals(0, send.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            val text = app.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }
            assertTrue(text.contains("test report"))
            assertFalse(text.contains("syntheticMarker"))
            assertEquals(1, shown.clipData!!.itemCount)
            assertEquals(uri, send.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM))
            assertFalse(uri.path!!.contains("updates"))
            check(File(app.cacheDir, "reports/" + uri.lastPathSegment).delete())
        } finally {
            report.delete()
        }
    }
}
