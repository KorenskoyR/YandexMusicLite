package com.korenskoy.yandexmusic.data.podcast

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(UnstableApi::class)
class PublicPodcastSourceTest {
    private val url = Uri.parse("https://publisher.example/sample.mp3")

    @Test fun pullsOnlyRequestedBytesAndSeeksByOpeningTheExactRange() {
        val client = OkHttpClient.Builder().addInterceptor { c ->
            assertEquals("bytes=321-323", c.request().header("Range"))
            Response.Builder().request(c.request()).protocol(Protocol.HTTP_1_1).code(206).message("fixture")
                .header("Content-Range", "bytes 321-323/1000").body(byteArrayOf(21, 22, 23).toResponseBody()).build()
        }.build()
        val media = PublicPodcastSource(client)
        try {
            assertEquals(3L, media.open(DataSpec.Builder().setUri(url).setPosition(321L).setLength(3L).build()))
            val bytes = ByteArray(3)
            assertEquals(1, media.read(bytes, 0, 1))
            assertEquals(2, media.read(bytes, 1, 2))
            assertArrayEquals(byteArrayOf(21, 22, 23), bytes)
            assertEquals(-1, media.read(bytes, 0, 1))
        } finally { media.close() }
    }

    @Test fun rejectsAnIgnoredOrDifferentRangeInsteadOfFeedingWrongBytes() {
        for ((code, range) in listOf(200 to null, 206 to "bytes 0-2/1000", 206 to "bytes 321-323/322")) {
            val client = OkHttpClient.Builder().addInterceptor { c ->
                Response.Builder().request(c.request()).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
                    .apply { range?.let { header("Content-Range", it) } }.body(ByteArray(3).toResponseBody()).build()
            }.build()
            val media = PublicPodcastSource(client)
            try {
                assertThrows(IOException::class.java) {
                    media.open(DataSpec.Builder().setUri(url).setPosition(321L).setLength(3L).build())
                }
            } finally { media.close() }
        }
    }

    @Test fun incompleteAdvertisedRangeIsNotSuccessfulEof() {
        val client = OkHttpClient.Builder().addInterceptor { c ->
            Response.Builder().request(c.request()).protocol(Protocol.HTTP_1_1).code(206).message("fixture")
                .header("Content-Range", "bytes 0-11/200").body(byteArrayOf(42).toResponseBody()).build()
        }.build()
        val media = PublicPodcastSource(client)
        try {
            assertEquals(12L, media.open(DataSpec.Builder().setUri(url).setLength(12L).build()))
            val bytes = ByteArray(12)
            assertEquals(1, media.read(bytes, 0, bytes.size))
            assertThrows(EOFException::class.java) { media.read(bytes, 0, bytes.size) }
        } finally { media.close() }
    }

    @Test fun intendedPublicRouteExcludesPrivateAndSyntheticResolution() {
        for (ip in listOf("127.0.0.1", "192.168.1.1", "10.0.0.1", "198.18.0.1", "::1", "fc00::1")) {
            assertFalse(ip, PublicPodcastUrls.publicAddress(InetAddress.getByName(ip)))
        }
        assertTrue(PublicPodcastUrls.publicAddress(InetAddress.getByName("1.1.1.1")))
    }
}
