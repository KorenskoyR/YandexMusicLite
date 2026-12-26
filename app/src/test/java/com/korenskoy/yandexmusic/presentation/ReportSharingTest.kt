package com.korenskoy.yandexmusic.presentation

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.presentation.crash.CrashLogViewModel
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReportSharingTest {
    @Test fun failedChooserLeavesClipboardAlone() = share(fail = true)
    @Test fun unselectedChooserLeavesClipboardAloneAndRedactsSummary() = share(fail = false)

    private fun share(fail: Boolean) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("before", "unchanged"))
        var chooser: Intent? = null
        val context = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) {
                chooser = intent
                if (fail) throw ActivityNotFoundException()
            }
        }
        val report = File(app.filesDir, "crashes/crash_123.txt")
        report.parentFile!!.mkdirs()
        report.writeText("test report\nAuthorization: Bearer syntheticMarker")
        val vm = CrashLogViewModel(context)
        vm.send()
        val main = shadowOf(Looper.getMainLooper())
        val deadline = System.nanoTime() + 10_000_000_000L
        while (chooser == null && System.nanoTime() < deadline) {
            main.idle()
            Thread.sleep(5)
        }
        val shown = checkNotNull(chooser)
        assertEquals("unchanged", clipboard.primaryClip!!.getItemAt(0).text)
        if (!fail) {
            val send = checkNotNull(shown.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
            assertEquals(Intent.ACTION_SEND, send.action)
            assertFalse(send.getStringExtra(Intent.EXTRA_TEXT)!!.contains("syntheticMarker"))
        }
    }
}
