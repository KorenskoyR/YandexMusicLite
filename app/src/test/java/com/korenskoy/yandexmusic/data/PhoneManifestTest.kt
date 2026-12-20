package com.korenskoy.yandexmusic.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Standard phone media integration with projection-only Android Auto (no car mode on the phone). */
class PhoneManifestTest {

    @Test
    fun manifestDeclaresAudioAppCategoryAndAppMusicIntentCategory() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue("Manifest must declare android:appCategory=\"audio\"", manifest.contains("""android:appCategory="audio""""))
        assertTrue("MainActivity must declare APP_MUSIC category", manifest.contains("android.intent.category.APP_MUSIC"))
    }
    @Test
    fun phonePlaybackAlsoDeclaresAnAutoMediaServiceButNoCarActivity() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("androidx.media3.session.MediaSessionService"))
        assertTrue(manifest.contains("android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK"))
        assertTrue(manifest.contains("com.google.android.gms.car.application"))
        assertTrue(manifest.contains("android.media.browse.MediaBrowserService"))
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val xml = doc.parse(File("src/main/AndroidManifest.xml"))
        val services = xml.getElementsByTagName("service")
        assertTrue((0 until services.length).map { services.item(it) as org.w3c.dom.Element }.any {
            it.getAttribute("android:name") == ".data.player.MusicService" && it.getAttribute("android:exported") == "true"
        })
        val activities = xml.getElementsByTagName("activity")
        assertFalse((0 until activities.length).map { activities.item(it) as org.w3c.dom.Element }.any {
            val name = it.getAttribute("android:name").substringAfterLast('.')
            name.contains("CarMode", true) || name.contains("Automotive", true) || name.contains("CarActivity", true)
        })
        assertFalse(manifest.contains("android.intent.category.CAR_MODE"))
        val caps = doc.parse(File("src/main/res/xml/automotive_app_desc.xml"))
        assertTrue(caps.documentElement.tagName == "automotiveApp")
        val uses = caps.getElementsByTagName("uses")
        assertTrue(uses.length == 1 && (uses.item(0) as org.w3c.dom.Element).getAttribute("name") == "media")
        assertFalse(manifest.contains("android.hardware.type.automotive"))
        assertTrue(manifest.contains("@xml/automotive_app_desc"))
        assertFalse(manifest.contains("android.permission.SYSTEM_ALERT_WINDOW"))
        assertFalse(manifest.contains("android.permission.MANAGE_EXTERNAL_STORAGE"))
        assertFalse(manifest.contains("android.permission.WRITE_EXTERNAL_STORAGE"))
        assertTrue(manifest.contains("android.permission.READ_MEDIA_AUDIO"))
    }
}
