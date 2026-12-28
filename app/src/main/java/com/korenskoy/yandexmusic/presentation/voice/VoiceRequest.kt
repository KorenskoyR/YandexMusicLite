package com.korenskoy.yandexmusic.presentation.voice

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import com.korenskoy.yandexmusic.MainActivity
import com.korenskoy.yandexmusic.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** A single request for all turns. Neither the partial hypothesis nor a launcher result survives recreation. */
internal class VoiceRequest(private val searchScreen: CoroutineScope? = null) {
    val fromSearch get() = searchScreen != null
    val canListen get() = searchScreen?.isActive != false
    fun retry() = if (canListen) VoiceRequest(searchScreen) else null

    var hearing by mutableStateOf<Listening.Hearing?>(null)
    var prompt by mutableStateOf<VoicePrompt?>(null)
    var error by mutableStateOf<Listening?>(null)
    var more by mutableStateOf(false)
    var external = false
    var interrupted = false
    val permission = CompletableDeferred<Boolean>()
    private var answer: CompletableDeferred<String?>? = null

    fun answer(phrase: String?) {
        answer?.complete(phrase)
    }

    suspend fun run(
        activity: MainActivity,
        lifecycle: Lifecycle,
        environment: () -> VoiceEnvironment,
        route: VoiceRoute
    ) = coroutineScope {
        val env = environment()
        val vm = env.vm
        val context = env.context
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        fun calling() = audio.mode == AudioManager.MODE_IN_CALL || audio.mode == AudioManager.MODE_IN_COMMUNICATION
        fun invalid() = interrupted || calling() || env.uid == null || env.uid != env.settings.profileKey ||
            !external && !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        if (invalid() || !canListen) return@coroutineScope
        val dialogue = VoiceDialogue(env.uid, VoiceContinuation.enabled(context))
        val recognizer = RecognizerSession(context)
        val owner = this
        val watchdog = launch {
            while (isActive) {
                if (invalid()) {
                    interrupted = true
                    owner.cancel()
                    break
                }
                delay(160)
            }
        }
        val paused = vm.pauseForVoice()
        val requestId = vm.voiceSessionId
        var resume = paused
        suspend fun listen(question: VoicePrompt? = null, consent: SensitiveAction? = null): String? {
            if (dialogue.closed || interrupted || !canListen) return null
            val followUp = dialogue.completed > 0 && question == null
            val timeout = when {
                followUp -> VoiceDialogue.NEXT_SPEECH_MS
                question == null && route == VoiceRoute.RECOGNIZER -> 14_000L
                else -> VoiceDialogue.CONSENT_MS
            }
            val promptText = question?.let {
                val choices = when {
                    it.consent || it.choices.lastOrNull() == "Отмена" -> " Скажите «${it.choices.first()}» или «Отмена»."
                    else -> " Назовите номер."
                }
                "${it.title} ${it.body}$choices"
            } ?: context.getString(R.string.voice_control_prompt)
            if (question != null && environment().car) say(context, promptText)
            if (interrupted || !canListen) return null
            // The confirmation clock starts after the car finishes reading the prompt aloud.
            if (consent != null) dialogue.request(consent, SystemClock.elapsedRealtime())
            val token = dialogue.listen()
            val text = when (route) {
                VoiceRoute.SYSTEM_WINDOW -> {
                    external = true
                    try {
                        val heard = activity.awaitVoiceInput(promptText, timeout) {
                            if (followUp) more = true else error = Listening.Failed(Listening.Why.OTHER)
                        }
                        val returned = withTimeoutOrNull(1_500L) {
                            lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
                        }
                        if (returned == null) {
                            interrupted = true
                            null
                        } else heard
                    } finally {
                        external = false
                    }
                }
                VoiceRoute.RECOGNIZER -> direct(recognizer, question, timeout, followUp)
                VoiceRoute.NONE -> {
                    error = Listening.Failed(Listening.Why.OTHER)
                    null
                }
            }
            if (invalid()) interrupted = true
            if (!dialogue.accept(token, env.uid) || interrupted || !canListen) return null
            return text
        }

        val executor = VoiceExecutor(environment, fromSearch) { question -> listen(question) }
        try {
            while (currentCoroutineContext().isActive && !dialogue.closed) {
                val raw = listen() ?: break
                if (!executor.sameSession()) break
                val command = executor.parse(raw)
                val sensitive = when {
                    command is SensitiveAction -> command
                    command == VoiceOp.EXIT_CAR && environment().settings.carOnlyMode -> SensitiveAction.CLASSIC
                    else -> null
                }
                val result = if (sensitive != null) {
                    val carOnly = environment().settings.carOnlyMode
                    val reply = listen(VoicePrompt.confirmation(sensitive), sensitive) ?: break
                    val confirmed = dialogue.confirm(VoiceGrammar.parse(reply), SystemClock.elapsedRealtime()) ?: break
                    if (!executor.sameSession() || environment().settings.carOnlyMode != carOnly) break
                    environment().confirmed(confirmed)
                } else executor.execute(command)
                if (result.playbackChanged) resume = false
                result.message?.let { text ->
                    Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
                    if (environment().car) say(context, text)
                }
                if (!dialogue.advance(result.finish || !canListen || !VoiceContinuation.enabled(context))) break
                // Allow the previous recognition service connection to close before another in-place command.
                delay(320L)
            }
        } finally {
            watchdog.cancel()
            dialogue.close()
            recognizer.stop()
            val safe = !invalid() && owner.isActive && executor.sameSession()
            // A successful asynchronous history selection may still need this pause if the entry is unavailable.
            if (!safe || resume) vm.resumeAfterVoice(safe && resume, requestId)
        }
    }

