package com.korenskoy.yandexmusic.data

import android.app.Application
import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.util.Base64
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.auth.DeviceSignIn
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.crash.CrashLog
import com.korenskoy.yandexmusic.data.download.KeystoreKey
import com.korenskoy.yandexmusic.data.download.KeystoreOps
import com.korenskoy.yandexmusic.data.download.OfflineCollection
import com.korenskoy.yandexmusic.data.download.OfflineCollections
import com.korenskoy.yandexmusic.data.dto.DownloadInfoResponseDto
import com.korenskoy.yandexmusic.data.dto.ErrorDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.TimeSync
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.repository.AuthRepositoryImpl
import com.korenskoy.yandexmusic.data.repository.LibraryRepository
import com.korenskoy.yandexmusic.data.repository.SettingsRepositoryImpl
import com.korenskoy.yandexmusic.data.repository.dataStore
import com.korenskoy.yandexmusic.data.security.AppIntegrity
import com.korenskoy.yandexmusic.data.updater.ApkInstallPreCheck
import com.korenskoy.yandexmusic.data.updater.AppUpdateCacheCleaner
import com.korenskoy.yandexmusic.data.updater.GitHubUpdateManager
import com.korenskoy.yandexmusic.domain.model.AppThemeMode
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import com.korenskoy.yandexmusic.presentation.auth.buildAuthUrl
import com.korenskoy.yandexmusic.presentation.auth.extractTokenFromUrl
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class Wave2DataAndUpdaterTest {

    private lateinit var context: Context
    private val json = Json { ignoreUnknownKeys = true }

    private class FakeAuth(initial: UserAccount?) : AuthRepository {
        private val _active = MutableStateFlow(initial)
        override val activeAccount: StateFlow<UserAccount?> = _active.asStateFlow()
        override val allAccounts: StateFlow<List<UserAccount>> = MutableStateFlow(listOfNotNull(initial))
        override val defaultAccountUid: StateFlow<String?> = MutableStateFlow(null)
        fun set(account: UserAccount?) { _active.value = account }
        override fun getToken(): String? = _active.value?.token
        override fun saveToken(token: String) = Unit
        override fun isAuthorized(): Flow<Boolean> = MutableStateFlow(_active.value != null)
        override fun clearToken() { _active.value = null }
        override fun getActiveAccount(): UserAccount? = _active.value
        override fun getAllAccounts(): List<UserAccount> = listOfNotNull(_active.value)
        override fun saveOrUpdateAccount(account: UserAccount) { _active.value = account }
        override fun switchAccount(uid: String): Boolean = false
        override fun removeAccount(uid: String): UserAccount? = null
        override fun clearAllAccounts() { _active.value = null }
        override fun getDefaultAccountUid(): String? = null
        override fun setDefaultAccountUid(uid: String?) = Unit
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        TimeSync.resetForTest()
    }

    @After
    fun tearDown() {
        TimeSync.resetForTest()
    }

    @Test
    fun timeSyncAdjustsPlusGraceWhenLocalClockRollsBack() {
        // Server date: Thu, 17 Dec 2026 12:00:00 GMT (1797508800000 ms)
        val serverMs = 1_797_508_800_000L
        val skewedLocalMs = serverMs - 5L * 24 * 60 * 60_000L
        TimeSync.updateFromHttpDate("Thu, 17 Dec 2026 12:00:00 GMT", localNowMs = skewedLocalMs)
        assertTrue(TimeSync.hasSynced)
        assertEquals(serverMs, TimeSync.currentTimeMillis(skewedLocalMs))

        val account = UserAccount(
            uid = "42",
            login = "user",
            token = "tok",
            hasPlus = true,
            plusCheckedAt = serverMs - 36L * 60 * 60_000L,
            plusExpiresAt = serverMs + 30L * 24 * 60 * 60_000L
        )
        assertTrue(account.isPlusGraceExpired(TimeSync.currentTimeMillis(skewedLocalMs)))
        assertFalse(UserAccount.isRealUid(null))
        assertFalse(UserAccount.isRealUid("me"))
        assertFalse(UserAccount.isRealUid("default"))
        assertFalse(UserAccount.isRealUid("temp_12345"))
        assertTrue(UserAccount.isRealUid("42"))
    }

    @Test
    fun authRepositoryGuardRailsAndAtomicUpdate() {
        // Seed stale legacy token before creating repo: getToken() must NOT read legacy fallback.
        context.getSharedPreferences("auth_prefs", Context.MODE_PRIVATE).edit()
            .putString("oauth_token", "legacy_should_be_ignored")
            .commit()
        val repo = AuthRepositoryImpl(context)
        assertNull(repo.getToken())

        val initial = UserAccount(uid = "temp_1", login = "u1", token = "tok_a", hasPlus = true, plusCheckedAt = 2_000L)
        repo.saveOrUpdateAccount(initial)

        // Older or zero plusCheckedAt must not overwrite verified newer status.
        repo.saveOrUpdateAccount(initial.copy(hasPlus = false, plusCheckedAt = 0L))
        assertTrue(repo.getActiveAccount()?.hasPlus == true)
        repo.saveOrUpdateAccount(initial.copy(hasPlus = false, plusCheckedAt = 1_500L))
        assertTrue(repo.getActiveAccount()?.hasPlus == true)

        // Wrong expected token must be rejected by updateAccountIfPresent.
        assertNull(repo.updateAccountIfPresent("temp_1", "wrong_tok") { it.copy(uid = "999") })
        assertEquals("temp_1", repo.getActiveAccount()?.uid)

        // Matching uid+token updates atomically.
        val updated = repo.updateAccountIfPresent("temp_1", "tok_a") { it.copy(uid = "999", hasPlus = false, plusCheckedAt = 3_000L) }
        assertEquals("999", updated?.uid)
        assertFalse(repo.getActiveAccount()?.hasPlus ?: true)
    }

    @Test
    fun settingsDefersLegacyMigrationForProvisionalUidAndMigratesLightTheme(): Unit = runBlocking {
        context.dataStore.edit {
            it.clear()
            it[intPreferencesKey("crossfade_seconds")] = 7
            it[booleanPreferencesKey("dark_theme")] = false
        }
        val provisional = UserAccount(uid = "temp_9", login = "tmp", token = "t", hasPlus = true, plusCheckedAt = 1L)
        val auth = FakeAuth(provisional)
        val settings = SettingsRepositoryImpl(context, auth)

        // Provisional UID must not consume legacy settings.
        assertEquals(3, settings.crossfadeSeconds.first())

        // Once resolved to a real UID, migrateProfile migrates legacy and maps dark_theme=false -> LIGHT.
        val real = provisional.copy(uid = "777")
        auth.set(real)
        settings.migrateProfile("temp_9", "777")
        assertEquals(7, settings.crossfadeSeconds.first())
        assertEquals(AppThemeMode.LIGHT, settings.themeMode.first())
        settings.setRoadReserveMb(-50)
        assertEquals(0, settings.roadReserveMb.first())
    }

    @Test
    fun offlineCollectionsIsolatesPerAccountAndRecoversTmpFile(): Unit = runBlocking {
        val accA = UserAccount(uid = "101", login = "a", token = "ta", hasPlus = true, plusCheckedAt = 1L)
        val accB = UserAccount(uid = "202", login = "b", token = "tb", hasPlus = true, plusCheckedAt = 1L)
        val auth = FakeAuth(accA)
        val collections = OfflineCollections(context, auth)
        val trackA = TrackDetailsDto(id = JsonPrimitive("tA"), title = "A")
        val trackB = TrackDetailsDto(id = JsonPrimitive("tB"), title = "B")

        collections.save(OfflineCollection("album:1", "AlbA", tracks = listOf(trackA)))
        assertEquals(setOf("tA"), collections.keptTrackIds())

        auth.set(accB)
        collections.reload()
        assertEquals(emptySet<String>(), collections.keptTrackIds())
        collections.save(OfflineCollection("album:2", "AlbB", tracks = listOf(trackB)))
        assertEquals(setOf("tA"), collections.allKeptTrackIdsExcept(accB.folderName))

        // Corrupt/missing main file recovers from atomic .tmp file.
        val file = File(context.filesDir, "offline_tmp_recovery_${System.nanoTime()}.json")
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText("""[{"key":"album:9","title":"Recovered","tracks":[{"id":"99"}]}]""")
        val recovered = OfflineCollections(file)
        assertEquals(setOf("99"), recovered.keptTrackIds())
        file.delete()
        tmp.delete()
    }

    @Test
    fun keystoreKeyPreservesWrappedKeyOnTransientErrorAndWhenEncryptedFilesExist() {
        val prefs = context.getSharedPreferences("ks_test_${System.nanoTime()}", Context.MODE_PRIVATE)
        val wrapped = Base64.encodeToString(ByteArray(40) { it.toByte() }, Base64.NO_WRAP)
        prefs.edit().putString("wrapped_key", wrapped).commit()
        val deleted = AtomicInteger(0)
        val dummyWrapper: SecretKey = SecretKeySpec(ByteArray(16) { 1 }, "AES")

        val transientOps = object : KeystoreOps {
            override fun hasWrapper(alias: String) = true
            override fun getOrCreateWrapper(alias: String) = dummyWrapper
            override fun deleteWrapper(alias: String) { deleted.incrementAndGet() }
            override fun encrypt(wrapper: SecretKey, plain: ByteArray) = plain
            override fun decrypt(wrapper: SecretKey, wrapped: ByteArray): ByteArray = throw RuntimeException("Keystore daemon busy")
        }
        val key1 = KeystoreKey({ prefs }, transientOps)
        assertNull(key1.key())
        assertEquals(0, deleted.get())
        assertEquals(wrapped, prefs.getString("wrapped_key", null))

        val permanentOps = object : KeystoreOps by transientOps {
            override fun decrypt(wrapper: SecretKey, wrapped: ByteArray): ByteArray =
                throw KeyPermanentlyInvalidatedException("invalidated")
        }
        val key2 = KeystoreKey({ prefs }, permanentOps, hasEncryptedFiles = { true })
        assertNull(key2.key())
        assertEquals(0, deleted.get())
        assertEquals(wrapped, prefs.getString("wrapped_key", null))
    }

    @Test
    fun appIntegrityIgnoresTransientFailures() {
        assertFalse(AppIntegrity.shouldMarkTampered(Result.failure(RuntimeException("DeadObjectException"))))
        assertFalse(AppIntegrity.shouldMarkTampered(Result.success(null)))
        assertFalse(AppIntegrity.shouldMarkTampered(Result.success(AppIntegrity.IntegrityReport(true, true, true, true))))
        assertTrue(AppIntegrity.shouldMarkTampered(Result.success(AppIntegrity.IntegrityReport(false, true, false, true))))
    }

    @Test
    fun crashLogRedactsSecretsSortsNumericallyAndClearsSharedFile() {
        val sample = """
            Authorization: OAuth y0_AgAAAA12345
            Cookie: Session_id=abc123; sessionid2=xyz987
            Set-Cookie: sid=secret
            Bearer tok_999.abc AQADsecretToken
            https://example.com/?access_token=aaa&refresh_token=bbb&client_secret=ccc&device_code=ddd&encraw_key=eee&sign=fff
        """.trimIndent()
        val redacted = CrashLog.redact(sample)
        for (secret in listOf("AgAAAA12345", "abc123", "xyz987", "sid=secret", "tok_999", "secretToken", "aaa", "bbb", "ccc", "ddd", "eee", "fff")) {
            assertFalse("Secret leaked: $secret in $redacted", redacted.contains(secret))
        }

        val dir = File(context.filesDir, "crashes").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        File(dir, "crash_9.txt").writeText("old\n\nboom9")
        File(dir, "crash_100.txt").writeText("new\n\nboom100")
        val reports = CrashLog.reports(context)
        assertEquals("crash_100.txt", reports.first().file.name)

        val shared = File(File(context.cacheDir, "updates").apply { mkdirs() }, "crash_report.txt").apply { writeText("x") }
        CrashLog.clear(context)
        assertFalse(shared.exists())
        assertTrue(CrashLog.reports(context).isEmpty())
    }

    @Test
    fun authUrlIncludesStateAndValidatesTokenExtraction() {
        val url = buildAuthUrl(state = "csrf 123")
        assertTrue(url.contains("state=csrf%20123"))
        assertNull(extractTokenFromUrl("https://oauth.yandex.ru/#access_token=abc&state=wrong", expectedState = "ok"))
        assertNull(extractTokenFromUrl("https://oauth.yandex.ru/#access_token=&state=ok", expectedState = "ok"))
        assertNull(extractTokenFromUrl("https://oauth.yandex.ru/#access_token=%20%20&state=ok", expectedState = "ok"))
        assertEquals(
            "abc=def",
            extractTokenFromUrl("https://oauth.yandex.ru/#access_token=abc%3Ddef&state=ok", expectedState = "ok")
        )
    }

    @Test
    fun deviceSignInTreats429AndHtmlCaptivePortalAsTransientIo(): Unit = runBlocking {
        for ((code, body) in listOf(429 to "{}", 200 to "<html><body>Captive portal</body></html>")) {
            val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("Test")
                    .body(body.toResponseBody("text/html".toMediaType()))
                    .build()
            }).build()
            val signIn = DeviceSignIn(client)
            val thrown = runCatching { signIn.requestCode() }.exceptionOrNull()
            assertTrue("Expected IOException for HTTP $code, got $thrown", thrown is IOException)
        }
    }

    @Test
    fun apiModelsHandleDefaultsAndJsonNullSafely() {
        val err = ErrorDto()
        assertEquals("", err.name)
        assertEquals("", err.message)
        val info = DownloadInfoResponseDto()
        assertEquals("", info.codec)
        assertEquals(0, info.bitrateInKbps)
        val track = json.decodeFromString<TrackDetailsDto>("""{"id":null,"title":"T"}""")
        assertEquals("", track.idString)
        assertEquals(JsonNull, track.id)
    }

    @Test
    fun updaterValidatesTagDigestRedirectsResumeAndNoFailOpen(): Unit = runBlocking {
        assertEquals("v1.15.0", GitHubUpdateManager.tagFromLocation("https://github.com/KorenskoyR/YandexMusicLite/releases/tag/v1.15.0"))
        assertEquals("1.2.3.4", GitHubUpdateManager.tagFromLocation("https://github.com/KorenskoyR/YandexMusicLite/releases/tag/1.2.3.4?x=1"))
        assertNull(GitHubUpdateManager.tagFromLocation("http://github.com/KorenskoyR/YandexMusicLite/releases/tag/v1.15.0"))
        assertNull(GitHubUpdateManager.tagFromLocation("https://evil.com/KorenskoyR/YandexMusicLite/releases/tag/v1.15.0"))
        assertNull(GitHubUpdateManager.tagFromLocation("https://github.com/Other/Repo/releases/tag/v1.15.0"))
        assertNull(GitHubUpdateManager.tagFromLocation("https://github.com/KorenskoyR/YandexMusicLite/releases/tag/v1/evil"))
        assertNull(GitHubUpdateManager.tagFromLocation("https://github.com/KorenskoyR/YandexMusicLite/releases/tag/latest"))

        val payload = "HELLO-APK-PAYLOAD-1234567890".toByteArray()
        val sha = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
        assertEquals(sha, GitHubUpdateManager.normalizeSha256("sha256:${sha.uppercase()}"))
        assertNull(GitHubUpdateManager.normalizeSha256("sha256:short"))
        assertNull(GitHubUpdateManager.normalizeSha256("sha256:${"z".repeat(64)}"))

        // Untrusted 302 redirect must be rejected.
        val evilClient = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(302)
                .message("Found")
                .header("Location", "https://evil.example.com/fake.apk")
                .body("".toResponseBody())
                .build()
        }).build()
        val evilMgr = GitHubUpdateManager(context, evilClient)
        val evilRes = evilMgr.downloadApk("https://github.com/KorenskoyR/YandexMusicLite/releases/download/v2.0.0/YandexMusicLite.apk", sha) {}
        assertTrue(evilRes.exceptionOrNull() is SecurityException)

        // Trusted redirect + resume after IOException with Range 206.
        val calls = AtomicInteger(0)
        var sawRangeHeader: String? = null
        val resumeClient = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val req = chain.request()
            if (req.url.host == "github.com") {
                return@Interceptor Response.Builder()
                    .request(req).protocol(Protocol.HTTP_1_1).code(302).message("Found")
                    .header("Location", "https://objects.githubusercontent.com/release/app.apk")
                    .body("".toResponseBody()).build()
            }
            val attempt = calls.incrementAndGet()
            sawRangeHeader = req.header("Range")
            if (attempt == 1) {
                val partialSource = object : Source {
                    private var sent = false
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        if (!sent) {
                            sent = true
                            sink.write(payload, 0, 10)
                            return 10
                        }
                        throw IOException("Network dropped mid-stream")
                    }
                    override fun timeout() = Timeout.NONE
                    override fun close() = Unit
                }
                val body = object : ResponseBody() {
                    override fun contentType() = "application/octet-stream".toMediaType()
                    override fun contentLength() = payload.size.toLong()
                    override fun source(): BufferedSource = partialSource.buffer()
                }
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body).build()
            } else {
                val tail = payload.copyOfRange(10, payload.size)
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(206).message("Partial")
                    .body(tail.toResponseBody("application/octet-stream".toMediaType())).build()
            }
        }).build()
        val mgr = GitHubUpdateManager(context, resumeClient)
        val first = mgr.downloadApk("https://github.com/KorenskoyR/YandexMusicLite/releases/download/v2.0.0/YandexMusicLite.apk", sha) {}
        assertTrue(first.isFailure)
        val second = mgr.downloadApk("https://github.com/KorenskoyR/YandexMusicLite/releases/download/v2.0.0/YandexMusicLite.apk", sha) {}
        assertTrue("Expected resumed download to succeed, got $second", second.isSuccess)
        assertEquals("bytes=10-", sawRangeHeader)
        assertEquals(String(payload), second.getOrThrow().readText())

        // checkApkCompatibility without expectedSha256 must fail closed when signatures are absent.
        val fakeApk = File(context.cacheDir, "unsigned_test.apk").apply { writeBytes(payload) }
        val shadowPm = Shadows.shadowOf(context.packageManager)
        val archiveInfo = PackageInfo().apply {
            packageName = context.packageName
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) longVersionCode = 9999L
        }
        shadowPm.setPackageArchiveInfo(fakeApk.absolutePath, archiveInfo)
        val preCheck = mgr.checkApkCompatibility(fakeApk, expectedSha256 = null)
        assertTrue("Expected fail-closed CorruptedApk, got $preCheck", preCheck is ApkInstallPreCheck.CorruptedApk)
        fakeApk.delete()
    }

    @Test
    fun appUpdateCacheCleanerRenamesImmediatelyAndSchedulesBackgroundDelete() {
        val prefs = context.getSharedPreferences("cleaner_${System.nanoTime()}", Context.MODE_PRIVATE)
        val dir = File(context.filesDir, "cleaner_${System.nanoTime()}").apply { mkdirs() }
        val item = File(dir, "http_cache").apply { mkdirs() }
        File(item, "a.bin").writeText("123")
        val scheduled = mutableListOf<File>()
        try {
            assertTrue(AppUpdateCacheCleaner.clearCacheDirsIfUpdated(prefs, listOf(dir), 80) { scheduled += it })
            assertFalse(item.exists())
            assertEquals(1, scheduled.size)
            assertTrue(scheduled.single().name.startsWith(AppUpdateCacheCleaner.OBSOLETE_PREFIX))
            assertTrue(scheduled.single().exists())

            // Same version still picks up leftover .obsolete_* directories.
            val leftover = mutableListOf<File>()
            assertFalse(AppUpdateCacheCleaner.clearCacheDirsIfUpdated(prefs, listOf(dir), 80) { leftover += it })
            assertEquals(1, leftover.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun playlistCacheManagerPointwiseLikeUpdatesAndRetryableCodes(): Unit = runBlocking {
        assertTrue(LibraryRepository.isRetryableHttpCode(429))
        assertTrue(LibraryRepository.isRetryableHttpCode(503))
        assertFalse(LibraryRepository.isRetryableHttpCode(400))

        val cache = PlaylistCacheManager(context, json)
        val folder = "test_user_${System.nanoTime()}"
        val t1 = TrackDetailsDto(id = JsonPrimitive("1"), title = "One")
        val t2 = TrackDetailsDto(id = JsonPrimitive("2"), title = "Two")
        val t3 = TrackDetailsDto(id = JsonPrimitive("3"), title = "Three")
        cache.saveLikedTracks(folder, listOf(t1, t2))
        assertTrue(cache.addLikedTrack(folder, t3))
        assertEquals(listOf("3", "1", "2"), cache.loadLikedTracks(folder).map { it.idString })
        cache.removeLikedTrack(folder, "1")
        assertEquals(listOf("3", "2"), cache.loadLikedTracks(folder).map { it.idString })
        cache.clearUserCache(folder)
    }

    @Test
    fun trackDownloadManagerServesSizeFromIndexAndRemovesCleanly(): Unit = runBlocking {
        val manager = TrackDownloadManager(context, OkHttpClient())
        val tracksDir = File(context.filesDir, "tracks").apply { mkdirs() }
        val f = File(tracksDir, "idx_test_1.mp3").apply { writeBytes(ByteArray(128) { 7 }) }
        manager.refresh()
        assertEquals(128L, manager.sizeOf(listOf("idx_test_1")))
        manager.removeTrack("idx_test_1")
        assertEquals(0L, manager.sizeOf(listOf("idx_test_1")))
        assertFalse(f.exists())
    }
}
