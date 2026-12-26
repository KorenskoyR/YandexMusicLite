package com.korenskoy.yandexmusic.data

import android.app.Application
import android.media.AudioManager
import android.media.MediaRecorder
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.korenskoy.yandexmusic.data.cache.PlaybackSnapshot
import com.korenskoy.yandexmusic.data.cache.PlaybackStateStore
import com.korenskoy.yandexmusic.data.download.AutoDownloadBaseline
import com.korenskoy.yandexmusic.data.download.DownloadQueueState
import com.korenskoy.yandexmusic.data.download.DownloadJobs
import com.korenskoy.yandexmusic.data.download.DownloadScheduler
import com.korenskoy.yandexmusic.data.download.OfflineCollection
import com.korenskoy.yandexmusic.data.download.OfflineCollections
import com.korenskoy.yandexmusic.data.download.enqueuePolicyForAllWork
import com.korenskoy.yandexmusic.data.download.isActivelyRunningWork
import com.korenskoy.yandexmusic.data.download.queueStateOf
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.local.LocalFolderScan
import com.korenskoy.yandexmusic.data.network.NetworkMonitor
import com.korenskoy.yandexmusic.data.player.AppEqualizer
import com.korenskoy.yandexmusic.data.player.AssistantMicDetector
import com.korenskoy.yandexmusic.data.player.AudioFocusBridge
import com.korenskoy.yandexmusic.data.player.CallAndAssistantWatch
import com.korenskoy.yandexmusic.data.player.FocusPolicy
import com.korenskoy.yandexmusic.data.player.RecordingSnapshot
import com.korenskoy.yandexmusic.data.player.StopCause
import com.korenskoy.yandexmusic.data.reserve.ReserveEntry
import com.korenskoy.yandexmusic.data.wave.WaveHistoryStore
import com.korenskoy.yandexmusic.data.wave.WaveTuningStore
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.model.WaveDiversity
import com.korenskoy.yandexmusic.domain.model.WaveMood
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import com.korenskoy.yandexmusic.utils.CoverSize
import com.korenskoy.yandexmusic.utils.toCoverUrl
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Executors

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class Wave5IntegrationAndHardeningTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun appContext(): Application = ApplicationProvider.getApplicationContext()

    private class FakeAuthRepository(initial: List<UserAccount> = emptyList()) : AuthRepository {
        private val accounts = initial.toMutableList()
        private var activeUid: String? = initial.firstOrNull()?.uid
        private var defaultUid: String? = null
        override val activeAccount = MutableStateFlow(initial.firstOrNull())
        override val allAccounts = MutableStateFlow(initial)
        override val defaultAccountUid = MutableStateFlow<String?>(null)
        override fun getToken(): String? = activeAccount.value?.token
        override fun saveToken(token: String) = Unit
        override fun isAuthorized(): Flow<Boolean> = activeAccount.map { it != null }
        override fun clearToken() = clearAllAccounts()
        override fun getActiveAccount(): UserAccount? = activeAccount.value
        override fun getAllAccounts(): List<UserAccount> = accounts.toList()
        override fun saveOrUpdateAccount(account: UserAccount) {
            accounts.removeAll { it.uid == account.uid }
            accounts.add(account)
            if (activeUid == null || activeUid == account.uid) {
                activeUid = account.uid
                activeAccount.value = account
            }
            allAccounts.value = accounts.toList()
        }
        override fun switchAccount(uid: String): Boolean {
            val found = accounts.firstOrNull { it.uid == uid } ?: return false
            activeUid = uid
            activeAccount.value = found
            return true
        }
        override fun removeAccount(uid: String): UserAccount? {
            val removed = accounts.firstOrNull { it.uid == uid } ?: return null
            accounts.remove(removed)
            if (activeUid == uid) {
                activeUid = accounts.firstOrNull()?.uid
                activeAccount.value = accounts.firstOrNull()
            }
            allAccounts.value = accounts.toList()
            return removed
        }
        override fun clearAllAccounts() {
            accounts.clear()
            activeUid = null
            activeAccount.value = null
            allAccounts.value = emptyList()
        }
        override fun getDefaultAccountUid(): String? = defaultUid
        override fun setDefaultAccountUid(uid: String?) {
            defaultUid = uid
            defaultAccountUid.value = uid
        }
    }

    @Test
    fun audioFocusBridgeAndAssistantMicDetectorCoordinateCallsAndSco() {
        val ctx = appContext()
        val bridge = AudioFocusBridge(ctx)
        var scoActive = false
        var focusRequests = 0
        var released = 0
        bridge.attach(
            requestBeforePlay = { focusRequests++; true },
            releaseNow = { released++ },
            onAudioTrackReady = {},
            isScoActive = { scoActive }
        )

        assertTrue(bridge.ensureFocusBeforePlay())
        assertEquals(1, focusRequests)

        // Active HFP SCO blocks focus acquisition without calling AudioManager request
        scoActive = true
        assertTrue(bridge.isCallActive())
        assertFalse(bridge.ensureFocusBeforePlay())
        assertEquals(1, focusRequests)
        scoActive = false

        // SCO_CONNECTING must not falsely look like an active connected call
        assertFalse(CallAndAssistantWatch.isScoCallConnected(AudioManager.SCO_AUDIO_STATE_CONNECTING))
        assertTrue(CallAndAssistantWatch.isScoCallConnected(AudioManager.SCO_AUDIO_STATE_CONNECTED))

        // Phone call audio modes block playback
        val am = ctx.getSystemService(AudioManager::class.java)
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        assertTrue(bridge.isCallActive())
        am.mode = AudioManager.MODE_NORMAL
        assertFalse(bridge.isCallActive())

        bridge.releaseFocusAndSessionNow()
        assertEquals(1, released)

        // AssistantMicDetector ignores baseline hotword and own voice session, detects external VOICE_RECOGNITION
        val detector = AssistantMicDetector()
        detector.captureBaseline(setOf(10))
        val baselineRec = RecordingSnapshot(sessionId = 10, audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION)
        assertNull(detector.onRecordingsChanged(listOf(baselineRec), ownVoiceSessionActive = false, nowMs = 1_000L))

        val extRec = RecordingSnapshot(sessionId = 20, audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION)
        assertNull(detector.onRecordingsChanged(listOf(baselineRec, extRec), ownVoiceSessionActive = true, nowMs = 1_100L))
        assertEquals(
            AssistantMicDetector.Event.AssistantStarted,
            detector.onRecordingsChanged(listOf(baselineRec, extRec), ownVoiceSessionActive = false, nowMs = 1_200L)
        )
        assertTrue(detector.isAssistantMicActive)

        val ended = detector.onRecordingsChanged(listOf(baselineRec), ownVoiceSessionActive = false, nowMs = 3_700L)
        assertTrue(ended is AssistantMicDetector.Event.AssistantEnded)
        assertEquals(2_500L, (ended as AssistantMicDetector.Event.AssistantEnded).durationMs)
        assertFalse(detector.isAssistantMicActive)

        // FocusPolicy ducks on CAN_DUCK without pausing
        var ducked = false
        val pauses = mutableListOf<StopCause>()
        val policy = FocusPolicy(object : FocusPolicy.Actions {
            override fun request(): Int = AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            override fun abandon() = Unit
            override fun wantsToPlay(): Boolean = true
            override fun pause(cause: StopCause) { pauses += cause }
            override fun resume() = Unit
            override fun duck(on: Boolean) { ducked = on }
        })
        policy.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, nowMs = 5_000L)
        assertTrue(ducked)
        assertTrue(pauses.isEmpty())
        policy.onFocusChange(AudioManager.AUDIOFOCUS_GAIN, nowMs = 6_000L)
        assertFalse(ducked)
    }

    @Test
    fun downloadSchedulerEnqueuesWithConnectedNetworkNotUnmetered() = runBlocking {
        val ctx = appContext()
        if (!WorkManager.isInitialized()) {
            val exec = Executors.newSingleThreadExecutor()
            val noopFactory = object : androidx.work.WorkerFactory() {
                override fun createWorker(
                    appContext: android.content.Context,
                    workerClassName: String,
                    workerParameters: androidx.work.WorkerParameters
                ): androidx.work.ListenableWorker = object : androidx.work.Worker(appContext, workerParameters) {
                    override fun doWork(): Result = Result.success()
                }
            }
            WorkManager.initialize(
                ctx,
                Configuration.Builder()
                    .setExecutor(exec)
                    .setTaskExecutor(exec)
                    .setWorkerFactory(noopFactory)
                    .build()
            )
        }
        assertEquals(ExistingWorkPolicy.REPLACE, enqueuePolicyForAllWork(isRunning = false, replaceIfNotRunning = true))
        assertEquals(ExistingWorkPolicy.KEEP, enqueuePolicyForAllWork(isRunning = true, replaceIfNotRunning = true))
        assertEquals(ExistingWorkPolicy.KEEP, enqueuePolicyForAllWork(isRunning = false, replaceIfNotRunning = false))
        assertTrue(isActivelyRunningWork(listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING)))
        assertFalse(isActivelyRunningWork(listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.SUCCEEDED)))
        assertEquals(DownloadQueueState.RUNNING, queueStateOf(listOf(WorkInfo.State.ENQUEUED), connected = true))
        assertEquals(DownloadQueueState.WAITING, queueStateOf(listOf(WorkInfo.State.ENQUEUED), connected = false))
        assertEquals(DownloadQueueState.IDLE, queueStateOf(listOf(WorkInfo.State.SUCCEEDED), connected = true))

        val account = UserAccount(uid = "1001", login = "alice", token = "test")
        val scheduler = DownloadScheduler(ctx, NetworkMonitor(ctx), FakeAuthRepository(listOf(account)))
        scheduler.cancelAll()
        scheduler.downloadAllLiked(replaceIfNotRunning = true)
        scheduler.downloadTrack("4242")

        val wm = WorkManager.getInstance(ctx)
        val allInfos = wm.getWorkInfosForUniqueWork(DownloadJobs.name(account.uid, "download_liked_tracks")).get()
        assertEquals(1, allInfos.size)
        assertEquals(NetworkType.CONNECTED, allInfos.first().constraints.requiredNetworkType)

        val trackInfos = wm.getWorkInfosForUniqueWork(DownloadJobs.name(account.uid, "download_track_4242")).get()
        assertEquals(1, trackInfos.size)
        assertEquals(NetworkType.CONNECTED, trackInfos.first().constraints.requiredNetworkType)
        scheduler.cancelAll()
    }

    @Test
    fun multiAccountStoresStayStrictlyIsolated() = runBlocking {
        val ctx = appContext()
        val accA = UserAccount(uid = "1001", login = "alice", token = "tok_a", hasPlus = true, plusCheckedAt = 1_000L)
        val accB = UserAccount(uid = "2002", login = "bob", token = "tok_b", hasPlus = true, plusCheckedAt = 1_000L)
        val auth = FakeAuthRepository(listOf(accA, accB))

        // WaveTuningStore
        val tuningStore = WaveTuningStore(ctx)
        val tuningA = WaveTuning(diversity = WaveDiversity.DISCOVER, mood = WaveMood.ACTIVE)
        val tuningB = WaveTuning(diversity = WaveDiversity.FAVORITE, mood = WaveMood.CALM)
        assertTrue(tuningStore.save("u_1001", tuningA))
        assertTrue(tuningStore.save("u_2002", tuningB))
        assertEquals(tuningA, tuningStore.loadAsync("u_1001"))
        assertEquals(tuningB, tuningStore.loadAsync("u_2002"))
        tuningStore.clear("u_1001")
        assertNull(tuningStore.loadAsync("u_1001"))
        assertEquals(tuningB, tuningStore.loadAsync("u_2002"))

        // WaveHistoryStore
        val history = WaveHistoryStore(ctx)
        history.clear("u_1001")
        history.clear("u_2002")
        history.record("u_1001", id = "t1", realId = "r1", artist = "A", atMs = 10_000L)
        assertTrue(history.isIdRecentlyPlayed("u_1001", "t1", nowMs = 10_500L))
        assertFalse(history.isIdRecentlyPlayed("u_2002", "t1", nowMs = 10_500L))

        // AutoDownloadBaseline
        val baseline = AutoDownloadBaseline(ctx, auth)
        baseline.set(listOf("a1", "a2"))
        assertTrue(auth.switchAccount("2002"))
        assertNull(baseline.get())
        baseline.set(listOf("b1"))
        assertEquals(setOf("b1"), baseline.get())
        assertTrue(auth.switchAccount("1001"))
        assertEquals(setOf("a1", "a2"), baseline.get())

        // OfflineCollections
        val collections = OfflineCollections(ctx, auth)
        collections.ensureLoaded()
        collections.save(OfflineCollection(key = "album:10", title = "Alice Album"))
        assertTrue(auth.switchAccount("2002"))
        collections.reload()
        assertTrue(collections.all.value.isEmpty())
        collections.save(OfflineCollection(key = "album:20", title = "Bob Album"))
        assertEquals(listOf("album:20"), collections.all.value.map { it.key })
        assertTrue(auth.switchAccount("1001"))
        collections.reload()
        assertEquals(listOf("album:10"), collections.all.value.map { it.key })

        // PlaybackStateStore round-trip + clear
        val playbackStore = PlaybackStateStore(ctx, json)
        val snap = PlaybackSnapshot(
            userFolder = accA.folderName,
            source = "VIBE",
            queue = listOf(TrackDetailsDto(id = JsonPrimitive("55"), title = "Song")),
            currentTrackId = "55",
            positionMs = 12_345L
        )
        playbackStore.save(snap)
        assertEquals(snap, playbackStore.load())
        playbackStore.clear()
        assertNull(playbackStore.load())
    }

    @Test
    fun serializableModelsRoundTripAndSecurityConfigsAreComplete() {
        val track = TrackDetailsDto(id = JsonPrimitive("9"), title = "Test")
        val snap = PlaybackSnapshot("f1", "VIBE", listOf(track), "9", 100L)
        assertEquals(snap, json.decodeFromString(PlaybackSnapshot.serializer(), json.encodeToString(PlaybackSnapshot.serializer(), snap)))

        val col = OfflineCollection("playlist:1:2", "Mix", "https://ex/%%", listOf(track))
        assertEquals(col, json.decodeFromString(OfflineCollection.serializer(), json.encodeToString(OfflineCollection.serializer(), col)))

        val entry = ReserveEntry(track, 500_000L, "flac", 1411, 1000L, null)
        assertEquals(entry, json.decodeFromString(ReserveEntry.serializer(), json.encodeToString(ReserveEntry.serializer(), entry)))

        val tags = LocalFolderScan.Tags(modified = 123L, size = 456L, title = "Local", bitrate = 320)
        assertEquals(tags, json.decodeFromString(LocalFolderScan.Tags.serializer(), json.encodeToString(LocalFolderScan.Tags.serializer(), tags)))

        val preset = AppEqualizer.Preset("p1", "Warm", listOf(1f, 2f, 0f), bass = 1.5f, treble = -0.5f, custom = true)
        assertEquals(preset, json.decodeFromString(AppEqualizer.Preset.serializer(), json.encodeToString(AppEqualizer.Preset.serializer(), preset)))

        // ProGuard rules contract
        val proguard = File("proguard-rules.pro").readText()
        val requiredKeeps = listOf(
            "AiMarks\$Entry",
            "AiMarks\$Store",
            "PlaybackSnapshot",
            "OfflineCollection",
            "LocalFolderScan\$Tags",
            "LocalFolderScan\$TagCache",
            "AppEqualizer\$Preset",
            "AppEqualizer\$Saved",
            "ReserveEntry"
        )
        for (rule in requiredKeeps) {
            assertTrue("proguard-rules.pro must keep $rule", proguard.contains(rule))
        }
        assertFalse("Dead Coil 2 keep must stay removed", proguard.contains("class coil.**"))
        assertFalse("Dead data.radio keep must stay removed", proguard.contains("data.radio.**"))
        assertFalse("Log.i must stay enabled for release telemetry", proguard.contains("public static int i(...)"))

        // Backup & FileProvider contract
        val requiredExcludes = listOf(
            "playback_state.json",
            "music_cache.db",
            "crashes/",
            "playback_journal.txt",
            "original_tracks_index.json",
            "ai_marks.json",
            "auto_download_baseline.txt",
            "app_update_cache.xml",
            "update_check.xml",
            "update_install.xml",
            "crash_log.xml",
            "original_tracks_cache.xml"
        )
        val backupXml = File("src/main/res/xml/backup_rules.xml").readText()
        val extractXml = File("src/main/res/xml/data_extraction_rules.xml").readText()
        val cloudBlock = extractXml.substringAfter("<cloud-backup>").substringBefore("</cloud-backup>")
        val transferBlock = extractXml.substringAfter("<device-transfer>").substringBefore("</device-transfer>")
        for (scope in listOf(backupXml, cloudBlock, transferBlock)) {
            assertTrue("An empty list would allow backup of all files", scope.contains("<include "))
            for (path in requiredExcludes) {
                assertFalse("Backup must omit $path", scope.contains("path=\"$path\""))
            }
        }

        val pathsXml = File("src/main/res/xml/update_file_paths.xml").readText()
        assertTrue(pathsXml.contains("path=\"updates\""))
        assertFalse("FileProvider must not expose entire cacheDir", pathsXml.contains("path=\".\""))

        // CoverSize sizing discipline (no oversized artwork fetches)
        assertEquals(CoverSize.Small, CoverSize.forPixels(120))
        assertEquals(CoverSize.Medium, CoverSize.forPixels(320))
        assertEquals(CoverSize.Large, CoverSize.forPixels(800))
        assertNotNull("https://avatars.yandex.net/get-music-content/1/2/%%".toCoverUrl(CoverSize.Small))
        assertTrue(
            "https://avatars.yandex.net/get-music-content/1/2/%%".toCoverUrl(CoverSize.Small)!!.endsWith("/200x200")
        )
    }
}
