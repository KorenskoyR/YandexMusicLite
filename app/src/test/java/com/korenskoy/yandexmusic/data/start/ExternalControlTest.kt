package com.korenskoy.yandexmusic.data.start

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.ExternalControlActivity
import com.korenskoy.yandexmusic.ExternalControlReceiver
import com.korenskoy.yandexmusic.MainActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ExternalControlTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private var nowMs = 1_000L
    private val dispatched = mutableListOf<Pair<BackgroundStartMode, String>>()

    @Before
    fun setUp() {
        nowMs = 1_000L
        dispatched.clear()
        ExternalControlDispatcher.debounceClockMs = { nowMs }
        ExternalControlDispatcher.resetDebounceForTest()
        ExternalControlDispatcher.dispatchOverride = { _, mode, signal ->
            dispatched += mode to signal
        }
    }

    @After
    fun tearDown() {
        ExternalControlDispatcher.dispatchOverride = null
        ExternalControlDispatcher.resetDebounceForTest()
    }

    @Test
    fun actionDebouncerIsPerIdenticalActionWith1000msWindow() {
        var clock = 0L
        val debouncer = ActionDebouncer(windowMs = 1_000L) { clock }

        assertTrue(debouncer.tryAcquire("A"))
        clock = 999L
        assertFalse(debouncer.tryAcquire("A"))
        assertTrue("Different action must not be blocked", debouncer.tryAcquire("B"))
        clock = 1_000L
        assertTrue("Same action must be allowed at 1000 ms", debouncer.tryAcquire("A"))
        clock = 1_500L
        assertFalse(debouncer.tryAcquire("B"))
    }

    @Test
    fun receiverMapsThreeActionsAndIgnoresUnknown() {
        val receiver = ExternalControlReceiver()
        receiver.onReceive(app, Intent(ACTION_START_BACKGROUND))
        receiver.onReceive(app, Intent(ACTION_PLAY_BACKGROUND))
        receiver.onReceive(app, Intent(ACTION_START_WAVE_BACKGROUND))
        receiver.onReceive(app, Intent("com.example.UNKNOWN"))
        receiver.onReceive(app, Intent())

        assertEquals(
            listOf(
                BackgroundStartMode.IDLE to ACTION_START_BACKGROUND,
                BackgroundStartMode.PLAY_CONTINUE to ACTION_PLAY_BACKGROUND,
                BackgroundStartMode.PLAY_WAVE to ACTION_START_WAVE_BACKGROUND
            ),
            dispatched
        )
    }

    @Test
    fun receiverAndActivityShareDebouncePerAction() {
        val receiver = ExternalControlReceiver()
        receiver.onReceive(app, Intent(ACTION_PLAY_BACKGROUND))
        nowMs = 1_400L

        val controller = Robolectric.buildActivity(
            ExternalControlActivity::class.java,
            Intent(ACTION_PLAY_BACKGROUND)
        ).create()
        assertTrue("Translucent activity must finish immediately", controller.get().isFinishing)
        assertEquals(1, dispatched.size)

        // Different action succeeds within the same window
        val waveController = Robolectric.buildActivity(
            ExternalControlActivity::class.java,
            Intent(ACTION_START_WAVE_BACKGROUND)
        ).create()
        assertTrue(waveController.get().isFinishing)
        assertEquals(2, dispatched.size)
        assertEquals(BackgroundStartMode.PLAY_WAVE, dispatched[1].first)

        // Original action succeeds again after 1000 ms
        nowMs = 2_000L
        receiver.onReceive(app, Intent(ACTION_PLAY_BACKGROUND))
        assertEquals(3, dispatched.size)
    }

    @Test
    fun mainActivityMinimizeFlagIgnoresNormalAndHistoryLaunches() {
        assertFalse(MainActivity.shouldStartMinimized(null))
        assertFalse(MainActivity.shouldStartMinimized(Intent(Intent.ACTION_MAIN)))
        assertFalse(MainActivity.shouldStartMinimized(Intent().putExtra(MainActivity.EXTRA_START_MINIMIZED, false)))
        assertTrue(MainActivity.shouldStartMinimized(Intent().putExtra(MainActivity.EXTRA_START_MINIMIZED, true)))
        assertFalse(
            "Recents relaunch must never minimize the app",
            MainActivity.shouldStartMinimized(
                Intent()
                    .putExtra(MainActivity.EXTRA_START_MINIMIZED, true)
                    .addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
            )
        )
    }
}
