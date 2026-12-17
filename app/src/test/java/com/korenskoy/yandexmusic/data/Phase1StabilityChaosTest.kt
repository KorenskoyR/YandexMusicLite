package com.korenskoy.yandexmusic.data

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.crash.CrashLog
import com.korenskoy.yandexmusic.data.download.UsbStorage
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.ResolvedStream
import com.korenskoy.yandexmusic.data.network.TrackPreloadManager.StreamQuality
import com.korenskoy.yandexmusic.data.player.AfterRest
import com.korenskoy.yandexmusic.data.player.PlaybackJournal
import com.korenskoy.yandexmusic.data.player.PlaybackQueue
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.data.player.Recovery
import com.korenskoy.yandexmusic.data.reserve.RoadReserve
import com.korenskoy.yandexmusic.data.start.WakeRules
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class Phase1StabilityChaosTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun roadReserveEvictInMemoryRemovesMissingFileSynchronously() = runBlocking {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(("ID3-audio-bytes-" + "x".repeat(4096)).toResponseBody("audio/mpeg".toMediaType()))
                    .build()
            }
            .build()
        val reserve = RoadReserve(context, client, Json { ignoreUnknownKeys = true })
        reserve.clear()
        val track = TrackDetailsDto(id = JsonPrimitive("42"), title = "Test")
        assertTrue(reserve.store(track, ResolvedStream("https://example.invalid/42", StreamQuality("mp3", 192))) { false })
        assertTrue(reserve.has("42"))
        val saved = reserve.fileOf("42")!!
        assertTrue(saved.delete())
        assertNull(reserve.fileOf("42"))
        assertTrue("Still in memory before eviction", reserve.has("42"))

        // Chaotic disconnect / deleted file: synchronous eviction must clear it immediately to prevent StackOverflowError loops
        reserve.evictInMemory("42")
        assertFalse(reserve.has("42"))
        assertFalse("42" in reserve.entries.value)
        assertEquals(0L, reserve.usedBytes.value)
    }

    @Test
    fun crashLogTruncatesHugeStackOverflowAndRedactsTokens() {
        val hugeStack = buildString {
            appendLine("java.lang.StackOverflowError: stack size 8192KB")
            repeat(2000) { i ->
                appendLine("\tat com.korenskoy.yandexmusic.data.player.PlaybackController.playCopy(PlaybackController.kt:${i + 1})")
            }
        }
        val compact = CrashLog.truncateStackTrace(hugeStack)
        val lines = compact.lines()
        assertTrue("Expected <= 120 lines, got ${lines.size}", lines.size <= 120)
        assertTrue(compact.contains("frames omitted"))

        val redacted = CrashLog.redact("Authorization: OAuth y0_AgAAAA12345 access_token=secret123")
        assertFalse(redacted.contains("AgAAAA12345"))
        assertFalse(redacted.contains("secret123"))
    }

    @Test
    fun radioReconnectAllowsSeriesOfRetriesAndDetectsPauseOver8Seconds() {
        var now = 1_000L
        val afterRest = AfterRest(elapsed = { now }, uptime = { now })
        afterRest.onPaused()
        now += 9_500L
        assertTrue((afterRest.pausedFor() ?: 0L) >= 8_000L)
        assertNull("9.5s is shorter than full track staleFor()", afterRest.staleFor())

        for (attempt in 0 until PlaybackQueue.MAX_RADIO_RETRIES) {
            assertEquals(
                "Attempt $attempt should reconnect",
                Recovery.RETRY,
                PlaybackQueue.recoveryFor(
                    offline = false,
                    isRadio = true,
                    isDownloaded = false,
                    alreadyRetried = attempt > 0,
                    failedTracksInARow = attempt + 1,
                    hasCopy = true,
                    weakLink = true,
                    networkFailure = true,
                    radioRetryCount = attempt
                )
            )
        }
        assertEquals(
            Recovery.STOP,
            PlaybackQueue.recoveryFor(
                offline = false,
                isRadio = true,
                isDownloaded = false,
                alreadyRetried = true,
                failedTracksInARow = PlaybackQueue.MAX_RADIO_RETRIES + 1,
                hasCopy = true,
                weakLink = true,
                networkFailure = true,
                radioRetryCount = PlaybackQueue.MAX_RADIO_RETRIES
            )
        )
    }

    @Test
    fun playbackJournalThrottlesAddPlayedPublishesWithoutLosingDuration() {
        var now = 1_000L
        val journal = PlaybackJournal(now = { now })
        val snapshots = mutableListOf<PlaybackJournal.Summary>()
        snapshots += journal.state.value.summary

        // First tick publishes immediately, next 39 ticks within 5s must NOT rebuild/publish every 100ms
        repeat(40) { i ->
            now = 1_000L + i * 100L
            val before = journal.state.value
            journal.addPlayed(100L)
            val after = journal.state.value
            if (after !== before) snapshots += after.summary
        }
        assertEquals("Only initial tick should publish within <5s", 2, snapshots.size)

        // Advance past 5s window and tick once more: full accumulated duration must flush
        now = 6_200L
        journal.addPlayed(100L)
        assertEquals(4_100L, journal.state.value.summary.playedMs)
    }

    @Test
    fun wakeRulesDetectsAllHeadUnitSleepAndWakeSignalsDistinctly() {
        assertTrue(WakeRules.isSleep("com.fyt.boot.ACCOFF"))
        assertTrue(WakeRules.isSleep("com.glsx.boot.ACCOFF"))
        assertTrue(WakeRules.isSleep("com.cayboy.action.ACC_OFF"))
        assertTrue(WakeRules.isSleep("com.carboy.action.ACC_OFF"))
        assertTrue(WakeRules.isSleep(Intent.ACTION_SHUTDOWN))
        assertFalse(WakeRules.isStart("com.fyt.boot.ACCOFF"))
        assertFalse(WakeRules.isSleep("com.fyt.boot.ACCON"))
        assertTrue(WakeRules.isStart("com.fyt.boot.ACCON"))
    }

    @Test
    fun repeatAndShuffleSupportsSearchAndTrendsButNotWaveOrRadio() {
        assertTrue(PlaybackQueue.supportsRepeatAndShuffle(PlaylistSource.SEARCH, isRadio = false))
        assertTrue(PlaybackQueue.supportsRepeatAndShuffle(PlaylistSource.TRENDS, isRadio = false))
        assertTrue(PlaybackQueue.supportsRepeatAndShuffle(PlaylistSource.LIBRARY, isRadio = false))
        assertTrue(PlaybackQueue.supportsRepeatAndShuffle(PlaylistSource.DEVICE, isRadio = false))
        assertFalse(PlaybackQueue.supportsRepeatAndShuffle(PlaylistSource.VIBE, isRadio = false))
        assertFalse(PlaybackQueue.supportsRepeatAndShuffle(PlaylistSource.RADIO, isRadio = true))
    }

    @Test
    fun usbStoragePutFallsBackWhenRenameDocumentUnsupported() {
        NoRenameDrive.root = File(context.cacheDir, "fake_no_rename_drive").apply { deleteRecursively(); mkdirs() }
        File(NoRenameDrive.root, "YandexMusicLite").mkdirs()
        val info = ProviderInfo().apply {
            authority = NoRenameDrive.AUTHORITY
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        Robolectric.buildContentProvider(NoRenameDrive::class.java).create(info)

        val tree = DocumentsContract.buildTreeDocumentUri(NoRenameDrive.AUTHORITY, "usb:YandexMusicLite")
        val usb = UsbStorage(context, flowOf(true), flowOf(tree.toString()))
        val deadline = System.currentTimeMillis() + 3_000L
        while (usb.folder.value != tree && System.currentTimeMillis() < deadline) Thread.sleep(10)

        val payload = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        assertTrue("Fallback write should succeed even without renameDocument", usb.put("track99.enc") { it.write(payload) })
        val savedFile = File(NoRenameDrive.root, "YandexMusicLite/track99.enc")
        assertTrue(savedFile.isFile)
        assertArrayEquals(payload, savedFile.readBytes())
        // Ensure leftover .part file was cleaned up
        assertTrue(File(NoRenameDrive.root, "YandexMusicLite").listFiles().orEmpty().none { it.name.endsWith(".part") })
    }
}

