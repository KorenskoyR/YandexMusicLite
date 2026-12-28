package com.korenskoy.yandexmusic

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.korenskoy.yandexmusic.domain.model.RadioCategory
import com.korenskoy.yandexmusic.presentation.main.MainViewModel
import com.korenskoy.yandexmusic.presentation.radio.RadioViewModel
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Tapping the playback notification must open the full-screen player (like Apple Music).
 * Uses a fake token to reach the main screen and radio (no Yandex account needed); logs out at the end.
 */
@RunWith(AndroidJUnit4::class)
class NotificationOpensPlayerInstrumentedTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)

    private val originalIdleTimeout = Configurator.getInstance().waitForIdleTimeout

    /** Exactly one (fake) account: with several, the startup account picker would cover the player. */
    @org.junit.Before
    @org.junit.After
    fun clearAccounts() {
        Configurator.getInstance().waitForIdleTimeout = originalIdleTimeout
        TestAuthSeed.clearAccounts(context)
    }

    /** Polls the hierarchy without UiAutomator's wait-for-idle, which never ends while player animations run. */
    private fun hasDesc(desc: String, timeoutMs: Long): Boolean {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < end) {
            if (device.findObject(By.desc(desc).pkg(context.packageName)) != null) return true
            Thread.sleep(200)
        }
        return false
    }

    private fun hasText(text: String, timeoutMs: Long): Boolean {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < end) {
            if (device.findObject(By.text(text).pkg(context.packageName)) != null) return true
            Thread.sleep(200)
        }
        return false
    }

    private fun selectGenre(category: RadioCategory) {
        repeat(5) {
            val label = device.findObject(By.text(category.title).pkg(context.packageName))
            if (label != null) {
                label.click()
                return
            }
            // On narrow screens the genre chips occupy a horizontally scrolling row.
            val anchor = RadioCategory.entries.firstNotNullOfOrNull {
                device.findObject(By.text(it.title).pkg(context.packageName))
            } ?: throw AssertionError("Genre row missing")
            val y = anchor.visibleCenter.y
            device.swipe(device.displayWidth * 4 / 5, y, device.displayWidth / 5, y, 24)
            Thread.sleep(400)
        }
        throw AssertionError("Missing genre: ${category.title}")
    }

    private fun stationSnapshot(name: String, section: String, station: String) {
        assertTrue("Expected radio section $section", hasText(section, 8_000))
        // Scroll from above the floating dock, not from the mini player.
        repeat(6) {
            val row = device.findObject(By.text(station).pkg(context.packageName))
            if (row != null && row.visibleCenter.y < device.displayHeight * 4 / 5) {
                assertTrue("Station must still be visible: $station", hasText(station, 1_000))
                snap(name)
                return
            }
            val x = device.displayWidth / 2
            device.swipe(x, device.displayHeight * 2 / 3, x, device.displayHeight / 3, 42)
            Thread.sleep(450)
        }
        throw AssertionError("No visible station $station in $section")
    }

    private fun verifyStationScreens() {
        // The dock exposes the tab as an icon description on tablets, not a text node.
        assertTrue("Radio tab must be present", hasDesc("Радио", 15_000) || hasText("Радио", 2_000))
        val tab = device.findObject(By.desc("Радио").pkg(context.packageName))
            ?: device.findObject(By.text("Радио").pkg(context.packageName))
        requireNotNull(tab) { "Radio tab disappeared" }.click()
        stationSnapshot("radio_list", "ВСЕ СТАНЦИИ", "Новое Радио")
        selectGenre(RadioCategory.DANCE)
        stationSnapshot("radio_dance", RadioCategory.DANCE.title.uppercase(), "Radio Record")
        // RadioTab exposes genres, not an EditText. Locate the requested station in its actual list.
        selectGenre(RadioCategory.TALK)
        stationSnapshot("radio_search", RadioCategory.TALK.title.uppercase(), "Радио России")
    }

    /** Screenshot for visual review; /data/local/tmp survives the uninstall that wipes the app's files. */
    private fun snap(name: String) {
        check(device.executeShellCommand("screencap -p /data/local/tmp/$name.png").isBlank()) { "Capture failed: $name" }
    }

    @Test
    fun notificationIntentOpensFullScreenPlayer() {
        Configurator.getInstance().waitForIdleTimeout = 0
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        TestAuthSeed.seedVerifiedPlusAccount(context)
        // Use startActivitySync directly: onNewIntent() calls setIntent(intent) with action=null (matching the
        // real notification PendingIntent), which breaks ActivityScenario's filterEquals(ACTION_MAIN) tracking
        // and leaves ActivityScenario stuck reporting the pre-onNewIntent PAUSED stage during close().
        val launchIntent = Intent(context, MainActivity::class.java)
            .setAction(Intent.ACTION_MAIN)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val hostActivity = instrumentation.startActivitySync(launchIntent) as MainActivity
        var mainVm: MainViewModel? = null
        var testFailed = false
        try {
            lateinit var vm: MainViewModel
            lateinit var radio: RadioViewModel
            instrumentation.runOnMainSync {
                vm = ViewModelProvider(hostActivity)[MainViewModel::class.java]
                radio = ViewModelProvider(hostActivity)[RadioViewModel::class.java]
            }
            mainVm = vm
            verifyStationScreens()
            val station = radio.stations.value.first { it.id == "record" }
            instrumentation.runOnMainSync { radio.play(station) }
            assertTrue("Mini player must contain the selected station", hasText(station.name, 10_000))
            assertFalse("full player must be closed before the tap", hasDesc("Свернуть плеер", 1_000))

            // Same intent MusicService puts into the notification (singleTop -> onNewIntent)
            instrumentation.runOnMainSync {
                hostActivity.startActivity(
                    Intent(hostActivity, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        .putExtra(MainActivity.EXTRA_OPEN_PLAYER, true)
                )
            }
            assertTrue("notification tap opens the full-screen player", hasDesc("Свернуть плеер", 10_000))
            assertTrue("player menu is shown", hasDesc("Меню", 2_000))
            assertFalse("timer must not duplicate the menu action in the header", hasDesc("Таймер сна", 500))
            Thread.sleep(1_500) // let the cover settle
            // Kept for visual review of the opened player
            snap("notification_player")

            device.findObject(By.desc("Меню").pkg(context.packageName)).click()
            val target = Until.findObject(By.desc("Таймер сна").pkg(context.packageName))
            val timer = device.wait(target, 2_000)
                ?: device.wait(Until.findObject(By.scrollable(true).pkg(context.packageName)), 3_000)
                    ?.scrollUntil(Direction.DOWN, target)
            assertTrue("sleep timer is accessible from the player menu", timer?.isEnabled == true)
            checkNotNull(timer).click()
            assertTrue("sleep timer menu opens", hasText("Через 15 мин", 3_000))
            assertFalse("radio has no track ending", hasText("В конце трека", 500))
            device.findObject(By.text("Через 15 мин")).click()
            assertTrue("remaining time is shown", hasText("Сон через 15 мин", 3_000))
            snap("sleep_timer")

        } catch (t: Throwable) {
            testFailed = true
            throw t
        } finally {
            instrumentation.runOnMainSync {
                mainVm?.cancelSleepTimer()
                mainVm?.stopAndClearPlayer()
                hostActivity.finish()
            }
            device.pressHome()
            val deadline = SystemClock.elapsedRealtime() + 10_000L
            while (!hostActivity.isDestroyed && SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(100)
            }
            TestAuthSeed.clearAccounts(context)
            if (!testFailed) {
                assertTrue("MainActivity must reach DESTROYED after finish()", hostActivity.isDestroyed)
            }
        }
    }
}
