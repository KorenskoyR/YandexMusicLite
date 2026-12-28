package com.korenskoy.yandexmusic.data.player

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.korenskoy.yandexmusic.domain.model.StartMusic
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/** Whether the app may start sound right now: Android 12+ forbids starting the player's service from the background. */
object AppPresence {
    private val visibleActivitiesCount = AtomicInteger(0)

    var visibleActivities: Int
        get() = visibleActivitiesCount.get()
        set(value) {
            visibleActivitiesCount.set(value.coerceAtLeast(0))
        }

    fun incrementVisibleActivities(): Int = visibleActivitiesCount.incrementAndGet()

    fun decrementVisibleActivities(): Int = visibleActivitiesCount.updateAndGet { (it - 1).coerceAtLeast(0) }

    @Volatile
    var playerServiceRunning: Boolean = false

    @Volatile
    var playerServiceInForeground: Boolean = false

    @Volatile
    var foregroundPromiseActive: Boolean = false

    @Volatile
    var callActiveOrCooldownProvider: (() -> Boolean)? = null

    @Volatile
    var mediaButtonHandler: ((Int) -> Boolean)? = null

    val isInForeground: Boolean
        get() = visibleActivities > 0 || playerServiceInForeground

    val canStartPlayback: Boolean
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            visibleActivities > 0 || playerServiceInForeground
        } else {
            visibleActivities > 0 || playerServiceRunning
        }
}

internal object BluetoothAutoplayRules {
    fun canResumeBlip(audioMode: Int, canStartPlayback: Boolean, externalMusicActive: Boolean): Boolean =
        canStartPlayback && !externalMusicActive && !AudioFocusBridge.isCallAudioMode(audioMode)

    fun canAutoPlay(
        isBluetooth: Boolean,
        autoplayEnabled: Boolean,
        canStartPlayback: Boolean,
        audioMode: Int,
        externalMusicActive: Boolean,
        lastStopCause: StopCause?
    ): Boolean = isBluetooth &&
        autoplayEnabled &&
        canStartPlayback &&
        !AudioFocusBridge.isCallAudioMode(audioMode) &&
        !externalMusicActive &&
        lastStopCause != StopCause.FOCUS_LOST &&
        lastStopCause?.byListener != true
}

/**
 * "Bluetooth of the car": the music starts when a Bluetooth audio output appears (the phone connected to
 * the car). Outputs already connected when the app starts do not count, nor does anything while music plays.
 *
 * Whatever the setting, headphones or a Bluetooth output back within seconds of going away (a car's Bluetooth
 * that drops for a moment) bring back the music their going away paused.
 */
@Singleton
class BluetoothAutoplay @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: SettingsRepository,
    private val auth: AuthRepository,
    private val playback: PlaybackController
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var baseline: Set<Int>? = null
    private var started = false
    private var connectJob: Job? = null

    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            val outputs = addedDevices.filter { it.isSink && it.type in PERSONAL_OUTPUTS }
            // The first call lists what is already connected; only what appears later is a new connection
            val known = baseline
            if (known == null) {
                baseline = outputs.map { it.id }.toSet()
                return
            }
            baseline = known + outputs.map { it.id }
            val fresh = outputs.filter { it.id !in known }
            if (fresh.isNotEmpty()) onConnected(fresh)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            baseline = baseline?.minus(removedDevices.map { it.id }.toSet())
        }
    }

    fun start() {
        if (started) return
        started = true
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching { audioManager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper())) }
            .onFailure { Log.w(TAG, "Audio devices are not observable here", it) }
    }

    private fun onConnected(outputs: List<AudioDeviceInfo>) {
        connectJob?.cancel()
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val owner = auth.sessionGeneration
        val revision = playback.playbackRequestRevision
        fun eligible() = owner == auth.sessionGeneration && !auth.getToken().isNullOrEmpty() &&
            revision == playback.playbackRequestRevision && playback.canStartFromOutput &&
            AppPresence.callActiveOrCooldownProvider?.invoke() != true
        connectJob = scope.launch {
            if (!eligible()) return@launch
            if (BluetoothAutoplayRules.canResumeBlip(manager.mode, AppPresence.canStartPlayback, manager.isMusicActive) &&
                playback.resumeAfterOutputBlip()
            ) {
                Log.i(TAG, "The output came back at once: the music plays on")
                return@launch
            }
            val bluetoothIds = outputs.filter { it.type in BLUETOOTH_OUTPUTS }.map { it.id }
            if (bluetoothIds.isEmpty() || !settings.bluetoothAutoplay.first()) return@launch
            playback.awaitRestoredSession()
            val startMode = settings.startMusic.first()
            // Restoration and settings reads can outlive a call, route, manual pause or account.
            val enabled = settings.bluetoothAutoplay.first()
            if (!eligible()) return@launch
            val canAutoPlay = BluetoothAutoplayRules.canAutoPlay(
                isBluetooth = bluetoothIds.any { baseline?.contains(it) == true },
                autoplayEnabled = enabled,
                canStartPlayback = AppPresence.canStartPlayback,
                audioMode = manager.mode,
                externalMusicActive = manager.isMusicActive,
                lastStopCause = playback.lastStopCause()
            )
            if (!canAutoPlay) return@launch
            if (startMode == StartMusic.WAVE && playback.currentSource.value != PlaylistSource.VIBE) {
                playback.playMyVibe()
            } else {
                playback.play()
            }
        }
    }

    internal companion object {
        const val TAG = "BluetoothAutoplay"
        val BLUETOOTH_OUTPUTS = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            26, // TYPE_BLE_HEADSET (Android 12)
            27 // TYPE_BLE_SPEAKER (Android 12)
        )

        /** Headphones of any kind and media Bluetooth outputs (excluding call SCO channel): what going away pauses the music. */
        val PERSONAL_OUTPUTS = BLUETOOTH_OUTPUTS + setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            22 // TYPE_USB_HEADSET (Android 8)
        )
    }
}
