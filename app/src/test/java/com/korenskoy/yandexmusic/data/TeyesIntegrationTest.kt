package com.korenskoy.yandexmusic.data

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** TDD reproduction for Teyes CC4 Pro / FYT launcher integration (#18). */
class TeyesIntegrationTest {

    @Test
    fun manifestDeclaresAudioAppCategoryAndAppMusicIntentCategory() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue("Manifest must declare android:appCategory=\"audio\"", manifest.contains("""android:appCategory="audio""""))
        assertTrue("MainActivity must declare APP_MUSIC category", manifest.contains("android.intent.category.APP_MUSIC"))
    }
}
