package com.korenskoy.yandexmusic

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.updater.InstallState
import com.korenskoy.yandexmusic.data.updater.SessionInstaller
import com.korenskoy.yandexmusic.data.updater.UpdateAccess
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Disposable emulator only. The receiver talks to the real singleton, which has no matching session.
 * The isolated installer therefore sees no callback, just like a unit that lost its confirmation.
 * No confirmation, chooser, permission change, or second installation is requested.
 */
@RunWith(AndroidJUnit4::class)
class GeelyUpdateInstrumentedTest {
    @Test
    fun lostCallbackAllowsManualReservationOnlyAfterTheWaitingSessionDisappears() = runBlocking {
        assumeTrue(Build.HARDWARE in setOf("ranchu", "goldfish") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pm = context.packageManager
        assumeTrue("Run after granting install permission on a disposable emulator", pm.canRequestPackageInstalls())
        val sessions = pm.packageInstaller
        val production = EntryPointAccessors.fromApplication(context.applicationContext, UpdateAccess::class.java).installer()
        assertFalse(production.busy)
        assertTrue("A separate empty emulator is required", sessions.mySessions.isEmpty())
        val installer = SessionInstaller(context)
        val prefs = context.getSharedPreferences(SessionInstaller.INSTALL_PREFS, Context.MODE_PRIVATE)
        val key = SessionInstaller.KEY_OUR_INSTALL_AT_MS
        val previous = if (prefs.contains(key)) prefs.getLong(key, 0) else null
        val apk = File.createTempFile("geely-session", ".apk", context.cacheDir)
        try {
            File(context.packageCodePath).copyTo(apk, overwrite = true)
            installer.install(apk).getOrThrow()
            val attempt = installer.attempt()
            assertEquals(InstallState.Started, attempt.state)
            val id = attempt.sessionId
            assertTrue(id >= 0)
            val deadline = SystemClock.elapsedRealtime() + 15_000
            // On API 37 the session can briefly be inactive before Android has even processed commit.
            var idleProgress: Float? = null
            var idle = false
            while (SystemClock.elapsedRealtime() < deadline && !idle) {
                val info = requireNotNull(sessions.getSessionInfo(id))
                val committed = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || info.isCommitted
                val sample = info.progress.takeIf { committed && !info.isActive }
                idle = sample != null && sample == idleProgress
                idleProgress = sample
                if (!idle) SystemClock.sleep(80)
            }
            assertTrue("Android never reached an idle committed session", idle)
            assertFalse("Expected an idle confirmation", requireNotNull(sessions.getSessionInfo(id)).isActive)
            assertFalse(production.busy)
            withContext(Dispatchers.Main) {
                fun describe() = runCatching {
                    val info = sessions.getSessionInfo(id)
                    val committed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info?.isCommitted else null
                    "active=${info?.isActive} committed=$committed progress=${info?.progress} sessions=${sessions.mySessions.size} state=${installer.state.value}"
                }.getOrElse { "query=${it.javaClass.simpleName}" }
                val before = describe()
                val started = SystemClock.elapsedRealtime()
                val ready = installer.reserveManualInstall(attempt)
                val details = "before ($before), after (${describe()}), elapsed ${SystemClock.elapsedRealtime() - started} ms"
                Log.i("GeelySessionTest", details)
                assertTrue(details, ready)
                assertFalse(installer.reserveManualInstall(attempt))
                assertNull(sessions.getSessionInfo(id))
                assertTrue(installer.busy)
                installer.onStatus(
                    Intent(SessionInstaller.ACTION_STATUS)
                        .putExtra(PackageInstaller.EXTRA_SESSION_ID, id)
                        .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_ABORTED)
                )
                assertNull(installer.state.value)
                installer.manualInstallReturned()
                assertFalse(installer.busy)
            }
            assertTrue(sessions.mySessions.isEmpty())
        } finally {
            installer.manualInstallReturned()
            installer.reset()
            val edit = prefs.edit()
            if (previous == null) edit.remove(key) else edit.putLong(key, previous)
            edit.commit()
            apk.delete()
        }
    }
}
