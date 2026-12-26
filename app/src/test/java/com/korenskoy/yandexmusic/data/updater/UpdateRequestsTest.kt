package com.korenskoy.yandexmusic.data.updater

import android.app.Application
import android.content.Context
import com.korenskoy.yandexmusic.data.network.AuthInterceptor
import com.korenskoy.yandexmusic.di.NetworkModule
import com.korenskoy.yandexmusic.di.UpdateClient
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The token is for Yandex: the updater talks to GitHub and must not send it there. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UpdateRequestsTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private val shared = NetworkModule.provideOkHttpClient(AuthInterceptor(SignedIn(TOKEN)), context)
    private val update = NetworkModule.provideUpdateClient(shared)

    private val sent = mutableListOf<Request>()

    /** Answers instead of the network, after every interceptor of the client has run. */
    private fun OkHttpClient.answering(body: String) = newBuilder()
        .addInterceptor(Interceptor { chain ->
            sent += chain.request()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody("application/octet-stream".toMediaType()))
                .build()
        })
        .build()

    private suspend fun fallback(asset: String?, head: Boolean = true): UpdateCheckResult {
        val root = "https://github.com/KorenskoyR/YandexMusicLite/releases"
        val client = update.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            sent += request
            val reply = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .message("test").body("".toResponseBody())
            when {
                request.url.host == "api.github.com" -> reply.code(429)
                request.url.encodedPath.endsWith("/latest") ->
                    reply.code(302).header("Location", "$root/tag/v9.1.2")
                request.url.toString() != "$root/download/v9.1.2/$asset" -> reply.code(404)
                request.method == "HEAD" && !head -> reply.code(405)
                request.method == "GET" -> reply.code(206).header("Content-Range", "bytes 0-0/1234")
                    .body("P".toResponseBody())
                else -> reply.code(200).header("Content-Length", "1234")
            }.build()
        }.build()
        return GitHubUpdateManager(context, client).checkForUpdates()
    }

    @Test fun versionedAssetWithoutHeadSupport() = runBlocking {
        val name = "YandexMusicLite.v9.1.2.apk"
        val update = fallback(name, head = false) as UpdateCheckResult.UpdateAvailable
        assertTrue(update.apkDownloadUrl.endsWith("/$name"))
        assertEquals(1234L, update.apkSizeBytes)
        assertEquals("bytes=0-0", sent.last().header("Range"))
        assertTrue(sent.all { it.header("Authorization") == null })
    }

    @Test fun releasePageNeverFollowsRedirectOutsideGitHub() = runBlocking {
        val client = update.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            sent += request
            val reply = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .message("test").body("".toResponseBody())
            when {
                request.url.host == "api.github.com" -> reply.code(404)
                request.url.encodedPath.endsWith("/latest") ->
                    reply.code(302).header("Location", "/KorenskoyR/YandexMusicLite/releases/tag/v9.1.2")
                else -> reply.code(302).header("Location", "https://github.com.invalid/unsafe.apk")
            }.build()
        }.build()
        assertTrue(GitHubUpdateManager(context, client).checkForUpdates() is UpdateCheckResult.Error)
        assertEquals(listOf("api.github.com", "github.com", "github.com"), sent.map { it.url.host })
    }

    @Test fun missingAssetsDoNotAnnounceAnUpdate() = runBlocking {
        assertTrue(fallback(null) is UpdateCheckResult.Error)
    }

    @Test fun bothGenerationsOfPublishedNamesAreRecognized() {
        for (tag in listOf("v1.17.0", "v1.17.5", "v1.17.6")) {
            assertEquals(listOf("YandexMusicLite.$tag.apk", "YandexMusicLite.apk"), GitHubUpdateManager.assetNames(tag))
        }
    }

    @Test fun malformedDigestCannotDowngradeToUnverifiedFallback() = runBlocking {
        val body = """{"tag_name":"v9.1.2","assets":[{"name":"YandexMusicLite.apk","size":1,
            "browser_download_url":"https://github.com/KorenskoyR/YandexMusicLite/releases/download/v9.1.2/YandexMusicLite.apk",
            "digest":"sha256:invalid"}]}"""
        val result = GitHubUpdateManager(context, update.answering(body)).checkForUpdates()
        assertTrue(result is UpdateCheckResult.Error)
        assertEquals(1, sent.size)
    }

    @Test fun legacyAssetStillWorks() = runBlocking {
        val update = fallback("YandexMusicLite.apk") as UpdateCheckResult.UpdateAvailable
        assertTrue(update.apkDownloadUrl.endsWith("/YandexMusicLite.apk"))
        assertEquals(1234L, update.apkSizeBytes)
    }

    @Test
    fun theTokenGoesToYandexHostsOnly() {
        for (url in listOf("https://example.com/file.mp3", "https://yandex.net.example.com/x", "https://notyandex.ru/x")) {
            shared.answering("x").newCall(Request.Builder().url(url).build()).execute().close()
        }
        assertEquals(listOf(null, null, null), sent.map { it.header("Authorization") })
        sent.clear()
        for (url in listOf("https://storage.mds.yandex.net/get-mp3/1", "https://login.yandex.ru/info")) {
            shared.answering("x").newCall(Request.Builder().url(url).build()).execute().close()
        }
        assertEquals(listOf("OAuth $TOKEN", "OAuth $TOKEN"), sent.map { it.header("Authorization") })
    }

    @Test
    fun yandexRequestsStillCarryTheToken() {
        val request = Request.Builder().url("https://api.music.yandex.net/account/status").build()

        shared.answering("{}").newCall(request).execute().close()

        assertEquals("OAuth $TOKEN", sent.single().header("Authorization"))
    }

    @Test
    fun checkingForUpdatesSendsNoToken() = runBlocking {
        val manager = GitHubUpdateManager(context, update.answering("""{"tag_name":"v0.0.1"}"""))

        val result = manager.checkForUpdates()

        assertTrue("the answer is still read: $result", result is UpdateCheckResult.UpToDate)
        val request = sent.single()
        assertEquals("api.github.com", request.url.host)
        assertNull(request.header("Authorization"))
        assertNull(request.header("X-Yandex-Music-Client"))
        assertEquals("YandexMusicLite-Android", request.header("User-Agent"))
        assertEquals("application/vnd.github.v3+json", request.header("Accept"))
    }

    @Test
    fun downloadingTheApkSendsNoToken() = runBlocking {
        val manager = GitHubUpdateManager(context, update.answering("apk"))

        val result = manager.downloadApk("https://github.com/KorenskoyR/YandexMusicLite/releases/download/v1/a.apk", APK_SHA256) {}

        assertEquals("the file still arrives and passes the checksum", "apk", result.getOrThrow().readText())
        val request = sent.single()
        assertEquals("github.com", request.url.host)
        assertNull(request.header("Authorization"))
        assertNull(request.header("X-Yandex-Music-Client"))
    }

    @Test
    fun onlyTheAuthIsTakenFromTheUpdateClient() {
        assertSame(shared.cache, update.cache)
        assertSame(shared.connectionPool, update.connectionPool)
        assertEquals(shared.connectTimeoutMillis, update.connectTimeoutMillis)
        assertEquals(shared.readTimeoutMillis, update.readTimeoutMillis)
        assertEquals(shared.interceptors.size - 1, update.interceptors.size)
    }

    @Test
    fun theManagerAsksForTheUpdateClient() {
        val parameters = GitHubUpdateManager::class.java.constructors.single().parameters
        val client = parameters.single { it.type == OkHttpClient::class.java }

        assertTrue(client.isAnnotationPresent(UpdateClient::class.java))
    }

    private class SignedIn(private val token: String) : AuthRepository {
        override val activeAccount = MutableStateFlow<UserAccount?>(null)
        override val allAccounts = MutableStateFlow(emptyList<UserAccount>())
        override val defaultAccountUid = MutableStateFlow<String?>(null)
        override fun getToken() = token
        override fun getActiveAccount(): UserAccount? = null
        override fun getAllAccounts() = emptyList<UserAccount>()
        override fun isAuthorized() = flowOf(true)
        override fun getDefaultAccountUid(): String? = null
        override fun saveToken(token: String) = Unit
        override fun clearToken() = Unit
        override fun saveOrUpdateAccount(account: UserAccount) = Unit
        override fun switchAccount(uid: String) = false
        override fun removeAccount(uid: String): UserAccount? = null
        override fun clearAllAccounts() = Unit
        override fun setDefaultAccountUid(uid: String?) = Unit
    }

    private companion object {
        const val TOKEN = "secret-token"
        const val APK_SHA256 = "dd37c2d7274f7ea982cb83390c36918fee9ce8889073c44b68cdc00bdb8c3e04"
    }
}
