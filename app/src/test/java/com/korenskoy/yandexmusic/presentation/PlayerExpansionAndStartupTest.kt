package com.korenskoy.yandexmusic.presentation

import android.app.Application
import com.korenskoy.yandexmusic.data.player.PlayRequests
import com.korenskoy.yandexmusic.presentation.main.components.MiniGesture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class PlayerExpansionAndStartupTest {

    private fun mainSource(relativePath: String): String {
        val candidates = listOf(
            File("src/main/java/$relativePath"),
            File("app/src/main/java/$relativePath")
        )
        return candidates.first { it.exists() }.readText()
    }

    @Test
    fun `process restart yields distinct processNonce so id 1 is never dropped`() {
        val firstProcess = PlayRequests()
        firstProcess.userStarted()
        val firstStart = firstProcess.starts.value!!

        val secondProcess = PlayRequests()
        secondProcess.userStarted()
        val secondStart = secondProcess.starts.value!!

        assertEquals(1L, firstStart.id)
        assertEquals(1L, secondStart.id)
        assertNotEquals(firstStart.processNonce, secondStart.processNonce)
    }

    @Test
    fun `mini player opens on fast short upward fling or sufficient upward drag`() {
        val density = 2f
        // Fast upward swipe over small distance (< 48dp * 0.6) still opens via velocityY
        assertEquals(
            MiniGesture.Outcome.OPEN,
            MiniGesture.outcome(
                axis = MiniGesture.Axis.VERTICAL,
                offsetX = 0f,
                offsetY = -12f,
                density = density,
                velocityY = -600f
            )
        )
        // Slow tiny drag does not open
        assertEquals(
            MiniGesture.Outcome.NONE,
            MiniGesture.outcome(
                axis = MiniGesture.Axis.VERTICAL,
                offsetX = 0f,
                offsetY = -12f,
                density = density,
                velocityY = -100f
            )
        )
        // Deep drag opens even with 0 release velocity
        assertEquals(
            MiniGesture.Outcome.OPEN,
            MiniGesture.outcome(
                axis = MiniGesture.Axis.VERTICAL,
                offsetX = 0f,
                offsetY = -70f,
                density = density,
                velocityY = 0f
            )
        )
    }

    @Test
    fun `car navigation leaves music startup to the restored session policy`() {
        val playbackController = mainSource("com/korenskoy/yandexmusic/data/player/PlaybackController.kt")
        val carScreen = mainSource("com/korenskoy/yandexmusic/presentation/car/CarScreen.kt")
        val mainTabs = mainSource("com/korenskoy/yandexmusic/presentation/main/MainTabs.kt")

        assertTrue(playbackController.contains("val isSessionRestored: StateFlow<Boolean>"))
        assertTrue(playbackController.contains("_isSessionRestored.value = true"))
        assertTrue(carScreen.contains("sessionRestored: Boolean = true"))
        assertFalse(carScreen.contains("LaunchedEffect(sessionRestored)"))
        val vm = mainSource("com/korenskoy/yandexmusic/presentation/main/MainViewModel.kt")
        assertTrue(vm.contains("playbackController.awaitRestoredSession()"))
        assertTrue(vm.contains("if (mode == StartMusic.OFF) return@launch"))
        assertTrue(vm.contains("settingsRepository.carOnlyMode.first()"))
        assertTrue(mainTabs.contains("sessionRestored = sessionRestored"))
    }

    @Test
    fun `last tab CAR avoids player auto-expansion on launch`() {
        val vm = mainSource("com/korenskoy/yandexmusic/presentation/main/MainViewModel.kt")
        val mainScreen = mainSource("com/korenskoy/yandexmusic/presentation/main/MainScreen.kt")

        assertTrue(vm.contains("startPage == StartPage.LAST && lastTab == MainTab.CAR.route"))
        assertTrue(mainScreen.contains("handledProcessNonce"))
        assertTrue(mainScreen.contains("!tabKnownState.value"))
        assertFalse(vm.contains("val toCar = settingsRepository.startPage.first() == StartPage.CAR\n"))
    }

    @Test
    fun `full screen player resets pull state on open and gates drag when landscape scrolled`() {
        val player = mainSource("com/korenskoy/yandexmusic/presentation/player/FullScreenPlayer.kt")
        assertTrue(player.contains("LaunchedEffect(Unit) { pull.snapTo(0f) }"))
        assertTrue(player.contains("(!isLandscape || landscapeControlsScroll.value == 0)"))
    }
}
