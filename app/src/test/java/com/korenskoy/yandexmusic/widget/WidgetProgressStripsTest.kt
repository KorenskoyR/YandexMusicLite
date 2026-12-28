package com.korenskoy.yandexmusic.widget

import android.app.Application
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WidgetProgressStripsTest {
    @Test
    fun eachSecondOfAFiveMinuteTrackChangesTheActualStripInBothThemes() {
        for (light in listOf(false, true)) {
            var previous = WidgetProgressStrips.forProgress(0f, light)
            for (second in 1..300) {
                val next = WidgetProgressStrips.forProgress(second / 300f, light)
                assertFalse("No movement at $second s, light=$light", next.sameAs(previous))
                previous = next
            }
        }
    }

    @Test
    fun adjacentSecondsInALongEpisodeAreNotRoundedToOnePercent() {
        for (light in listOf(false, true)) {
            val previous = WidgetProgressStrips.forProgress(1_800f / 3_600, light)
            val next = WidgetProgressStrips.forProgress(1_801f / 3_600, light)
            assertFalse(previous.sameAs(next))
            assertSame(next, WidgetProgressStrips.forProgress(1_801f / 3_600, light))
        }
    }
}
