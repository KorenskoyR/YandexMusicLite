package com.korenskoy.yandexmusic.data.download

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import com.korenskoy.yandexmusic.data.network.NetworkMonitor
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.repository.AccountSession
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

internal fun enqueuePolicyForAllWork(isRunning: Boolean, replaceIfNotRunning: Boolean): ExistingWorkPolicy =
    if (replaceIfNotRunning && !isRunning) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP

internal fun isActivelyRunningWork(states: List<WorkInfo.State>): Boolean =
    states.any { it == WorkInfo.State.RUNNING }

/**
 * Emits each newly completed "download all" outcome that had unavailable tracks, without dropping
 * the first run's completion and without re-emitting an old completion that already existed before subscription.
 */
internal fun Flow<List<WorkInfo>>.newSucceededOutcomes(): Flow<DownloadOutcome> = flow {
    var initialized = false
    var initialSucceededId: UUID? = null
    var lastEmittedId: UUID? = null
    collect { infos ->
        val succeeded = infos.firstOrNull { it.state == WorkInfo.State.SUCCEEDED }
        if (!initialized) {
            initialized = true
            initialSucceededId = succeeded?.id
            return@collect
        }
        if (succeeded == null || succeeded.id == initialSucceededId || succeeded.id == lastEmittedId) return@collect
        lastEmittedId = succeeded.id
        val done = succeeded.outputData.getInt(LikedTracksDownloadWorker.KEY_DONE, 0)
        val failed = succeeded.outputData.getInt(LikedTracksDownloadWorker.KEY_FAILED, 0)
        if (failed > 0) emit(DownloadOutcome(done, failed))
    }
}

/** State of the "download all liked" job: idle, waiting for a connection, or running. */
enum class DownloadQueueState { IDLE, WAITING, RUNNING }

/**
 * Maps the work states to one queue state; extracted as a pure function so it is unit-testable. A job queued while
 * there is a connection is about to start, not waiting for the network: "Ожидание сети" flashed for a moment on
 * every press with a good Wi-Fi (1.14.10).
 */
fun queueStateOf(states: List<WorkInfo.State>, connected: Boolean = false): DownloadQueueState = when {
    states.any { it == WorkInfo.State.RUNNING } -> DownloadQueueState.RUNNING
    states.any { it == WorkInfo.State.ENQUEUED || it == WorkInfo.State.BLOCKED } ->
        if (connected) DownloadQueueState.RUNNING else DownloadQueueState.WAITING
    else -> DownloadQueueState.IDLE
}

/** Schedules offline downloads in WorkManager (they survive the app being closed). */
@Singleton
class DownloadScheduler @Inject constructor(
    @ApplicationContext context: Context,
    network: NetworkMonitor,
    auth: AuthRepository
) {
    private val jobs = DownloadJobs(context, auth)

    /** True while the "download all liked" job is queued or running. */
    val isDownloadingAll: Flow<Boolean> = jobs.infos(DownloadJobs.ALL)
        .map { infos -> infos.any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED } }

    /**
     * Running vs merely waiting for a connection (or storage). Waiting stays visible and cancellable so a
     * job that cannot start yet (no network) can still be dismissed.
     */
    val downloadAllState: Flow<DownloadQueueState> = combine(
        jobs.infos(DownloadJobs.ALL),
        network.isConnectedFlow
    ) { infos, connected -> queueStateOf(infos.map { it.state }, connected) }

    /**
     * Each finished «Скачать всю коллекцию» with tracks that could not be downloaded: said once, so the listener
     * knows why the count stops short of the collection.
     */
    val downloadAllOutcomes: Flow<DownloadOutcome> = jobs.observe(DownloadJobs.ALL) { it.newSucceededOutcomes() }

    /** True while saved tracks are being re-downloaded in a better quality. */
    val isUpgradingQuality: Flow<Boolean> = jobs.infos(DownloadJobs.UPGRADE)
        .map { infos -> infos.any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED } }

    suspend fun isDownloadAllActivelyRunning(): Boolean =
        jobs.capture()?.let { jobs.running(it, DownloadJobs.ALL) } ?: false

    suspend fun downloadAllLiked(replaceIfNotRunning: Boolean = true) {
        val login = jobs.capture() ?: return
        val policy = enqueuePolicyForAllWork(jobs.running(login, DownloadJobs.ALL), replaceIfNotRunning)
        jobs.enqueue(login, DownloadJobs.ALL, policy)
    }

    /** A like made while the worker runs is taken by the next pass. */
    suspend fun downloadNewLikes(login: AccountSession) {
        jobs.enqueue(login, DownloadJobs.NEW, ExistingWorkPolicy.APPEND_OR_REPLACE)
    }

    suspend fun upgradeDownloadedQuality() {
        val login = jobs.capture() ?: return
        jobs.enqueue(login, DownloadJobs.UPGRADE, ExistingWorkPolicy.KEEP)
    }

    suspend fun downloadTrack(trackId: String) {
        val login = jobs.capture() ?: return
        jobs.enqueue(login, DownloadJobs.TRACK + trackId, ExistingWorkPolicy.KEEP)
    }

    fun cancelAll() = jobs.cancelLikes()

    internal suspend fun pause(account: UserAccount?) = jobs.pause(account)
    internal suspend fun resume() = jobs.resume()
    internal suspend fun discard(account: UserAccount) = jobs.discard(account)
}