    private suspend fun direct(
        recognizer: RecognizerSession,
        question: VoicePrompt?,
        timeout: Long,
        followUp: Boolean
    ): String? {
        val reply = CompletableDeferred<String?>()
        answer = reply
        prompt = question
        hearing = Listening.Hearing()
        try {
            recognizer.start(timeout) { state ->
                if (!reply.isCompleted) {
                    when (state) {
                        is Listening.Hearing -> hearing = state
                        is Listening.Heard -> reply.complete(state.text)
                        else -> {
                            if (followUp && state is Listening.Failed && state.why == Listening.Why.OTHER) more = true
                            else if (state !is Listening.Missed) error = state
                            reply.complete(null)
                        }
                    }
                }
            }
            return reply.await()
        } finally {
            answer = null
            hearing = null
            prompt = null
            recognizer.stop()
            reply.cancel()
        }
    }
}

/** Only an installed Russian voice capable of offline synthesis. Do not speak over recognition. */
private suspend fun say(context: Context, text: String) {
    val ready = CompletableDeferred<Int>()
    val done = CompletableDeferred<Unit>()
    var tts: TextToSpeech? = null
    try {
        withTimeoutOrNull(9_000L) {
            val engine = TextToSpeech(context.applicationContext) { ready.complete(it) }
            tts = engine
            if (withTimeoutOrNull(1_500L) { ready.await() } != TextToSpeech.SUCCESS) return@withTimeoutOrNull
            val russian = engine.voices?.firstOrNull {
                it.locale.language == "ru" && !it.isNetworkConnectionRequired
            } ?: return@withTimeoutOrNull
            if (engine.setVoice(russian) != TextToSpeech.SUCCESS) return@withTimeoutOrNull
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) { done.complete(Unit) }
                @Deprecated("Required by the platform")
                override fun onError(utteranceId: String?) { done.complete(Unit) }
            })
            if (engine.speak(text.take(300), TextToSpeech.QUEUE_FLUSH, null, "voice") == TextToSpeech.SUCCESS) done.await()
        }
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: RuntimeException) {
        // Vendor TTS may disappear during initialization. The visible prompt is always available.
    } finally {
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
    }
}
