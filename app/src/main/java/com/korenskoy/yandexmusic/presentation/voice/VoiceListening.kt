package com.korenskoy.yandexmusic.presentation.voice

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import android.util.Log
import com.korenskoy.yandexmusic.data.player.VoiceListeningState

/** What the app's own listening window shows. */
sealed interface Listening {
    /** Listening; [partial] is what is heard so far, [level] how loud (0..1). */
    data class Hearing(val partial: String = "", val level: Float = 0f) : Listening

    /** Heard [text]: it goes to the search. */
    data class Heard(val text: String) : Listening

    /** Nothing said, or nothing understood. */
    data object Missed : Listening

    /** The microphone is not allowed. */
    data object NoMic : Listening

    /** The recognition did not work: [why]. */
    data class Failed(val why: Why) : Listening

    enum class Why { NETWORK, LANGUAGE, OTHER }

    companion object {
        /** A [SpeechRecognizer] error, as the window shows it. Pure. */
        fun ofError(error: Int): Listening = when (error) {
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT, SpeechRecognizer.ERROR_NO_MATCH -> Missed
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> NoMic
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER,
            ERROR_SERVER_DISCONNECTED -> Failed(Why.NETWORK)
            ERROR_LANGUAGE_NOT_SUPPORTED, ERROR_LANGUAGE_UNAVAILABLE -> Failed(Why.LANGUAGE)
            else -> Failed(Why.OTHER)
        }

        /** How loud, from the service's level in dB (about −2 in silence to 10 aloud), 0..1. Pure. */
        fun levelOf(rmsDb: Float): Float = ((rmsDb + 2f) / 12f).coerceIn(0f, 1f)

        // SpeechRecognizer's errors of Android 12 and later, written out
        private const val ERROR_SERVER_DISCONNECTED = 11
        private const val ERROR_LANGUAGE_NOT_SUPPORTED = 12
        private const val ERROR_LANGUAGE_UNAVAILABLE = 13
    }
}

/**
 * One listening at a time through the device's speech recognition service. Used on the main thread, as the
 * service asks; [stop] lets the microphone go.
 */
internal class RecognizerSession(context: Context) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var held = false
    private var finished = true
    private var timeoutTask: Runnable? = null

    fun start(waitForSpeechMs: Long = HEARING_TIMEOUT_MS, onState: (Listening) -> Unit) {
        stop()
        VoiceListeningState.begin()
        held = true
        finished = false
        val r = createRecognizer()
        if (r == null) {
            finished = true
            release()
            onState(Listening.Failed(Listening.Why.OTHER))
            return
        }
        recognizer = r
        // recognizer identity guards against an old service callback following a retry.
        fun current(): Boolean = !finished && recognizer === r
        var partial = ""
        var level = 0f
        fun finish(state: Listening) {
            if (!current()) return
            finished = true
            release()
            onState(state)
        }
        // A partial hypothesis is for display only. In particular it must never authorise an action.
        val timeout = Runnable { finish(Listening.Missed) }
        timeoutTask = timeout
        mainHandler.postDelayed(timeout, waitForSpeechMs)
        var started = false
        fun speechStarted() {
            if (started || !current()) return
            started = true
            mainHandler.removeCallbacks(timeout)
            mainHandler.postDelayed(timeout, HEARING_TIMEOUT_MS)
        }
        val listener = object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (current()) onState(Listening.Hearing(partial, level))
            }
            override fun onBeginningOfSpeech() = speechStarted()
            override fun onRmsChanged(rmsdB: Float) {
                if (!current()) return
                level = Listening.levelOf(rmsdB)
                onState(Listening.Hearing(partial, level))
            }
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onError(error: Int) {
                Log.i(TAG, "Recognition error $error")
                finish(Listening.ofError(error))
            }
            override fun onResults(results: Bundle?) {
                val text = firstOf(results)
                finish(if (text.isNullOrBlank()) Listening.Missed else Listening.Heard(text))
            }
            override fun onPartialResults(partialResults: Bundle?) {
                if (!current()) return
                firstOf(partialResults)?.takeIf { it.isNotBlank() }?.let { speechStarted(); partial = it }
                onState(Listening.Hearing(partial, level))
            }
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        }
        runCatching {
            r.setRecognitionListener(listener)
            r.startListening(VoiceInput.listeningIntent(appContext))
        }.onFailure {
            Log.w(TAG, "Listening did not start", it)
            finish(Listening.Failed(Listening.Why.OTHER))
        }
    }

    private fun createRecognizer(): SpeechRecognizer? = runCatching {
        val saved = VoiceInput.savedRecognizer(appContext)
        val explicit = if (saved != null) VoiceInput.recognizers(appContext).firstOrNull { it.id == saved }?.component() else null
        when {
            explicit != null -> SpeechRecognizer.createSpeechRecognizer(appContext, explicit)
            else -> runCatching { SpeechRecognizer.createSpeechRecognizer(appContext) }.getOrNull()
                ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
                } else {
                    null
                }
        }
    }.onFailure { Log.w(TAG, "No speech recognizer", it) }.getOrNull()

    /** Stops listening and lets the microphone go; nothing more is told. */
    fun stop() {
        finished = true
        recognizer?.let { r -> runCatching { r.cancel() } }
        release()
    }

    private fun release() {
        timeoutTask?.let { mainHandler.removeCallbacks(it) }
        timeoutTask = null
        if (held) {
            held = false
            VoiceListeningState.end()
        }
        recognizer?.let { r ->
            runCatching { r.setRecognitionListener(null) }
            runCatching { r.destroy() }
        }
        recognizer = null
    }

    private fun firstOf(bundle: Bundle?): String? = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()

    private companion object {
        const val TAG = "VoiceListening"
        const val HEARING_TIMEOUT_MS = 14_000L
    }
}
