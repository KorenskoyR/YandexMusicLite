package com.korenskoy.yandexmusic.data.download

import android.app.Application
import android.content.Context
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
import android.system.ErrnoException
import android.system.OsConstants
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class StorageChaosTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var tempRoot: File

    @Before
    fun setUp() {
        tempRoot = File(context.cacheDir, "storage_chaos").apply { deleteRecursively(); mkdirs() }
        NoRenameProvider.root = File(tempRoot, "saf_drive").apply { mkdirs() }
        File(NoRenameProvider.root, "YandexMusicLite").mkdirs()
        val info = ProviderInfo().apply {
            authority = NoRenameProvider.AUTHORITY
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        Robolectric.buildContentProvider(NoRenameProvider::class.java).create(info)
    }

    @Test
    fun targetFreeBytesReturnsNullWhenExternalStatFsFailsOrIsZero() {
        val emptyDrive = File(tempRoot, "empty_usb").apply { mkdirs() }
        val card = testCard(context, emptyDrive, ByteArray(32) { 1 }, wanted = true)
        val tree = DocumentsContract.buildTreeDocumentUri(NoRenameProvider.AUTHORITY, "usb:YandexMusicLite")
        val usb = UsbStorage(context, flowOf(true), flowOf(tree.toString()))
        runBlocking {
            card.wanted.first { it }
            usb.wanted.first { it }
            usb.folder.first { it != null }
        }
        // Fake provider returns null available bytes -> UsbStorage.freeBytes() is 0L, but targetFreeBytes() must be null, never 0L!
        val downloads = TrackDownloadManager(context, OkHttpClient(), card, usb)
        assertNull(downloads.targetFreeBytes())
    }

    @Test
    fun classifyIoErrorDistinguishesReadOnlyNoSpaceAndPermissions() {
        assertEquals(PathCheck.ReadOnly, CardStorage.classifyIoError(IOException("ro", ErrnoException("open", OsConstants.EROFS))))
        assertEquals(PathCheck.NoSpace, CardStorage.classifyIoError(IOException("full", ErrnoException("write", OsConstants.ENOSPC))))
        assertEquals(PathCheck.PermissionNeeded, CardStorage.classifyIoError(IOException("denied", ErrnoException("open", OsConstants.EACCES))))
        assertEquals(PathCheck.PermissionNeeded, CardStorage.classifyIoError(IOException("perm", ErrnoException("open", OsConstants.EPERM))))
        assertEquals(PathCheck.ReadOnly, CardStorage.classifyIoError(IOException("Read-only file system")))
        assertEquals(PathCheck.NotWritable, CardStorage.classifyIoError(IOException("unknown i/o error")))
    }

    @Test
    fun probeDetailedAndCandidateFilterWorkForHeadUnits() {
        val fakeStorage = File(tempRoot, "storage").apply { mkdirs() }
        File(fakeStorage, "emulated").mkdirs()
        File(fakeStorage, "self").mkdirs()
        File(fakeStorage, "enc_emulated").mkdirs()
        val udisk1 = File(fakeStorage, "udisk1").apply { mkdirs() }
        val usb0 = File(fakeStorage, "USB_DISK0").apply { mkdirs() }

        val discovered = RemovableDrives.filterCandidateMounts(fakeStorage.listFiles()?.toList().orEmpty())
        assertEquals(listOf(usb0.path, udisk1.path).sorted(), discovered.sorted())
        assertTrue(RemovableDrives.isUsb(null, "/storage/udisk1"))
        assertTrue(RemovableDrives.isUsb(null, "/storage/otg1"))
        assertTrue(RemovableDrives.isUsb(null, "/mnt/mass_storage/usb0"))

        val card = testCard(context, udisk1, ByteArray(32) { 2 }, wanted = false)
        assertEquals(PathCheck.NotFound, card.check("/definitely/missing/geely/udisk9"))
        assertEquals("/storage/udisk1", RemovableDrives.normalize(" /storage/udisk1/ "))
        val folder = File(udisk1, RemovableDrives.FOLDER)
        val ok = card.probeDetailed(folder, udisk1)
        assertTrue(ok is PathCheck.Ok)
        assertEquals(folder.path, (ok as PathCheck.Ok).path)
    }

    @Test
    fun usbPutInvokesOneShotWriteExactlyOnceEvenWhenRenameDocumentUnsupported() {
        val tree = DocumentsContract.buildTreeDocumentUri(NoRenameProvider.AUTHORITY, "usb:YandexMusicLite")
        val usb = UsbStorage(context, flowOf(true), flowOf(tree.toString()))
        runBlocking {
            usb.folder.first { it != null }
            usb.wanted.first { it }
        }
        val calls = AtomicInteger(0)
        val payload = ByteArray(16_384) { (it % 251).toByte() }

        val ok = usb.put("track123.enc") { out ->
            calls.incrementAndGet()
            out.write(payload)
        }

        assertTrue(ok)
        assertEquals(1, calls.get())
        val saved = File(File(NoRenameProvider.root, "YandexMusicLite"), "track123.enc")
        assertTrue(saved.isFile)
        assertEquals(payload.size, saved.length().toInt())
        assertFalse(File(NoRenameProvider.root, "YandexMusicLite").listFiles().orEmpty().any { it.name.endsWith(".part") })
    }

    class NoRenameProvider : DocumentsProvider() {
        private fun file(id: String) = File(root, id.removePrefix("usb:"))
        private fun id(file: File) = "usb:" + file.relativeTo(root).path.replace('\\', '/')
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
            arrayOf(
                Document.COLUMN_DOCUMENT_ID,
                Document.COLUMN_DISPLAY_NAME,
                Document.COLUMN_MIME_TYPE,
                Document.COLUMN_SIZE,
                Document.COLUMN_FLAGS
            )
        )

        override fun onCreate(): Boolean = true

        override fun queryRoots(projection: Array<out String>?): Cursor =
            MatrixCursor(arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_FLAGS)).apply {
                addRow(arrayOf<Any?>("usb", "usb:", "Geely USB", Root.FLAG_SUPPORTS_CREATE))
            }

        override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor = cursor().apply {
            val f = file(documentId)
            if (f.exists()) row(this, f)
        }

        override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor = cursor().apply {
            file(parentDocumentId).listFiles()?.forEach { row(this, it) }
        }

        override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
            val f = File(file(parentDocumentId), displayName)
            f.createNewFile()
            return id(f)
        }

        override fun renameDocument(documentId: String, displayName: String): String? = null // Emulates OEM DocumentProvider

        override fun deleteDocument(documentId: String) {
            file(documentId).delete()
        }

        override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean = documentId.startsWith(parentDocumentId)

        override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
            val f = file(documentId)
            if (!f.exists() && !mode.contains('w')) throw java.io.FileNotFoundException(documentId)
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.parseMode(mode))
        }

        companion object {
            const val AUTHORITY = "com.korenskoy.yandexmusic.test.norename.usb"
            lateinit var root: File
        }
    }
}
