package com.korenskoy.yandexmusic.data.updater

import android.app.Application
import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Closing the update window stops the download: the connection is cut and nothing half-written stays. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UpdateCancelTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val blocked = CompletableDeferred<Call>()
    private val cancelled = CountDownLatch(1)
    private val interrupted = CompletableDeferred<Boolean>()

    /** A stalled connection wakes up only on real Call.cancel(), or on a bounded test failure. */
    private fun awaitCancellation(call: Call): Nothing {
        blocked.complete(call)
        interrupted.complete(cancelled.await(5, TimeUnit.SECONDS) && call.isCanceled())
        throw IOException("Canceled")
    }

    private fun slowServer(beforeHeaders: Boolean) = Interceptor { chain ->
        val call = chain.call()
        if (beforeHeaders) awaitCancellation(call)
        val source = object : Source {
            private var remaining = 128 * 1024L

            override fun read(sink: Buffer, byteCount: Long): Long {
                if (remaining == 0L) awaitCancellation(call)
                val count = minOf(remaining, byteCount)
                sink.write(ByteArray(count.toInt()))
                remaining -= count
                return count
            }

            override fun timeout(): Timeout = Timeout.NONE
            override fun close() = Unit
        }.buffer()
        val body = object : ResponseBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = 50L * 1024 * 1024
            override fun source(): BufferedSource = source
        }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body).build()
    }

    @Test
    fun cancellingBeforeTheFirstReadCutsThePendingRequest() = checkCancellation(beforeHeaders = true)

    @Test
    fun cancellingTheDownloadCutsTheConnection() = checkCancellation(beforeHeaders = false)

    private fun checkCancellation(beforeHeaders: Boolean) = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor(slowServer(beforeHeaders))
            .eventListener(object : EventListener() {
                override fun canceled(call: Call) = cancelled.countDown()
            }).build()
        val manager = GitHubUpdateManager(context, client)
        val dir = File(context.cacheDir, "updates")
        val partial = File(dir, "YandexMusicLite_download.tmp")
        val metadata = File(dir, "YandexMusicLite_download.meta")
        val download = async(Dispatchers.IO) {
            manager.downloadApk("https://github.com/KorenskoyR/YandexMusicLite/releases/download/v9/app.apk", null) {}
        }
        val active = withTimeout(5_000) { blocked.await() }
        assertTrue(metadata.isFile)
        if (beforeHeaders) assertFalse(partial.exists()) else assertTrue(partial.length() > 0)
        assertFalse(active.isCanceled())
        download.cancel()
        withTimeout(5_000) { download.join() }

        assertTrue(download.isCancelled)
        assertTrue("the active request was cancelled while blocked", interrupted.await())
        assertFalse(partial.exists())
        assertFalse(metadata.exists())
        assertFalse(File(dir, GitHubUpdateManager.APK_NAME).exists())
    }
}
