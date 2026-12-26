package com.korenskoy.yandexmusic.data.download

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.data.player.SoundMode
import com.korenskoy.yandexmusic.data.repository.LibraryFixture
import com.korenskoy.yandexmusic.data.repository.LibraryRepository
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.repository.AccountSession
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DownloadOwnershipTest : LibraryFixture() {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val work get() = WorkManager.getInstance(context)
    private val other = UserAccount(uid = "777", login = "second", token = "second-token")

    @Before fun initWork() {
        if (!WorkManager.isInitialized()) {
            val executor = Executors.newSingleThreadExecutor()
            WorkManager.initialize(context, Configuration.Builder().setExecutor(executor).setTaskExecutor(executor).build())
        }
        work.cancelAllWork().result.get()
        work.pruneWork().result.get()
    }

    @Test fun matchingPlaylistKeysMustNotShareQueuedWork() = runBlocking {
        val store = OfflineCollections(context, auth)
        val library = LibraryRepository(api, auth, cache)
        val settings = Proxy.newProxyInstance(
            SettingsRepository::class.java.classLoader, arrayOf(SettingsRepository::class.java)
        ) { _, _, _ -> error("Unexpected settings access") } as SettingsRepository
        val offline = OfflineDownloads(context, store, TrackDownloadManager(context, OkHttpClient()), library, settings,
            AutoDownloadBaseline(context), auth, cache)
        val collection = OfflineCollection("album:55", "saved", null, listOf(newTrack))
        fun tasks() = work.getWorkInfosByTag(CollectionDownloadWorker::class.java.name).get().filterNot { it.state.isFinished }

        offline.download(collection)
        val originalId = tasks().single().id
        auth.saveOrUpdateAccount(other)
        store.reload()
        offline.download(collection)
        assertEquals(2, tasks().size)
        offline.remove(collection.key)
        assertEquals(originalId, tasks().single().id)
    }

    private fun tasks(uid: String) = work.getWorkInfosForUniqueWork(DownloadJobs.name(uid, DownloadJobs.ALL))
        .get().filterNot { it.state.isFinished }

    private fun input(uid: String): androidx.work.Data {
        val owner = DownloadJobs.name(uid, "").removeSuffix(":")
        val ticket = context.getSharedPreferences("download_jobs", 0).getString(owner, null)
        return workDataOf("download_owner" to owner, "download_ticket" to checkNotNull(ticket))
    }

    @Test fun fullDiskMustNotStartWorkWithoutAPersistedTicket() = runBlocking {
        val first = auth.getActiveAccount()!!
        val jobs = DownloadJobs(context, auth) { it.apply(); false }
        jobs.enqueue(checkNotNull(jobs.capture()), DownloadJobs.ALL, ExistingWorkPolicy.KEEP)
        assertTrue(tasks(first.uid).isEmpty())
    }

    @Test fun failedPausePersistenceStillRevokesAndCancelsWork() = runBlocking {
        val first = auth.getActiveAccount()!!
        val jobs = DownloadJobs(context, auth)
        jobs.enqueue(checkNotNull(jobs.capture()), DownloadJobs.ALL, ExistingWorkPolicy.KEEP)
        val oldData = input(first.uid)
        val full = DownloadJobs(context, auth) { it.apply(); false }
        full.pause(first)
        assertNull(full.claim(oldData))
        assertTrue(tasks(first.uid).isEmpty())
        full.resume()
        assertTrue(tasks(first.uid).isEmpty())
        jobs.resume()
        assertEquals(1, tasks(first.uid).size)
        assertNull(jobs.claim(oldData))
    }

    @Test fun switchPausesAndRecreatesWorkWithAFreshTicket() = runBlocking {
        val first = auth.getActiveAccount()!!
        val jobs = DownloadJobs(context, auth)
        val session = checkNotNull(AccountSession.capture(auth))
        assertNull(jobs.claim(workDataOf("track_id" to "222")))
        jobs.enqueue(session, DownloadJobs.ALL, ExistingWorkPolicy.KEEP)
        val originalId = tasks(first.uid).single().id
        val oldData = input(first.uid)
        val previous = checkNotNull(DownloadJobs(context, auth).claim(oldData))
        assertTrue(previous.current())
        jobs.pause(first)
        auth.saveOrUpdateAccount(other)
        assertFalse(previous.current())
        assertNull(jobs.claim(oldData))
        assertTrue(tasks(first.uid).isEmpty())
        jobs.resume()
        assertTrue(tasks(other.uid).isEmpty())
        auth.saveOrUpdateAccount(first)
        val fresh = DownloadJobs(context, auth)
        fresh.resume()
        assertNotEquals(originalId, tasks(first.uid).single().id)
        assertNull(fresh.claim(oldData))
        val active = input(first.uid)
        assertTrue(fresh.claim(active)!!.current())
        val awaitingIo = checkNotNull(fresh.capture())
        fresh.discard(first)
        assertNull(fresh.claim(active))
        fresh.enqueue(awaitingIo, DownloadJobs.ALL, ExistingWorkPolicy.REPLACE)
        fresh.resume()
        assertTrue(tasks(first.uid).isEmpty())
    }

    @Test fun logoutRevokesPausedDownloadsEvenWithTheSameCredentials() = runBlocking {
        val first = auth.getActiveAccount()!!
        val jobs = DownloadJobs(context, auth)
        jobs.enqueue(checkNotNull(AccountSession.capture(auth)), DownloadJobs.ALL, ExistingWorkPolicy.KEEP)
        val oldData = input(first.uid)
        jobs.pause(first)
        auth.saveOrUpdateAccount(other)
        jobs.discard(first)
        auth.saveOrUpdateAccount(first)
        jobs.resume()
        assertTrue(tasks(first.uid).isEmpty())
        assertNull(jobs.claim(oldData))
    }

    @Test fun switchWhileWritingPreservesPreviousCopyAndRemovesTemp() = runBlocking {
        val previous = ByteArray(150_000) { 17 }
        val destination = File(context.filesDir, "tracks/4242.mp3")
        destination.parentFile!!.mkdirs()
        destination.writeBytes(previous)
        val login = checkNotNull(AccountSession.capture(auth))
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            auth.saveOrUpdateAccount(other)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
                .body("ID3abc".toResponseBody("audio/mpeg".toMediaType())).build()
        }.build()
        val manager = TrackDownloadManager(context, http)
        assertFalse(manager.downloadTrack("4242", "https://example.com/song", replace = true, stillRequested = login::current))
        assertArrayEquals(previous, destination.readBytes())
        assertFalse(File(context.filesDir, "tracks/4242.tmp").exists())
    }

    @Test fun switchingWhileResolvingCannotDownloadOrPruneAnotherOwnersSingle() = runBlocking {
        val login = checkNotNull(AccountSession.capture(auth))
        val store = OfflineCollections(File(context.filesDir, "singles_owner.json"))
        store.save(OfflineCollection(OfflineCollection.SINGLES_KEY, "saved", null, listOf(newTrack)))
        var audioAttempts = 0
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            when {
                url.encodedPath.endsWith("/download-info") -> {
                    auth.saveOrUpdateAccount(other)
                    respond(chain, 200, """{"result":[{"codec":"mp3","bitrateInKbps":192,
                      "downloadInfoUrl":"https://storage.example/info","preview":false}]}""")
                }
                url.host == "storage.example" ->
                    respond(chain, 200, "<download-info><host>cdn.example</host><path>/ok.mp3</path><ts>1</ts><s>s</s></download-info>")
                else -> {
                    audioAttempts++
                    respond(chain, 404, "{}")
                }
            }
        }.build()
        val mock = Retrofit.Builder().baseUrl("https://api.music.yandex.net/").client(http)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build().create(YandexMusicApi::class.java)
        val manager = TrackDownloadManager(context, http)
        val preload = TrackPreloadManager(mock, manager, http, auth, SoundMode(flowOf(true), {}, { true }), { true }, null)
        val result = CollectionDownloadWorker.executeDownload(
            OfflineCollection.SINGLES_KEY, store, manager, preload, 0,
            isStopped = { !login.current() }, isOnline = { true },
            noSpaceError = { "full" }, unavailableError = { "unavailable" }
        )
        assertFalse(login.current())
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(0, audioAttempts)
        assertEquals(listOf("222"), store.get(OfflineCollection.SINGLES_KEY)?.trackIds)
    }
}
