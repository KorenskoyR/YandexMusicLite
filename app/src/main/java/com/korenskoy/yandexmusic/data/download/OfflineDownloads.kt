package com.korenskoy.yandexmusic.data.download

import kotlinx.coroutines.flow.first
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.repository.UserPlaylistsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.Dispatchers
import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.repository.LibraryRepository
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Playlists and albums on the device: the download button, following a playlist's new tracks, and
 * removing only what nothing else keeps. A track stays while it is liked or in any kept playlist or album.
 */
@Singleton
class OfflineDownloads @Inject constructor(
    @ApplicationContext private val context: Context,
    private val collections: OfflineCollections,
    private val downloads: TrackDownloadManager,
    private val library: LibraryRepository,
    private val settings: SettingsRepository,
    private val autoDownloadBaseline: AutoDownloadBaseline,
    private val authRepository: AuthRepository,
    private val cacheManager: PlaylistCacheManager
) {
    private val workManager get() = WorkManager.getInstance(context)

    val all: Flow<List<OfflineCollection>> = collections.all

    fun keptTrackIds(): Set<String> = collections.keptTrackIds()

    /** True when the file of [trackId] must stay although it is no longer liked. */
    fun keepsFile(trackId: String): Boolean = trackId in collections.keptTrackIds()

    /** Keeps [collection] on the device: saves its list and downloads what is missing. */
    suspend fun download(collection: OfflineCollection) {
        collections.save(collection)
        enqueue(collection.key)
    }

    /**
     * Stops a download or takes a kept playlist off the device. The playlist stays in the library and plays
     * from the network; its files go unless they are liked or in another kept playlist.
     */
    suspend fun remove(key: String) {
        workManager.cancelUniqueWork(workName(key))
        val removed = collections.remove(key) ?: return
        deleteUnkept(removed.trackIds)
    }

    /**
     * The playlist was loaded fresh: if it is kept, its list follows — new tracks are downloaded, removed ones
     * leave the device unless something else keeps them. Nothing happens for a playlist that is not kept.
     */
    suspend fun sync(key: String, title: String, coverUri: String?, fresh: List<TrackDetailsDto>) {
        val saved = collections.get(key) ?: return
        if (fresh.isEmpty() && saved.tracks.isNotEmpty()) return // a failed or empty answer never wipes the copy
        val updated = saved.copy(title = title.ifBlank { saved.title }, coverUri = coverUri ?: saved.coverUri, tracks = fresh)
        if (updated != saved) collections.save(updated)
        val gone = saved.trackIds - fresh.map { it.idString }.toSet()
        if (gone.isNotEmpty()) deleteUnkept(gone)
        if (OfflineRules.missing(updated, downloads.downloadedTrackIds.value).isNotEmpty()) enqueue(key)
    }

    /** Downloads what [key] still misses (a download cut short, tracks that could not be fetched before). */
    fun resume(key: String) {
        val kept = collections.get(key) ?: return
        if (OfflineRules.missing(kept, downloads.downloadedTrackIds.value).isNotEmpty()) enqueue(key)
    }

    // region One track at a time

    /** Where [trackId] is: the player's download button and a track's menu follow it. */
    fun trackState(trackId: String): Flow<TrackOfflineState> = combine(
        collections.all.map { list -> list.firstOrNull { it.isSingles } },
        downloads.downloadedTrackIds,
        workManager.getWorkInfosForUniqueWorkFlow(workName(OfflineCollection.SINGLES_KEY))
    ) { singles, onDevice, infos ->
        OfflineRules.trackState(trackId, onDevice, singles, singlesRunning = isWorkActive(infos))
    }.distinctUntilChanged()

    /**
     * "Скачать" for one track: it joins the tracks downloaded one by one and is fetched in the background
     * (on through a closed app and a lost connection), then listed among the downloads.
     */
    suspend fun downloadTrack(track: TrackDetailsDto) {
        if (track.isRadio || track.isLocal || track.idString.isEmpty()) return
        val singles = collections.get(OfflineCollection.SINGLES_KEY)
        val replace = !isWorkRunning(OfflineCollection.SINGLES_KEY)
        if (singles?.trackIds?.contains(track.idString) == true) {
            enqueue(OfflineCollection.SINGLES_KEY, replace = replace)
            return
        }
        // The newest first, as in "Скачанные"
        collections.save(
            OfflineCollection(
                OfflineCollection.SINGLES_KEY,
                context.getString(R.string.offline_singles_title),
                tracks = listOf(track) + singles?.tracks.orEmpty()
            )
        )
        enqueue(OfflineCollection.SINGLES_KEY, replace = replace)
    }

    /**
     * "Убрать с устройства" for one track: out of the tracks downloaded one by one (its download stops), and
     * its file goes unless something else keeps it — then [RemoveOutcome] says what.
     */
    suspend fun removeTrackFromDevice(trackId: String): RemoveOutcome {
        val singles = collections.get(OfflineCollection.SINGLES_KEY)
        if (singles != null && trackId in singles.trackIds) {
            // The track may be the one downloading now: the work stops and goes on with the rest
            workManager.cancelUniqueWork(workName(OfflineCollection.SINGLES_KEY))
            val rest = singles.tracks.filterNot { it.idString == trackId }
            if (rest.isEmpty()) collections.remove(OfflineCollection.SINGLES_KEY)
            else {
                collections.save(singles.copy(tracks = rest))
                if (OfflineRules.missing(singles.copy(tracks = rest), downloads.downloadedTrackIds.value).isNotEmpty()) {
                    enqueue(OfflineCollection.SINGLES_KEY, replace = true)
                }
            }
        }
        val outcome = OfflineRules.removeOutcome(
            inKeptCollection = trackId in collections.keptTrackIds(),
            // A like from before auto-download was on is not fetched again: it may go
            liked = library.likedTracks.value.any { it.idString == trackId } &&
                autoDownloadBaseline.get()?.contains(trackId) != true,
            autoDownloadLiked = settings.autoDownloadLikedTracks.first()
        )
        if (outcome == RemoveOutcome.REMOVED) {
            runCatching { downloads.removeTrack(trackId) }.onFailure { Log.w(TAG, "Not removed: $trackId", it) }
        }
        return outcome
    }

    // endregion

    /** "Очистить": every download is gone, so no playlist is kept any more. */
    suspend fun forgetAll() {
        collections.all.value.forEach { workManager.cancelUniqueWork(workName(it.key)) }
        collections.clear()
    }

    /** What the button of [key] shows: nothing, "3 из 34", or done with the size on the device. */
    fun state(key: String): Flow<OfflineState> = combine(
        collections.all.map { list -> list.firstOrNull { it.key == key } },
        downloads.downloadedTrackIds,
        workManager.getWorkInfosForUniqueWorkFlow(workName(key))
    ) { collection, downloaded, infos ->
        val running = infos.firstOrNull { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
        val bytes = collection?.let { downloads.sizeOf(it.trackIds) } ?: 0L
        OfflineRules.stateOf(collection, running != null, running?.progress?.getString(CollectionDownloadWorker.KEY_CURRENT), downloaded, bytes)
    }.flowOn(Dispatchers.IO).distinctUntilChanged()

    private suspend fun deleteUnkept(candidates: Collection<String>) {
        val active = authRepository.getActiveAccount()
        val activeFolder = active?.folderName
        val liked = library.likedTracks.value.mapTo(mutableSetOf()) { it.idString }
        val otherAccountLikes = kotlinx.coroutines.withContext(Dispatchers.IO) {
            authRepository.getAllAccounts()
                .filter { it.uid != active?.uid }
                .flatMapTo(mutableSetOf()) { other -> cacheManager.loadLikedTracks(other.folderName).map { it.idString } }
        }
        val otherAccountKept = kotlinx.coroutines.withContext(Dispatchers.IO) {
            collections.allKeptTrackIdsExcept(activeFolder)
        }
        val stillKept = OfflineRules.kept(collections.all.value, liked) + otherAccountLikes + otherAccountKept
        OfflineRules.toDelete(candidates, stillKept).forEach { id ->
            runCatching { downloads.removeTrack(id) }.onFailure { Log.w(TAG, "Not removed: $id", it) }
        }
    }

    private fun isWorkActive(infos: List<WorkInfo>): Boolean =
        infos.any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }

    private suspend fun isWorkRunning(key: String): Boolean = kotlinx.coroutines.withContext(Dispatchers.IO) {
        runCatching {
            isActivelyRunningWork(workManager.getWorkInfosForUniqueWork(workName(key)).get().map { it.state })
        }.getOrDefault(false)
    }

    private fun enqueue(key: String, replace: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<CollectionDownloadWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setInputData(workDataOf(CollectionDownloadWorker.KEY_COLLECTION to key))
            .build()
        val policy = if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        workManager.enqueueUniqueWork(workName(key), policy, request)
    }

    companion object {
        private const val TAG = "OfflineDownloads"
        fun workName(key: String) = "download_collection_$key"
    }
}

/**
 * At start, with a connection: kept playlists are compared with the server, so tracks added on another
 * device are downloaded and removed ones leave; anything still missing (a download cut short) is resumed.
 */
@Singleton
class OfflineSync @Inject constructor(
    private val offline: OfflineDownloads,
    private val collections: OfflineCollections,
    private val playlists: UserPlaylistsRepository
) {
    suspend fun refreshAll() {
        for (kept in collections.all.value) {
            try {
                if (!kept.isAlbum) {
                    // The user's own playlists and the saved ones of other people
                    val playlist = (playlists.playlists.value + playlists.saved.value).firstOrNull { OfflineCollection.keyOf(it) == kept.key }
                    if (playlist != null) offline.sync(kept.key, playlist.title.orEmpty(), playlist.coverUri, playlists.tracks(playlist))
                }
                offline.resume(kept.key)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("OfflineSync", "Kept ${kept.key} not refreshed", e)
            }
        }
    }
}
