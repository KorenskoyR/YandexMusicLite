package com.korenskoy.yandexmusic.data.player

/** Buffering must settle even during audio-focus suppression; a ready episode may pause for focus. */
internal object PodcastRecoveryRules {
    fun shouldWatch(requested: Boolean, failed: Boolean, buffering: Boolean, ready: Boolean, suppressed: Boolean) =
        requested && !failed && (buffering || ready && !suppressed)

    fun hasActiveRequest(requested: Boolean, failed: Boolean, buffering: Boolean, ready: Boolean, suppressed: Boolean) =
        requested && !failed && !suppressed && (buffering || ready)
}

/** Watches forward audio position, not BUFFERING transitions. Brief bursts cannot reset the clock. */
internal class PodcastProgressWatchdog {
    enum class Decision { WAIT, RETRY, STOP }

    private var startAt: Long? = null
    private var startPosition = 0L
    private var retryUsed = false

    /** A new manual play has its own single retry budget. */
    fun newRequest() {
        retryUsed = false
        resetWindow()
    }

    /** Pause, seek, focus loss and completed playback clear the sample, not the retry budget. */
    fun resetWindow() {
        startAt = null
    }

    fun sample(nowMs: Long, positionMs: Long, speed: Float): Decision {
        val since = startAt
        if (since == null) {
            startAt = nowMs
            startPosition = positionMs
            return Decision.WAIT
        }
        val span = if (retryUsed) 10_000L else 14_000L
        if (nowMs - since < span) return Decision.WAIT
        val validSpeed = speed.takeIf { it.isFinite() && it in .5f..2f } ?: 1f
        val minimumAdvance = (span * validSpeed * .50f).toLong()
        val enough = positionMs >= startPosition && positionMs - startPosition >= minimumAdvance
        startAt = nowMs
        startPosition = positionMs
        if (enough) return Decision.WAIT
        return if (!retryUsed) {
            retryUsed = true
            Decision.RETRY
        } else Decision.STOP
    }
}
