package com.korenskoy.yandexmusic.data.reserve

import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.DeliveryLevel
import com.korenskoy.yandexmusic.data.player.SoundQuality

internal object LookAhead {
    const val TARGET_MS = 12 * 60_000L
    const val MOBILE_BYTES = 20 * 1024L * 1024L

    fun depth(level: DeliveryLevel, quality: SoundQuality, restricted: Boolean): Int = when {
        restricted -> 0
        quality == SoundQuality.ECONOMY -> minOf(2, level.ahead)
        else -> level.ahead
    }

    /** Count positions including ready neighbours so that a cache hit cannot expand the window. */
    fun window(queue: Sequence<TrackDetailsDto>, depth: Int): List<TrackDetailsDto> {
        val result = mutableListOf<TrackDetailsDto>()
        var time = 0L
        for (track in queue.take(depth)) {
            if (time >= TARGET_MS || track.isRadio || track.isSpoken) break
            result.add(track)
            time += track.durationMs?.takeIf { it > 0L } ?: 210_000L
        }
        return result
    }
}

/** Include interrupted downloads. A played file releases its charge; abandoned ones age out. */
internal class AheadBudget(private val now: () -> Long = { android.os.SystemClock.elapsedRealtime() }) {
    private data class Charge(
        var bytes: Long, var until: Long, var ready: Boolean = false,
        var remainingMs: Long = 0, var playable: Long = 0
    )
    private val charges = mutableMapOf<String, Charge>()
    private val pending = mutableSetOf<String>()

    @Synchronized fun remaining(): Long {
        val t = now()
        charges.entries.removeAll { (!it.value.ready || it.key !in pending) && it.value.until <= t }
        return (LookAhead.MOBILE_BYTES - charges.values.sumOf { it.bytes }).coerceAtLeast(0)
    }

    @Synchronized fun updateQueue(ids: Collection<String>) {
        val until = now() + 15 * 60_000L
        for (id in pending) if (id !in ids) charges[id]?.until = until
        pending.clear()
        pending.addAll(ids)
    }

    @Synchronized fun add(id: String, bytes: Int): Boolean {
        val available = remaining()
        val entry = charges.getOrPut(id) { Charge(0, 0) }
        entry.bytes += bytes
        entry.until = now() + 15 * 60_000L
        return bytes <= available
    }

    @Synchronized fun ready(id: String, size: Long = Long.MAX_VALUE, durationMs: Long = 210_000L) {
        val charge = charges[id] ?: return
        charge.ready = true
        charge.playable = minOf(charge.bytes, size)
        charge.remainingMs = durationMs.coerceAtLeast(1L)
    }

    /** Release only time actually heard. A seek or skipping after one second cannot reset the cap. */
    @Synchronized fun heard(id: String, elapsedMs: Long) {
        val charge = charges[id] ?: return
        if (!charge.ready || charge.remainingMs <= 0L || elapsedMs <= 0) return
        val heard = elapsedMs.coerceAtMost(charge.remainingMs)
        val released = charge.playable * heard / charge.remainingMs
        charge.remainingMs -= heard
        charge.playable -= released
        charge.bytes -= released
        charge.until = now() + 15 * 60_000L
        if (charge.bytes <= 0) charges.remove(id)
    }
}
