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
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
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
class DeviceWake @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val playbackController: Provider<PlaybackController>,
    private val settings: SettingsRepository,
    private val audioFocusBridge: AudioFocusBridge
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var started = false
    private var screenOffAt = 0L
    @Volatile
    private var pauseOnHeadUnitSleepCached = true

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (val action = intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOffAt = SystemClock.elapsedRealtime()
                    if (isHeadUnitEnvironment(context) && pauseOnHeadUnitSleepCached) {
                        val pending = goAsync()
                        scope.launch {
                            try {
                                pauseAndReleaseForSleep("SCREEN_OFF")
                            } finally {
                                pending.finish()
                            }
                        }
                    }
                }
                Intent.ACTION_SCREEN_ON -> {
                    val prevOff = screenOffAt
                    screenOffAt = 0L
                    val slept = prevOff > 0 && SystemClock.elapsedRealtime() - prevOff >= WakeRules.LONG_SLEEP_MS
                    if (slept && isHeadUnitEnvironment(context)) DeviceStartReceiver.onStart(context, "SCREEN_ON")
                }
                else -> if (WakeRules.isSleep(action)) {
                    if (action == Intent.ACTION_SHUTDOWN || pauseOnHeadUnitSleepCached) {
                        val pending = goAsync()
                        scope.launch {
                            try {
                                pauseAndReleaseForSleep(action.orEmpty())
                            } finally {
                                pending.finish()
                            }
                        }
                    }
                } else if (WakeRules.isStart(action)) {
                    DeviceStartReceiver.onStart(context, action.orEmpty())
                }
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
        scope.launch {
            settings.pauseOnHeadUnitSleep.collect { pauseOnHeadUnitSleepCached = it }
        }
        val system = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SHUTDOWN)
        }
        runCatching {
            ContextCompat.registerReceiver(context, receiver, system, ContextCompat.RECEIVER_NOT_EXPORTED)
            if (isHeadUnitEnvironment(context)) {
                val vendors = IntentFilter().apply {
                    val wakes = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                        WakeRules.VENDOR_WAKES - WakeRules.MANIFEST_VENDOR_WAKES
                    } else {
                        WakeRules.VENDOR_WAKES
                    }
                    wakes.forEach(::addAction)
                    WakeRules.VENDOR_SLEEPS.filter { it != Intent.ACTION_SHUTDOWN }.forEach(::addAction)
                }
                // Sent by the units' own system apps: from outside the app
                ContextCompat.registerReceiver(context, receiver, vendors, ContextCompat.RECEIVER_EXPORTED)
            }
        }.onFailure { Log.w(TAG, "No listening for the waking", it) }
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
            isCarUiMode = isCarMode
        )
    }

    companion object {
        private const val TAG = "DeviceWake"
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

    /** The ignition turned on: FYT (Teyes, Joying and others), GLSX, Microntek, XYAuto, Topway, QF. */
    val VENDOR_WAKES = setOf(
        "com.fyt.boot.ACCON",
        "com.glsx.boot.ACCON",
        "com.cayboy.action.ACC_ON",
        "com.carboy.action.ACC_ON",
        "com.xyauto.broadcast.ACC_ON",
        "com.ts.MainUI.ACC_ON",
        "com.qf.action.ACC_ON"
    )

    /** Vendor ignition actions also declared in AndroidManifest (avoid duplicate firing on API < 26). */
    val MANIFEST_VENDOR_WAKES = setOf(
        "com.fyt.boot.ACCON",
        "com.glsx.boot.ACCON",
        "com.cayboy.action.ACC_ON",
        "com.carboy.action.ACC_ON"
    )

    /** Ignition off / head-unit sleep or shutdown: pause playback immediately (Issue #46 Voyah/FYT/GLSX). */
    val VENDOR_SLEEPS = setOf(
        "com.fyt.boot.ACCOFF",
        "com.glsx.boot.ACCOFF",
        "com.cayboy.action.ACC_OFF",
        "com.carboy.action.ACC_OFF",
        "com.xyauto.broadcast.ACC_OFF",
        "com.ts.MainUI.ACC_OFF",
        "com.qf.action.ACC_OFF",
        Intent.ACTION_SHUTDOWN
    )

    /** The screen dark at least this long before it came on: a sleep of the unit, not a glance. */
    const val LONG_SLEEP_MS = 2 * 60_000L

    /** One start opens the app once: the boot and the ignition of the same start do not open it twice. */
    const val ONCE_PER_MS = 60_000L

    fun isStart(action: String?): Boolean = action != null && (action in STARTS || action in VENDOR_WAKES || action == "SCREEN_ON")

    fun isSleep(action: String?): Boolean = action != null && action in VENDOR_SLEEPS

    /** Whether a start at [now] opens the app, the last having opened it at [lastAt]. */
    fun opens(now: Long, lastAt: Long): Boolean = lastAt == 0L || now - lastAt >= ONCE_PER_MS

    /**
     * Head units often have no battery or report a dummy Battery HAL (0 mV, empty technology, UNKNOWN status).
     * Phones/tablets with real batteries must never be mistaken for head units on normal screen-off.
     */
    fun isLikelyHeadUnit(
        batteryPresent: Boolean,
        voltageMv: Int,
        batteryTechnology: String?,
        batteryStatus: Int,
        isAutomotive: Boolean,
        isCarUiMode: Boolean
    ): Boolean {
        if (isAutomotive || !batteryPresent) return true
        // Phones/tablets with a real battery (including Android Auto's UI_MODE_TYPE_CAR) are never head units.
        if (voltageMv > 0) return false
        return isCarUiMode ||
            (batteryTechnology.isNullOrBlank() && batteryStatus == BatteryManager.BATTERY_STATUS_UNKNOWN)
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
