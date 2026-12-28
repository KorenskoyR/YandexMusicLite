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
    val audioSource: Int,
    val isSilenced: Boolean = false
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
        activeExternalSessionIds = activeExternalSessionIds - activeSessionIds
        if (activeExternalSessionIds.isEmpty()) activeStartedAtMs = null
    }

    @Synchronized
    fun onRecordingsChanged(
        recordings: List<RecordingSnapshot>,
        ownVoiceSessionActive: Boolean,
        nowMs: Long = SystemClock.elapsedRealtime()
    ): Event? {
        if (ownVoiceSessionActive) return null
        val assistantSources = setOf(MediaRecorder.AudioSource.VOICE_RECOGNITION)
        val currentIds = recordings.asSequence()
            .filter { !it.isSilenced && it.audioSource in assistantSources && it.sessionId !in baselineSessionIds }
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
    fun isFreshAssistantMic(
        nowMs: Long = SystemClock.elapsedRealtime(),
        maxAgeMs: Long = CallAndAssistantWatch.FRESH_MIC_WINDOW_MS
    ): Boolean {
        val started = activeStartedAtMs ?: return false
        return activeExternalSessionIds.isNotEmpty() && (nowMs - started) in 0L..maxAgeMs
    }

    @Synchronized
    fun activeSourcesSummary(): String =
        if (activeExternalSessionIds.isEmpty()) "none" else activeExternalSessionIds.joinToString(",")

    @Synchronized
    fun reset() {
        baselineSessionIds.clear()
        activeExternalSessionIds = emptySet()
        activeStartedAtMs = null
    }
}

/**
 * Reports confirmed call routes and their stable end separately from assistant diagnostics.
 * Neither playback usage nor a microphone alone can open the call gate.
 */
