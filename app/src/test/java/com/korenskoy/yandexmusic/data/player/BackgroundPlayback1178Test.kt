package com.korenskoy.yandexmusic.data.player

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.PowerManager
import android.provider.Settings
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BackgroundPlayback1178Test {
    private val app get() = RuntimeEnvironment.getApplication()
    private val power get() = shadowOf(app.getSystemService(Context.POWER_SERVICE) as PowerManager)
    private val processes get() = shadowOf(app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)

    @Test
    fun ordinaryBatteryOptimizationIsNotABackgroundRestriction() {
        for (exempt in listOf(false, true)) {
            power.setIgnoringBatteryOptimizations(app.packageName, exempt)
            processes.setBackgroundRestricted(false)
            assertFalse(BackgroundWork.restricted(app))
            processes.setBackgroundRestricted(true)
            assertTrue(BackgroundWork.restricted(app))
        }
    }

    @Test
    fun openingSettingsDoesNotPromptForABatteryExemption() {
        power.setIgnoringBatteryOptimizations(app.packageName, false)
        processes.setBackgroundRestricted(false)
        val intent = BackgroundWork.settingsIntent(app)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
        assertEquals("package:${app.packageName}", intent.dataString)
    }

    @Test
    fun requestedPlaybackCannotStandInForAMissingPhysicalLock() {
        val noPowerManager = object : ContextWrapper(app) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.POWER_SERVICE) null else super.getSystemService(name)
        }
        val helper = PlaybackWakeLockHelper(noPowerManager)
        helper.setPlaying(true)
        helper.refreshPlaybackLock()
        assertFalse(helper.isPlaybackWakeLockHeld())
        helper.release()
    }

    @Test
    fun externalLockLossIsObservableAndRenewalRequiresActivePlayback() {
        val helper = PlaybackWakeLockHelper(app)
        try {
            helper.setPlaying(true)
            val actual = requireNotNull(ShadowPowerManager.getLatestWakeLock())
            assertTrue(actual.isHeld)
            actual.release()
            assertFalse(helper.isPlaybackWakeLockHeld())
            helper.refreshPlaybackLock()
            assertTrue(actual.isHeld)
            helper.setPlaying(false)
            helper.refreshPlaybackLock()
            assertFalse(actual.isHeld)
        } finally {
            helper.release()
        }
    }

    @Test
    fun tenMinuteRefreshUsesABoundedLockAndPauseReleasesIt() {
        val helper = PlaybackWakeLockHelper(app)
        try {
            helper.setPlaying(true)
            val actual = requireNotNull(ShadowPowerManager.getLatestWakeLock())
            repeat(12) {
                ShadowSystemClock.advanceBy(10, TimeUnit.MINUTES)
                assertTrue(actual.isHeld)
                helper.refreshPlaybackLock()
            }
            helper.setPlaying(false)
            assertFalse(actual.isHeld)
            helper.setPlaying(true)
            ShadowSystemClock.advanceBy(31, TimeUnit.MINUTES)
            assertFalse(actual.isHeld)
            assertFalse(helper.isPlaybackWakeLockHeld())
        } finally {
            helper.release()
        }
    }
}
