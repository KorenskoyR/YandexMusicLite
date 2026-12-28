package com.korenskoy.yandexmusic

import android.Manifest
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import androidx.test.uiautomator.StaleObjectException
import com.korenskoy.yandexmusic.domain.model.CarLayout
import com.korenskoy.yandexmusic.domain.model.CarUnderCover
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real window and persistent preferences, only in a read-only laboratory AVD. */
@RunWith(AndroidJUnit4::class)
class PermanentCarInstrumentedTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private val device = UiDevice.getInstance(inst)
    private fun desc(s: String) = By.desc(s).pkg(context.packageName)
    private fun text(s: String) = By.text(s).pkg(context.packageName)
    private val menu = desc("Меню")
    private val exit = text("Выйти из авто")
    private val question = text("Выйти из авто?")

    private fun bounds(label: String): Rect? =
        (device.findObject(desc(label)) ?: device.findObject(text(label)))?.visibleBounds

    private fun verifyLayout(label: String) {
        val deadline = SystemClock.elapsedRealtime() + 5000
        while (true) {
            val boxes = try {
                listOf("Воспроизведение или пауза", "Очередь", "Поиск", "Музыка", "Радио").map(::bounds)
            } catch (_: StaleObjectException) {
                emptyList()
            }
            if (boxes.size == 5) {
                val (play, queue, search, music, radio) = boxes
                if (play != null && queue != null && search != null) {
                    val ready = when (label) {
                        "two" -> music != null && radio != null && queue.top > play.bottom &&
                            queue.left > radio.right && play.centerX() in search.left..music.right
                        "three", "auto" -> music != null && radio != null && queue.bottom < play.top &&
                            queue.centerX() in music.left..radio.right && play.right < search.left
                        "right" -> music == null && radio == null && search.bottom < play.top &&
                            queue.right < play.left && play.centerX() > device.displayWidth / 2
                        else -> error("Unknown car layout")
                    }
                    if (ready) {
                        Log.i("LabCar", "$label play, queue, search, music, radio = $boxes")
                        return
                    }
                }
            }
            check(SystemClock.elapsedRealtime() < deadline) { "$label unexpected control bounds $boxes" }
            SystemClock.sleep(120)
        }
    }

    private fun inspect(label: String) {
        if (label != "confirm") verifyLayout(label)
        if (InstrumentationRegistry.getArguments().getString("captureCar") == "true") {
            SystemClock.sleep(500)
            check(device.executeShellCommand("screencap -p /data/local/tmp/labcar_$label.png").isBlank())
        }
    }

    @Test fun permanentModeSurvivesRecreationAndExitsOnlyAfterConfirmation() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("ymlLab") == "disposable" && args.getString("permanentCar") == "true")
        check(device.executeShellCommand("getprop ro.boot.qemu").trim() == "1")
        check(device.displayWidth == 1920 && device.displayHeight == 720) { "Use a 1920x720 mdpi laboratory window" }
        val cfg = Configurator.getInstance()
        val previous = cfg.waitForIdleTimeout
        cfg.waitForIdleTimeout = 0
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                inst.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
            }
            TestAuthSeed.seedVerifiedPlusAccount(context)
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                lateinit var settings: SettingsRepository
                activity.onActivity { settings = it.settingsRepository }
                val save = runBlocking {
                    val only = settings.carOnlyMode.first()
                    val dock = settings.carSourceBar.first()
                    val layout = settings.carLayout.first()
                    val under = settings.carUnderCover.first()
                    val left = settings.steeringWheelOnLeft.first()
                    val restore: suspend () -> Unit = {
                        settings.setCarOnlyMode(only)
                        settings.setCarSourceBar(dock)
                        settings.setCarLayout(layout)
                        settings.setCarUnderCover(under)
                        settings.setSteeringWheelOnLeft(left)
                    }
                    restore
                }
                try {
                    runBlocking {
                        settings.setCarLayout(CarLayout.TWO)
                        settings.setCarUnderCover(CarUnderCover.QUEUE)
                        settings.setSteeringWheelOnLeft(true)
                        settings.setCarSourceBar(true)
                        settings.setCarOnlyMode(true)
                    }
                    check(device.wait(Until.hasObject(menu), 15_000))
                    activity.recreate()
                    check(device.wait(Until.hasObject(menu), 15_000))
                    check(!device.hasObject(desc("В авто")))
                    inspect("two")
                    runBlocking { settings.setCarLayout(CarLayout.THREE) }
                    inspect("three")
                    runBlocking { settings.setCarLayout(CarLayout.AUTO) }
                    inspect("auto")
                    runBlocking {
                        settings.setSteeringWheelOnLeft(false)
                        settings.setCarSourceBar(false)
                    }
                    inspect("right")
                    check(device.hasObject(desc("Поиск")))
                    fun ask() {
                        checkNotNull(device.wait(Until.findObject(menu), 5_000)).click()
                        checkNotNull(device.wait(Until.findObject(exit), 5_000)).click()
                        check(device.wait(Until.hasObject(question), 5_000))
                    }
                    ask()
                    inspect("confirm")
                    device.findObject(text("Отмена")).click()
                    check(device.wait(Until.gone(question), 5_000))
                    check(runBlocking { settings.carOnlyMode.first() } && device.hasObject(menu))
                    ask()
                    device.findObject(exit).click()
                    check(device.wait(Until.hasObject(desc("В авто")), 10_000))
                    check(!runBlocking { settings.carOnlyMode.first() })
                    activity.recreate()
                    check(device.wait(Until.hasObject(desc("В авто")), 10_000))
                    check(!device.hasObject(menu))
                } finally {
                    runBlocking { save() }
                }
            }
        } finally {
            cfg.waitForIdleTimeout = previous
            TestAuthSeed.clearAccounts(context)
        }
    }
}
