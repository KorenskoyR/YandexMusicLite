package com.korenskoy.yandexmusic

import android.app.Application
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.system.ErrnoException
import android.system.OsConstants
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.auth.DeviceSignIn
import com.korenskoy.yandexmusic.data.download.CardStorage
import com.korenskoy.yandexmusic.data.download.KeystoreKey
import com.korenskoy.yandexmusic.data.download.KeystoreOps
import com.korenskoy.yandexmusic.data.download.PathCheck
import com.korenskoy.yandexmusic.data.download.UsbStorage
import com.korenskoy.yandexmusic.data.download.testCard
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.utils.AutoScaleReason
import com.korenskoy.yandexmusic.utils.DisplayScale
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.w3c.dom.Element
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.AEADBadTagException
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Executable regression suite anchoring all 5 platform families from `platform_quirks_matrix.json`
 * (Geely, FYT/Teyes, Chery, AI-Box, and Phones/Tablets including SM-T725).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PlatformQuirksRegressionTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manifestFile = File("src/main/AndroidManifest.xml")
    private val networkSecurityFile = File("src/main/res/xml/network_security_config.xml")
    private lateinit var tempRoot: File

    @Before
    fun setUp() {
        tempRoot = File(context.cacheDir, "platform_quirks_regression").apply {
            deleteRecursively()
            mkdirs()
        }
        QuirksDocumentsProvider.root = File(tempRoot, "usb").apply { mkdirs() }
        File(QuirksDocumentsProvider.root, "YandexMusicLite").mkdirs()
        QuirksDocumentsProvider.reportedAvailableBytes = 0L
        QuirksDocumentsProvider.forbidRename = false
        val info = ProviderInfo().apply {
            authority = QuirksDocumentsProvider.AUTHORITY
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        Robolectric.buildContentProvider(QuirksDocumentsProvider::class.java).create(info)
    }

    @Test
    fun registryContainsAllFiveAnchoredPlatformFamilies() {
        val matrixFile = DeviceMatrixFiles.find(DeviceMatrixFiles.PLATFORM_QUIRKS_NAME) ?: return
        val root = Json.parseToJsonElement(matrixFile.readText(Charsets.UTF_8)).jsonObject
        val families = requireNotNull(root["families"]) {
            "Missing 'families' array in ${matrixFile.path}"
        }.jsonArray
        assertEquals("Expected exactly 5 platform families in ${matrixFile.path}", 5, families.size)

        val names = families.mapIndexed { idx, element ->
            val obj = element.jsonObject
            val name = obj["family"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            assertTrue("families[$idx].family must not be blank", name.isNotEmpty())
            for (section in listOf("storage_quirks", "audio_quirks", "auth_and_net_quirks", "ui_and_window_quirks")) {
                val entries = requireNotNull(obj[section]) {
                    "families[$idx] ($name) missing '$section'"
                }.jsonArray
                assertTrue("families[$idx] ($name).$section must not be empty", entries.isNotEmpty())
            }
            name
        }

        val expectedPrefixes = listOf("Geely", "FYT / Teyes", "Chery", "AI-Box", "Samsung / Xiaomi")
        for (prefix in expectedPrefixes) {
            assertTrue(
                "Missing anchored platform family starting with '$prefix'; found: $names",
                names.any { it.startsWith(prefix) }
            )
        }
    }

    @Test
    fun family1GeelyZeroStatFsAndSpoofed321DpiAreHandled() {
        // 1. FAT32/FUSE USB reporting 0 available bytes must translate to null (unknown), never 0L.
        QuirksDocumentsProvider.reportedAvailableBytes = 0L
        val cardDir = File(tempRoot, "card").apply { mkdirs() }
        val card = testCard(context, cardDir, ByteArray(32) { 1 }, wanted = true)
        val tree = DocumentsContract.buildTreeDocumentUri(QuirksDocumentsProvider.AUTHORITY, "usb:YandexMusicLite")
        val usb = UsbStorage(context, flowOf(true), flowOf(tree.toString()))
        runBlocking {
            card.wanted.first { it }
            usb.wanted.first { it }
            usb.folder.first { it != null }
        }
        assertEquals(0L, usb.freeBytes())
        val downloads = TrackDownloadManager(context, OkHttpClient(), card, usb)
        assertNull("Zero StatFs/available bytes must return null so downloads are not falsely aborted", downloads.targetFreeBytes())

        // 2. Geely Monjaro 12.3" 1760x720 @ 160 dpi misreporting 321 dpi physical -> IMPLAUSIBLE, 1.0x.
        val scale = DisplayScale.decide(1760, 720, reportedDpi = 160, physicalDpi = 321)
        assertEquals(AutoScaleReason.IMPLAUSIBLE, scale.reason)
        assertEquals(1.0f, scale.autoScale, 0.001f)
        assertTrue("Implied diagonal should be under 7 inches, got ${scale.impliedDiagonalIn}", scale.impliedDiagonalIn < 7.0f)
    }

    @Test
    fun family2FytTeyesIsrgRootsAndUsbCopyFallbackWhenRenameUnsupported() {
        // 1. Bundled ISRG Root X1/X2 certificates must parse as valid X.509 roots and be referenced in NSC.
        val cf = CertificateFactory.getInstance("X.509")
        val rawDir = File("src/main/res/raw")
        for ((fileName, expectedCn) in listOf("isrg_root_x1.crt" to "ISRG Root X1", "isrg_root_x2.crt" to "ISRG Root X2")) {
            val certFile = File(rawDir, fileName)
            assertTrue("Missing bundled root cert ${certFile.path}", certFile.isFile)
            val cert = certFile.inputStream().use { cf.generateCertificate(it) as X509Certificate }
            assertTrue(
                "Expected $expectedCn in ${cert.subjectX500Principal.name}",
                cert.subjectX500Principal.name.contains("CN=$expectedCn")
            )
        }
        val nscDoc = parseXml(networkSecurityFile)
        val certSources = elements(nscDoc, "certificates").map { it.getAttribute("src") }.toSet()
        assertTrue("network_security_config.xml must trust system CAs", "system" in certSources)
        assertTrue("network_security_config.xml must trust @raw/isrg_root_x1", "@raw/isrg_root_x1" in certSources)
        assertTrue("network_security_config.xml must trust @raw/isrg_root_x2", "@raw/isrg_root_x2" in certSources)

        // 2. When DocumentProvider rejects renameDocument, UsbStorage.put copies .part -> direct in one write call.
        QuirksDocumentsProvider.forbidRename = true
        val tree = DocumentsContract.buildTreeDocumentUri(QuirksDocumentsProvider.AUTHORITY, "usb:YandexMusicLite")
        val usb = UsbStorage(context, flowOf(true), flowOf(tree.toString()))
        runBlocking {
            usb.folder.first { it != null }
            usb.wanted.first { it }
        }
        val writeCalls = AtomicInteger(0)
        val payload = ByteArray(8_192) { ((it * 31) and 0xFF).toByte() }
        val ok = usb.put("fyt_fallback.enc") { out ->
            writeCalls.incrementAndGet()
            out.write(payload)
        }
        assertTrue("UsbStorage.put must succeed via .part -> direct copy fallback", ok)
        assertEquals("Write callback must be invoked once (no second stream read)", 1, writeCalls.get())
        val folder = File(QuirksDocumentsProvider.root, "YandexMusicLite")
        val saved = File(folder, "fyt_fallback.enc")
        assertTrue("Copied target file must exist", saved.isFile)
        assertArrayEquals(payload, saved.readBytes())
        assertTrue("No .part leftover may remain", folder.list().orEmpty().none { it.endsWith(".part") })
    }

    @Test
    fun family3CheryKeystoreRecoveryFallbackErofsAndMinimalOAuthScope() {
        // 1. Corrupted / invalidated TEE key triggers alias deletion and clean regeneration.
        for (err in listOf<Throwable>(AEADBadTagException("bad tag"), KeyPermanentlyInvalidatedException("reset"))) {
            val prefs = context.getSharedPreferences("quirks_ks_${err::class.java.simpleName}", Context.MODE_PRIVATE)
            prefs.edit(commit = true) {
                clear()
                putString("wrapped_key", Base64.getEncoder().encodeToString(ByteArray(32) { 0x42 }))
            }
            val ops = StubKeystoreOps(failFirstDecrypt = err)
            val recovered = KeystoreKey({ prefs }, ops).key()
            assertNotNull("Expected recovery after ${err::class.java.simpleName}", recovered)
            assertEquals(32, recovered!!.size)
            assertEquals("Expected corrupt alias to be deleted once", 1, ops.deletedAliases)
        }

        // 2. Completely unavailable AndroidKeyStore falls back to a stable app-private key.
        val fallbackPrefs = context.getSharedPreferences("quirks_ks_unavailable", Context.MODE_PRIVATE)
        fallbackPrefs.edit(commit = true) { clear() }
        val fallbackKey = KeystoreKey({ fallbackPrefs }, StubKeystoreOps(unavailable = true))
        val first = fallbackKey.key()
        assertNotNull(first)
        assertEquals(32, first!!.size)
        assertArrayEquals(first, fallbackKey.key())
        assertTrue("Unavailable Keystore must store app-private fallback_key", fallbackPrefs.contains("fallback_key"))

        // 3. EROFS on pulled/locked USB maps to ReadOnly diagnosis.
        val erofs = IOException("read-only", ErrnoException("open", OsConstants.EROFS))
        assertEquals(PathCheck.ReadOnly, CardStorage.classifyIoError(erofs))

        // 4. Minimal OAuth scope is sent verbatim on device-code authorization request.
        val expectedScope = "music:content music:read music:write login:avatar"
        assertEquals(expectedScope, DeviceSignIn.OAUTH_SCOPE)
        val form = DeviceSignIn.buildCodeRequestBody()
        val fields = (0 until form.size).associate { i -> form.name(i) to form.value(i) }
        assertEquals(expectedScope, fields["scope"])
        assertEquals(
            setOf("music:content", "music:read", "music:write", "login:avatar"),
            fields["scope"]!!.split(' ').filter { it.isNotBlank() }.toSet()
        )
    }

    @Test
    fun family4AiBoxMicrophoneFeatureIsNotRequired() {
        val doc = parseXml(manifestFile)
        val micFeature = elements(doc, "uses-feature")
            .firstOrNull { it.getAttributeNS(ANDROID_NS, "name") == "android.hardware.microphone" }
        assertNotNull("AndroidManifest.xml must declare android.hardware.microphone uses-feature", micFeature)
        assertEquals(
            "android.hardware.microphone must have android:required=\"false\" for AI-boxes like Mgears Mstick",
            "false",
            micFeature!!.getAttributeNS(ANDROID_NS, "required")
        )
    }

    @Test
    fun family5PhonesAndTabletsResizeableConfigChangesAndSmT725Scale() {
        val doc = parseXml(manifestFile)
        val app = elements(doc, "application").single()
        assertNotEquals(
            "<application> must not set android:resizeableActivity=\"false\"",
            "false",
            app.getAttributeNS(ANDROID_NS, "resizeableActivity")
        )
        val mainActivity = elements(doc, "activity")
            .firstOrNull { it.getAttributeNS(ANDROID_NS, "name") == ".MainActivity" }
        assertNotNull("MainActivity must be declared in AndroidManifest.xml", mainActivity)
        val configChanges = mainActivity!!.getAttributeNS(ANDROID_NS, "configChanges")
            .split('|')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        for (flag in listOf("orientation", "screenSize", "smallestScreenSize", "screenLayout")) {
            assertTrue("MainActivity configChanges missing '$flag' (got $configChanges)", flag in configChanges)
        }
        val orientation = mainActivity.getAttributeNS(ANDROID_NS, "screenOrientation")
        assertFalse(
            "MainActivity must not lock screenOrientation to portrait (got '$orientation')",
            orientation.contains("portrait", ignoreCase = true)
        )
        assertNotEquals(
            "MainActivity must not set android:resizeableActivity=\"false\"",
            "false",
            mainActivity.getAttributeNS(ANDROID_NS, "resizeableActivity")
        )

        // Reference tablet SM-T725 (1600x2560 @ 320 dpi, 10.5" ~288 ppi physical): mismatch is 10% (<15%) -> TRUSTED 1.0x.
        val smT725Real = DisplayScale.decide(1600, 2560, reportedDpi = 320, physicalDpi = 288)
        assertEquals(AutoScaleReason.TRUSTED, smT725Real.reason)
        assertEquals(1.0f, smT725Real.autoScale, 0.001f)
        val smT725Exact = DisplayScale.decide(1600, 2560, reportedDpi = 320, physicalDpi = 320)
        assertEquals(AutoScaleReason.TRUSTED, smT725Exact.reason)
        assertEquals(1.0f, smT725Exact.autoScale, 0.001f)
        assertTrue("Half-screen split on SM-T725 must be classified as sub-window", DisplayScale.inWindow(smT725Real, 800, 2560).isSubWindow)
    }

    private fun parseXml(file: File): org.w3c.dom.Document {
        assertTrue("Missing XML file: ${file.path}", file.isFile)
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        return factory.newDocumentBuilder().parse(file)
    }

    private fun elements(doc: org.w3c.dom.Document, tag: String): List<Element> {
        val list = doc.getElementsByTagName(tag)
        return (0 until list.length).map { list.item(it) as Element }
    }

    private class StubKeystoreOps(
        private var failFirstDecrypt: Throwable? = null,
        private val unavailable: Boolean = false
    ) : KeystoreOps {
        var deletedAliases = 0
        private var hasAlias = true
        private val wrapper = SecretKeySpec(ByteArray(32) { 9 }, "AES")

        override fun hasWrapper(alias: String): Boolean = !unavailable && hasAlias

        override fun getOrCreateWrapper(alias: String): SecretKey? {
            if (unavailable) return null
            hasAlias = true
            return wrapper
        }

        override fun deleteWrapper(alias: String) {
            deletedAliases++
            hasAlias = false
        }

        override fun encrypt(wrapper: SecretKey, plain: ByteArray): ByteArray {
            val iv = ByteArray(12) { 5 }
            val body = plain.mapIndexed { i, b -> (b.toInt() xor (i + 23)).toByte() }.toByteArray()
            return iv + body
        }

        override fun decrypt(wrapper: SecretKey, wrapped: ByteArray): ByteArray {
            failFirstDecrypt?.let { err ->
                failFirstDecrypt = null
                throw err
            }
            return wrapped.copyOfRange(12, wrapped.size)
                .mapIndexed { i, b -> (b.toInt() xor (i + 23)).toByte() }
                .toByteArray()
        }
    }

    class QuirksDocumentsProvider : DocumentsProvider() {
        companion object {
            const val AUTHORITY = "test.quirks.drive"
            lateinit var root: File
            @Volatile
            var reportedAvailableBytes: Long? = 0L
            @Volatile
            var forbidRename: Boolean = false
        }

        private fun file(id: String) = File(root, id.removePrefix("usb:"))
        private fun docId(f: File) = "usb:" + f.relativeTo(root).path.replace('\\', '/')

        override fun onCreate(): Boolean = true

        override fun queryRoots(projection: Array<out String>?): Cursor {
            val cols = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_FLAGS, Root.COLUMN_AVAILABLE_BYTES)
            return MatrixCursor(cols).apply {
                addRow(arrayOf<Any?>("usb", "usb:", "USB", Root.FLAG_SUPPORTS_CREATE, reportedAvailableBytes))
            }
        }

        private fun row(cursor: MatrixCursor, f: File) {
            var flags = Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_DIR_SUPPORTS_CREATE
            if (!forbidRename) flags = flags or Document.FLAG_SUPPORTS_RENAME
            cursor.addRow(
                arrayOf<Any>(
                    docId(f),
                    f.name,
                    if (f.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream",
                    f.length(),
                    flags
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

        override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor = cursor().apply {
            val f = file(documentId)
            if (f.exists()) row(this, f)
        }

        override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor =
            cursor().apply {
                file(parentDocumentId).listFiles()?.forEach { row(this, it) }
            }

        override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
            val f = file(documentId)
            if (!f.exists() && !mode.contains('w')) throw FileNotFoundException(documentId)
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.parseMode(mode))
        }

        override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
            val f = File(file(parentDocumentId), displayName)
            f.createNewFile()
            return docId(f)
        }

        override fun renameDocument(documentId: String, displayName: String): String {
            if (forbidRename) throw UnsupportedOperationException("FYT DocumentProvider does not support renameDocument")
            val f = file(documentId)
            val target = File(f.parentFile, displayName)
            check(f.renameTo(target))
            return docId(target)
        }

        override fun deleteDocument(documentId: String) {
            file(documentId).delete()
        }

        override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
            documentId.startsWith(parentDocumentId)
    }

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    }
}
