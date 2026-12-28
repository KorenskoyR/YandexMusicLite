package com.korenskoy.yandexmusic.data.start

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.WindowManager
import androidx.core.content.ContextCompat
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.app.UiModeManager
import com.korenskoy.yandexmusic.data.player.AudioFocusBridge
import com.korenskoy.yandexmusic.data.player.PlaybackController
import com.korenskoy.yandexmusic.data.player.StopCause
import com.korenskoy.yandexmusic.domain.model.AutoStartMode
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Locale
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * «Запуск с устройством» while the app's process lives on: head units do not boot when the ignition turns on, they
 * wake from a sleep, and no "boot completed" comes then (the start did not work every time, 1.15 feedback). The
 * vendors' own ignition signals reach a listener registered here from Android 8 on, where the system no longer hands
 * them to a closed app; and on a unit with no battery (a head unit, never a phone) the screen coming on after a long
 * sleep is the waking too.
 */
@Singleton
class DeviceWake internal constructor(
    private val context: Context,
    private val playbackController: Provider<PlaybackController>,
    private val settings: SettingsRepository,
    private val audioFocusBridge: AudioFocusBridge,
    private val clockMs: () -> Long,
    private val onWakeSignal: (Context, String) -> Unit
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        playbackController: Provider<PlaybackController>,
        settings: SettingsRepository,
        audioFocusBridge: AudioFocusBridge
    ) : this(context, playbackController, settings, audioFocusBridge, SystemClock::elapsedRealtime, DeviceStartReceiver::onStart)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var started = false
    private var vendorReceiverRegistered = false
    private var screenOffAt = 0L
    private var lastSleepWakeAt = 0L

    @Volatile
    private var pauseOnHeadUnitSleepCached = true

    @Volatile
    private var autoStartModeCached = AutoStartMode.OFF

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            handleBroadcast(context, intent) { goAsync() }
        }
    }

    private val vendorReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            handleBroadcast(context, intent) { goAsync() }
        }
    }

    internal fun dispatchForTest(intent: Intent) {
        handleBroadcast(context, intent, startAsync = null)
    }

    private fun handleBroadcast(
        context: Context,
        intent: Intent,
        startAsync: (() -> BroadcastReceiver.PendingResult)?
    ) {
        when (val action = intent.action) {
            Intent.ACTION_SCREEN_OFF -> {
                screenOffAt = clockMs()
                lastSleepWakeAt = 0L
                if (isHeadUnitEnvironment(context) && pauseOnHeadUnitSleepCached) {
                    launchSleepPause("SCREEN_OFF", startAsync)
                }
            }
            Intent.ACTION_SCREEN_ON -> {
                audioFocusBridge.onHeadUnitAwake()
                val now = clockMs()
                val prevOff = screenOffAt
                screenOffAt = 0L
                val slept = prevOff > 0 && now - prevOff >= WakeRules.LONG_SLEEP_MS
                if (slept) lastSleepWakeAt = now
                if (slept && isHeadUnitEnvironment(context)) onWakeSignal(context, "SCREEN_ON")
            }
            Intent.ACTION_USER_PRESENT -> {
                audioFocusBridge.onHeadUnitAwake()
                val now = clockMs()
                val prevOff = screenOffAt
                val slept = (prevOff > 0 && now - prevOff >= WakeRules.LONG_SLEEP_MS) ||
                    (lastSleepWakeAt > 0 && now - lastSleepWakeAt in 0..USER_PRESENT_GRACE_MS)
                if (slept) {
                    screenOffAt = 0L
                    lastSleepWakeAt = 0L
                    if (isHeadUnitEnvironment(context)) onWakeSignal(context, Intent.ACTION_USER_PRESENT)
                }
            }
            else -> if (WakeRules.isSleep(action)) {
                if (screenOffAt == 0L) screenOffAt = clockMs()
                if (action == Intent.ACTION_SHUTDOWN || pauseOnHeadUnitSleepCached) {
                    launchSleepPause(action.orEmpty(), startAsync)
                }
            } else if (WakeRules.isStart(action)) {
                handleVendorWake(context, action.orEmpty())
            }
        }
    }

    private fun handleVendorWake(context: Context, action: String) {
        // Some units power accessories back on while the display stays asleep.
        if (audioFocusBridge.headUnitAsleep) {
            val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (power?.isInteractive != true) return
            audioFocusBridge.onHeadUnitAwake()
        }
        onWakeSignal(context, action)
    }

    private fun launchSleepPause(detail: String, startAsync: (() -> BroadcastReceiver.PendingResult)?) {
        val pending = startAsync?.invoke()
        scope.launch {
            try {
                pauseAndReleaseForSleep(detail)
            } finally {
                pending?.finish()
            }
        }
    }

    private fun pauseAndReleaseForSleep(detail: String) {
        val controller = playbackController.get()
        if (controller.isPlaying.value || controller.isStarting.value) {
            controller.pause(StopCause.USER_DEVICE, detail)
        }
        audioFocusBridge.releaseFocusAndSessionNow()
    }

    fun start() {
        if (started) return
        started = true
        val system = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SHUTDOWN)
        }
        runCatching {
            android.os.Trace.beginSection("YML.register.systemReceiver")
            try {
                ContextCompat.registerReceiver(context, systemReceiver, system, ContextCompat.RECEIVER_NOT_EXPORTED)
            } finally {
                android.os.Trace.endSection()
            }
        }.onFailure { Log.w(TAG, "No listening for system wake signals", it) }
        updateVendorReceiverRegistration()
        scope.launch {
            settings.pauseOnHeadUnitSleep.collect { pauseOnHeadUnitSleepCached = it }
        }
        scope.launch {
            settings.autoStartMode.collect { mode ->
                autoStartModeCached = mode
                updateVendorReceiverRegistration()
            }
        }
    }

    @Synchronized
    private fun updateVendorReceiverRegistration() {
        // Vendor ignition/bootcheck broadcasts are head-unit-specific and never fire on smartphones;
        // subscribe whenever the device looks like a head unit OR the user explicitly enabled autostart.
        val shouldRegister = isHeadUnitEnvironment(context) || autoStartModeCached != AutoStartMode.OFF
        if (shouldRegister == vendorReceiverRegistered) return
        if (shouldRegister) {
            val vendors = buildVendorIntentFilter()
            if (vendors.countActions() == 0) return
            runCatching {
                // Sent by the units' own system apps: from outside the app.
                android.os.Trace.beginSection("YML.register.vendorReceiver")
                try {
                    ContextCompat.registerReceiver(context, vendorReceiver, vendors, ContextCompat.RECEIVER_EXPORTED)
                } finally {
                    android.os.Trace.endSection()
                }
                vendorReceiverRegistered = true
            }.onFailure { Log.w(TAG, "No listening for vendor wake signals", it) }
        } else {
            runCatching { context.unregisterReceiver(vendorReceiver) }
            vendorReceiverRegistered = false
        }
    }

    private fun buildVendorIntentFilter(): IntentFilter = IntentFilter().apply {
        val dynamicOnlyWakes = WakeRules.VENDOR_WAKES - Intent.ACTION_USER_PRESENT
        val wakes = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            dynamicOnlyWakes - WakeRules.MANIFEST_VENDOR_WAKES
        } else {
            dynamicOnlyWakes
        }
        wakes.forEach(::addAction)
        WakeRules.VENDOR_SLEEPS.filter { it != Intent.ACTION_SHUTDOWN }.forEach(::addAction)
    }

    private fun isHeadUnitEnvironment(context: Context): Boolean {
        val isAutomotive = runCatching {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)
        }.getOrDefault(false)
        val battery = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return isAutomotive
        val present = battery.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true)
        val voltage = battery.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)
        val tech = battery.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY)
        val status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val rawLevel = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val levelPct = if (rawLevel >= 0) (rawLevel * 100) / scale else -1
        val plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val hasTelephony = runCatching {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        }.getOrDefault(false)
        val isCarMode = runCatching {
            val uiMode = context.getSystemService(UiModeManager::class.java)
            uiMode?.currentModeType == Configuration.UI_MODE_TYPE_CAR
        }.getOrDefault(false)
        return WakeRules.isLikelyHeadUnit(
            batteryPresent = present,
            voltageMv = voltage,
            batteryTechnology = tech,
            batteryStatus = status,
            isAutomotive = isAutomotive,
            isCarUiMode = isCarMode,
            batteryLevel = levelPct,
            batteryPlugged = plugged,
            hasTelephony = hasTelephony,
            hasProximitySensor = hasTelephony && levelPct == 100 && plugged > 0 && runCatching {
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_SENSOR_PROXIMITY)
            }.getOrDefault(false)
        )
    }

    companion object {
        private const val TAG = "DeviceWake"
        private const val USER_PRESENT_GRACE_MS = 15_000L
    }
}

