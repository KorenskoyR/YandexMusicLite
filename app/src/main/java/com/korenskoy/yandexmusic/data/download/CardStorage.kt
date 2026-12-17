package com.korenskoy.yandexmusic.data.download

import java.io.IOException
import android.os.storage.StorageManager
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.TransferListener
import kotlinx.coroutines.flow.Flow
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Base64
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.content.edit
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.math.BigInteger
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.CipherOutputStream
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Downloads on the removable SD card. A card can be read by any computer, and the tracks are music by
 * subscription, so on the card they are encrypted (AES-CTR, a random IV at the head of each file) with a
 * key that never leaves the phone: the key itself is kept wrapped by the Android Keystore. Only this app
 * can play them. The internal storage keeps plain files, as before.
 */
@Singleton
class CardStorage(
    private val context: Context,
    wantsCard: Flow<Boolean>,
    private val keyProvider: () -> ByteArray?,
    private val cardRootOverride: (() -> File?)? = null,
    chosenRoot: Flow<String?> = flowOf(null)
) {
    @Inject
    constructor(@ApplicationContext context: Context, settings: SettingsRepository) :
        this(context, settings.downloadsOnSdCard, KeystoreKey(context)::key, chosenRoot = settings.cardRoot)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The user's choice; whether the card is there is checked separately each time. */
    val wanted: StateFlow<Boolean> = wantsCard.stateIn(scope, SharingStarted.Eagerly, false)

    /** The drive's folder chosen in the settings (found or typed); null — the first removable drive. */
    val chosen: StateFlow<String?> = chosenRoot.stateIn(scope, SharingStarted.Eagerly, null)

    /**
     * Where the encrypted downloads go: the chosen folder while its drive is in, else (nothing chosen) the app's own
     * folder on the first mounted removable drive; null without one.
     */
    fun cardRoot(): File? {
        cardRootOverride?.let { return it() }
        chosen.value?.let { return File(it).takeIf(::writableDir) }
        return defaultRoot()
    }

    /** The removable drives the app may write to by itself (its own folder on each), with their system names. */
    fun drives(): List<Drive> {
        val storage = context.getSystemService(StorageManager::class.java)
        return runCatching {
            context.getExternalFilesDirs(null).drop(1).filterNotNull().filter { mounted(it) }.map { dir ->
                val name = runCatching { storage?.getStorageVolume(dir)?.getDescription(context) }.getOrNull()
                Drive(dir.path, name ?: RemovableDrives.volumeRoot(dir.path), RemovableDrives.isUsb(name, dir.path), free(dir))
            }
        }.getOrDefault(emptyList())
    }

    /** Whether the downloads' place is a flash drive (by the system's name for it, or its path). */
    fun rootIsUsb(): Boolean {
        val root = cardRoot()?.path ?: return false
        return drives().firstOrNull { it.path == root }?.usb ?: RemovableDrives.isUsb(null, root)
    }

    /**
     * A path typed by the user: on a drive the app knows, its own folder there; any other folder — a folder of
     * the app's made in it, or Android/data/<pkg>/files fallback when direct root write is blocked by Scoped Storage.
     */
    fun check(input: String): PathCheck {
        val path = RemovableDrives.normalize(input) ?: return PathCheck.NotFound
        RemovableDrives.driveFor(path, drives())?.let { return PathCheck.Ok(it.path, it.freeBytes) }
        val base = File(path)
        if (!base.isDirectory) return PathCheck.NotFound
        val folder = File(base, RemovableDrives.FOLDER)
        val directResult = probeDetailed(folder, base)
        if (directResult is PathCheck.Ok) return directResult
        if (directResult == PathCheck.PermissionNeeded && !RemovableDrives.isAppFolder(path)) {
            val appFolder = File(base, "Android/data/${context.packageName}/files")
            if (probeDetailed(appFolder, base) is PathCheck.Ok) {
                return PathCheck.Ok(appFolder.path, free(appFolder))
            }
        }
        return directResult
    }

    /** Candidate removable mount points (System drives + /storage & /mnt scan), excluding already selected path. */
    fun candidatePaths(): List<String> {
        val known = drives().map { RemovableDrives.volumeRoot(it.path) }
        val discovered = RemovableDrives.discoverMountPoints()
        val currentRoot = cardRoot()?.path?.let(RemovableDrives::volumeRoot)
        return (known + discovered)
            .distinct()
            .filter { candidate -> currentRoot == null || RemovableDrives.volumeRoot(candidate) != currentRoot }
    }

    internal fun probeDetailed(dir: File, fallbackBase: File? = dir.parentFile): PathCheck {
        return try {
            if (!dir.isDirectory && !dir.mkdirs()) {
                // mkdirs() swallows ErrnoException; probe parent or dir directly to surface EACCES/EROFS/ENOSPC.
                val target = if (dir.isDirectory) dir else fallbackBase ?: return PathCheck.NotWritable
                val probeFile = File(target, ".write-check-${System.nanoTime()}")
                probeFile.writeBytes(PROBE)
                probeFile.delete()
            }
            val file = File(dir, ".write-check")
            file.writeBytes(PROBE)
            val read = file.readBytes()
            file.delete()
            if (read.contentEquals(PROBE)) PathCheck.Ok(dir.path, free(dir)) else PathCheck.NotWritable
        } catch (e: SecurityException) {
            Log.i(TAG, "Not allowed to write to $dir", e)
            PathCheck.PermissionNeeded
        } catch (e: IOException) {
            Log.i(TAG, "Cannot write to $dir", e)
            classifyIoError(e)
        }
    }

    private fun writableDir(dir: File): Boolean = mounted(dir) && (dir.isDirectory || dir.mkdirs()) && dir.canWrite()

    /** A path the system does not know as a drive ("unknown") counts as there; its folder check decides. */
    private fun mounted(dir: File): Boolean = runCatching { Environment.getExternalStorageState(dir) }.getOrNull()
        .let { it == Environment.MEDIA_MOUNTED || it == Environment.MEDIA_UNKNOWN }

    private fun free(dir: File): Long = runCatching { StatFs(dir.path).availableBytes }.getOrDefault(0L)

    private fun defaultRoot(): File? {
        return runCatching {
            context.getExternalFilesDirs(null).drop(1).firstOrNull { dir ->
                dir != null && Environment.isExternalStorageRemovable(dir) && Environment.getExternalStorageState(dir) == Environment.MEDIA_MOUNTED
            }
        }.getOrNull()
    }

    fun cardTracksDir(): File? = cardRoot()?.let { File(it, "tracks").apply { mkdirs() } }?.takeIf { it.isDirectory }

    fun freeBytes(): Long = cardRoot()?.let { runCatching { StatFs(it.path).availableBytes }.getOrDefault(0L) } ?: 0L

    /** Null when this device cannot keep the key safely: then the card is not offered. */
    fun key(): ByteArray? = runCatching { keyProvider() }.onFailure { Log.w(TAG, "No key for the card", it) }.getOrNull()

    val cardUsable: Boolean
        get() = cardTracksDir() != null && key() != null

    /** An encrypted track to read: a file on the card, or a document on a flash drive. */
    fun openSeekable(uri: Uri): SeekableBytes = when (uri.scheme) {
        "content" -> SeekableBytes.of(requireNotNull(context.contentResolver.openFileDescriptor(uri, "r")) { "No document $uri" })
        else -> SeekableBytes.of(RandomAccessFile(File(requireNotNull(uri.path)), "r"))
    }

    companion object {
        const val TAG = "CardStorage"
        const val EXTENSION = "enc"
        private val PROBE = byteArrayOf(0x59, 0x4D, 0x4C)
        private const val IV_BYTES = 16
        internal const val HEADER_IV_BYTES = IV_BYTES

        /** Maps an IOException (or nested ErrnoException) into an actionable PathCheck diagnosis. */
        internal fun classifyIoError(error: Throwable): PathCheck {
            var cur: Throwable? = error
            while (cur != null) {
                if (cur is ErrnoException) {
                    return when (cur.errno) {
                        OsConstants.EROFS -> PathCheck.ReadOnly
                        OsConstants.ENOSPC -> PathCheck.NoSpace
                        OsConstants.EACCES, OsConstants.EPERM -> PathCheck.PermissionNeeded
                        else -> PathCheck.NotWritable
                    }
                }
                cur = cur.cause
            }
            val msg = error.message.orEmpty()
            return when {
                msg.contains("EROFS", ignoreCase = true) || msg.contains("Read-only file system", ignoreCase = true) -> PathCheck.ReadOnly
                msg.contains("ENOSPC", ignoreCase = true) || msg.contains("No space left", ignoreCase = true) -> PathCheck.NoSpace
                msg.contains("EACCES", ignoreCase = true) || msg.contains("EPERM", ignoreCase = true) ||
                    msg.contains("Permission denied", ignoreCase = true) -> PathCheck.PermissionNeeded
                else -> PathCheck.NotWritable
            }
        }

        /** Wraps [out] so what is written lands encrypted; writes the IV first. */
        fun encrypting(key: ByteArray, out: OutputStream): OutputStream {
            val iv = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }
            out.write(iv)
            val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv)) }
            return CipherOutputStream(out, cipher)
        }

        /** Reads an encrypted file from [position] (of the plain content) on. */
        fun decrypting(key: ByteArray, file: RandomAccessFile, position: Long): CipherReader = decrypting(key, SeekableBytes.of(file), position)

        /** The same for any seekable source: a file, or a document on a flash drive. */
        fun decrypting(key: ByteArray, file: SeekableBytes, position: Long): CipherReader {
            val iv = ByteArray(IV_BYTES)
            file.seek(0)
            file.readFully(iv)
            file.seek(IV_BYTES + position)
            // CTR: the counter for the block holding [position], then the bytes before it within the block are skipped
            val counter = BigInteger(1, iv).add(BigInteger.valueOf(position / 16)).toByteArray().takeLast(IV_BYTES).toByteArray()
            val ivAt = ByteArray(IV_BYTES - counter.size) + counter
            val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ivAt)) }
            val skip = (position % 16).toInt()
            if (skip > 0) cipher.update(ByteArray(skip))
            return CipherReader(file, cipher)
        }

        fun plainLength(file: File): Long = (file.length() - IV_BYTES).coerceAtLeast(0L)

        fun plainLength(encryptedBytes: Long): Long = (encryptedBytes - IV_BYTES).coerceAtLeast(0L)

        /** The whole plain content, for moving a track back to the internal storage. */
        fun decryptingStream(key: ByteArray, file: File): InputStream = decryptingStream(key, SeekableBytes.of(RandomAccessFile(file, "r")))

        /** The same from any seekable source; closing the stream closes [source]. */
        fun decryptingStream(key: ByteArray, source: SeekableBytes): InputStream {
            val reader = try {
                decrypting(key, source, 0)
            } catch (e: Exception) {
                source.close()
                throw e
            }
            return object : InputStream() {
                override fun read(): Int {
                    val one = ByteArray(1)
                    return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xFF
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int = reader.read(b, off, len)
                override fun close() = source.close()
            }
        }
    }

    class CipherReader(private val file: SeekableBytes, private val cipher: Cipher) {
        private val buffer = ByteArray(64 * 1024)

        fun read(target: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val read = file.read(buffer, 0, minOf(length, buffer.size))
            if (read <= 0) return -1
            return cipher.update(buffer, 0, read, target, offset)
        }
    }
}

