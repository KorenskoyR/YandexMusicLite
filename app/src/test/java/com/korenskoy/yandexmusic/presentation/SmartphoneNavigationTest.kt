package com.korenskoy.yandexmusic.presentation

import com.korenskoy.yandexmusic.domain.model.StartPage
import com.korenskoy.yandexmusic.presentation.main.components.MainTab
import org.junit.Assert.assertEquals
import org.junit.Test

class SmartphoneNavigationTest {
    @Test fun tabsExposeTheFivePhoneScreensInOrder() {
        assertEquals(listOf("home", "search", "library", "radio", "podcasts"), MainTab.entries.map { it.route })
    }

    @Test fun startupUsesTheWaveOrLastPhoneTab() {
        assertEquals(setOf("LAST", "WAVE"), StartPage.entries.map { it.name }.toSet())
    }
}