/** The signals of a start and of a waking, and how often they open the app. Pure; unit-tested. */
object WakeRules {
    /** A full start, the quick ones (HTC, MediaTek's quick boot and IPO), the vendors' ignition. */
    val STARTS = setOf(
        Intent.ACTION_BOOT_COMPLETED,
        "android.intent.action.QUICKBOOT_POWERON",
        "com.htc.intent.action.QUICKBOOT_POWERON",
        "android.intent.action.ACTION_BOOT_IPO"
    )

    /** Vendor ignition actions also declared in AndroidManifest (avoid duplicate firing on API < 26). */
    val MANIFEST_VENDOR_WAKES = setOf(
        "com.fyt.boot.ACCON",
        "com.glsx.boot.ACCON",
        "com.cayboy.action.ACC_ON",
        "com.carboy.action.ACC_ON",
        "com.xyauto.broadcast.ACC_ON",
        "com.ts.MainUI.ACC_ON",
        "com.qf.action.ACC_ON",
        "com.microntek.bootcheck",
        "com.hct.boot",
        "com.forfan.accon",
        "com.tw.acc.on",
        "com.dudu.acc.on",
        "com.autochips.acc.on",
        "com.syu.ms.accon"
    )

    /** The ignition turned on plus dynamic USER_PRESENT unlock wake (never registered statically in manifest). */
    val VENDOR_WAKES = MANIFEST_VENDOR_WAKES + Intent.ACTION_USER_PRESENT