/** The key for the card, wrapped by a Keystore key so it is useless off this phone. */
internal interface KeystoreOps {
    fun hasWrapper(alias: String): Boolean
    fun getOrCreateWrapper(alias: String): SecretKey?
    fun deleteWrapper(alias: String)
    fun encrypt(wrapper: SecretKey, plain: ByteArray): ByteArray
    fun decrypt(wrapper: SecretKey, wrapped: ByteArray): ByteArray
}

internal object AndroidKeystoreOps : KeystoreOps {
    override fun hasWrapper(alias: String): Boolean = runCatching {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(alias)
    }.getOrDefault(true)

    override fun getOrCreateWrapper(alias: String): SecretKey? = runCatching {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey ?: run {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            generator.generateKey()
        }
    }.getOrNull()

    override fun deleteWrapper(alias: String) {
        runCatching {
            KeyStore.getInstance("AndroidKeyStore").apply {
                load(null)
                if (containsAlias(alias)) deleteEntry(alias)
            }
        }
    }

    override fun encrypt(wrapper: SecretKey, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, wrapper) }
        return cipher.iv + cipher.doFinal(plain)
    }

    override fun decrypt(wrapper: SecretKey, wrapped: ByteArray): ByteArray {
        val iv = wrapped.copyOfRange(0, 12)
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, wrapper, GCMParameterSpec(128, iv))
            doFinal(wrapped, 12, wrapped.size - 12)
        }
    }
}

