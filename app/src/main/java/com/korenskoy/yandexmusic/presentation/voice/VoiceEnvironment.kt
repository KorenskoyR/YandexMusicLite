package com.korenskoy.yandexmusic.presentation.voice

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.presentation.catalog.CatalogViewModel
import com.korenskoy.yandexmusic.presentation.main.MainViewModel
import com.korenskoy.yandexmusic.presentation.main.PlaylistsViewModel
import com.korenskoy.yandexmusic.presentation.main.SearchViewModel
import com.korenskoy.yandexmusic.presentation.main.components.MainTab
import com.korenskoy.yandexmusic.presentation.main.components.SettingsActions
import com.korenskoy.yandexmusic.presentation.main.components.SettingsUiState
import com.korenskoy.yandexmusic.presentation.radio.RadioViewModel

/** Only an active dialogue on the search screen may refer to a result by number. */
internal data class VoiceList(
    val tab: MainTab,
    val ids: List<String>,
    val query: String,
    val offset: Int = 0
) {
    fun matches(currentTab: MainTab, currentQuery: String, currentIds: List<String>): Boolean =
        tab == currentTab && query == currentQuery && ids.isNotEmpty() && ids == currentIds
}

internal class VoiceOverlays {
    var page by mutableStateOf<VoicePage?>(null)
    var help by mutableStateOf(false)
    var undoTab by mutableStateOf(false)
    var carTimer by mutableStateOf(false)
    val visible get() = page != null || carTimer || help

    fun dismiss() {
        page = null
        undoTab = false
        help = false
        carTimer = false
    }
}

internal data class VoiceResult(
    val message: String? = null,
    val playbackChanged: Boolean = false,
    val finish: Boolean = false
) {
    companion object {
        val Done = VoiceResult()
        val Playback = VoiceResult(playbackChanged = true, finish = true)
        val End = VoiceResult(finish = true)
        fun unavailable(reason: String) = VoiceResult(reason)
    }
}

internal class VoiceEnvironment(
    val context: Context,
    val vm: MainViewModel,
    val search: SearchViewModel,
    val playlists: PlaylistsViewModel,
    val catalog: CatalogViewModel,
    val radio: RadioViewModel,
    val settings: SettingsUiState,
    val actions: SettingsActions,
    val tab: MainTab,
    val previous: MainTab,
    val switchTab: (MainTab) -> Unit,
    val expand: (Boolean) -> Unit,
    val share: (TrackDetailsDto) -> Unit,
    val history: (VoiceHistoryAction) -> Unit,
    val back: () -> Unit,
    val maximumScale: Int,
    val voice: AppVoice,
    val overlays: VoiceOverlays
) {
    val car get() = tab == MainTab.CAR || settings.carOnlyMode
    val current get() = vm.currentTrack.value
    val uid get() = vm.activeAccount.value?.uid

    fun visit(target: VoiceDestination): VoiceResult {
        val player = target in PLAYER_TARGETS
        val carMenu = car && target == VoiceDestination.MENU
        if (player && current == null && !carMenu) {
            return VoiceResult.unavailable("Сначала выберите трек")
        }
        overlays.dismiss()
        catalog.closeAll()
        expand(player && !car)
        if (target.opensLibrary) playlists.close()
        if (car && target == VoiceDestination.TIMER) {
            overlays.carTimer = true
            return VoiceResult.Done
        }
        if (!car) {
            when {
                target == VoiceDestination.HOME || target == VoiceDestination.TUNE -> switchTab(MainTab.HOME)
                target == VoiceDestination.SEARCH -> switchTab(MainTab.SEARCH)
                target.opensLibrary -> switchTab(MainTab.LIBRARY)
                target == VoiceDestination.RADIO -> switchTab(MainTab.RADIO)
            }
        }
        voice.visit = VoiceVisit(target, car)
        return VoiceResult.Done
    }

    fun open(page: VoicePage): VoiceResult {
        overlays.dismiss()
        overlays.page = page
        if (page == VoicePage.TASTES) actions.onOpenTastes()
        return VoiceResult.Done
    }

    fun searchSnapshot() = VoiceList(tab, search.results.value.map { it.idString }, search.query.value)

    fun currentResults(snapshot: VoiceList): List<TrackDetailsDto>? {
        if (search.isSearching.value || search.searchError.value) return null
        val tracks = search.results.value
        return tracks.takeIf { snapshot.matches(tab, search.query.value, tracks.map { it.idString }) }
    }

    fun next(): TrackDetailsDto? = vm.visibleVoiceQueue(2).getOrNull(1)

    companion object {
        private val PLAYER_TARGETS = setOf(
            VoiceDestination.PLAYER, VoiceDestination.MENU, VoiceDestination.QUEUE, VoiceDestination.LYRICS,
            VoiceDestination.DELIVERY, VoiceDestination.QUALITY, VoiceDestination.TIMER
        )
    }
}