    /** Ignition off / head-unit sleep or shutdown: pause playback immediately (Issue #46 Voyah/FYT/GLSX). */
    val VENDOR_SLEEPS = setOf(
        "com.fyt.boot.ACCOFF",
        "com.glsx.boot.ACCOFF",
        "com.cayboy.action.ACC_OFF",
        "com.carboy.action.ACC_OFF",
        "com.xyauto.broadcast.ACC_OFF",
        "com.ts.MainUI.ACC_OFF",
        "com.qf.action.ACC_OFF",
        "com.forfan.accoff",
        "com.tw.acc.off",
        "com.dudu.acc.off",
        "com.autochips.acc.off",
        "com.syu.ms.accoff",
        Intent.ACTION_SHUTDOWN
    )

    /** The screen dark at least this long before it came on: a sleep of the unit, not a glance. */
    const val LONG_SLEEP_MS = 60_000L

    /** One start opens the app once: the boot and the ignition of the same start do not open it twice. */
    const val ONCE_PER_MS = 60_000L

    private val REAL_BATTERY_TECHNOLOGIES = setOf("li-ion", "liion", "li-poly", "li-polymer", "li-po", "lipo", "lifepo4")

    fun isStart(action: String?): Boolean = action != null && (action in STARTS || action in VENDOR_WAKES || action == "SCREEN_ON")

    fun isWakeSignal(action: String?): Boolean =
        action != null && (action in VENDOR_WAKES || action == "SCREEN_ON" || action == Intent.ACTION_USER_PRESENT)

    fun isSleep(action: String?): Boolean = action != null && action in VENDOR_SLEEPS

