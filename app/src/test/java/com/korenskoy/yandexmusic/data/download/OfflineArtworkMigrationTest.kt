package com.korenskoy.yandexmusic.data.download

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import coil3.disk.DiskCache
import com.korenskoy.yandexmusic.data.dto.TrackAlbumDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.updater.AppUpdateCacheCleaner
import com.korenskoy.yandexmusic.utils.CoverSize
import com.korenskoy.yandexmusic.utils.toCoverUrl
import com.korenskoy.yandexmusic.utils.toOfflineCoverUri
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import okio.Path.Companion.toOkioPath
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
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OfflineArtworkMigrationTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val url = "https://avatars.yandex.net/get-music-content/42/album.1/400x400"
    private val template = "avatars.yandex.net/get-music-content/42/album.1/%%"
    private val cover = checkNotNull(OfflineCover.from(url))
    private val owner = OfflineArtworkMode.profile("A")

    private fun isolated(test: (Context) -> Unit) {
        val root = File(app.filesDir, "cover-test-${System.nanoTime()}").apply { mkdirs() }
        val context = object : ContextWrapper(app) {
            override fun getCacheDir(): File = root.resolve("cache").apply { mkdirs() }
            override fun getCodeCacheDir(): File = root.resolve("code").apply { mkdirs() }
            override fun getExternalCacheDir(): File = root.resolve("external").apply { mkdirs() }
            override fun getNoBackupFilesDir(): File = root.resolve("private").apply { mkdirs() }
            override fun getFilesDir(): File = root.resolve("files").apply { mkdirs() }
        }
        try {
            test(context)
        } finally {
            OfflineArtworkMode.bind { null }
            root.deleteRecursively()
        }
    }

    private fun image(): ByteArray {
        val bitmap = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(Color.BLUE)
            val bytes = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, bytes))
            bytes.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun seed(cache: File, data: ByteArray) {
        val disk = DiskCache.Builder().directory(cache.toOkioPath()).maxSizeBytes(1_048_576L).build()
        try {
            val entry = checkNotNull(disk.openEditor(url))
            entry.metadata.toFile().writeText("fixture")
            entry.data.toFile().writeBytes(data)
            entry.commit()
            checkNotNull(disk.openSnapshot(url)).use {
                check(it.data.toFile().readBytes().contentEquals(data))
            }
        } finally {
            disk.shutdown()
        }
    }

    @Test
    fun replacingApkKeepsPreviousCoilDataAvailableUntilTheOfflineImportRuns() = isolated { context ->
        val prefs = context.getSharedPreferences(AppUpdateCacheCleaner.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putInt(AppUpdateCacheCleaner.KEY_VERSION_CODE, 74).commit()
        val previous = context.cacheDir.resolve("covers")
        val data = image()
        seed(previous, data)
        assertTrue(AppUpdateCacheCleaner.clearCacheIfUpdated(context, 75))
        assertFalse("The old cache must not serve new requests", previous.exists())
        assertTrue(
            "The upgrade discarded the only offline artwork before the importer could read it",
            context.noBackupFilesDir.walkTopDown().any {
                it.isFile && it.length() == data.size.toLong() && it.readBytes().contentEquals(data)
            }
        )
    }

    @Test
    fun allSizesSurviveImportAndASecondUpdateWithoutKeepingTheOldCache() = isolated { context ->
        val saved = OfflineCoverStore(context, owner) { true }
        val prefs = context.getSharedPreferences(AppUpdateCacheCleaner.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putInt(AppUpdateCacheCleaner.KEY_VERSION_CODE, 74).commit()
        val track = context.filesDir.resolve("unchanged.mp3").apply { writeText("original audio fixture") }
        seed(context.cacheDir.resolve("covers"), image())
        assertTrue(AppUpdateCacheCleaner.clearCacheIfUpdated(context, 75))
        assertFalse(AppUpdateCacheCleaner.clearCacheIfUpdated(context, 75))
        runBlocking {
            OfflineCoverStore.importStaged(context) { disk ->
                assertTrue(saved.copyFrom(disk, cover) { true })
            }
        }
        assertTrue(AppUpdateCacheCleaner.clearCacheIfUpdated(context, 76))
        OfflineArtworkMode.bind { "A" }
        val restarted = OfflineCoverStore(context, owner)
        assertTrue(restarted.present(cover))
        val link = checkNotNull(template.toOfflineCoverUri())
        for (size in CoverSize.entries) {
            assertEquals(link, template.toCoverUrl(size).toOfflineCoverUri())
        }
        assertNotNull(OfflineCoverStore.resolve(context, Uri.parse(link)))
        assertEquals(1, context.noBackupFilesDir.walkTopDown().count { it.isFile })
        assertEquals("original audio fixture", track.readText())
    }

    @Test
    fun failedReplacementLogoutAndLateRepliesCannotLeakOrReplaceAnImage() = isolated { context ->
        OfflineArtworkMode.bind { "A" }
        val saved = OfflineCoverStore(context, owner) { true }
        val input = image()
        assertTrue(saved.save(cover, input) { true })
        val uri = Uri.parse(template.toOfflineCoverUri()!!)
        val file = checkNotNull(OfflineCoverStore.resolve(context, uri))
        val original = file.readBytes()
        assertTrue(original.size <= 256 * 1024)
        assertFalse(OfflineCoverStore(context, owner) { false }.save(cover, input) { true })
        assertFalse(saved.save(cover, "not an image".toByteArray()) { true })
        var current = true
        assertFalse(saved.save(cover, input) { current.also { current = false } })
        assertTrue(original.contentEquals(file.readBytes()))
        assertEquals(1, file.parentFile!!.listFiles()!!.size)
        OfflineArtworkMode.bind { "B" }
        assertNull(OfflineCoverStore.resolve(context, uri))
        val second = Uri.parse(template.toOfflineCoverUri()!!)
        assertFalse(second == uri)
        val other = OfflineCoverStore(context, OfflineArtworkMode.profile("B")) { true }
        assertTrue(other.save(cover, input) { true })
        saved.clear()
        assertFalse(saved.save(cover, input) { true })
        assertTrue(other.save(cover, input) { true })
        assertFalse(file.exists())
        assertNotNull(OfflineCoverStore.resolve(context, second))
        assertNull(OfflineCoverStore.resolve(context, Uri.parse("$second?src=file:///private")))
        assertNull(OfflineCoverStore.resolve(context, Uri.parse(second.toString().replace(cover.key, ".."))))
    }

    @Test
    fun missingTrackArtUsesItsAlbumButNeverTheCustomPlaylistPhoto() {
        val own = TrackDetailsDto(JsonPrimitive("1"), albums = listOf(TrackAlbumDto(coverUri = template)))
        val second = TrackDetailsDto(JsonPrimitive("2"))
        val third = TrackDetailsDto(JsonPrimitive("3"))
        val partial = listOf(own, second)
        val album = OfflineCollection("album:12", "album", url, partial)
        val photo = url.replace("get-music-content", "get-music-user-playlist")
        val playlist = OfflineCollection("playlist:me:1", "playlist", photo, listOf(third))
        val ids = setOf("1", "2", "3")
        val songs = OfflineRules.downloadedTracks(partial, listOf(album, playlist), ids)
        assertEquals(listOf(template, url, null), songs.map { it.coverUri })
        val card = OfflineRules.musicCards(listOf(album), ids).single()
        assertEquals(listOf(template, url), card.tracks.map { it.coverUri })
        assertNull(second.coverUri)
    }

    @Test
    fun aSharedCoverStaysUntilTheLastOwnerIsRemovedEvenIfUsbDisappears() = isolated { context ->
        val first = TrackDetailsDto(JsonPrimitive("1"), coverUri = template)
        val second = first.copy(id = JsonPrimitive("2"), coverUri = url)
        val album = OfflineCollection("album:12", "album", template, listOf(first, second))
        val playlist = OfflineCollection("playlist:me:1", "playlist", url, listOf(second))
        val all = OfflineArtworkIndex(listOf(first), listOf(album, playlist), setOf("1", "2"))
        assertEquals(setOf(cover.key), all.wanted.keys)
        val saved = OfflineCoverStore(context, owner) { true }
        assertTrue(saved.save(cover, image()) { true })
        val absent = OfflineArtworkIndex(emptyList(), listOf(playlist), emptySet())
        assertTrue(absent.wanted.isEmpty())
        assertEquals(setOf(cover.key), absent.importable.keys)
        saved.retain(absent.retained)
        assertTrue(saved.present(cover))
        val liked = OfflineArtworkIndex(listOf(first), emptyList(), emptySet())
        assertTrue(liked.importable.isEmpty())
        saved.retain(liked.retained)
        assertTrue(saved.present(cover))
        saved.retain(emptySet())
        assertFalse(saved.present(cover))
    }
}
