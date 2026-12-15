package com.korenskoy.yandexmusic.data.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Minimal platform-agnostic snapshot of an active recording configuration for unit tests. */
data class RecordingSnapshot(
    val sessionId: Int,
    val audioSource: Int
)

/**
 * Pure state machine for detecting an external voice assistant microphone session (e.g. Alice in Yandex Navigator)
 * without reacting to background always-on hotword mics or the app's own voice recognition (#57).
 */
class AssistantMicDetector {
    sealed interface Event {
        data object AssistantStarted : Event
        data class AssistantEnded(val durationMs: Long) : Event
    }

    private val baselineSessionIds = mutableSetOf<Int>()
    private var activeExternalSessionIds = emptySet<Int>()
    private var activeStartedAtMs: Long? = null

    val isAssistantMicActive: Boolean get() = activeExternalSessionIds.isNotEmpty()

    /** Captures recording session IDs that were already running when playback started. */
    @Synchronized
    fun captureBaseline(activeSessionIds: Set<Int>) {
        baselineSessionIds.clear()
        baselineSessionIds.addAll(activeSessionIds)
    }

    @Synchronized
    fun onRecordingsChanged(
        recordings: List<RecordingSnapshot>,
        ownVoiceSessionActive: Boolean,
        nowMs: Long = SystemClock.elapsedRealtime()
    ): Event? {
        if (ownVoiceSessionActive) return null
        val assistantSources = setOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC
        )
        val currentIds = recordings.asSequence()
            .filter { it.audioSource in assistantSources && it.sessionId !in baselineSessionIds }
            .map { it.sessionId }
            .toSet()

        val wasActive = activeExternalSessionIds.isNotEmpty()
        val nowActive = currentIds.isNotEmpty()
        activeExternalSessionIds = currentIds

        if (!wasActive && nowActive) {
            activeStartedAtMs = nowMs
            return Event.AssistantStarted
        }
        if (wasActive && !nowActive) {
            val started = activeStartedAtMs ?: nowMs
            activeStartedAtMs = null
            return Event.AssistantEnded((nowMs - started).coerceAtLeast(0L))
        }
        return null
    }

    @Synchronized
    fun reset() {
        baselineSessionIds.clear()
        activeExternalSessionIds = emptySet()
        activeStartedAtMs = null
    }
}

/**
 * Watches phone calls, HFP SCO audio channels, external assistant playback, and new external mic sessions
 * to handle head units (Voyah/Twix, Teyes/FYT) that omit or delay standard Android AudioFocus callbacks (#4, #8, #57).
 */
