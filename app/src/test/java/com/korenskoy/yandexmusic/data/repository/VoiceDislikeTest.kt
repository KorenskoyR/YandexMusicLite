package com.korenskoy.yandexmusic.data.repository

import android.app.Application
import com.korenskoy.yandexmusic.data.network.AuthInterceptor
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.domain.repository.AccountSession
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class VoiceDislikeTest : LibraryFixture() {
    private val profile = auth.getActiveAccount()!!
    private val reactions = mutableSetOf("222")
    private var responseUid = profile.uid
    private var replaceAccount = false
    private var failRead = false

    @Before
    @After
    fun clear() = runBlocking {
        check(cache.clearUserCache(profile.folderName))
    }

    private fun library(): LibraryRepository {
        val network = OkHttpClient.Builder()
            .addInterceptor(AuthInterceptor(auth))
            .addInterceptor { chain ->
                val request = chain.request()
                check(request.tag(AccountSession::class.java)?.current() == true)
                val path = request.url.encodedPath
                seen.add(path)
                when (path) {
                    "/users/$UID/dislikes/tracks" -> {
                        if (failRead) return@addInterceptor respond(chain, 503, "{}")
                        if (replaceAccount) auth.saveOrUpdateAccount(profile.copy(uid = "313", token = "other"))
                        val tracks = reactions.joinToString { """{"id":"$it"}""" }
                        respond(chain, 200, """{"result":{"library":{"uid":"$responseUid","tracks":[$tracks]}}}""")
                    }
                    "/users/$UID/dislikes/tracks/remove" -> {
                        val body = okio.Buffer().also { request.body?.writeTo(it) }.readUtf8()
                        check(body == "track-ids=222")
                        check(reactions.remove("222"))
                        respond(chain, 200, """{"result":"ok"}""")
                    }
                    else -> error("Unexpected reaction")
                }
            }.build()
        val remote = Retrofit.Builder().baseUrl("https://example.invalid/")
            .client(network).addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build().create(YandexMusicApi::class.java)
        return LibraryRepository(remote, auth, cache)
    }

    @Test
    fun removesOnlyAnExistingDislikeWithoutCreatingALike() = runBlocking {
        val library = library()
        assertTrue(library.removeDislike(newTrack))
        assertFalse(library.removeDislike(newTrack))
        assertEquals(1, seen.count { it.endsWith("/remove") })
        assertTrue(library.likedIds.value.isEmpty())
    }

    @Test
    fun neverWritesAfterReadErrorWrongOwnerOrProfileChange() = runBlocking {
        val library = library()
        failRead = true
        assertFalse(library.removeDislike(newTrack))
        failRead = false
        responseUid = "313"
        assertFalse(library.removeDislike(newTrack))
        responseUid = profile.uid
        replaceAccount = true
        assertFalse(library.removeDislike(newTrack))
        assertTrue(seen.none { it.endsWith("/remove") })
    }

    @Test
    fun pendingAndPersonalItemsNeverTriggerNetworkWrites() = runBlocking {
        val library = library()
        cache.savePendingReactions(folder, listOf("DISLIKE:222"))
        assertFalse(library.removeDislike(newTrack))
        assertFalse(library.removeDislike(newTrack.copy(localUri = "content://example/music")))
        assertFalse(library.removeDislike(newTrack.copy(isRadio = true)))
        assertTrue(seen.isEmpty())
        assertEquals(listOf("DISLIKE:222"), cache.loadPendingReactions(folder))
    }
}
