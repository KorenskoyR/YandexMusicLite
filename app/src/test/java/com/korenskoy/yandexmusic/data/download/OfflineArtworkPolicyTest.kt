package com.korenskoy.yandexmusic.data.download

import android.app.Application
import android.net.Uri
import coil3.intercept.Interceptor
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.size.Size
import com.korenskoy.yandexmusic.data.local.LocalArtProvider
import com.korenskoy.yandexmusic.data.player.CarArtworkRule
import com.korenskoy.yandexmusic.di.PlayerModule
import com.korenskoy.yandexmusic.utils.toOfflineCoverUri
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.FileNotFoundException
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class OfflineArtworkPolicyTest {
    private val url = "https://avatars.yandex.net/get-music-content/42/album.1/400x400"
    private val calls = mutableListOf<ImageRequest>()

    private inner class Chain(
        override val request: ImageRequest,
        override val size: Size = Size.ORIGINAL
    ) : Interceptor.Chain {
        override fun withRequest(request: ImageRequest) = Chain(request, size)
        override fun withSize(size: Size) = Chain(request, size)
        override suspend fun proceed(): ImageResult {
            calls.add(request)
            return ErrorResult(null, request, FileNotFoundException())
        }
    }

    private fun dispatch(data: Any) = runBlocking {
        val request = ImageRequest.Builder(RuntimeEnvironment.getApplication()).data(data).build()
        OfflineCoverInterceptor.intercept(Chain(request))
    }

    @After
    fun reset() {
        OfflineArtworkMode.leavePage()
        OfflineArtworkMode.leavePage()
        OfflineArtworkMode.setQueue(false)
        OfflineArtworkMode.bind { null }
    }

    @Test
    fun coilRewritesRawUrlsAndRejectsCrossProfileHandlesBeforeItsMemoryCache() {
        OfflineArtworkMode.bind { "A" }
        OfflineArtworkMode.enterPage()
        dispatch(Uri.parse(url))
        val first = calls.single()
        val handle = first.data.toString()
        assertTrue(handle.startsWith("content://${LocalArtProvider.AUTHORITY}/download/"))
        assertEquals(url.toOfflineCoverUri(), handle)
        assertFalse(handle.contains("album.1"))
        assertEquals(CachePolicy.DISABLED, first.diskCachePolicy)
        assertEquals(CachePolicy.DISABLED, first.networkCachePolicy)
        OfflineArtworkMode.bind { "B" }
        dispatch(handle)
        dispatch("https://example.net/avatar")
        assertEquals(1, calls.size)
        OfflineArtworkMode.leavePage()
        dispatch(url)
        assertEquals(url, calls.last().data)
        assertEquals(2, calls.size)
    }

    @Test
    fun openingEitherPageOrPlayingTheLocalQueueStopsLateRequestsEvenForUnknownHosts() {
        var requests = 0
        val client = OfflineArtworkMode.imageClient().newBuilder().addInterceptor { chain ->
            requests++
            Response.Builder().code(200).message("OK").request(chain.request()).protocol(Protocol.HTTP_1_1)
                .body("image".toResponseBody()).build()
        }.build()
        fun tryRequest() = try {
            client.newCall(Request.Builder().url("https://example.net/image").build()).execute().use { it.isSuccessful }
        } catch (_: IOException) {
            false
        }
        OfflineArtworkMode.enterPage()
        OfflineArtworkMode.enterPage()
        OfflineArtworkMode.leavePage()
        assertFalse(tryRequest())
        OfflineArtworkMode.setQueue(true)
        OfflineArtworkMode.leavePage()
        assertFalse(tryRequest())
        assertEquals(0, requests)
        OfflineArtworkMode.setQueue(false)
        assertTrue(tryRequest())
        assertEquals(1, requests)
    }

    @Test
    fun notificationScheduledBeforeOpeningDownloadsCannotStartALateRequest() {
        var calls = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            Response.Builder().code(200).message("OK").request(chain.request()).protocol(Protocol.HTTP_1_1)
                .body("image".toResponseBody()).build()
        }.build()
        val pending = { PlayerModule.notificationArtwork(url, client) }
        OfflineArtworkMode.enterPage()
        assertNull(pending())
        assertEquals(0, calls)
        OfflineArtworkMode.leavePage()
        assertTrue(checkNotNull(pending()).contentEquals("image".toByteArray()))
        assertEquals(1, calls)
    }

    @Test
    fun onlyKnownTemplatesQualifyAndPrivatePlaylistImagesNeverGoToAndroidAuto() {
        val playlist = url.replace("get-music-content", "get-music-user-playlist")
        assertNotNull(OfflineCover.from(playlist))
        assertFalse(CarArtworkRule.publicCover(playlist))
        assertTrue(CarArtworkRule.publicCover(url))
        assertFalse(CarArtworkRule.canExposeDirectly(playlist, offline = false, station = false))
        assertFalse(CarArtworkRule.canExposeDirectly(url, offline = true, station = false))
        assertTrue(CarArtworkRule.canExposeDirectly(url, offline = false, station = false))
        assertTrue(CarArtworkRule.canExposeDirectly("https://example.net/logo", offline = false, station = true))
        val invalid = listOf(
            url.replace(".net/", ".net.example.org/"), url.replace("42", ".."),
            url.replace("album.1", "album%2F1"), "${url}?token=private", "file:///private", "content://media/1"
        )
        for (value in invalid) assertNull(OfflineCover.from(value))
    }
}