class CallAndAssistantWatch(
    private val context: Context,
    private val audioManager: AudioManager?,
    private val scope: CoroutineScope,
    private val ownSessionIdProvider: () -> Int,
    private val isOwnVoiceListening: () -> Boolean,
    private val shouldWatch: () -> Boolean,
    private val onInterruptStarted: (isAssistantOnly: Boolean) -> Unit,
    private val onInterruptEnded: (isAssistantOnly: Boolean, durationMs: Long) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private val micDetector = AssistantMicDetector()

    @Volatile
    private var scoConnected = false

    @Volatile
    private var modeInCall = false

    @Volatile
    private var playbackAssistantActive = false

    @Volatile
    private var lastCallEndedAtMs = 0L

    private var interruptActive = false
    private var interruptStartedAtMs = 0L
    private var interruptWasAssistantOnly = false
    private var endDebounceJob: Job? = null
    private var legacyModePollJob: Job? = null

    private var registered = false
    private var modeListener: Any? = null
    private var playbackCallback: Any? = null
    private var recordingCallback: Any? = null

    private val scoReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) return
            val state = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, AudioManager.SCO_AUDIO_STATE_DISCONNECTED)
            scoConnected = state == AudioManager.SCO_AUDIO_STATE_CONNECTED ||
                state == AudioManager.SCO_AUDIO_STATE_CONNECTING
            evaluateState(fromAssistantMic = false)
        }
    }

    fun isAssistantActive(): Boolean = playbackAssistantActive || micDetector.isAssistantMicActive

    fun isCallOrAssistantActive(): Boolean = modeInCall || scoConnected || isAssistantActive()

    fun isCallActiveOrCooldown(nowMs: Long = SystemClock.elapsedRealtime()): Boolean =
        modeInCall || scoConnected || (lastCallEndedAtMs > 0L && (nowMs - lastCallEndedAtMs) <= CALL_COOLDOWN_MS)

    fun captureMicBaseline() {
        val activeIds = runCatching {
            audioManager?.activeRecordingConfigurations.orEmpty().map { it.clientAudioSessionId }.toSet()
        }.getOrDefault(emptySet())
        micDetector.captureBaseline(activeIds)
    }

    fun start() {
        if (registered) return
        registered = true
        updateAudioMode(audioManager?.mode ?: AudioManager.MODE_NORMAL)

        runCatching {
            ContextCompat.registerReceiver(
                context,
                scoReceiver,
                IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
                ContextCompat.RECEIVER_EXPORTED
            )
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val listener = AudioManager.OnModeChangedListener { mode -> updateAudioMode(mode) }
            modeListener = listener
            runCatching { audioManager?.addOnModeChangedListener(context.mainExecutor, listener) }
        } else {
            legacyModePollJob = scope.launch {
                while (isActive) {
                    if (shouldWatch() || interruptActive) {
                        updateAudioMode(audioManager?.mode ?: AudioManager.MODE_NORMAL)
                    }
                    delay(LEGACY_MODE_POLL_MS)
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val cb = object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                    val ownSession = ownSessionIdProvider()
                    val list = configs.orEmpty()
                    val callUsage = list.any {
                        val u = it.audioAttributes.usage
                        u == AudioAttributes.USAGE_VOICE_COMMUNICATION || u == AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING
                    }
                    val assistantUsage = list.any {
                        val u = it.audioAttributes.usage
                        (u == AudioAttributes.USAGE_ASSISTANT || u == AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE) &&
                            it.audioAttributes.usage != AudioAttributes.USAGE_MEDIA &&
                            ownSession >= 0
                    }
                    playbackAssistantActive = assistantUsage
                    if (callUsage) modeInCall = true
                    else updateAudioMode(audioManager?.mode ?: AudioManager.MODE_NORMAL)
                    evaluateState(fromAssistantMic = false)
                }
            }
            playbackCallback = cb
            runCatching { audioManager?.registerAudioPlaybackCallback(cb, handler) }
        }

        val recCb = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                val snapshots = configs.orEmpty().map {
                    @Suppress("DEPRECATION")
                    RecordingSnapshot(it.clientAudioSessionId, it.clientAudioSource)
                }
                val event = micDetector.onRecordingsChanged(snapshots, isOwnVoiceListening())
                if (event is AssistantMicDetector.Event.AssistantStarted) {
                    evaluateState(fromAssistantMic = true)
                } else if (event is AssistantMicDetector.Event.AssistantEnded) {
                    evaluateState(fromAssistantMic = false, explicitDurationMs = event.durationMs)
                }
            }
        }
        recordingCallback = recCb
        runCatching { audioManager?.registerAudioRecordingCallback(recCb, handler) }
    }

    fun stop() {
        if (!registered) return
        registered = false
        endDebounceJob?.cancel()
        legacyModePollJob?.cancel()
        runCatching { context.unregisterReceiver(scoReceiver) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (modeListener as? AudioManager.OnModeChangedListener)?.let {
                runCatching { audioManager?.removeOnModeChangedListener(it) }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            (playbackCallback as? AudioManager.AudioPlaybackCallback)?.let {
                runCatching { audioManager?.unregisterAudioPlaybackCallback(it) }
            }
        }
        (recordingCallback as? AudioManager.AudioRecordingCallback)?.let {
            runCatching { audioManager?.unregisterAudioRecordingCallback(it) }
        }
        micDetector.reset()
    }

    private fun updateAudioMode(mode: Int) {
        val nextCall = mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_RINGTONE ||
            mode == AudioManager.MODE_IN_COMMUNICATION
        if (nextCall != modeInCall) {
            modeInCall = nextCall
            evaluateState(fromAssistantMic = false)
        }
    }

    private fun evaluateState(fromAssistantMic: Boolean, explicitDurationMs: Long? = null) {
        val activeNow = isCallOrAssistantActive()
        val callNow = modeInCall || scoConnected
        val assistantOnlyNow = !callNow && isAssistantActive()
        if (activeNow) {
            endDebounceJob?.cancel()
            if (!interruptActive) {
                interruptActive = true
                interruptStartedAtMs = SystemClock.elapsedRealtime()
                interruptWasAssistantOnly = assistantOnlyNow || fromAssistantMic
                onInterruptStarted(interruptWasAssistantOnly)
            } else if (callNow) {
                interruptWasAssistantOnly = false
            }
        } else if (interruptActive) {
            lastCallEndedAtMs = SystemClock.elapsedRealtime()
            endDebounceJob?.cancel()
            endDebounceJob = scope.launch {
                delay(END_DEBOUNCE_MS)
                if (!isCallOrAssistantActive() && interruptActive) {
                    val wasAssistant = interruptWasAssistantOnly
                    val duration = explicitDurationMs ?: (SystemClock.elapsedRealtime() - interruptStartedAtMs)
                    interruptActive = false
                    interruptWasAssistantOnly = false
                    lastCallEndedAtMs = SystemClock.elapsedRealtime()
                    onInterruptEnded(wasAssistant, duration)
                }
            }
        }
    }

    companion object {
        private const val END_DEBOUNCE_MS = 700L
        private const val LEGACY_MODE_POLL_MS = 500L
        private const val CALL_COOLDOWN_MS = 2_000L
    }
}
