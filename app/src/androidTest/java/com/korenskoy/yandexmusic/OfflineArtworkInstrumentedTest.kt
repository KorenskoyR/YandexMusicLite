package com.korenskoy.yandexmusic

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.toBitmap
import com.korenskoy.yandexmusic.data.download.CollectionDownloadWorker
import com.korenskoy.yandexmusic.data.download.OfflineArtworkMode
import com.korenskoy.yandexmusic.data.download.OfflineCollection
import com.korenskoy.yandexmusic.data.download.OfflineCover
import com.korenskoy.yandexmusic.data.download.OfflineCoverStore
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.CarArtworkLease
import com.korenskoy.yandexmusic.utils.CoverSize
import com.korenskoy.yandexmusic.utils.cover
import com.korenskoy.yandexmusic.utils.toCoverUrl
import com.korenskoy.yandexmusic.utils.toOfflineCoverUri
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

@RunWith(AndroidJUnit4::class)
class OfflineArtworkInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val template = "avatars.yandex.net/get-music-content/42/offline.fixture/%%"

    @Test
    fun appLoaderPrivateProviderAndAndroidAutoUseOneSavedPicture() {
        assumeTrue(downloadsLab())
        runBlocking(Dispatchers.IO) { verifyOfflineArtwork() }
    }

    private suspend fun verifyOfflineArtwork() {
        val deps = EntryPointAccessors.fromApplication(context.applicationContext, CollectionDownloadWorker.Dependencies::class.java)
        check(deps.authRepository().allAccounts.value.isEmpty()) { "Requires an empty disposable test profile" }
        val collections = deps.offlineCollections()
        val track = TrackDetailsDto(JsonPrimitive("88119001"), coverUri = template)
        val album = OfflineCollection("album:88119001", "fixture", template, listOf(track))
        val loader = SingletonImageLoader.get(context)
        val disk = checkNotNull(loader.diskCache)
        val url = checkNotNull(template.toCoverUrl(CoverSize.Large))
        OfflineArtworkMode.enterPage()
        try {
            val user = TestAuthSeed.seedVerifiedPlusAccount(context)
            val owner = OfflineArtworkMode.profile(user.uid)
            assertEquals(owner, OfflineArtworkMode.owner)
            val store = OfflineCoverStore(context, owner)
            val cover = checkNotNull(OfflineCover.from(template))
            val editor = checkNotNull(disk.openEditor(url))
            editor.metadata.toFile().writeText("fixture")
            editor.data.toFile().writeBytes(image())
            editor.commit()
            collections.save(album)
            // No audio file is mounted. The observer should migrate the kept album from disk without a network job.
            withTimeout(8_000L) { while (!store.present(cover)) delay(50L) }
            disk.remove(url)
            val handle = checkNotNull(template.toOfflineCoverUri())
            val bytes = context.contentResolver.openInputStream(Uri.parse(handle))!!.use { it.readBytes() }
            assertTrue(bytes.size in 1..256 * 1024)
            assertEquals(1000, BitmapFactory.decodeByteArray(bytes, 0, bytes.size).width)
            for (size in CoverSize.entries) {
                val row = ImageRequest.Builder(context).cover(template, size).build()
                val raw = ImageRequest.Builder(context).data(template.toCoverUrl(size)).size(size.px).build()
                for (request in listOf(row, raw)) {
                    val result = loader.execute(request)
                    assertTrue("Offline ${size.name} failed: $result", result is SuccessResult)
                    val bitmap = (result as SuccessResult).image.toBitmap()
                    assertTrue(bitmap.getPixel(0, 0).let { Color.blue(it) > 225 && Color.red(it) < 30 })
                }
            }
            checkCarPath(handle)
            val missing = template.replace("fixture", "missing")
            val absent = ImageRequest.Builder(context).data(missing.toCoverUrl(CoverSize.Small)).build()
            assertFalse(loader.execute(absent) is SuccessResult)
            collections.remove(album.key)
            withTimeout(8_000L) { while (store.present(cover)) delay(50L) }
        } finally {
            try {
                disk.remove(url)
                collections.remove(album.key)
                TestAuthSeed.clearAccounts(context)
            } finally {
                OfflineArtworkMode.leavePage()
            }
        }
    }

    private fun checkCarPath(handle: String) {
        val lease = checkNotNull(CarArtworkLease.create(context, context.packageName) { true })
        try {
            val url = checkNotNull(template.toCoverUrl(CoverSize.Medium))
            val alias = checkNotNull(lease.alias(url, localOnly = true))
            assertFalse(alias.toString().contains("offline.fixture"))
            assertEquals(handle, CarArtworkLease.resolve(alias))
            context.contentResolver.openInputStream(alias)!!.use { assertNotNull(BitmapFactory.decodeStream(it)) }
            assertNull(lease.alias(url.replace("get-music-content", "get-music-user-playlist"), localOnly = true))
            assertNull(lease.alias(handle, localOnly = true))
        } finally {
            lease.close()
        }
    }

    private fun image(): ByteArray {
        val bitmap = Bitmap.createBitmap(1000, 1000, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(Color.BLUE)
            val output = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, output))
            output.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }
}
