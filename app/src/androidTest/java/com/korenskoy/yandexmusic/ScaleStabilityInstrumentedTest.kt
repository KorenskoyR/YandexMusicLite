package com.korenskoy.yandexmusic

import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import com.korenskoy.yandexmusic.utils.DisplayScale
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Sample the actual window at rest and after every menu cycle on a disposable head-unit display. */
@RunWith(AndroidJUnit4::class)
class ScaleStabilityInstrumentedTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private val device = UiDevice.getInstance(inst)
    private val menu = By.desc("Меню").pkg(context.packageName)
    private val exit = By.text("Выйти из авто").pkg(context.packageName)
    private val controls = setOf("Меню", "Настроить волну", "Очередь", "Поиск", "Настройки",
        "Голосовой поиск", "Связь и воспроизведение", "Моя волна", "Музыка", "Радио")

    @Test fun stationaryAndMenus() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("ymlLab") == "disposable" && args.getString("scaleProbe") == "true")
        check(device.executeShellCommand("getprop ro.boot.qemu").trim() == "1")
        val configurator = Configurator.getInstance()
        val previous = configurator.waitForIdleTimeout
        configurator.waitForIdleTimeout = 0
        TestAuthSeed.seedVerifiedPlusAccount(context)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                lateinit var settings: SettingsRepository
                activity.onActivity { settings = it.settingsRepository }
                val save = runBlocking { settings.uiScaleAuto.first() to settings.uiScaleManual.first() }
                try {
                    val car = By.desc("В авто").pkg(context.packageName)
                    if (!device.hasObject(menu)) checkNotNull(device.wait(Until.findObject(car), 15_000)).click()
                    check(device.wait(Until.hasObject(menu), 15_000))
                    var scale = 1f
                    activity.onActivity {
                        val (w, h) = DisplayScale.realDisplaySizePx(it)
                        val window = it.window.decorView
                        val info = DisplayScale.analyze(it.resources.displayMetrics, w, h, window.width, window.height)
                        scale = DisplayScale.effectiveScale(true, 1f, info)
                    }
                    for ((name, auto, factor) in listOf(
                        Triple("auto", true, scale), Triple("equivalent", false, scale), Triple("100", false, 1f)
                    )) {
                        runBlocking {
                            settings.setUiScaleManual(factor)
                            settings.setUiScaleAuto(auto)
                        }
                        Thread.sleep(1800)
                        measure(name, factor)
                    }
                } finally {
                    runBlocking {
                        settings.setUiScaleManual(save.second)
                        settings.setUiScaleAuto(save.first)
                    }
                }
            }
        } finally {
            configurator.waitForIdleTimeout = previous
            TestAuthSeed.clearAccounts(context)
        }
    }

    private fun snapshot(): Map<String, Rect> {
        val bounds = mutableMapOf<String, Rect>()
        fun walk(node: AccessibilityNodeInfo) {
            if (node.isVisibleToUser) {
                val key = node.contentDescription?.toString() ?: node.text?.toString()
                if (key in controls && key != null) bounds[key] = Rect().also(node::getBoundsInScreen)
            }
            repeat(node.childCount) { index -> node.getChild(index)?.let { walk(it) } }
        }
        checkNotNull(inst.uiAutomation.rootInActiveWindow).let { root ->
            check(root.packageName == context.packageName)
            walk(root)
        }
        return bounds
    }

    private fun measure(name: String, factor: Float) {
        val initial = snapshot()
        Log.i("YmlScale", "$name factor=$factor controls=$initial")
        check("Меню" in initial && initial.size >= 3)
        var samples = 0
        fun verify() {
            val current = snapshot()
            check(initial == current) { "Layout changed $name sample=$samples $current" }
            samples++
        }
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start < 30_000L) {
            verify()
            Thread.sleep(120)
        }
        Log.i("YmlScale", "$name static=$samples timeMs=" + (SystemClock.elapsedRealtime() - start))
        repeat(20) {
            checkNotNull(device.findObject(menu)).click()
            check(device.wait(Until.hasObject(exit), 5000))
            device.pressBack()
            check(device.wait(Until.gone(exit), 5000))
            check(device.wait(Until.hasObject(menu), 5000))
            Thread.sleep(450)
            verify()
        }
        Log.i("YmlScale", "$name cycles=20 totalSamples=$samples")
    }
}
