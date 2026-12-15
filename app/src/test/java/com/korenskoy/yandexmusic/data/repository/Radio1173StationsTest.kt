package com.korenskoy.yandexmusic.data.repository

import android.app.Application
import com.korenskoy.yandexmusic.domain.model.RadioCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** Verification for the 3 verified radio stations added in 1.17.3 (#2, #5) and datacenter.by cleartext/redirect rules. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class Radio1173StationsTest {

    private fun appFile(relative: String): File =
        listOf(File(relative), File("app/$relative")).first { it.exists() }

    @Test
    fun threeNewVerifiedStationsPresentWithBundledLogos() {
        val app = RuntimeEnvironment.getApplication()
        val repo = RadioRepository(app)
        val stations = repo.getBuiltinStations()

        val frisky = stations.firstOrNull { it.id == "frisky" }
        val pravda = stations.firstOrNull { it.id == "pravda_radio" }
        val radius = stations.firstOrNull { it.id == "radius_fm" }

        assertNotNull("Frisky Radio must be present", frisky)
        assertNotNull("Правда Радио must be present", pravda)
        assertNotNull("Радиус FM must be present", radius)

        assertEquals("https://stream.frisky.friskyradio.com/", frisky!!.streamUrl)
        assertEquals(RadioCategory.DANCE, frisky.category)
        assertEquals("https://stream2.datacenter.by/gomelskayapravda", pravda!!.streamUrl)
        assertEquals(RadioCategory.POPULAR, pravda.category)
        assertEquals("https://stream2.datacenter.by/radiusfm_main", radius!!.streamUrl)
        assertEquals(RadioCategory.POPULAR, radius.category)

        assertTrue(appFile("src/main/res/drawable-nodpi/radio_frisky.png").length() > 0L)
        assertTrue(appFile("src/main/res/drawable-nodpi/radio_pravda_radio.png").length() > 0L)
        assertTrue(appFile("src/main/res/drawable-nodpi/radio_radius_fm.png").length() > 0L)
    }

    @Test
    fun networkConfigAllowsDatacenterByCleartextAndStreamClientFollowsSslRedirects() {
        val netConfig = appFile("src/main/res/xml/network_security_config.xml").readText()
        assertTrue(
            "network_security_config.xml must permit datacenter.by cleartext for Радиус FM 302 redirect",
            netConfig.contains("datacenter.by") && netConfig.contains("cleartextTrafficPermitted=\"true\"")
        )
        val networkModule = appFile("src/main/java/com/korenskoy/yandexmusic/di/NetworkModule.kt").readText()
        assertTrue(
            "Stream OkHttpClient must enable followSslRedirects(true)",
            networkModule.contains(".followSslRedirects(true)")
        )
    }
}
