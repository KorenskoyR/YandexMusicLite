package com.korenskoy.yandexmusic.data.repository

import android.app.Application
import com.korenskoy.yandexmusic.data.player.VoicePhrase
import com.korenskoy.yandexmusic.domain.model.RadioCategory
import com.korenskoy.yandexmusic.presentation.radio.RadioDial
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** Verification for Issue #60: Detskoe Radio in dedicated KIDS category, opaque VP8 WebP logo, unique 96.8 FM, voice aliases. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class Radio1175DetskoeTest {

    private fun appFile(relative: String): File =
        listOf(File(relative), File("app/$relative")).firstOrNull { it.exists() } ?: File(relative)

    @Test
    fun kidsCategoryAndDetskoeRadioPresentWithUniqueFrequencyAndOpaqueVp8WebpLogo() {
        val kidsCategory = RadioCategory.entries.firstOrNull { it.name == "KIDS" }
        assertNotNull("RadioCategory.KIDS must exist", kidsCategory)
        assertEquals("Детям", kidsCategory!!.title)

        val stations = RadioRepository(RuntimeEnvironment.getApplication()).getBuiltinStations()
        assertEquals("Expected 53 builtin stations", 53, stations.size)
        val detskoe = stations.firstOrNull { it.id == "detskoe_radio" }
        assertNotNull("detskoe_radio station must exist", detskoe)
        assertEquals("Детское радио", detskoe!!.name)
        assertEquals("96.8 FM", detskoe.frequency)
        assertEquals("https://gpm.hostingradio.ru/gpm-detifm495.aacp", detskoe.streamUrl)
        assertEquals(kidsCategory, detskoe.category)
        assertEquals("AAC 96", detskoe.format)
        assertNotNull(detskoe.iconRes)

        val on968 = stations.filter { RadioDial.parseMhz(it.frequency) == 96.8f }
        assertEquals("96.8 FM must have zero frequency conflicts", listOf("detskoe_radio"), on968.map { it.id })
        assertEquals("detskoe_radio", RadioDial.nearest(stations, RadioDial.fraction(96.8f))?.id)

        val logo = appFile("src/main/res/drawable-nodpi/radio_detskoe_radio.webp")
        assertTrue("radio_detskoe_radio.webp must exist and be non-empty", logo.exists() && logo.length() > 1000L)
        val bytes = logo.readBytes()
        assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
        assertEquals("WEBP", String(bytes, 8, 4, Charsets.US_ASCII))
        assertEquals("VP8 ", String(bytes, 12, 4, Charsets.US_ASCII))
    }

    @Test
    fun voiceSearchMatchesDetskoeRadioAliasesWithoutHijackingGenericQueries() {
        val stations = RadioRepository(RuntimeEnvironment.getApplication()).getBuiltinStations()
        for (phrase in listOf("включи детское радио", "включи дети фм", "включи радио для детей", "детское радио", "дети фм")) {
            val spoken = VoicePhrase.of(phrase)
            val matched = VoicePhrase.station(spoken.query, spoken.wantsRadio, stations)
            assertEquals("phrase '$phrase' -> query='${spoken.query}' wantsRadio=${spoken.wantsRadio}", "detskoe_radio", matched?.id)
        }
        assertEquals("detskoe_radio", VoicePhrase.station("радио для детей", wantsRadio = false, stations)?.id)
        assertEquals("detskoe_radio", VoicePhrase.station("детское", wantsRadio = true, stations)?.id)
        assertNull("generic 'детское' without 'радио' must stay a search", VoicePhrase.station("детское", wantsRadio = false, stations))
        assertNull("generic 'дети' without 'радио' must stay a search", VoicePhrase.station("дети", wantsRadio = false, stations))
    }

    @Test
    fun kidsCategoryFilterIsolatesDetskoeRadioAndPreservesEnergy() {
        val stations = RadioRepository(RuntimeEnvironment.getApplication()).getBuiltinStations()
        val kidsCategory = RadioCategory.entries.firstOrNull { it.name == "KIDS" }
        assertNotNull(kidsCategory)
        val filtered = stations.filter { it.category == kidsCategory }
        assertEquals(listOf("detskoe_radio"), filtered.map { it.id })

        val energy = stations.firstOrNull { it.id == "energy" }
        assertNotNull(energy)
        assertEquals("https://gpm.hostingradio.ru/gpm-energyfm495.aacp", energy!!.streamUrl)
        assertEquals("104.2 FM", energy.frequency)
    }
}
