package com.korenskoy.yandexmusic.data.player

import android.app.Application
import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PodcastSpeedPreferenceTest {
    @Test fun selectedPodcastSpeedSurvivesRecreationUntilChanged() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        val first = PodcastSpeedPreference(ctx)
        assertEquals(1f, first.read(), 0f)
        assertTrue(first.set(1.25f))
        val next = PodcastSpeedPreference(ctx)
        assertEquals(1.25f, next.read(), 0f)
        assertFalse(next.set(Float.NaN))
        assertEquals(1.25f, next.read(), 0f)
        assertTrue(next.set(1.5f))
        assertEquals(1.5f, PodcastSpeedPreference(ctx).read(), 0f)
    }
}
