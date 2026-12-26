package com.korenskoy.yandexmusic.data.download

import android.database.Cursor
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import androidx.core.content.IntentCompat
import java.io.File
import kotlinx.coroutines.CancellationException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.util.Log
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.io.FilterOutputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Downloads on a USB flash drive. Android gives an app no direct path to a flash drive, only a folder the
 * user picks once in the system's own window; the permission is kept across restarts. Files there are
 * "<id>.enc", encrypted with the same key as on the SD card, so they play only in this app.
 */
@Singleton
class UsbStorage(
    private val context: Context,
    wantsUsb: Flow<Boolean>,
    folderUri: Flow<String?>
) {
    @Inject
    constructor(@ApplicationContext context: Context, settings: SettingsRepository) :
        this(context, settings.downloadsOnUsb, settings.usbFolder)

    /** One file in the folder: where it is and how big. */
    data class Entry(val uri: Uri, val size: Long)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Marks this run's unfinished files ("<name>.<run>.part"): a listing cleans away only those of earlier
     * runs, never a file another download is writing right now.
     */
    private val run = java.lang.Long.toString(System.nanoTime() and 0xFFFFFF, 36)
    private val resolver get() = context.contentResolver

    /** The user's choice; whether the drive is in is checked each time. */
    val wanted: StateFlow<Boolean> = wantsUsb.stateIn(scope, SharingStarted.Eagerly, false)

    /** The folder picked in the system window; null until one was. */
    val folder: StateFlow<Uri?> = folderUri.map { it?.let(Uri::parse) }.stateIn(scope, SharingStarted.Eagerly, null)

    @Volatile
    private var cachedFiles: ConcurrentHashMap<String, Entry>? = null
    @Volatile
    private var cachedTree: Uri? = null
    private val knownSizesByUri = ConcurrentHashMap<Uri, Long>()

    fun invalidateCache() {
        cachedFiles = null
        cachedTree = null
    }

    /** The folder as a document, while the drive is in and the permission holds; null otherwise. */
    fun folderDocument(): Uri? {
        val tree = folder.value ?: return null
        return runCatching {
            val doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            queryDocuments(doc, arrayOf(Document.COLUMN_DOCUMENT_ID))?.use { if (it.moveToFirst()) doc else null }
        }.getOrNull()
    }

    val present: Boolean get() = folderDocument() != null

    /**
     * Where the system window opens: the root of a removable drive that is in, a USB one first (a head unit
     * may have a card too). Null on Android 9 and older, or with nothing plugged in: the window opens as usual.
     */
    fun pickerStart(): Uri? = removableDriveRoot(context)

    /** The folder's name, like "USB-накопитель › YandexMusicLite". */
    fun label(): String? {
        val doc = folderDocument() ?: return null
        val name = runCatching {
            queryDocuments(doc, arrayOf(Document.COLUMN_DISPLAY_NAME))?.use {
                if (it.moveToFirst()) it.getString(it.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)) else null
            }
        }.getOrNull()
        // The drive's own name from the system (an app may not read the providers' list of drives)
        val drive = volume()?.getDescription(context) ?: rootRow(Root.COLUMN_TITLE) as? String
        return listOfNotNull(drive, name).distinct().joinToString(" › ").ifBlank { null }
    }

    fun freeBytes(): Long {
        val dir = volumeDirectory()
        if (dir != null) runCatching { return StatFs(dir.path).availableBytes }
        return (rootRow(Root.COLUMN_AVAILABLE_BYTES) as? Long) ?: 0L
    }

    /** The drive the folder is on: a tree id starts with the volume's id ("6266-080C:YandexMusicLite"). */
    private fun volume(): StorageVolume? {
        val tree = folder.value ?: return null
        val uuid = runCatching { DocumentsContract.getTreeDocumentId(tree).substringBefore(':') }.getOrNull() ?: return null
        return context.getSystemService(StorageManager::class.java)?.storageVolumes
            ?.firstOrNull { it.uuid.equals(uuid, ignoreCase = true) }
    }

    private fun volumeDirectory(): File? {
        val vol = volume() ?: return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) vol.directory
        else vol.uuid?.let { File("/storage/$it") }
    }

    /** The files in the folder by name; unfinished ones ("*.part") are cleaned away. */
    fun files(): Map<String, Entry> {
        val tree = folder.value ?: return emptyMap()
        val parent = folderDocument() ?: return emptyMap()
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent))
        val found = mutableMapOf<String, Entry>()
        runCatching {
            queryDocuments(children, arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE))?.use { c ->
                // By name: a provider may give the columns in its own order
                val idColumn = c.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
                val nameColumn = c.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
                val sizeColumn = c.getColumnIndex(Document.COLUMN_SIZE)
                while (c.moveToNext()) {
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(idColumn))
                    val name = c.getString(nameColumn) ?: continue
                    if (name.endsWith(PART)) {
                        // Left by an earlier run that was cut short; this run's own are being written
                        if (!name.endsWith(".$run$PART")) delete(uri)
                        continue
                    }
                    val reported = if (sizeColumn < 0 || c.isNull(sizeColumn)) 0L else c.getLong(sizeColumn)
                    val resolvedSize = if (reported > 0L) {
                        knownSizesByUri[uri] = reported
                        reported
                    } else {
                        knownSizesByUri[uri] ?: probeStatSize(uri)
                    }
                    found[name] = Entry(uri, resolvedSize)
                }
            }
        }.onFailure { Log.w(TAG, "Flash drive not listed", it) }
        // An unplug between the two renames may leave only the previous encrypted copy.
        for (backup in found.keys.filter { it.endsWith(".enc$PREVIOUS") }) {
            val previous = found.remove(backup) ?: continue
            found.putIfAbsent(backup.removeSuffix(PREVIOUS), previous)
        }
        cachedTree = tree
        cachedFiles = ConcurrentHashMap(found)
        return found
    }

    private fun probeStatSize(uri: Uri): Long = runCatching {
        resolver.openFileDescriptor(uri, "r")?.use { pfd ->
            pfd.statSize.takeIf { it > 0L }?.also { knownSizesByUri[uri] = it } ?: 0L
        } ?: 0L
    }.getOrDefault(0L)

    /**
     * Writes a new file [name] through [write]: first as "<name>.<run>.part", renamed once complete, so a drive
     * pulled out half-way never leaves a broken track behind. On OEM head units whose DocumentProvider does not
     * support renameDocument, copies the already-written `.part` document into [name] so [write] is never called twice.
     */
    fun put(name: String, stillRequested: () -> Boolean = { true }, write: (OutputStream) -> Unit): Boolean {
        val tree = folder.value ?: return false
        val parent = folderDocument() ?: return false
        val current = { folder.value == tree && stillRequested() }
        if (!current()) return false
        val existing = ((if (cachedTree == tree) cachedFiles else null) ?: files())[name]
        return try {
            // Some OEM providers reject the temporary extension instead of returning null.
            val part = tryCreate(parent, "$name.$run$PART")
            when {
                part != null -> commitPart(parent, part, name, existing, current, write)
                existing == null -> writeNew(parent, name, current, write)
                else -> false // Cannot safely overwrite the only copy in place.
            }.also { if (!it) invalidateCache() }
        } catch (e: CancellationException) {
            invalidateCache()
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Flash drive write failed: ${e.javaClass.simpleName}")
            invalidateCache()
            false
        }
    }

    private fun tryCreate(parent: Uri, name: String): Uri? = try {
        DocumentsContract.createDocument(resolver, parent, MIME, name)
    } catch (e: CancellationException) {
        throw e
    } catch (_: UnsupportedOperationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun writeNew(parent: Uri, name: String, current: () -> Boolean, write: (OutputStream) -> Unit): Boolean {
        if (!current()) return false
        val direct = createExactDocument(parent, name) ?: return false
        var committed = false
        try {
            val size = writeAndCount(direct, write)
            if (!current() || size == 0L) return false
            recordWritten(name, direct, size)
            committed = true
            return true
        } finally {
            if (!committed) delete(direct)
        }
    }

    private fun commitPart(
        parent: Uri,
        part: Uri,
        name: String,
        existing: Entry?,
        current: () -> Boolean,
        write: (OutputStream) -> Unit
    ): Boolean {
        var rollback: Uri? = null
        var target: Uri? = null
        var committed = false
        try {
            val size = writeAndCount(part, write)
            if (size == 0L || !current()) return false
            if (existing != null) {
                // A failed or unsupported rename must leave the playable document intact.
                rollback = if (queryDisplayName(existing.uri) == name + PREVIOUS) existing.uri
                else rename(existing.uri, name + PREVIOUS) ?: return false
                if (queryDisplayName(rollback) != name + PREVIOUS) return false
            }
            if (!current()) return false
            // Some providers return the unchanged URI for an unsupported rename.
            target = rename(part, name)?.takeUnless { it == part && queryDisplayName(it)?.endsWith(PART) == true }
            if (target == null) {
                if (existing != null) return false
                return writeNew(parent, name, current) { out ->
                    requireNotNull(resolver.openInputStream(part)).use { input -> check(input.copyTo(out) == size) }
                }
            }
            if (queryDisplayName(target) != name || !current()) return false
            recordWritten(name, target, size)
            committed = true
            return true
        } finally {
            if (committed) {
                rollback?.let(::delete)
            } else {
                target?.let(::delete) ?: delete(part)
                rollback?.let { rename(it, name) }
            }
        }
    }

    private fun rename(uri: Uri, name: String): Uri? = try {
        DocumentsContract.renameDocument(resolver, uri, name)
            ?.takeIf { DocumentsContract.getDocumentId(it)?.let { id -> id.isNotBlank() && id != "null" } == true }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun recordWritten(name: String, uri: Uri, writtenBytes: Long) {
        if (writtenBytes > 0L) knownSizesByUri[uri] = writtenBytes
        cachedFiles?.set(name, Entry(uri, writtenBytes))
    }

    private fun createExactDocument(parent: Uri, name: String): Uri? {
        val created = tryCreate(parent, name) ?: return null
        val actual = queryDisplayName(created)
        if (actual == null || actual == name) return created
        // Never delete a conflicting document that was not created by this write.
        delete(created)
        return null
    }

    fun delete(uri: Uri): Boolean = runCatching {
        DocumentsContract.deleteDocument(resolver, uri)
    }.also {
        if (it.getOrDefault(false)) {
            cachedFiles?.entries?.removeIf { entry -> entry.value.uri == uri }
        }
    }.getOrDefault(false)

    /** Keeps the permission for a folder picked in the system window across restarts. */
    fun keep(tree: Uri): Boolean = runCatching {
        resolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        true
    }.onFailure { Log.w(TAG, "Folder permission not kept", it) }.getOrDefault(false)

    /** A column of the drive's root (its name, free space): the root whose id the folder's id starts with. */
    private fun rootRow(column: String): Any? {
        val tree = folder.value ?: return null
        val treeId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return null
        return runCatching {
            queryDocuments(DocumentsContract.buildRootsUri(tree.authority), arrayOf(Root.COLUMN_DOCUMENT_ID, column))?.use { c ->
                val docColumn = c.getColumnIndexOrThrow(Root.COLUMN_DOCUMENT_ID)
                val wanted = c.getColumnIndex(column).takeIf { it >= 0 } ?: return@use null
                while (c.moveToNext()) {
                    val rootDoc = c.getString(docColumn) ?: continue
                    if (treeId.startsWith(rootDoc.trimEnd('/'))) {
                        return@use when (c.getType(wanted)) {
                            Cursor.FIELD_TYPE_INTEGER -> c.getLong(wanted)
                            Cursor.FIELD_TYPE_STRING -> c.getString(wanted)
                            else -> null
                        }
                    }
                }
                null
            }
        }.getOrNull()
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        queryDocuments(uri, arrayOf(Document.COLUMN_DISPLAY_NAME))?.use { c ->
            val col = c.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
            if (col >= 0 && c.moveToFirst()) c.getString(col) else null
        }
    }.getOrNull()

    /**
     * A documents provider's rows. From Android 8 in the Bundle form, as the providers expect it; Android 7.1 has
     * only the old form, which its providers take.
     */
    private fun queryDocuments(uri: Uri, projection: Array<String>): Cursor? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) resolver.query(uri, projection, null as android.os.Bundle?, null)
        else resolver.query(uri, projection, null, null, null)

    private fun writeAndCount(uri: Uri, write: (OutputStream) -> Unit): Long {
        val raw = requireNotNull(resolver.openOutputStream(uri, "w"))
        val counting = CountingOutputStream(raw)
        counting.use(write)
        return counting.count
    }

    private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        var count: Long = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            count += len
        }
    }

    companion object {
        private const val PREVIOUS = ".yml-previous"
        private const val TAG = "UsbStorage"
        private const val MIME = "application/octet-stream"
        private const val PART = ".part"
    }
}

/**
 * Where the system's folder window opens: the root of a removable drive that is in, a USB one first (a head unit
 * may have a card too). Null on Android 9 and older, or with nothing plugged in: the window opens as usual.
 */
fun removableDriveRoot(context: Context): Uri? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
    val storage = context.getSystemService(StorageManager::class.java) ?: return null
    return runCatching {
        storage.storageVolumes
            .filter { it.isRemovable && it.state == Environment.MEDIA_MOUNTED }
            .sortedByDescending { it.getDescription(context).contains("USB", ignoreCase = true) }
            .firstNotNullOfOrNull {
                IntentCompat.getParcelableExtra(it.createOpenDocumentTreeIntent(), DocumentsContract.EXTRA_INITIAL_URI, Uri::class.java)
            }
    }.getOrNull()
}
