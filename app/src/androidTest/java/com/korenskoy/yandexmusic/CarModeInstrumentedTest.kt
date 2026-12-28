package com.korenskoy.yandexmusic

import android.Manifest
import android.os.Build
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import com.korenskoy.yandexmusic.presentation.account.AccountViewModel
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The car tab is a full screen of its own: the app's bottom bar must disappear there and come back
 * when the user leaves it. Note: wipes the app's auth storage — run on a test device/emulator only.
 */
@RunWith(AndroidJUnit4::class)
class CarModeInstrumentedTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)

    @Before
    @After
    fun wipe() {
        TestAuthSeed.clearAccounts(context)
    }

    private fun waitFor(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (condition()) return true
            Thread.sleep(200)
        }
        return false
    }

    private fun hasDesc(desc: String) = device.findObject(By.desc(desc)) != null

    @Test
    fun bottomBarIsHiddenInCarModeAndBackAfterExit() {
        androidx.test.uiautomator.Configurator.getInstance().waitForIdleTimeout = 0
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        TestAuthSeed.seedVerifiedPlusAccount(context)

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var accounts: AccountViewModel? = null
        try {
            scenario.onActivity { accounts = ViewModelProvider(it)[AccountViewModel::class.java] }
            assertTrue("bottom bar", waitFor(15_000) { hasDesc("В авто") && hasDesc("Музыка") })
            device.findObject(By.desc("В авто")).click()

            assertTrue("car screen", waitFor(10_000) { device.findObject(By.text("Моя волна")) != null })
            assertTrue(
                "bottom bar hidden in car mode",
                waitFor(3_000) {
                    !hasDesc("В авто") && !hasDesc("Волна") && hasDesc("Меню") &&
                        !hasDesc("Выйти из режима В авто") && device.findObject(By.text("Выйти из авто")) == null
                }
            )
            device.executeShellCommand("screencap -p /data/local/tmp/car_mode.png")

            val menu = By.desc("Меню").pkg(context.packageName)
            val exit = By.text("Выйти из авто").pkg(context.packageName)
            device.findObject(menu).click()
            assertTrue("exit is in the car menu", waitFor(3_000) { device.findObject(exit) != null })
            device.pressBack()
            assertTrue("first Back only closes the menu", waitFor(3_000) {
                !hasDesc("В авто") && device.findObject(menu) != null && device.findObject(exit) == null
            })
            device.pressBack()
            fun classicBarShown() = hasDesc("В авто") && hasDesc("Волна") && hasDesc("Музыка")
            assertTrue("Back returns to the classic bar", waitFor(5_000) { classicBarShown() })

            device.findObject(By.desc("В авто")).click()
            assertTrue("reopened car screen", waitFor(5_000) { !hasDesc("В авто") && device.findObject(menu) != null })
            device.findObject(menu).click()
            assertTrue("exit is available again", waitFor(3_000) { device.findObject(exit) != null })
            device.findObject(exit).click()
            assertTrue("manual car mode needs no confirmation", waitFor(5_000) { classicBarShown() })
        } finally {
            accounts?.let { vm -> instrumentation.runOnMainSync { vm.logoutAllAccounts() } }
            scenario.close()
        }
    }
}