internal class KeystoreKey(
    private val prefsProvider: () -> SharedPreferences,
    private val ops: KeystoreOps = AndroidKeystoreOps,
    private val hasEncryptedFiles: () -> Boolean = { false }
) {
    constructor(context: Context) : this(
        prefsProvider = { context.getSharedPreferences("card_storage", Context.MODE_PRIVATE) },
        hasEncryptedFiles = { hasEncryptedFilesOnDisk(context.applicationContext) }
    )

    private sealed interface UnwrapResult {
        data class Ok(val bytes: ByteArray) : UnwrapResult
        data object PermanentInvalid : UnwrapResult
        data object TransientError : UnwrapResult
    }

    private val prefs by lazy(prefsProvider)

    @Volatile
    private var cachedKey: ByteArray? = null

    @Synchronized
    fun key(): ByteArray? {
        cachedKey?.let { return it }
        val saved = prefs.getString(KEY, null)
        if (saved != null) {
            when (val unwrapped = unwrapSavedKey(saved)) {
                is UnwrapResult.Ok -> {
                    cachedKey = unwrapped.bytes
                    return unwrapped.bytes
                }
                UnwrapResult.TransientError -> {
                    // Transient AndroidKeyStore failure: preserve wrapped_key and alias so existing .enc files survive.
                    Log.w(CardStorage.TAG, "Transient Keystore error; keeping existing wrapped card key")
                    return null
                }
                UnwrapResult.PermanentInvalid -> {
                    if (hasEncryptedFiles()) {
                        Log.e(CardStorage.TAG, "Card key permanently invalid while encrypted files exist; refusing to wipe key")
                        return null
                    }
                    cachedKey = null
                    prefs.edit(commit = true) { remove(KEY) }
                    ops.deleteWrapper(ALIAS)
                }
            }
        }
        generateAndWrapKey()?.let {
            cachedKey = it
            return it
        }
        // Broken OEM Keystore HAL: keep a device-local key in MODE_PRIVATE prefs so SD/USB & cache keep working.
        prefs.getString(FALLBACK_KEY, null)
            ?.let { raw -> runCatching { Base64.decode(raw, Base64.NO_WRAP) }.getOrNull() }
            ?.takeIf { it.size == 32 }
            ?.let {
                cachedKey = it
                return it
            }
        val fallback = ByteArray(32).also { SecureRandom().nextBytes(it) }
        prefs.edit(commit = true) { putString(FALLBACK_KEY, Base64.encodeToString(fallback, Base64.NO_WRAP)) }
        Log.w(CardStorage.TAG, "AndroidKeyStore unavailable on this firmware; using app-private key fallback")
        cachedKey = fallback
        return fallback
    }

    private fun unwrapSavedKey(saved: String): UnwrapResult {
        if (!ops.hasWrapper(ALIAS)) return UnwrapResult.PermanentInvalid
        val wrapper = ops.getOrCreateWrapper(ALIAS) ?: return UnwrapResult.TransientError
        val bytes = try {
            Base64.decode(saved, Base64.NO_WRAP)
        } catch (e: IllegalArgumentException) {
            Log.w(CardStorage.TAG, "Corrupt base64 wrapped key", e)
            return UnwrapResult.PermanentInvalid
        }
        if (bytes.size <= 12) return UnwrapResult.PermanentInvalid
        return try {
            UnwrapResult.Ok(ops.decrypt(wrapper, bytes))
        } catch (e: KeyPermanentlyInvalidatedException) {
            Log.w(CardStorage.TAG, "Keystore wrapper permanently invalidated", e)
            UnwrapResult.PermanentInvalid
        } catch (e: AEADBadTagException) {
            Log.w(CardStorage.TAG, "Wrapped key failed GCM authentication", e)
            UnwrapResult.PermanentInvalid
        } catch (e: BadPaddingException) {
            Log.w(CardStorage.TAG, "Wrapped key padding invalid", e)
            UnwrapResult.PermanentInvalid
        } catch (e: IllegalArgumentException) {
            Log.w(CardStorage.TAG, "Wrapped key malformed", e)
            UnwrapResult.PermanentInvalid
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            Log.w(CardStorage.TAG, "Transient Keystore unwrap failure", e)
            UnwrapResult.TransientError
        }
    }

    private fun generateAndWrapKey(): ByteArray? {
        val wrapper = ops.getOrCreateWrapper(ALIAS) ?: return null
        val fresh = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val wrapped = runCatching { ops.encrypt(wrapper, fresh) }.onFailure { err ->
            Log.w(CardStorage.TAG, "Keystore wrap failed, resetting alias", err)
        }.getOrNull()
        if (wrapped != null) {
            prefs.edit(commit = true) {
                putString(KEY, Base64.encodeToString(wrapped, Base64.NO_WRAP))
                remove(FALLBACK_KEY)
            }
            return fresh
        }
        ops.deleteWrapper(ALIAS)
        return null
    }

    private companion object {
        const val ALIAS = "yandex_music_lite_card"
        const val KEY = "wrapped_key"
        const val FALLBACK_KEY = "fallback_key"

        fun hasEncryptedFilesOnDisk(context: Context): Boolean = runCatching {
            context.getExternalFilesDirs(null).drop(1).filterNotNull().any { root ->
                val tracks = File(root, "tracks")
                tracks.isDirectory && tracks.list()?.any { it.endsWith(".${CardStorage.EXTENSION}") } == true
            }
        }.getOrDefault(false)
    }
}

