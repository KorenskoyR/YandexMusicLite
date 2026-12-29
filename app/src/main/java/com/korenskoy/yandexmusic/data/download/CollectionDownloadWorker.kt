package com.korenskoy.yandexmusic.data.download

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.censor.CensorBypassRepository
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager
import com.korenskoy.yandexmusic.data.reserve.RoadReserve
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlin.math.abs

/**
 * Downloads a kept playlist, album, or single track ([OfflineCollection.SINGLES_KEY]). Runs in WorkManager:
 * it survives closing the app, waits for a connection and shows progress in a notification. It reads the list
 * again after each pass, so tracks added meanwhile are fetched too. Uses the user's chosen download quality
 * (with fallback from dead censor-bypass mirrors to official streams) and prunes permanently unresolvable
 * singles when online so failed single downloads never stay stuck.
 */
class CollectionDownloadWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun offlineCollections(): OfflineCollections
        fun downloadManager(): TrackDownloadManager
        fun preloadManager(): TrackPreloadManager
        fun roadReserve(): RoadReserve
        fun authRepository(): AuthRepository
    }

    private val deps = EntryPointAccessors.fromApplication(context.applicationContext, Dependencies::class.java)
    private val key: String get() = inputData.getString(KEY_COLLECTION).orEmpty()
    private val login by lazy { DownloadJobs(applicationContext, deps.authRepository()).claim(inputData) }

    override suspend fun doWork(): Result {
        val owner = login ?: return Result.success()
        if (!owner.current()) return Result.success()
        return executeDownload(
            key = key,
            collections = deps.offlineCollections(),
            downloads = deps.downloadManager(),
            preload = deps.preloadManager(),
            runAttemptCount = runAttemptCount,
            isStopped = { isStopped || !owner.current() },
            reuse = { track, quality ->
                deps.downloadManager().copyFromReserve(track, quality, deps.roadReserve()) {
                    val account = deps.authRepository().getActiveAccount()
                    !isStopped && owner.current() && account?.hasVerifiedActivePlus() == true &&
                        deps.preloadManager().allowsDownloadNow(quality) &&
                        deps.offlineCollections().get(key)?.tracks?.any { it.idString == track.idString } == true
                }
            },
            isOnline = { isOnline() },
            noSpaceError = { applicationContext.getString(R.string.download_error_no_space) },
            unavailableError = { failedCount ->
                applicationContext.getString(R.string.download_all_some_unavailable, "0", failedCount.toString())
            },
            onTrackStart = { title, done, total, trackId ->
                owner.checkCurrent()
                setProgress(workDataOf(KEY_DONE to done, KEY_TOTAL to total, KEY_CURRENT to trackId))
                owner.checkCurrent()
                try {
                    setForeground(foregroundInfo(title, done, total))
                } catch (e: CancellationException) {
                    throw e
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    android.util.Log.w("CollectionDownloadWorker", "setForeground skipped on OEM", e)
                }
            }
        )
    }

    private fun isOnline(): Boolean = runCatching {
        val manager = applicationContext.getSystemService(ConnectivityManager::class.java)
        manager.getNetworkCapabilities(manager.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.getOrDefault(true)

    override suspend fun getForegroundInfo(): ForegroundInfo =
        foregroundInfo(if (login?.current() == true) deps.offlineCollections().get(key)?.title.orEmpty() else "", 0, 0)

    private fun foregroundInfo(title: String, done: Int, total: Int): ForegroundInfo {
        val context = applicationContext
        NotificationManagerCompat.from(context).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(context.getString(R.string.download_channel_name))
                .build()
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.offline_notification_title, title))
            .setContentText(if (total > 0) context.getString(R.string.download_progress_count, done, total) else null)
            .setProgress(total, done, total == 0)
            .setOngoing(true)
            .setSilent(true)
            // Stopped from the playlist's own button: that also takes it off the device, which a notification can't ask
            .build()
        // One notification per playlist: two playlists downloading at once don't take each other's place
        val notificationId = NOTIFICATION_BASE + abs(key.hashCode() % 1000)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notificationId, notification)
        }
    }

    companion object {
        const val KEY_COLLECTION = "collection"
        const val KEY_DONE = "done"
        const val KEY_TOTAL = "total"
        const val KEY_CURRENT = "current"
        private const val CHANNEL_ID = "yandex_music_lite_downloads"
        private const val MIN_FREE_EXTERNAL_BYTES = 64L * 1024L * 1024L
        private const val MIN_FREE_INTERNAL_BYTES = 128L * 1024L * 1024L
        private const val NOTIFICATION_BASE = 5000
        internal const val MAX_RETRY_ATTEMPTS = 3

        internal suspend fun executeDownload(
            key: String,
            collections: OfflineCollections,
            downloads: TrackDownloadManager,
            preload: TrackPreloadManager,
            runAttemptCount: Int,
            isStopped: () -> Boolean,
            isOnline: () -> Boolean,
            noSpaceError: () -> String,
            unavailableError: (Int) -> String,
            reuse: suspend (TrackDetailsDto, TrackPreloadManager.StreamQuality) -> Boolean = { _, _ -> false },
            onTrackStart: suspend (title: String, done: Int, total: Int, trackId: String) -> Unit = { _, _, _, _ -> }
        ): Result {
            if (isStopped()) return Result.success()
            // WorkManager may start the process before either lazy index is available. The first
            // decision must include existing files and the active account's pending requests.
            collections.ensureLoaded()
            downloads.awaitInitialScan()
            val attemptedFailed = mutableSetOf<String>()
            var totalSaved = 0
            while (!isStopped()) {
                val collection = collections.get(key) ?: return Result.success()
                val missing = OfflineRules.missing(collection, downloads.downloadedTrackIds.value)
                if (missing.isEmpty()) return Result.success()
                val pending = missing.filterNot { it.idString in attemptedFailed }
                if (pending.isEmpty()) {
                    return finishWithFailures(
                        key, collections, downloads, attemptedFailed, totalSaved, isOnline(), runAttemptCount, unavailableError(attemptedFailed.size), isStopped
                    )
                }
                val total = collection.trackIds.distinct().size
                var savedInPass = 0
                for (track in pending) {
                    if (isStopped() || collections.get(key) == null) return Result.success()
                    val minFree = if (downloads.isExternalDestination()) MIN_FREE_EXTERNAL_BYTES else MIN_FREE_INTERNAL_BYTES
                    val free = downloads.targetFreeBytes()
                    if (free != null && free < minFree) {
                        downloads.reportError(noSpaceError())
                        return Result.failure()
                    }
                    val done = collection.trackIds.distinct().count { it in downloads.downloadedTrackIds.value }
                    onTrackStart(collection.title, done, total, track.idString)
                    var temporary = false
                    val unrequested = { isStopped() || !stillKept(collections, collection, track.idString) }
                    if (unrequested()) continue
                    val downloaded = downloadWithFallback(preload, downloads, track, reuse, unrequested) { temporary = true }
                    if (isStopped()) return Result.success()
                    if (downloaded) {
                        preload.clearBrokenLocalCopy(track.idString)
                        savedInPass++
                        totalSaved++
                        continue
                    }
                    // A connected hotspot may have no uplink. Keep the request even after the last retry.
                    if (temporary && key == OfflineCollection.SINGLES_KEY) {
                        return retrySingle(runAttemptCount, isOnline, downloads, unavailableError)
                    }
                    attemptedFailed += track.idString
                }
                if (savedInPass == 0) {
                    val stillPending = collections.get(key)
                        ?.let { OfflineRules.missing(it, downloads.downloadedTrackIds.value) }
                        .orEmpty()
                        .filterNot { it.idString in attemptedFailed }
                    if (stillPending.isEmpty() || !isOnline()) {
                        return finishWithFailures(
                            key, collections, downloads, attemptedFailed, totalSaved, isOnline(), runAttemptCount, unavailableError(attemptedFailed.size), isStopped
                        )
                    }
                }
            }
            return Result.success()
        }

        private fun stillKept(store: OfflineCollections, before: OfflineCollection, id: String): Boolean {
            val current = store.get(before.key) ?: return false
            return current === before || current.tracks.any { it.idString == id }
        }

        private fun retrySingle(
            runAttemptCount: Int,
            isOnline: () -> Boolean,
            downloads: TrackDownloadManager,
            unavailableError: (Int) -> String
        ): Result {
            if (runAttemptCount < MAX_RETRY_ATTEMPTS) return Result.retry()
            if (isOnline()) downloads.reportError(unavailableError(1))
            return Result.failure()
        }

        private suspend fun downloadWithFallback(
            preload: TrackPreloadManager,
            downloads: TrackDownloadManager,
            track: TrackDetailsDto,
            reuse: suspend (TrackDetailsDto, TrackPreloadManager.StreamQuality) -> Boolean,
            isStopped: () -> Boolean,
            onTemporaryFailure: () -> Unit
        ): Boolean {
            val stream = preload.resolveForDownload(track.idString, track, onTemporaryFailure = onTemporaryFailure)
            if (isStopped()) return false
            if (stream == null) return false
            if (canReuseReserve(stream) && preload.allowsDownload(stream.quality) && reuse(track, stream.quality)) return true
            if (isStopped()) return false
            if (downloadFromStream(preload, downloads, track.idString, stream, isStopped, onTemporaryFailure)) return true
            if (!isStopped() && CensorBypassRepository.isBypassUrl(stream.url)) {
                val fallback = preload.resolveForDownload(track.idString, track, allowBypass = false, onTemporaryFailure = onTemporaryFailure)
                if (fallback != null && downloadFromStream(preload, downloads, track.idString, fallback, isStopped, onTemporaryFailure)) return true
            }
            return false
        }

        // Existing reserve metadata cannot distinguish an alternate 320 kbps MP3 from the standard edition.
        private fun canReuseReserve(stream: TrackPreloadManager.ResolvedStream): Boolean {
            if (CensorBypassRepository.isBypassUrl(stream.url)) return false
            return !stream.quality.codec.equals("mp3", true) || stream.quality.bitrateKbps != 320
        }

        private suspend fun downloadFromStream(
            preload: TrackPreloadManager,
            downloads: TrackDownloadManager,
            trackId: String,
            stream: TrackPreloadManager.ResolvedStream,
            isStopped: () -> Boolean,
            onTemporaryFailure: () -> Unit
        ): Boolean {
            val candidates = listOf(stream.url) + stream.fallbackUrls
            return candidates.any { url ->
                !isStopped() && preload.allowsDownload(stream.quality) && downloads.downloadTrack(
                    trackId, url, stream.quality,
                    stillRequested = { !isStopped() && preload.allowsDownloadNow(stream.quality) },
                    onTemporaryFailure = onTemporaryFailure
                )
            }
        }

        private suspend fun finishWithFailures(
            key: String,
            collections: OfflineCollections,
            downloads: TrackDownloadManager,
            attemptedFailed: Set<String>,
            totalSaved: Int,
            online: Boolean,
            runAttemptCount: Int,
            errorMessage: String,
            isStopped: () -> Boolean
        ): Result {
            if (isStopped()) return Result.success()
            val exhausted = runAttemptCount >= MAX_RETRY_ATTEMPTS
            if (!online && !exhausted) return Result.retry()
            if (key == OfflineCollection.SINGLES_KEY && online) {
                pruneFailedSingles(collections, attemptedFailed, downloads.downloadedTrackIds.value, isStopped)
                if (totalSaved == 0 && !isStopped()) downloads.reportError(errorMessage)
            }
            return if (totalSaved > 0) Result.success() else Result.failure()
        }

        private suspend fun pruneFailedSingles(
            collections: OfflineCollections,
            failedIds: Set<String>,
            downloadedIds: Set<String>,
            isStopped: () -> Boolean
        ) {
            val toPrune = failedIds - downloadedIds
            if (toPrune.isEmpty()) return
            val latest = collections.get(OfflineCollection.SINGLES_KEY) ?: return
            val remaining = latest.tracks.filterNot { it.idString in toPrune }
            if (remaining.size == latest.tracks.size) return
            if (remaining.isEmpty()) {
                collections.remove(OfflineCollection.SINGLES_KEY) { !isStopped() }
            } else {
                collections.save(latest.copy(tracks = remaining)) { !isStopped() }
            }
        }
    }
}
