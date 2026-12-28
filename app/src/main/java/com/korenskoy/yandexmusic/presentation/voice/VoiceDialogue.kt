package com.korenskoy.yandexmusic.presentation.voice

/**
 * All callbacks are delivered on the main thread. A token belongs to exactly one listening attempt,
 * including a clarification. An invalid reply consumes the outstanding request rather than executing
 * a different command. Keep no spoken text here.
 */
internal class VoiceDialogue(private val profile: String?, continuous: Boolean) {
    private val limit = if (continuous) 3 else 1
    private var nextToken = 0
    private var activeToken: Int? = null
    private var answer: Answer? = null
    var closed: Boolean = false
        private set
    var completed: Int = 0
        private set

    private data class Answer(val expected: SensitiveAction, val expiresAt: Long)

    fun listen(): Int {
        check(!closed && activeToken == null)
        return (++nextToken).also { activeToken = it }
    }

    /** Consume before performing side effects, so a repeated result or a delayed timeout is a no-op. */
    fun accept(token: Int, current: String?): Boolean {
        if (closed || token != activeToken) return false
        activeToken = null
        if (profile != current) close()
        return !closed
    }

    fun request(action: SensitiveAction, now: Long) {
        check(!closed && activeToken == null && answer == null)
        answer = Answer(action, now + CONSENT_MS)
    }

    fun confirm(command: VoiceIntent, now: Long): SensitiveAction? {
        val pending = answer ?: return null
        answer = null
        if (!closed && now < pending.expiresAt && command == VoiceIntent.Consent(pending.expected)) return pending.expected
        close()
        return null
    }

    fun advance(stop: Boolean): Boolean {
        if (closed) return false
        completed++
        if (stop || completed >= limit) close()
        return !closed
    }

    fun close() {
        closed = true
        answer = null
        activeToken = null
    }

    companion object {
        const val CONSENT_MS = 15_000L
        const val NEXT_SPEECH_MS = 6_000L
    }
}
