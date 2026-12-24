package com.korenskoy.yandexmusic.data.reserve

/** Only an interrupted, resumable transfer is eligible for a short retry. */
internal class PrefetchBackoff(private val nowMs: () -> Long) {
    private data class Wait(val until: Long, val quickRetries: Int = 0, val server: Boolean = false)

    private val waits = mutableMapOf<String, Wait>()

    @Synchronized fun waiting(id: String): Boolean {
        val now = nowMs()
        waits.entries.removeAll { (_, wait) ->
            now >= wait.until && (wait.quickRetries == 0 || now - wait.until >= PrefetchPrefix.LIFETIME_MS)
        }
        return (waits[id]?.until ?: 0L) > now
    }

    @Synchronized fun interrupted(id: String) {
        val previous = waits[id]?.quickRetries ?: 0
        val pause = QUICK_RETRIES_MS.getOrNull(previous)
        if (pause == null) {
            defer(id)
        } else {
            waits[id] = Wait(nowMs() + pause, quickRetries = previous + 1)
        }
    }

    @Synchronized fun defer(id: String, retryAfterMs: Long? = null) {
        val now = nowMs()
        val pause = maxOf(FAILURE_MS, retryAfterMs ?: 0L)
        waits[id] = Wait(now + pause.coerceAtMost(Long.MAX_VALUE - now), server = retryAfterMs != null)
    }

    @Synchronized fun complete(id: String) {
        waits.remove(id)
    }

    @Synchronized fun clear() {
        waits.clear()
    }

    @Synchronized fun clearLocal() {
        waits.entries.removeAll { !it.value.server }
    }

    private companion object {
        val QUICK_RETRIES_MS = longArrayOf(5_000L, 30_000L)
        const val FAILURE_MS = 15 * 60_000L
    }
}
