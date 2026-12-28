package com.korenskoy.yandexmusic.data.player

/** Main-thread only. A pause belongs to this mute until another playback request supersedes it. */
internal class MediaMute {
    var muted: Boolean = false
        private set
    private var resumeRevision: Long? = null

    fun cancelResume() {
        resumeRevision = null
    }

    fun changed(
        value: Boolean,
        active: Boolean,
        interrupted: Boolean,
        revision: () -> Long,
        pause: () -> Unit,
        resume: () -> Unit
    ) {
        if (value == muted) return
        muted = value
        val owner = resumeRevision
        cancelResume()
        if (value) {
            if (active) {
                pause()
                if (!interrupted) resumeRevision = revision()
            }
        } else if (owner == revision() && !interrupted && !active) {
            resume()
        }
    }
}
