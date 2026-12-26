package com.korenskoy.yandexmusic.data.repository

import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.cache.PlaylistCacheManager
import com.korenskoy.yandexmusic.data.dto.TrackAlbumDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.IOException

abstract class LibraryFixture {
    protected val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }
    protected val changes = mutableListOf<String>()
    @Volatile protected var offline = false
    protected var refuse = false
    protected var conflict = false
    protected var missing = false
    protected var onPlaylistRead: (() -> Unit)? = null
    protected var alreadyAdded = false
    protected var loseReply = false
    protected val liked = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    protected val bodies = java.util.concurrent.CopyOnWriteArrayList<String>()

    protected val seen = java.util.concurrent.CopyOnWriteArrayList<String>()
    protected val entered = java.util.concurrent.CountDownLatch(1)
    protected val release = java.util.concurrent.CountDownLatch(1)
    @Volatile protected var delayFirst = false
    protected val folder get() = auth.getActiveAccount()!!.folderName
    protected val server = Interceptor { chain ->
        if (offline) throw IOException("no network")
        val request = chain.request()
        val path = request.url.encodedPath
        if (path.endsWith("/likes/tracks") || path.endsWith("/dislikes/tracks")) {
            val ids = if (path.endsWith("/likes/tracks")) liked else emptySet()
            val tracks = ids.joinToString { """{"id":"$it"}""" }
            return@Interceptor respond(chain, 200, """{"result":{"library":{"tracks":[$tracks]}}}""")
        }
        if (path.contains("/likes/tracks/") || path.contains("/dislikes/tracks/")) {
            check(request.header("Authorization") == "OAuth " + auth.getToken())
            val body = okio.Buffer().also { request.body?.writeTo(it) }.readUtf8()
            bodies.add(body)
            val id = body.substringAfter('=')
            seen.add(path)
            if (delayFirst && seen.size == 1) {
                entered.countDown()
                check(release.await(20, java.util.concurrent.TimeUnit.SECONDS))
            }
            if (path.endsWith("/likes/tracks/add-multiple")) liked.add(id) else liked.remove(id)
            if (loseReply) throw IOException("reply lost")
            return@Interceptor respond(chain, 200, """{"result":"ok"}""")
        }
        if (path == "/users/$UID/playlists/1003") onPlaylistRead?.invoke()
        when {
            path == "/users/$UID/playlists/list" -> respond(chain, 200, """{"result":[$ROCK]}""")
            path == "/users/$UID/playlists/1003" -> when {
                missing -> respond(chain, 404, """{"error":{"name":"not-found"}}""")
                alreadyAdded -> respond(chain, 200, """{"result":${ROCK_FULL.replace("111", "222")}}""")
                else -> respond(chain, 200, """{"result":$ROCK_FULL}""")
            }
            path == "/users/$UID/playlists/1003/change-relative" -> {
                changes += okio.Buffer().also { request.body?.writeTo(it) }.readUtf8()
                if (refuse) respond(chain, 400, """{"error":{"name":"invalid-track","message":""}}""")
                else if (conflict) respond(chain, 400, """{"error":{"name":"wrong-revision","message":""}}""")
                else respond(chain, 200, """{"result":{"uid":$UID,"kind":1003,"title":"Рок","trackCount":2,"revision":9}}""")
            }
            else -> respond(chain, 404, """{"error":{"name":"not-found","message":""}}""")
        }
    }

    protected fun respond(chain: Interceptor.Chain, code: Int, body: String): Response = Response.Builder()
        .request(chain.request())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()

    protected val auth = FakeAuth(UserAccount(uid = UID, login = "driver", token = "token"))
    protected val api = Retrofit.Builder()
        .baseUrl("https://api.music.yandex.net/")
        .client(OkHttpClient.Builder().addInterceptor(com.korenskoy.yandexmusic.data.network.AuthInterceptor(auth)).addInterceptor(server).build())
        .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
        .build()
        .create(YandexMusicApi::class.java)

    protected val cache = PlaylistCacheManager(ApplicationProvider.getApplicationContext(), json)


    protected fun repository() = UserPlaylistsRepository(api, auth, LibraryRepository(api, auth, cache), cache)

    protected val newTrack = TrackDetailsDto(id = JsonPrimitive("222"), title = "Новая", albums = listOf(TrackAlbumDto(id = JsonPrimitive(5))))

    protected fun rockOnly() = json.decodeFromString<com.korenskoy.yandexmusic.data.dto.UserPlaylistDto>(ROCK)

    protected class FakeAuth(account: UserAccount) : AuthRepository {
        override val activeAccount = MutableStateFlow<UserAccount?>(account)
        override val allAccounts = MutableStateFlow(listOf(account))
        override val defaultAccountUid = MutableStateFlow<String?>(null)
        override fun getActiveAccount() = activeAccount.value
        override fun getAllAccounts() = allAccounts.value
        override fun getToken() = activeAccount.value?.token
        override fun isAuthorized() = flowOf(true)
        override fun getDefaultAccountUid(): String? = null
        override fun saveToken(token: String) = Unit
        override fun clearToken() = Unit
        override fun saveOrUpdateAccount(account: UserAccount) {
            activeAccount.value = account
        }
        override fun switchAccount(uid: String) = false
        override fun removeAccount(uid: String): UserAccount? = null
        override fun clearAllAccounts() = Unit
        override fun setDefaultAccountUid(uid: String?) = Unit
    }

    protected companion object {
        const val UID = "414787002"
        const val ROCK = """{"uid":414787002,"kind":1003,"title":"Рок","trackCount":1,"revision":8}"""
        const val ROCK_FULL = """{"uid":414787002,"kind":1003,"title":"Рок","trackCount":1,"revision":8,"tracks":[{"id":111,"albumId":7,"track":{"id":"111","title":"Первая","albums":[{"id":7}]}}]}"""
    }
}