/** Plays an encrypted track from the card; everything else goes to [upstream] untouched. */
@OptIn(UnstableApi::class)
class CardAwareDataSourceFactory(private val upstream: DataSource.Factory, private val card: CardStorage) : DataSource.Factory {
    override fun createDataSource(): DataSource = Router(upstream.createDataSource(), card)

    private class Router(private val other: DataSource, private val card: CardStorage) : DataSource {
        /** "<id>.enc": a file on the card, or a document on a flash drive (its id ends with the name). */
        private fun isEncrypted(uri: Uri): Boolean = when (uri.scheme) {
            "file" -> uri.path?.endsWith(".${CardStorage.EXTENSION}") == true
            "content" -> uri.lastPathSegment?.endsWith(".${CardStorage.EXTENSION}") == true
            else -> false
        }

        private var active: DataSource? = null
        private val listeners = mutableListOf<TransferListener>()

        override fun addTransferListener(transferListener: TransferListener) {
            listeners += transferListener
            other.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val source = if (isEncrypted(dataSpec.uri)) {
                EncryptedFileDataSource(card).also { encrypted -> listeners.forEach(encrypted::addTransferListener) }
            } else other
            active = source
            return source.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = active?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
        override fun getUri(): Uri? = active?.uri
        override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders ?: emptyMap()
        override fun close() {
            try {
                active?.close()
            } finally {
                active = null
            }
        }
    }
}

@OptIn(UnstableApi::class)
internal class EncryptedFileDataSource(private val card: CardStorage) : BaseDataSource(false) {
    private var file: SeekableBytes? = null
    private var reader: CardStorage.CipherReader? = null
    private var uri: Uri? = null
    private var remaining = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val key = card.key() ?: throw DataSourceException(PlaybackException.ERROR_CODE_IO_NO_PERMISSION)
        val raf = try {
            card.openSeekable(dataSpec.uri)
        } catch (e: Exception) {
            // The card or the flash drive was taken out
            throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
        }
        val rawLength = try {
            raf.length
        } catch (e: Exception) {
            runCatching { raf.close() }
            throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        }
        if (rawLength < CardStorage.HEADER_IV_BYTES) {
            runCatching { raf.close() }
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        }
        val length = CardStorage.plainLength(rawLength)
        if (dataSpec.position > length) {
            runCatching { raf.close() }
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        reader = try {
            CardStorage.decrypting(key, raf, dataSpec.position)
        } catch (e: Exception) {
            runCatching { raf.close() }
            throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        }
        file = raf
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) minOf(dataSpec.length, length - dataSpec.position) else length - dataSpec.position
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val read = reader?.read(buffer, offset, minOf(length.toLong(), remaining).toInt()) ?: return C.RESULT_END_OF_INPUT
        if (read == -1) return C.RESULT_END_OF_INPUT
        remaining -= read
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        try {
            file?.close()
        } finally {
            file = null
            reader = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}

/** For tests: a card with a fixed key and folder. */
internal fun testCard(context: Context, root: File, key: ByteArray, wanted: Boolean = true) =
    CardStorage(context, flowOf(wanted), { key }, { root })
