package com.korenskoy.yandexmusic.presentation

import com.korenskoy.yandexmusic.domain.model.WaveDiversity
import com.korenskoy.yandexmusic.domain.model.WaveLanguage
import com.korenskoy.yandexmusic.domain.model.WaveMood
import com.korenskoy.yandexmusic.domain.model.WaveStyle
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import com.korenskoy.yandexmusic.presentation.main.components.WaveTuneOptions
import com.korenskoy.yandexmusic.presentation.main.components.toggleWaveField
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** TDD reproduction for one-tap wave reset and deselecting active chips without "Любой"/"Любое" (#11, #15). */
class WaveTuneResetTest {

    @Test
    fun choicesExcludeAnyChipsAndTappingSelectedDeselectsToAny() {
        assertFalse(WaveDiversity.ANY in WaveTuneOptions.diversities)
        assertFalse(WaveMood.ANY in WaveTuneOptions.moods)
        assertFalse(WaveLanguage.ANY in WaveTuneOptions.languages)
        assertFalse(WaveStyle.ANY in WaveTuneOptions.styles)

        assertEquals(WaveMood.FUN, toggleWaveField(WaveMood.ANY, WaveMood.FUN, WaveMood.ANY))
        assertEquals(WaveMood.ANY, toggleWaveField(WaveMood.FUN, WaveMood.FUN, WaveMood.ANY))

        assertEquals(WaveStyle.ROCK, toggleWaveField(WaveStyle.ANY, WaveStyle.ROCK, WaveStyle.ANY))
        assertEquals(WaveStyle.ANY, toggleWaveField(WaveStyle.ROCK, WaveStyle.ROCK, WaveStyle.ANY))

        val tuned = WaveTuning(WaveDiversity.DISCOVER, WaveMood.ACTIVE, WaveLanguage.RUSSIAN, WaveStyle.INDIE)
        assertFalse(tuned.isDefault)
        assertTrue(WaveTuning().isDefault)
    }
}