    /** Whether a start at [now] opens the app, the last having opened it at [lastAt]. */
    fun opens(now: Long, lastAt: Long): Boolean = lastAt == 0L || now - lastAt >= ONCE_PER_MS

    /**
     * Head units often have no battery or report a fake Battery HAL (0 mV or fake 4000-4200 mV pinned at 100% AC,
     * empty technology, or no telephony). Phones/tablets with real batteries (including Android Auto's
     * UI_MODE_TYPE_CAR) must never be mistaken for head units on normal screen-off.
     */
    fun isLikelyHeadUnit(
        batteryPresent: Boolean,
        voltageMv: Int,
        batteryTechnology: String?,
        batteryStatus: Int,
        isAutomotive: Boolean,
        @Suppress("UNUSED_PARAMETER") isCarUiMode: Boolean,
        batteryLevel: Int = -1,
        batteryPlugged: Int = -1,
        hasTelephony: Boolean = false,
        hasProximitySensor: Boolean = false
    ): Boolean {
        if (isAutomotive || !batteryPresent) return true
        // OEMs can omit the chemistry, report "LiIon", or expose a dual-cell pack
        // voltage. A real charge/discharge reading still identifies a mobile device.
        // A modem alone is not enough: LTE head units can have a dummy battery.
        val discharging = batteryStatus == BatteryManager.BATTERY_STATUS_DISCHARGING && batteryPlugged == 0
        val charging = batteryStatus == BatteryManager.BATTERY_STATUS_CHARGING && batteryPlugged > 0
        if (batteryLevel in 1..100 && discharging) return false
        val unpluggedWithModem = hasTelephony && batteryPlugged == 0
        if (batteryLevel in 1..99 && (charging || unpluggedWithModem)) return false
        val normalizedTech = batteryTechnology?.trim()?.lowercase(Locale.ROOT)
        // Some handsets report the charger or dual-cell voltage at 100%. Require
        // corroboration: a cellular modem alone is common on aftermarket head units.
        val fullHandset = batteryLevel == 100 && batteryPlugged > 0 && hasTelephony && hasProximitySensor &&
            (charging || batteryStatus == BatteryManager.BATTERY_STATUS_FULL)
        if (fullHandset && voltageMv in 2500..9200 && normalizedTech in REAL_BATTERY_TECHNOLOGIES) return false
        val telemetryOmitted = batteryLevel < 0 && batteryPlugged < 0
        val hasDynamicOrPhoneSignal = batteryLevel in 1..99 ||
            batteryPlugged == 0 ||
            hasTelephony ||
            (telemetryOmitted && (
                batteryStatus == BatteryManager.BATTERY_STATUS_DISCHARGING ||
                    batteryStatus == BatteryManager.BATTERY_STATUS_CHARGING
                ))
        val hasRealBattery = voltageMv in 2500..4600 &&
            normalizedTech in REAL_BATTERY_TECHNOLOGIES &&
            hasDynamicOrPhoneSignal
        return !hasRealBattery
    }
}

/**
 * From Android 15 «Поверх других приложений» lets an app open itself only while one of its windows is on the screen:
 * a window of a pixel, invisible and untouchable, for the moment of opening. Without it the opening was refused with
 * no error at all, and the start showed nothing.
 */
internal object VisiblePixel {
    @SuppressLint("InlinedApi")
    fun around(context: Context, open: () -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM || !Settings.canDrawOverlays(context)) {
            open()
            return
        }
        val main = Handler(Looper.getMainLooper())
        main.post {
            val manager = context.getSystemService(WindowManager::class.java)
            val pixel = View(context)
            val added = runCatching {
                manager.addView(
                    pixel,
                    WindowManager.LayoutParams(
                        1, 1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                        PixelFormat.TRANSLUCENT
                    )
                )
            }.isSuccess
            open()
            if (added) main.postDelayed({ runCatching { manager.removeView(pixel) } }, PIXEL_MS)
        }
    }

    private const val PIXEL_MS = 3_000L
}
