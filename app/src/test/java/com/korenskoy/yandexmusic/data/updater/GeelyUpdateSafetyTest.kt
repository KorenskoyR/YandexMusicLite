package com.korenskoy.yandexmusic.data.updater

import android.app.Application
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.Signature
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28, 35])
class GeelyUpdateSafetyTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val pm get() = context.packageManager
    private val sessions get() = pm.packageInstaller
    private val apk by lazy { File.createTempFile("update", ".apk", context.cacheDir).apply { writeText("verified") } }

    @After
    fun cleanUp() {
        sessions.mySessions.forEach { sessions.abandonSession(it.sessionId) }
        apk.delete()
    }

    @Test
    fun receivingTheSameSignerMustNotOverrideAChangedApkDigest() {
        signedArchive()
        val manager = GitHubUpdateManager(context, OkHttpClient())
        val valid = manager.checkApkCompatibility(apk)
        assertTrue("fixture must be a compatible update, got $valid", valid is ApkInstallPreCheck.Compatible)
        val changed = manager.checkApkCompatibility(apk, "0".repeat(64))
        assertTrue("published checksum was ignored", changed is ApkInstallPreCheck.CorruptedApk)
    }

    @Test
    fun anActiveSessionIsNotAbandonedByTheTimeout() = runBlocking {
        val installer = SessionInstaller(context)
        installer.install(apk).getOrThrow()
        val session = sessions.mySessions.single()
        assertTrue(session.isActive)
        installer.noAnswer()
        assertEquals(InstallState.Started, installer.state.value)
        assertEquals(session.sessionId, sessions.mySessions.single().sessionId)
    }

    @Test
    fun aStatusWithoutAnySessionTokenCannotCancelTheCurrentInstall() = runBlocking {
        val installer = SessionInstaller(context)
        installer.install(apk).getOrThrow()
        installer.onStatus(Intent().putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_ABORTED))
        assertEquals(InstallState.Started, installer.state.value)
    }

    @Suppress("DEPRECATION")
    private fun signedArchive() {
        val signatures = arrayOf(Signature(byteArrayOf(1, 2, 3)))
        val installed = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
        installed.signatures = signatures
        shadowOf(pm).installPackage(installed)
        shadowOf(pm).setPackageArchiveInfo(
            apk.absolutePath,
            PackageInfo().apply {
                packageName = context.packageName
                longVersionCode = installed.longVersionCode + 1
                this.signatures = signatures
            }
        )
    }
}
