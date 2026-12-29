package com.korenskoy.yandexmusic.data.player

/** Main-thread only. A pause belongs to this mute until another playback request supersedes it. */
internal class MediaMute {
    private class Resume(val revision: Long, val action: () -> Unit)

    var muted: Boolean = false
        private set
    private var pending: Resume? = null

    fun cancelResume() {
        pending = null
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
        val owner = pending
        cancelResume()
        if (value) {
            if (active) {
                pause()
                // Keep the intent captured before pause cleared the controller's pending work.
                if (!interrupted) pending = Resume(revision(), resume)
            }
        } else if (owner != null && !interrupted && !active) {
            if (owner.revision == revision()) owner.action()
        }
    }
}
