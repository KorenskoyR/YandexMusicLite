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
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.repository.LibraryRepository
import com.korenskoy.yandexmusic.domain.repository.AccountSession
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
    private val jobs = DownloadJobs(context, authRepository)

    internal fun currentLogin() = jobs.capture() ?: AccountSession.local(authRepository)

    internal fun clearProgress() {
        downloads.setDownloadProgress(null)
        downloads.reportError(null)
    }

    val all: Flow<List<OfflineCollection>> = collections.all

    fun keptTrackIds(): Set<String> = collections.keptTrackIds()

    internal suspend fun afterUnlike(trackId: String, login: AccountSession) {
        deleteUnkept(listOf(trackId), login)
    }

    /** Keeps [collection] on the device: saves its list and downloads what is missing. */
    suspend fun download(collection: OfflineCollection) {
        val login = currentLogin()
        collections.save(collection, login::current)
        enqueue(login, collection.key)
    }

    /**
     * Stops a download or takes a kept playlist off the device. The playlist stays in the library and plays
     * from the network; its files go unless they are liked or in another kept playlist.
     */
    suspend fun remove(key: String) {
        val login = AccountSession.local(authRepository)
        jobs.cancel(login, workName(key))
        val removed = collections.remove(key, login::current) ?: return
        deleteUnkept(removed.trackIds, login)
    }

    /**
     * The playlist was loaded fresh: if it is kept, its list follows — new tracks are downloaded, removed ones
     * leave the device unless something else keeps them. Nothing happens for a playlist that is not kept.
     */
    suspend fun sync(
        key: String, title: String, coverUri: String?, fresh: List<TrackDetailsDto>,
        login: AccountSession = currentLogin()
    ) {
        login.checkCurrent()
        val saved = collections.get(key) ?: return
        if (fresh.isEmpty() && saved.tracks.isNotEmpty()) return // a failed or empty answer never wipes the copy
        val updated = saved.copy(title = title.ifBlank { saved.title }, coverUri = coverUri ?: saved.coverUri, tracks = fresh)
        if (updated != saved) collections.save(updated, login::current)
        val gone = saved.trackIds - fresh.map { it.idString }.toSet()
        if (gone.isNotEmpty()) deleteUnkept(gone, login)
        if (login.current() && OfflineRules.missing(updated, downloads.downloadedTrackIds.value).isNotEmpty()) enqueue(login, key)
    }

    /** Downloads what [key] still misses (a download cut short, tracks that could not be fetched before). */
    suspend fun resume(key: String, login: AccountSession = currentLogin()) {
        login.checkCurrent()
        val kept = collections.get(key) ?: return
        if (OfflineRules.missing(kept, downloads.downloadedTrackIds.value).isNotEmpty()) enqueue(login, key)
    }

    // region One track at a time

    /** Where [trackId] is: the player's download button and a track's menu follow it. */
    fun trackState(trackId: String): Flow<TrackOfflineState> = combine(
        collections.all.map { list -> list.firstOrNull { it.isSingles } },
        downloads.downloadedTrackIds,
        jobs.infos(workName(OfflineCollection.SINGLES_KEY))
    ) { singles, onDevice, infos ->
        OfflineRules.trackState(trackId, onDevice, singles, singlesRunning = isWorkActive(infos))
    }.distinctUntilChanged()

    /**
     * "Скачать" for one track: it joins the tracks downloaded one by one and is fetched in the background
     * (on through a closed app and a lost connection), then listed among the downloads.
     */
    suspend fun downloadTrack(track: TrackDetailsDto) {
        if (track.isRadio || track.isLocal || track.idString.isEmpty()) return
        val login = currentLogin()
        val replace = !jobs.running(login, workName(OfflineCollection.SINGLES_KEY))
        login.checkCurrent()
        val singles = collections.get(OfflineCollection.SINGLES_KEY)
        if (singles?.trackIds?.contains(track.idString) == true) {
            enqueue(login, OfflineCollection.SINGLES_KEY, replace = replace)
            return
        }
        // The newest first, as in "Скачанные"
        collections.save(
            OfflineCollection(
                OfflineCollection.SINGLES_KEY,
                context.getString(R.string.offline_singles_title),
                tracks = listOf(track) + singles?.tracks.orEmpty()
            ),
            login::current
        )
        enqueue(login, OfflineCollection.SINGLES_KEY, replace = replace)
    }

    /**
     * "Убрать с устройства" for one track: out of the tracks downloaded one by one (its download stops), and
     * its file goes unless something else keeps it — then [RemoveOutcome] says what.
     */
    suspend fun removeTrackFromDevice(trackId: String): RemoveOutcome {
        val login = AccountSession.local(authRepository)
        val singles = collections.get(OfflineCollection.SINGLES_KEY)
        if (singles != null && trackId in singles.trackIds) {
            // The track may be the one downloading now: the work stops and goes on with the rest
            jobs.cancel(login, workName(OfflineCollection.SINGLES_KEY))
            val rest = singles.tracks.filterNot { it.idString == trackId }
            if (rest.isEmpty()) collections.remove(OfflineCollection.SINGLES_KEY, login::current)
            else {
                collections.save(singles.copy(tracks = rest), login::current)
                if (OfflineRules.missing(singles.copy(tracks = rest), downloads.downloadedTrackIds.value).isNotEmpty()) {
                    enqueue(login, OfflineCollection.SINGLES_KEY, replace = true)
                }
            }
        }
        val auto = settings.autoDownloadLikedTracks.first()
        val liked = trackId in library.likedIds.value && autoDownloadBaseline.get()?.contains(trackId) != true
        return deleteUnkept(listOf(trackId), login, keepLikes = auto && liked)
    }

    // endregion

    /** "Очистить": every download is gone, so no playlist is kept any more. */
    suspend fun clearMusic(login: AccountSession, candidates: Collection<String>) {
        login.checkCurrent()
        collections.ensureLoaded()
        login.checkCurrent()
        val ids = candidates + collections.keptTrackIds()
        jobs.discard(login)
        login.checkCurrent()
        clearProgress()
        collections.clear(login::current)
        deleteUnkept(ids, login, keepLikes = false)
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            if (login.current()) OfflineCoverStore(context, OfflineArtworkMode.profile(login.uid)).clear()
        }
    }

    /** What the button of [key] shows: nothing, "3 из 34", or done with the size on the device. */
    fun state(key: String): Flow<OfflineState> = combine(
        collections.all.map { list -> list.firstOrNull { it.key == key } },
        downloads.downloadedTrackIds,
        jobs.infos(workName(key))
    ) { collection, downloaded, infos ->
        val running = infos.firstOrNull { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
        val bytes = collection?.let { downloads.sizeOf(it.trackIds) } ?: 0L
        OfflineRules.stateOf(collection, running != null, running?.progress?.getString(CollectionDownloadWorker.KEY_CURRENT), downloaded, bytes)
    }.flowOn(Dispatchers.IO).distinctUntilChanged()

    /** All routes to physical removal consult the other profiles, including single-track downloads. */
    private suspend fun deleteUnkept(
        candidates: Collection<String>,
        login: AccountSession,
        keepLikes: Boolean = true
    ): RemoveOutcome {
        login.checkCurrent()
        return try {
            collections.withOwners(login.folder) { own, others ->
                val otherLikes = authRepository.getAllAccounts().filter { it.folderName != login.folder }
                    .flatMapTo(mutableSetOf()) { cacheManager.retainedLikes(it.folderName) }
                var outcome = RemoveOutcome.REMOVED
                for (id in candidates.distinct()) {
                    login.checkCurrent()
                    outcome = OfflineRules.removeOutcome(
                        inKeptCollection = id in own || id in others,
                        liked = id in otherLikes || (keepLikes && id in library.likedIds.value),
                        autoDownloadLiked = true
                    )
                    if (outcome == RemoveOutcome.REMOVED) {
                        downloads.removeTrack(id) { login.current() && (!keepLikes || id !in library.likedIds.value) }
                    }
                }
                outcome
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Log.w(TAG, "Offline ownership unavailable, keeping files")
            RemoveOutcome.KEPT_BY_COLLECTION
        }
    }

    private fun isWorkActive(infos: List<WorkInfo>): Boolean =
        infos.any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }

    private suspend fun enqueue(login: AccountSession, key: String, replace: Boolean = false) {
        val policy = if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        jobs.enqueue(login, workName(key), policy)
    }

    companion object {
        private const val TAG = "OfflineDownloads"
        fun workName(key: String) = DownloadJobs.COLLECTION + key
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
        val login = offline.currentLogin()
        for (kept in collections.all.value) {
            try {
                login.checkCurrent()
                if (!kept.isAlbum) {
                    // The user's own playlists and the saved ones of other people
                    val playlist = (playlists.playlists.value + playlists.saved.value).firstOrNull { OfflineCollection.keyOf(it) == kept.key }
                    if (playlist != null) offline.sync(kept.key, playlist.title.orEmpty(), playlist.coverUri, playlists.tracks(playlist), login)
                }
                offline.resume(kept.key, login)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("OfflineSync", "Kept ${kept.key} not refreshed", e)
            }
        }
    }
}