class CallAndAssistantWatch(
    private val context: Context,
    private val audioManager: AudioManager?,
    private val scope: CoroutineScope,
    private val ownSessionIdProvider: () -> Int,
    private val isOwnVoiceListening: () -> Boolean,
    private val shouldWatch: () -> Boolean,
    private val onInterruptStarted: (isAssistantOnly: Boolean) -> Unit,
    private val onInterruptEnded: (isAssistantOnly: Boolean, durationMs: Long) -> Unit,
    private val shouldWatchRecentlyPaused: () -> Boolean = { false },
    private val nowProvider: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private val handler = Handler(Looper.getMainLooper())
    private val micDetector = AssistantMicDetector()

    @Volatile
    private var scoConnected = false

    @Volatile
    internal var observedMode: Int = -1
        private set

    @Volatile
    private var modeInCall = false

    internal var onPromptChanged: ((FocusEvent) -> Unit)? = null

    @Volatile
    private var hasNavigationPlayback = false

    @Volatile
    private var playbackAssistantActive = false

    @Volatile
    private var hasCallPlayback = false

    @Volatile
    private var activeUsagesSnapshot: List<Int> = emptyList()

    @Volatile
    private var activeMicSourcesSnapshot: List<Int> = emptyList()

    @Volatile
    private var lastCallEndedAtMs = 0L

    private var interruptActive = false
    private var assistantInterruptActive = false
    private var endDebounceJob: Job? = null
    private var legacyModePollJob: Job? = null
    private var callRecheckJob: Job? = null
    private var playingModeJob: Job? = null

    private var registered = false
    private var modeListener: Any? = null
    private var playbackCallback: Any? = null
    private var recordingCallback: Any? = null

    private val scoReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) return
            val state = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, AudioManager.SCO_AUDIO_STATE_DISCONNECTED)
            val nextSco = isScoCallConnected(state)
            if (nextSco != scoConnected) {
                scoConnected = nextSco
                evaluateCallState()
            }
        }
    }

    private fun safeElapsedMs(): Long = try {
        nowProvider()
    } catch (_: RuntimeException) {
        0L
    }

    fun isCallActive(): Boolean = modeInCall || scoConnected

    private fun isCallSignalOrHoldActive(): Boolean = isCallActive() || (interruptActive && hasCallPlayback)

    fun isScoConnected(): Boolean = scoConnected

    fun isStrictAssistantInterrupt(nowMs: Long = safeElapsedMs()): Boolean = evaluateStrictAssistant(
        hasNavigationPlayback = hasNavigationPlayback,
        hasAssistantPlayback = playbackAssistantActive,
        isFreshAssistantMic = micDetector.isFreshAssistantMic(nowMs, FRESH_MIC_WINDOW_MS)
    )

    fun isAssistantActive(): Boolean = isStrictAssistantInterrupt()

    fun isCallOrAssistantActive(): Boolean = isCallSignalOrHoldActive() || isStrictAssistantInterrupt()

    fun isCallActiveOrCooldown(nowMs: Long = safeElapsedMs()): Boolean =
        interruptActive || isCallActive() || (lastCallEndedAtMs > 0L && (nowMs - lastCallEndedAtMs) <= CALL_COOLDOWN_MS)

    fun diagnosticSnapshot(): String {
        // Called before a focus pause. Formatting must not wait on a synchronous AudioManager binder call.
        val mode = observedMode.takeIf { it >= 0 }?.let(::audioModeName) ?: "UNKNOWN"
        val usages = activeUsagesSnapshot.joinToString(",", prefix = "[", postfix = "]") { usageName(it) }
        val mics = activeMicSourcesSnapshot.joinToString(",", prefix = "[", postfix = "]") { micSourceName(it) }
        return "observedMode=$mode sco=$scoConnected nav=$hasNavigationPlayback " +
            "asst=$playbackAssistantActive callPb=$hasCallPlayback extMic=${micDetector.activeSourcesSummary()} usages=$usages mics=$mics"
    }

    fun captureMicBaseline() {
        val activeIds = runCatching {
            audioManager?.activeRecordingConfigurations.orEmpty().map { it.clientAudioSessionId }.toSet()
        }.getOrDefault(emptySet())
        micDetector.captureBaseline(activeIds)
    }

    fun start() {
        if (registered) return
        registered = true
        refreshAudioMode()

        runCatching {
            ContextCompat.registerReceiver(
                context,
                scoReceiver,
                IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
                ContextCompat.RECEIVER_EXPORTED
            )
        }

        val manager = audioManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && manager != null) {
            val listener = AudioManager.OnModeChangedListener { mode -> updateAudioMode(mode) }
            runCatching { manager.addOnModeChangedListener(context.mainExecutor, listener) }
                .onSuccess { modeListener = listener }
        }
        if (modeListener == null && manager != null) {
            legacyModePollJob = scope.launch {
                while (isActive) {
                    if (shouldWatch() || interruptActive || shouldWatchRecentlyPaused()) {
                        refreshAudioMode()
                    }
                    delay(LEGACY_MODE_POLL_MS)
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val cb = object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                    handlePlaybackUsages(configs.orEmpty().map { it.audioAttributes.usage }.distinct())
                }
            }
            playbackCallback = cb
            runCatching { audioManager?.registerAudioPlaybackCallback(cb, handler) }
        }

        val recCb = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                val snapshots = configs.orEmpty().map {
                    @Suppress("DEPRECATION")
                    val silenced = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) it.isClientSilenced else false
                    @Suppress("DEPRECATION")
                    RecordingSnapshot(it.clientAudioSessionId, it.clientAudioSource, silenced)
                }
                handleRecordings(snapshots)
            }
        }
        recordingCallback = recCb
        runCatching { audioManager?.registerAudioRecordingCallback(recCb, handler) }
    }

    /**
     * A head unit may switch to IN_CALL with neither focus loss, a visible voice stream
     * nor a mode callback. Check the real mode only during playback. A confirmed call
     * has its own recovery loop and older systems already use legacyModePollJob.
     */
    internal fun onPlaybackActivity(active: Boolean) {
        if (!active) {
            playingModeJob?.cancel()
            playingModeJob = null
            return
        }
        if (!registered || modeListener == null || playingModeJob?.isActive == true) return
        playingModeJob = scope.launch {
            while (isActive) {
                delay(CALL_RECHECK_MS)
                if (!interruptActive && shouldWatch()) refreshAudioMode()
            }
        }
    }

    fun stop() {
        if (!registered) return
        onPlaybackActivity(false)
        registered = false
        endDebounceJob?.cancel()
        legacyModePollJob?.cancel()
        callRecheckJob?.cancel()
        runCatching { context.unregisterReceiver(scoReceiver) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (modeListener as? AudioManager.OnModeChangedListener)?.let {
                runCatching { audioManager?.removeOnModeChangedListener(it) }
            }
            modeListener = null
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
        scoConnected = false
        modeInCall = false
        hasNavigationPlayback = false
        playbackAssistantActive = false
        hasCallPlayback = false
        interruptActive = false
        assistantInterruptActive = false
        lastCallEndedAtMs = 0L
        activeUsagesSnapshot = emptyList()
        activeMicSourcesSnapshot = emptyList()
    }

    private fun handlePlaybackUsages(usages: List<Int>) {
        val ownSession = ownSessionIdProvider()
        val prevCallPlayback = hasCallPlayback
        val navigation = hasNavigationPlayback
        val assistant = playbackAssistantActive
        activeUsagesSnapshot = usages
        hasNavigationPlayback = AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE in usages
        playbackAssistantActive = shouldTreatPlaybackAsAssistant(usages, ownSession)
        // Navigation alone must never arm call interruption. A concurrent prompt must not
        // hide the continuing voice route of an already confirmed call either.
        val voiceActive = hasActiveCallPlayback(usages, hasNavigationPlayback = false)
        hasCallPlayback = voiceActive && (interruptActive || !hasNavigationPlayback)
        // The voice stream may arrive before the mode listener. Only a confirmed mode
        // or SCO can start a call pause, never the presence of voice audio on its own.
        val checkMode = voiceActive || AudioAttributes.USAGE_NOTIFICATION_RINGTONE in usages
        if (registered && !interruptActive && checkMode) {
            refreshAudioMode()
        } else if (interruptActive && hasCallPlayback != prevCallPlayback) {
            evaluateCallState()
        }
        // Android can duck at the mixer without a Media3 command. Usage is an observation only.
        if (navigation != hasNavigationPlayback) {
            onPromptChanged?.invoke(if (hasNavigationPlayback) FocusEvent.NAV_AUDIO else FocusEvent.NAV_END)
        }
        if (assistant != playbackAssistantActive) {
            onPromptChanged?.invoke(if (playbackAssistantActive) FocusEvent.ASSISTANT_AUDIO else FocusEvent.AUDIO_END)
        }
    }

    private fun handleRecordings(snapshots: List<RecordingSnapshot>) {
        activeMicSourcesSnapshot = snapshots.map { it.audioSource }.distinct()
        val event = micDetector.onRecordingsChanged(snapshots, isOwnVoiceListening(), safeElapsedMs())
        when (event) {
            AssistantMicDetector.Event.AssistantStarted -> {
                val canInterrupt = !interruptActive && !isCallSignalOrHoldActive() && !assistantInterruptActive
                if (canInterrupt && shouldWatch()) {
                    assistantInterruptActive = true
                    onInterruptStarted(true)
                }
            }
            is AssistantMicDetector.Event.AssistantEnded -> {
                if (assistantInterruptActive) {
                    assistantInterruptActive = false
                    if (!interruptActive && !isCallSignalOrHoldActive()) {
                        onInterruptEnded(true, event.durationMs)
                    }
                }
            }
            null -> Unit
        }
    }

    internal fun onPlaybackUsagesForTest(usages: List<Int>) = handlePlaybackUsages(usages.distinct())

    internal fun onRecordingsForTest(snapshots: List<RecordingSnapshot>) = handleRecordings(snapshots)

    internal fun onAudioModeForTest(mode: Int) = updateAudioMode(mode)

    internal fun refreshAudioMode() {
        val mode = runCatching { audioManager?.mode }.getOrNull() ?: return
        updateAudioMode(mode)
    }

    internal fun onScoConnectedForTest(connected: Boolean) {
        if (connected != scoConnected) {
            scoConnected = connected
            evaluateCallState()
        }
    }

    private fun updateAudioMode(mode: Int) {
        observedMode = mode
        val nextCall = AudioFocusBridge.isCallAudioMode(mode)
        if (nextCall != modeInCall) {
            modeInCall = nextCall
            evaluateCallState()
        }
    }

    /**
     * A head unit can omit the last mode or playback change. Reconcile only an
     * existing call against current Android state. Never synthesize focus gain,
     * assume a missing SCO disconnect, or treat a failed query as an empty list.
     */
    private fun recheckCallUntilEnded() {
        if (!registered || audioManager == null) return
        callRecheckJob?.cancel()
        callRecheckJob = scope.launch {
            while (isActive && interruptActive) {
                delay(CALL_RECHECK_MS)
                // Older Android versions already poll mode while interruptActive.
                if (modeListener != null && modeInCall) refreshAudioMode()
                if (!isCallActive() && hasCallPlayback) refreshCallPlayback()
            }
        }
    }

    private fun refreshCallPlayback() {
        val manager = audioManager ?: return
        if (!registered || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val usages = runCatching {
            manager.activePlaybackConfigurations.map { it.audioAttributes.usage }.distinct()
        }.getOrNull() ?: return
        handlePlaybackUsages(usages)
    }

    /** Autonomous pause/resume without AudioFocus fires ONLY for confirmed calls (modeInCall or SCO_CONNECTED). */
    private fun evaluateCallState() {
        if (isCallActive()) {
            endDebounceJob?.cancel()
            if (!interruptActive) {
                interruptActive = true
                hasCallPlayback = hasActiveCallPlayback(activeUsagesSnapshot, hasNavigationPlayback = false)
                recheckCallUntilEnded()
                onInterruptStarted(false)
            }
        } else if (interruptActive) {
            if (hasCallPlayback) {
                // Keep call pause held while outgoing ringback / signalling playback continues.
                endDebounceJob?.cancel()
                return
            }
            lastCallEndedAtMs = safeElapsedMs()
            endDebounceJob?.cancel()
            endDebounceJob = scope.launch {
                delay(END_DEBOUNCE_MS)
                // A new call may already block AudioFocusBridge before its mode callback arrives.
                refreshAudioMode()
                // Ringback from a second call may already have started without its callback.
                if (!isCallActive()) refreshCallPlayback()
                if (!isCallSignalOrHoldActive() && interruptActive) {
                    interruptActive = false
                    callRecheckJob?.cancel()
                    lastCallEndedAtMs = safeElapsedMs()
                    onInterruptEnded(false, 0L)
                }
            }
        }
    }

    companion object {
        /** Debounce after call/SCO drops so ringback-to-answer flicker does not steal focus back prematurely. */
        internal const val END_DEBOUNCE_MS = 1_800L
        private const val LEGACY_MODE_POLL_MS = 500L
        private const val CALL_RECHECK_MS = 1_000L
        private const val CALL_COOLDOWN_MS = 4_500L
        internal const val FRESH_MIC_WINDOW_MS = 3_000L
        /** AudioAttributes.USAGE_ASSISTANT (API 26+): kept as a constant for minSdk 25 lint safety. */
        internal const val USAGE_ASSISTANT = 16

        internal fun isScoCallConnected(scoState: Int): Boolean =
            scoState == AudioManager.SCO_AUDIO_STATE_CONNECTED

        internal fun shouldTreatPlaybackAsAssistant(usages: Collection<Int>, ownSessionId: Int): Boolean =
            ownSessionId >= 0 && USAGE_ASSISTANT in usages

        internal fun hasActiveCallPlayback(usages: Collection<Int>, hasNavigationPlayback: Boolean): Boolean =
            !hasNavigationPlayback && (
                AudioAttributes.USAGE_VOICE_COMMUNICATION in usages ||
                    AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING in usages
                )

        internal fun evaluateStrictAssistant(
            hasNavigationPlayback: Boolean,
            hasAssistantPlayback: Boolean = false,
            isFreshAssistantMic: Boolean
        ): Boolean = isFreshAssistantMic && (!hasNavigationPlayback || hasAssistantPlayback)

        internal fun audioModeName(mode: Int): String = when (mode) {
            AudioManager.MODE_NORMAL -> "NORMAL"
            AudioManager.MODE_RINGTONE -> "RINGTONE"
            AudioManager.MODE_IN_CALL -> "IN_CALL"
            AudioManager.MODE_IN_COMMUNICATION -> "IN_COMM"
            4 -> "CALL_SCREENING"
            5 -> "CALL_REDIRECT"
            6 -> "COMM_REDIRECT"
            else -> "MODE_$mode"
        }

        private fun usageName(usage: Int): String = when (usage) {
            AudioAttributes.USAGE_MEDIA -> "MEDIA"
            AudioAttributes.USAGE_VOICE_COMMUNICATION -> "VOICE_COMM"
            AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING -> "VOICE_SIG"
            AudioAttributes.USAGE_ALARM -> "ALARM"
            AudioAttributes.USAGE_NOTIFICATION -> "NOTIF"
            AudioAttributes.USAGE_NOTIFICATION_RINGTONE -> "RINGTONE"
            AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE -> "NAV"
            USAGE_ASSISTANT -> "ASSISTANT"
            else -> "U$usage"
        }

        private fun micSourceName(source: Int): String = when (source) {
            MediaRecorder.AudioSource.MIC -> "MIC"
            MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_REC"
            MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMM"
            else -> "SRC_$source"
        }
    }
}