class NoRenameDrive : DocumentsProvider() {
    companion object {
        const val AUTHORITY = "test.fake.norename.drive"
        lateinit var root: File
    }

    private fun file(id: String) = File(root, id.removePrefix("usb:"))
    private fun id(file: File) = "usb:" + file.relativeTo(root).path.replace('\\', '/')

    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): Cursor =
        MatrixCursor(arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_AVAILABLE_BYTES)).apply {
            addRow(arrayOf<Any>("usb", "usb:", "USB-no-rename", 10_000_000_000L))
        }

    private fun row(cursor: MatrixCursor, f: File) {
        cursor.addRow(
            arrayOf<Any>(
                id(f),
                f.name,
                if (f.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream",
                f.length(),
                Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_DIR_SUPPORTS_CREATE
            )
        )
    }

    private fun cursor() = MatrixCursor(
        arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_FLAGS)
    )

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor = cursor().apply {
        val f = file(documentId)
        if (f.exists()) row(this, f)
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor = cursor().apply {
        file(parentDocumentId).listFiles()?.forEach { row(this, it) }
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val f = file(documentId)
        if (!f.exists() && !mode.contains('w')) throw java.io.FileNotFoundException(documentId)
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.parseMode(mode))
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val f = File(file(parentDocumentId), displayName)
        f.createNewFile()
        return id(f)
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        throw UnsupportedOperationException("OEM FAT32 provider does not support renameDocument")
    }

    override fun deleteDocument(documentId: String) {
        file(documentId).delete()
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String) = documentId.startsWith(parentDocumentId)
}
