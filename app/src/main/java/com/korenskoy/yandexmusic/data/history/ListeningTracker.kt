package com.korenskoy.yandexmusic.data.history

import android.content.Context
import android.os.SystemClock
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** One instance per playback, independent of stream URL, buffering and player swaps. */
internal class ListenMeter {
    private var last: Long? = null
    private var elapsed = 0L
    private var heard = 0L
    private var recorded = false

    fun discontinuity() { last = null }

    fun sample(position: Long, now: Long, duration: Long, audible: Boolean): Boolean {
        if (recorded) return false
        if (!audible || duration <= 0 || position < 0) {
            discontinuity()
            return false
        }
        val previous = last
        val dt = now - elapsed
        last = position
        elapsed = now
        if (previous == null || dt <= 0) return false
        val delta = position - previous
        // Smooth over the usual progress tick jitter. Explicit seeks reset the baseline separately.
        if (delta <= 0 || delta > dt + 250L) return false
        heard += delta
        if (heard < (duration + 1) / 2) return false
        recorded = true
        return true
    }
}

internal class ListeningTracker(
    context: Context,
    private val auth: AuthRepository,
    private val scope: CoroutineScope,
    private val onSpokenCheckpoint: () -> Unit = {}
) {
    private val store by lazy { ListeningStore.get(context) }
    private var meter = ListenMeter()
    private var ticket = -1L
    private var generation = -1L
    private var uid: String? = null
    private var part: TrackDetailsDto? = null
    private var lastPosition = -1L
    private var lastSave = -1L
    private var completed = false
    private var localWrite: Job? = null
    private var lastCheckpoint = 0L

    fun start(track: TrackDetailsDto?) {
        flush()
        part = track
        uid = auth.activeAccount.value?.takeIf { it.hasRealUid }?.uid
        generation = auth.sessionGeneration
        lastPosition = -1L
        lastSave = -1L
        completed = false
        localWrite = null
        lastCheckpoint = SystemClock.elapsedRealtime()
        meter = ListenMeter()
        ticket = -1L
    }

    private fun valid(owner: String, session: Long) =
        auth.sessionGeneration == session && auth.activeAccount.value?.uid == owner

    fun tick(id: String?, position: Long, source: String, playing: Boolean) {
        val track = part ?: return
        val owner = uid ?: return
        val session = generation
        val activePart = track.idString == id && playing
        if (!activePart || track.isRadio || !valid(owner, session)) {
            meter.discontinuity()
            return
        }
        if (track.isSpoken) {
            if (completed) return
            lastPosition = position
            if (kotlin.math.abs(position - lastSave) >= 5000) {
                flush(sync = SystemClock.elapsedRealtime() - lastCheckpoint >= 60_000L)
            }
            return
        }
        val revision = store.revision.value
        if (ticket != revision) {
            ticket = revision
            meter = ListenMeter()
        }
        if (meter.sample(position, SystemClock.elapsedRealtime(), track.durationMs ?: 0L, true)) {
            val event = ListenEvent.from(owner, track, source, System.currentTimeMillis())
            scope.launch { store.record(event, revision) { valid(owner, session) } }
        }
    }

    fun seek(position: Long) {
        meter.discontinuity()
        if (part?.isSpoken == true) {
            completed = false
            lastPosition = position
            flush()
        }
    }

    fun flush(finished: Boolean = false, sync: Boolean = true) {
        meter.discontinuity()
        val track = part?.takeIf { it.isSpoken } ?: return
        val owner = uid ?: return
        val album = track.albumId ?: return
        val session = generation
        if (completed || !valid(owner, session)) return
        if (!finished && lastPosition < 0L) return
        if (!finished && lastPosition == lastSave) {
            // A pause may coincide with the five-second local checkpoint. Wait for Room
            // without re-dating the same position or scheduling a duplicate upload.
            val write = localWrite?.takeIf { sync } ?: return
            localWrite = null
            lastCheckpoint = SystemClock.elapsedRealtime()
            scope.launch {
                write.join()
                if (!write.isCancelled && valid(owner, session)) onSpokenCheckpoint()
            }
            return
        }
        completed = finished
        lastSave = lastPosition
        val point = SpokenPoint(owner, track.idString, album, lastPosition.coerceAtLeast(0),
            track.durationMs ?: 0L, com.korenskoy.yandexmusic.data.network.TimeSync.currentTimeMillis(), finished)
        if (sync) lastCheckpoint = SystemClock.elapsedRealtime()
        val write = scope.launch {
            store.save(point) { valid(owner, session) }
            if (sync && valid(owner, session)) onSpokenCheckpoint()
        }
        localWrite = write.takeUnless { sync }
    }
}
