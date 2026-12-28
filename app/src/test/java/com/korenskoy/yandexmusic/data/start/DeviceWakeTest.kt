package com.korenskoy.yandexmusic.data.start

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.os.BatteryManager
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.player.AudioFocusBridge
import com.korenskoy.yandexmusic.domain.model.AnimationMode
import com.korenskoy.yandexmusic.domain.model.AppThemeMode
import com.korenskoy.yandexmusic.domain.model.AutoStartMode
import com.korenskoy.yandexmusic.domain.model.CarLayout
import com.korenskoy.yandexmusic.domain.model.CarUnderCover
import com.korenskoy.yandexmusic.domain.model.MiniOnWave
import com.korenskoy.yandexmusic.domain.model.StartMusic
import com.korenskoy.yandexmusic.domain.model.StartPage
import com.korenskoy.yandexmusic.domain.model.ThemeScheduleType
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import javax.inject.Provider

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DeviceWakeTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    private class StubSettings(initialMode: AutoStartMode, pauseOnSleep: Boolean = false) : SettingsRepository {
        val mode = MutableStateFlow(initialMode)
        override val autoStartMode: Flow<AutoStartMode> = mode
        override val autoStartWithDevice: Flow<Boolean> = MutableStateFlow(initialMode != AutoStartMode.OFF)
        override suspend fun setAutoStartWithDevice(enabled: Boolean) {
            mode.value = if (enabled) AutoStartMode.FOREGROUND else AutoStartMode.OFF
        }
        override val pauseOnHeadUnitSleep: Flow<Boolean> = flowOf(pauseOnSleep)
        override val isDarkTheme: Flow<Boolean> = flowOf(true)
        override val autoDownloadLikedTracks: Flow<Boolean> = flowOf(false)
        override val crossfadeSeconds: Flow<Int> = flowOf(3)
        override val steeringWheelOnLeft: Flow<Boolean> = flowOf(true)
        override val uiScaleAuto: Flow<Boolean> = flowOf(true)
        override val uiScaleManual: Flow<Float> = flowOf(1f)
        override val skippedUpdateVersion: Flow<String?> = flowOf(null)
        override val autoCheckUpdates: Flow<Boolean> = flowOf(true)
        override val roadReserveMb: Flow<Int> = flowOf(100)
        override suspend fun setDarkTheme(enabled: Boolean) {}
        override suspend fun setAutoDownloadLikedTracks(enabled: Boolean) {}
        override suspend fun setCrossfadeSeconds(seconds: Int) {}
        override suspend fun setSteeringWheelOnLeft(onLeft: Boolean) {}
        override suspend fun setUiScaleAuto(enabled: Boolean) {}
        override suspend fun setUiScaleManual(scale: Float) {}
        override suspend fun setSkippedUpdateVersion(version: String?) {}
        override suspend fun setAutoCheckUpdates(enabled: Boolean) {}
        override suspend fun setRoadReserveMb(megabytes: Int) {}
        override val economySound = flowOf(false)
        override suspend fun setEconomySound(enabled: Boolean) = Unit
        override val hideCarTab = flowOf(false)
        override suspend fun setHideCarTab(enabled: Boolean) = Unit
        override val compatibleSound: Flow<Boolean?> = flowOf(null)
        override suspend fun setCompatibleSound(enabled: Boolean) {}
        override val startMusic: Flow<StartMusic> = flowOf(StartMusic.OFF)
        override suspend fun setStartMusic(value: StartMusic) {}
        override val startPage: Flow<StartPage> = flowOf(StartPage.WAVE)
        override suspend fun setStartPage(value: StartPage) {}
        override val lastTab: Flow<String?> = flowOf(null)
        override suspend fun setLastTab(route: String) {}
        override val expandPlayerOnPlay: Flow<Boolean> = flowOf(false)
        override suspend fun setExpandPlayerOnPlay(enabled: Boolean) {}
        override val swipeToCloseMiniPlayer: Flow<Boolean> = flowOf(true)
        override suspend fun setSwipeToCloseMiniPlayer(enabled: Boolean) {}
        override val carClock: Flow<Boolean> = flowOf(true)
        override suspend fun setCarClock(enabled: Boolean) {}
        override val carUnderCover: Flow<CarUnderCover> = flowOf(CarUnderCover.QUEUE)
        override suspend fun setCarUnderCover(value: CarUnderCover) {}
        override val carLayout: Flow<CarLayout> = flowOf(CarLayout.AUTO)
        override suspend fun setCarLayout(value: CarLayout) {}
        override val animationMode: Flow<AnimationMode> = flowOf(AnimationMode.AUTO)
        override suspend fun setAnimationMode(value: AnimationMode) {}
        override val miniOnWave: Flow<MiniOnWave> = flowOf(MiniOnWave.LANDSCAPE)
        override suspend fun setMiniOnWave(value: MiniOnWave) {}
        override val normalizeVolume: Flow<Boolean> = flowOf(false)
        override suspend fun setNormalizeVolume(enabled: Boolean) {}
        override val bluetoothAutoplay: Flow<Boolean> = flowOf(false)
        override suspend fun setBluetoothAutoplay(enabled: Boolean) {}
        override val roadReserveOnDrive: Flow<Boolean> = flowOf(false)
        override suspend fun setRoadReserveOnDrive(onDrive: Boolean) {}
        override val skipExplicit: Flow<Boolean> = flowOf(false)
        override suspend fun setSkipExplicit(enabled: Boolean) {}
        override val skipAi: Flow<Boolean> = flowOf(false)
        override suspend fun setSkipAi(enabled: Boolean) {}
        override val smoothPlayback: Flow<Boolean> = flowOf(true)
        override suspend fun setSmoothPlayback(enabled: Boolean) {}
        override val downloadsOnSdCard: Flow<Boolean> = flowOf(false)
        override suspend fun setDownloadsOnSdCard(enabled: Boolean) {}
        override val downloadsOnUsb: Flow<Boolean> = flowOf(false)
        override suspend fun setDownloadsOnUsb(enabled: Boolean) {}
        override val usbFolder: Flow<String?> = flowOf(null)
        override suspend fun setUsbFolder(uri: String?) {}
        override val cardRoot: Flow<String?> = flowOf(null)
        override suspend fun setCardRoot(path: String?) {}
        override val themeMode: Flow<AppThemeMode> = flowOf(AppThemeMode.DARK)
        override suspend fun setThemeMode(mode: AppThemeMode) {}
        override val themeScheduleType: Flow<ThemeScheduleType> = flowOf(ThemeScheduleType.CUSTOM)
        override suspend fun setThemeScheduleType(type: ThemeScheduleType) {}
        override val themeLightMinutes: Flow<Int> = flowOf(420)
        override suspend fun setThemeLightMinutes(minutes: Int) {}
        override val themeDarkMinutes: Flow<Int> = flowOf(1200)
        override suspend fun setThemeDarkMinutes(minutes: Int) {}
        override val fullscreenMode: Flow<Boolean> = flowOf(false)
        override suspend fun setFullscreenMode(enabled: Boolean) {}
    }

    private fun setStickyBattery(
        present: Boolean,
        voltage: Int,
        tech: String,
        level: Int,
        plugged: Int,
        telephony: Boolean,
        status: Int = BatteryManager.BATTERY_STATUS_FULL
    ) {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_TELEPHONY, telephony)
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_AUTOMOTIVE, false)
        @Suppress("DEPRECATION")
        app.sendStickyBroadcast(
            Intent(Intent.ACTION_BATTERY_CHANGED)
                .putExtra(BatteryManager.EXTRA_PRESENT, present)
                .putExtra(BatteryManager.EXTRA_VOLTAGE, voltage)
                .putExtra(BatteryManager.EXTRA_TECHNOLOGY, tech)
                .putExtra(BatteryManager.EXTRA_LEVEL, level)
                .putExtra(BatteryManager.EXTRA_SCALE, 100)
                .putExtra(BatteryManager.EXTRA_PLUGGED, plugged)
                .putExtra(BatteryManager.EXTRA_STATUS, status)
        )
    }

    private fun hasRegisteredAction(action: String): Boolean =
        shadowOf(app).registeredReceivers.any {
            it.broadcastReceiver.javaClass.name.startsWith(DeviceWake::class.java.name) &&
                it.intentFilter.hasAction(action)
        }

    @Test
    fun fullHandsetOnACDoesNotSleepOrStartAsAHeadUnit() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_SENSOR_PROXIMITY, true)
        var now = 5_000L
        val bridge = AudioFocusBridge(app)
        val wakes = mutableListOf<String>()
        val wake = DeviceWake(
            context = app,
            playbackController = Provider { error("Phone lock must not stop music") },
            settings = StubSettings(AutoStartMode.OFF, pauseOnSleep = true),
            audioFocusBridge = bridge,
            clockMs = { now },
            onWakeSignal = { _, action -> wakes += action }
        )
        for (status in listOf(BatteryManager.BATTERY_STATUS_CHARGING, BatteryManager.BATTERY_STATUS_FULL)) {
            setStickyBattery(true, 5000, "Li-ion", 100, BatteryManager.BATTERY_PLUGGED_AC, true, status)
            wake.start()
            assertFalse("a charged phone must not subscribe to ACC", hasRegisteredAction("com.syu.ms.accon"))
            wake.dispatchForTest(Intent(Intent.ACTION_SCREEN_OFF))
            shadowOf(app.mainLooper).idle()
            assertFalse(bridge.headUnitAsleep)
            now += 90_000L
            wake.dispatchForTest(Intent(Intent.ACTION_SCREEN_ON))
            wake.dispatchForTest(Intent(Intent.ACTION_USER_PRESENT))
            assertTrue(wakes.isEmpty())
        }
    }

    @Test
    fun automotiveAndBatterylessDevicesKeepSleepRulesEvenWithHandsetSensors() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_SENSOR_PROXIMITY, true)
        for (automotive in listOf(false, true)) {
            setStickyBattery(automotive, 5000, "Li-ion", 100, BatteryManager.BATTERY_PLUGGED_AC, true)
            shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_AUTOMOTIVE, automotive)
            val wakes = mutableListOf<String>()
            var now = 5_000L
            val wake = DeviceWake(
                context = app,
                playbackController = Provider { error("Pause disabled") },
                settings = StubSettings(AutoStartMode.OFF, pauseOnSleep = false),
                audioFocusBridge = AudioFocusBridge(app),
                clockMs = { now },
                onWakeSignal = { _, action -> wakes += action }
            )
            wake.start()
            shadowOf(app.mainLooper).idle()
            wake.dispatchForTest(Intent(Intent.ACTION_SCREEN_OFF))
            now += 90_000L
            wake.dispatchForTest(Intent(Intent.ACTION_SCREEN_ON))
            assertEquals(listOf("SCREEN_ON"), wakes)
        }
    }

    @Test
    fun screenOffWithSleepPauseEnabledDoesNotTouchPlayerOnPhoneWithMissingBatteryMetadata() {
        setStickyBattery(
            present = true, voltage = -1, tech = "", level = 52, plugged = 0, telephony = true,
            status = BatteryManager.BATTERY_STATUS_DISCHARGING
        )
        var now = 5_000L
        var touched = false
        val wake = DeviceWake(
            context = app,
            playbackController = Provider {
                touched = true
                error("Locking a phone must not invoke the head-unit pause")
            },
            settings = StubSettings(AutoStartMode.OFF, pauseOnSleep = true),
            audioFocusBridge = AudioFocusBridge(app),
            clockMs = { now },
            onWakeSignal = { _, signal -> error("Unexpected wake on phone: $signal") }
        )
        wake.start()
        wake.dispatchForTest(Intent(Intent.ACTION_SCREEN_OFF))
        shadowOf(app.mainLooper).idle()
        assertFalse(touched)
        now += 90_000L
        wake.dispatchForTest(Intent(Intent.ACTION_SCREEN_ON))
        wake.dispatchForTest(Intent(Intent.ACTION_USER_PRESENT))
    }

    @Test
    fun smartphoneSubscribesToVendorWakesDynamicallyWhenAutoStartEnabledAndIgnoresScreenOn() {
        setStickyBattery(present = true, voltage = 4150, tech = "Li-ion", level = 70, plugged = 0, telephony = true)
        val settings = StubSettings(AutoStartMode.OFF)
        var now = 10_000L
        val wakes = mutableListOf<String>()
        val wake = DeviceWake(
            context = app,
            playbackController = Provider { error("not needed") },
            settings = settings,
            audioFocusBridge = AudioFocusBridge(app),
            clockMs = { now },
            onWakeSignal = { _, sig -> wakes += sig }
        )

        wake.start()
        assertFalse(hasRegisteredAction("com.dudu.acc.on"))

        // Enabling autoStartMode dynamically subscribes to vendor wakes (even on ambiguous/phone battery).
        settings.mode.value = AutoStartMode.BACKGROUND_PLAY
        assertTrue(hasRegisteredAction("com.dudu.acc.on"))
        assertTrue(hasRegisteredAction("com.microntek.bootcheck"))

        // Screen off -> 120s -> screen on & user present must NOT trigger autostart on a smartphone.
        wake.dispatchForTest(Intent(Intent.ACTION_SCREEN_OFF))
        now += 120_000L
        wake.dispatchForTest(Intent(Intent.ACTION_SCREEN_ON))
        wake.dispatchForTest(Intent(Intent.ACTION_USER_PRESENT))
        assertEquals(emptyList<String>(), wakes)

        // Vendor wake fires cleanly when subscribed.
        wake.dispatchForTest(Intent("com.dudu.acc.on"))
        assertEquals(listOf("com.dudu.acc.on"), wakes)

        // Turning autoStartMode back OFF unregisters vendor receiver on smartphone.
        settings.mode.value = AutoStartMode.OFF
        assertFalse(hasRegisteredAction("com.dudu.acc.on"))
    }

    @Test
    fun accessoryPowerWhileScreenIsOffDoesNotUnlockPlayback() {
        val bridge = AudioFocusBridge(app)
        val power = app.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
        val wakes = mutableListOf<String>()
        val wake = DeviceWake(app, Provider { error("no player needed") }, StubSettings(AutoStartMode.OFF),
            bridge, { 5000L }, { _, signal -> wakes += signal })
        shadowOf(power).setIsInteractive(false)
        bridge.releaseFocusAndSessionNow()
        wake.dispatchForTest(Intent("com.dudu.acc.on"))
        assertTrue(bridge.headUnitAsleep)
        assertTrue(wakes.isEmpty())
        shadowOf(power).setIsInteractive(true)
        wake.dispatchForTest(Intent(Intent.ACTION_SCREEN_ON))
        assertFalse(bridge.headUnitAsleep)
        assertTrue(wakes.isEmpty())
    }

    @Test
    fun fakeHalHeadUnitTriggersAfterOneMinuteSleepOnScreenOnAndUserPresent() {
        setStickyBattery(present = true, voltage = 4200, tech = "Li-ion", level = 100, plugged = BatteryManager.BATTERY_PLUGGED_AC, telephony = false)
        val settings = StubSettings(AutoStartMode.OFF)
        var now = 5_000L
        val wakes = mutableListOf<String>()
        val wake = DeviceWake(
            context = app,
            playbackController = Provider { error("not needed") },
            settings = settings,
            audioFocusBridge = AudioFocusBridge(app),
            clockMs = { now },
            onWakeSignal = { _, sig -> wakes += sig }
        )

        wake.start()
        assertTrue(hasRegisteredAction("com.syu.ms.accon"))

        // Short 59s glance: ignored.
        wake.dispatchForTest(Intent(Intent.ACTION_SCREEN_OFF))
        now += 59_000L
        wake.dispatchForTest(Intent(Intent.ACTION_SCREEN_ON))
        assertEquals(emptyList<String>(), wakes)

        // 60s sleep: triggers.
        wake.dispatchForTest(Intent(Intent.ACTION_SCREEN_OFF))
        now += 60_000L
        wake.dispatchForTest(Intent(Intent.ACTION_SCREEN_ON))
        assertEquals(listOf("SCREEN_ON"), wakes)

        // 60s sleep ending in USER_PRESENT directly: triggers.
        wake.dispatchForTest(Intent(Intent.ACTION_SCREEN_OFF))
        now += 60_000L
        wake.dispatchForTest(Intent(Intent.ACTION_USER_PRESENT))
        assertEquals(listOf("SCREEN_ON", Intent.ACTION_USER_PRESENT), wakes)
    }

    @Test
    @Config(sdk = [25])
    fun preOreoSkipsManifestVendorWakesToAvoidDuplicates() {
        setStickyBattery(present = false, voltage = 0, tech = "", level = 0, plugged = 0, telephony = false)
        val settings = StubSettings(AutoStartMode.FOREGROUND)
        val wake = DeviceWake(
            context = app,
            playbackController = Provider { error("not needed") },
            settings = settings,
            audioFocusBridge = AudioFocusBridge(app),
            clockMs = { 0L },
            onWakeSignal = { _, _ -> }
        )
        wake.start()
        for (action in WakeRules.MANIFEST_VENDOR_WAKES) {
            assertFalse("API 25 must not duplicate manifest action $action dynamically", hasRegisteredAction(action))
        }
        assertTrue("API 25 must still listen for dynamic vendor sleep actions", hasRegisteredAction("com.fyt.boot.ACCOFF"))
    }

    @Test
    fun manifestMirrorsVendorWakesWithoutStaticUserPresentOrScreenOn() {
        val manifest = File("src/main/AndroidManifest.xml")
            .takeIf { it.exists() }
            ?: File("app/src/main/AndroidManifest.xml")
        val text = manifest.readText()
        for (action in WakeRules.MANIFEST_VENDOR_WAKES) {
            assertTrue("Manifest must declare $action for API < 26", text.contains("android:name=\"$action\""))
        }
        assertFalse("Manifest must not statically register ACTION_USER_PRESENT", text.contains(Intent.ACTION_USER_PRESENT))
        assertFalse("Manifest must not statically register ACTION_SCREEN_ON", text.contains(Intent.ACTION_SCREEN_ON))
    }
}
