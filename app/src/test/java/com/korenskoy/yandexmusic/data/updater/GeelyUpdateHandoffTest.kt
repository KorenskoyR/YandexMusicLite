package com.korenskoy.yandexmusic.data.updater

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.Signature
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.player.AppPresence
import com.korenskoy.yandexmusic.presentation.update.ManualApkHandoff
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File

/** The installer session and provider use the Android sandbox. No chooser or external install is actually launched. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28, 35])
class GeelyUpdateHandoffTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val pm get() = context.packageManager
    private val sessions get() = pm.packageInstaller
    private val manager by lazy { GitHubUpdateManager(context, OkHttpClient()) }
    private val installer by lazy { SessionInstaller(context) }
    private val handoff by lazy { ManualApkHandoff(manager, installer) }
    private val authority get() = "${context.packageName}.update_provider"
    private val launches = mutableListOf<Intent>()
    private lateinit var apk: File
    private lateinit var verified: ApkInstallPreCheck.Compatible
    private lateinit var archive: PackageInfo
    private var previousVisibility = 0

    @Before
    @Suppress("DEPRECATION")
    fun prepare() {
        previousVisibility = AppPresence.visibleActivities
        AppPresence.visibleActivities = 1
        val root = File(context.cacheDir, "updates").canonicalFile.apply { mkdirs() }
        val real = File.createTempFile("checked", ".apk", root).apply { writeText("verified") }
        // AndroidX compares the root and a literal '/'. Model Android separators for this sandbox file on Windows.
        apk = if (File.separatorChar == '/') real else object : File(real.path) {
            override fun getCanonicalPath() = root.path + "/" + real.name
        }
        val signatures = arrayOf(Signature(byteArrayOf(1, 2, 3)))
        val installed = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES or
            PackageManager.GET_PROVIDERS or PackageManager.GET_META_DATA)
        installed.signatures = signatures
        shadowOf(pm).installPackage(installed)
        attachProvider()
        shadowOf(pm).setCanRequestPackageInstalls(true)
        archive = PackageInfo().apply {
            packageName = context.packageName
            longVersionCode = installed.longVersionCode + 1
            this.signatures = signatures
        }
        shadowOf(pm).setPackageArchiveInfo(apk.absolutePath, archive)
        verified = manager.checkApkCompatibility(apk) as ApkInstallPreCheck.Compatible
    }

    private fun attachProvider() {
        val provider = requireNotNull(pm.resolveContentProvider(authority, PackageManager.GET_META_DATA))
        FileProvider().attachInfo(context, provider)
    }

    @After
    fun cleanUp() {
        AppPresence.visibleActivities = previousVisibility
        sessions.mySessions.forEach { sessions.abandonSession(it.sessionId) }
        if (::apk.isInitialized) apk.delete()
        attachProvider()
    }

    private fun addHandler() {
        val handler = ComponentName("test.installer", "test.Installer")
        shadowOf(pm).addActivityIfNotPresent(handler)
        shadowOf(pm).addIntentFilterForActivity(
            handler,
            IntentFilter(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addDataScheme("content")
                addDataType("application/vnd.android.package-archive")
            }
        )
    }

    private suspend fun waitingSession(): Int {
        installer.install(apk).getOrThrow()
        val info = sessions.mySessions.single()
        // The Robolectric session defaults to active even after commit. Mirror a waiting firmware response.
        ReflectionHelpers.setField(info, "active", false)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            ReflectionHelpers.setField(info, "isCommitted", true)
        }
        assertFalse(sessions.getSessionInfo(info.sessionId)!!.isActive)
        return info.sessionId
    }

    private fun status(id: Int, code: Int) = Intent(SessionInstaller.ACTION_STATUS)
        .putExtra(SessionInstaller.EXTRA_ATTEMPT_ID, id)
        .putExtra(PackageInstaller.EXTRA_STATUS, code)

    @Test
    @Config(sdk = [35])
    fun aBrieflyInactiveSessionBeforeCommitIsStillBeingVerifiedByAndroid() = runBlocking {
        val id = waitingSession()
        val info = sessions.mySessions.single()
        ReflectionHelpers.setField(info, "isCommitted", false)
        assertFalse(info.isCommitted)
        assertFalse("Must not interrupt Android while the commit is being verified", installer.reserveManualInstall(installer.attempt()))
        assertEquals(id, sessions.mySessions.single().sessionId)
    }

    @Test
    @Config(sdk = [35])
    fun aTransientIdleReadingFollowedByValidationMustSettleBeforeHandoff() = runBlocking {
        val id = waitingSession()
        val info = sessions.mySessions.single()
        ReflectionHelpers.setField(info, "isCommitted", false)
        val attempt = installer.attempt()
        val reserved = async(start = CoroutineStart.UNDISPATCHED) { installer.reserveManualInstall(attempt) }
        ReflectionHelpers.setField(info, "active", true)
        ReflectionHelpers.setField(info, "isCommitted", true)
        delay(100)
        assertFalse(reserved.isCompleted)
        assertEquals(id, sessions.mySessions.single().sessionId)
        ReflectionHelpers.setField(info, "active", false)
        assertTrue(reserved.await())
        assertTrue(sessions.mySessions.isEmpty())
        installer.manualInstallReturned()
    }

    @Test
    fun onlyOneChooserReceivesTheVerifiedUriAndAnOldCallbackCannotRestartAnInstall() = runBlocking {
        addHandler()
        val id = waitingSession()
        val first = async(start = CoroutineStart.UNDISPATCHED) { handoff.open(verified) { launches.add(it) } }
        assertTrue(handoff.pending.value)
        assertNull(handoff.open(verified) { throw AssertionError("Repeated tap") })
        assertNull(first.await())
        assertTrue(sessions.mySessions.isEmpty())
        val chooser = launches.single()
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val view = requireNotNull(IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_VIEW, view.action)
        assertTrue(view.getBooleanExtra(Intent.EXTRA_RETURN_RESULT, false))
        assertEquals("application/vnd.android.package-archive", view.type)
        assertEquals(FileProvider.getUriForFile(context, authority, apk), view.data)
        assertNull(view.component)
        assertNull(view.`package`)
        for (intent in listOf(chooser, view)) {
            assertEquals(1, intent.clipData?.itemCount)
            assertEquals(view.data, intent.clipData?.getItemAt(0)?.uri)
            assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertEquals(0, intent.flags and (Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION))
        }
        installer.install(apk).getOrThrow()
        assertTrue(sessions.mySessions.isEmpty())
        assertTrue(installer.busy)
        handoff.returned()
        handoff.returned()
        assertFalse(handoff.pending.value)
        assertFalse(installer.busy)
        assertTrue(sessions.mySessions.isEmpty())
        val nextId = waitingSession()
        installer.onStatus(status(id, PackageInstaller.STATUS_FAILURE_ABORTED))
        assertEquals(nextId, installer.attempt().sessionId)
        installer.onStatus(status(nextId, PackageInstaller.STATUS_FAILURE_ABORTED))
        assertNull(installer.state.value)
    }

    @Test
    fun aConfirmationClosingWithoutAnAnswerAllowsManualHandoff() = runBlocking {
        addHandler()
        val id = waitingSession()
        installer.onStatus(status(id, PackageInstaller.STATUS_PENDING_USER_ACTION)
            .putExtra(Intent.EXTRA_INTENT, Intent("test.CONFIRM")))
        assertEquals(InstallState.Confirming, installer.state.value)
        assertNull(handoff.open(verified) { launches.add(it) })
        assertTrue(sessions.mySessions.isEmpty())
        installer.onStatus(status(id, PackageInstaller.STATUS_PENDING_USER_ACTION))
        assertNull(installer.state.value)
        assertEquals(1, launches.size)
        handoff.returned()
    }

    @Test
    fun progressAfterConfirmationAndLaterDoNotWithdrawAnInstall() = runBlocking {
        addHandler()
        val id = waitingSession()
        val previous = installer.attempt()
        installer.onStatus(status(id, PackageInstaller.STATUS_PENDING_USER_ACTION)
            .putExtra(Intent.EXTRA_INTENT, Intent("test.CONFIRM")))
        assertFalse(installer.reserveManualInstall(previous))
        ReflectionHelpers.setField(sessions.mySessions.single(), "progress", 0.9f)
        assertEquals(R.string.update_manual_active, handoff.open(verified) { error("Advancing session") })
        installer.dismissOffer()
        installer.noAnswer()
        assertEquals(id, sessions.mySessions.single().sessionId)
        assertEquals(InstallState.Confirming, installer.state.value)
    }

    @Test
    fun cancellingDuringTheDigestCheckCannotReopenTheInstaller() = runBlocking {
        addHandler()
        val id = waitingSession()
        val request = async(start = CoroutineStart.UNDISPATCHED) { handoff.open(verified) { launches.add(it) } }
        installer.onStatus(status(id, PackageInstaller.STATUS_FAILURE_ABORTED))
        assertNull(request.await())
        assertFalse(handoff.pending.value)
        assertTrue(launches.isEmpty())
        assertNull(installer.state.value)
    }

    @Test
    fun leavingBeforeHandoffReleasesTheGateWithoutAbandoningTheSession() = runBlocking {
        addHandler()
        val id = waitingSession()
        val request = async(start = CoroutineStart.UNDISPATCHED) { handoff.open(verified) { launches.add(it) } }
        request.cancel()
        request.join()
        assertFalse(handoff.pending.value)
        assertTrue(launches.isEmpty())
        assertEquals(id, installer.attempt().sessionId)
        assertEquals(id, sessions.mySessions.single().sessionId)
    }

    @Test
    fun advancingSessionBlocksTheChooserAndALateConfirmationAfterLater() = runBlocking {
        addHandler()
        installer.install(apk).getOrThrow()
        val info = sessions.mySessions.single()
        assertTrue(info.isActive)
        assertEquals(R.string.update_manual_active, handoff.open(verified) { launches.add(it) })
        assertTrue(launches.isEmpty())
        installer.dismissOffer()
        installer.onStatus(status(info.sessionId, PackageInstaller.STATUS_PENDING_USER_ACTION)
            .putExtra(Intent.EXTRA_INTENT, Intent("test.CONFIRM")))
        assertEquals(info.sessionId, sessions.mySessions.single().sessionId)
        assertEquals(InstallState.Started, installer.state.value)
    }

    @Test
    fun aDeniedPermissionOrMissingHandlerLeavesTheExistingSessionIntact() = runBlocking {
        val id = waitingSession()
        shadowOf(pm).setCanRequestPackageInstalls(false)
        assertEquals(R.string.update_manual_permission, handoff.open(verified) { error("Permission denied") })
        shadowOf(pm).setCanRequestPackageInstalls(true)
        assertEquals(R.string.update_manual_missing, handoff.open(verified) { error("No handler") })
        assertFalse(handoff.pending.value)
        assertEquals(id, sessions.mySessions.single().sessionId)
        assertEquals(InstallState.Started, installer.state.value)
    }

    @Test
    @Suppress("DEPRECATION")
    fun theSecondCheckRejectsASwappedPackageVersionSignerOrBytesEvenForOlderReleases() = runBlocking {
        addHandler()
        val id = waitingSession()
        suspend fun reject() {
            shadowOf(pm).setPackageArchiveInfo(apk.absolutePath, archive)
            assertEquals(R.string.update_manual_changed, handoff.open(verified) { error("File changed") })
            assertFalse(handoff.pending.value)
            assertEquals(id, installer.attempt().sessionId)
        }
        archive.packageName = "someone.else"
        reject()
        archive.packageName = context.packageName
        archive.longVersionCode--
        reject()
        archive.longVersionCode++
        val original = archive.signatures
        archive.signatures = arrayOf(Signature(byteArrayOf(4, 5, 6)))
        reject()
        archive.signatures = original
        apk.writeText("modified")
        reject()
        apk.delete()
        reject()
    }

    @Test
    fun chooserFailureAllowsRetryAndACompletedTimeoutDoesNotLoseTheCheckedFile() = runBlocking {
        addHandler()
        waitingSession()
        installer.noAnswer()
        assertEquals(InstallState.NoAnswer, installer.state.value)
        assertEquals(R.string.update_manual_missing, handoff.open(verified) { throw ActivityNotFoundException() })
        assertFalse(installer.busy)
        assertFalse(handoff.pending.value)
        assertNull(handoff.open(verified) { launches.add(it) })
        handoff.returned()
        assertEquals(1, launches.size)
    }
}
