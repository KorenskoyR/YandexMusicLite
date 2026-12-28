package com.korenskoy.yandexmusic.presentation.voice

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** Only in-process, user-initiated speech can publish these events. No intent extras or media search. */
internal enum class VoiceDestination(val section: String? = null) {
    HOME, PLAYER, MENU, QUEUE, LYRICS, TIMER, QUALITY, DELIVERY, TUNE, RADIO, SEARCH, LIBRARY, HISTORY,
    LIKED("LIKED"), DOWNLOADS("DOWNLOADED"), LOCAL_FILES("LOCAL"), PLAYLISTS("PLAYLISTS"),
    ALBUMS("ALBUMS"), BOOKS("BOOKS"), PODCASTS("PODCASTS");

    val opensLibrary: Boolean get() = this == LIBRARY || section != null
}

internal enum class VoiceHistoryAction { OPEN, YESTERDAY, PREVIOUS, PAUSE, RESUME, CLEAR }

internal class VoiceVisit(val target: VoiceDestination, val car: Boolean) {
    var carHandled = false
    var childHandled = false
}

@Stable
internal class AppVoice(route: VoiceRoute) {
    var available by mutableStateOf(route != VoiceRoute.NONE)
    private val requestPlay: () -> Unit = { if (available && request == null) request = VoiceRequest() }

    // Closing the car search leaves the same tab selected. Bind replies to the actual search composition.
    val search: (() -> Unit)?
        @Composable get() {
            val screen = rememberCoroutineScope()
            val start: () -> Unit = remember(this, screen) {
                { if (screen.isActive && available && request == null) request = VoiceRequest(screen) }
            }
            return start.takeIf { available }
        }

    val play get() = requestPlay.takeIf { available }
    var visit by mutableStateOf<VoiceVisit?>(null)
    var request by mutableStateOf<VoiceRequest?>(null)
    var lastDislike: Pair<com.korenskoy.yandexmusic.data.dto.TrackDetailsDto, Long>? = null
}

internal val LocalAppVoice = staticCompositionLocalOf<AppVoice?> { null }

/** Deliver once, even if a tab is recreated while the transition is still on screen. */
@Composable
internal fun VoiceDestinationEffect(vararg targets: VoiceDestination, receive: (VoiceDestination) -> Unit) {
    val event = LocalAppVoice.current?.visit ?: return
    if (event.target !in targets) return
    LaunchedEffect(event) {
        if (!event.childHandled) {
            event.childHandled = true
            receive(event.target)
        }
    }
}

@Composable
internal fun VoiceLibraryEffect(open: (String?) -> Unit) {
    val event = LocalAppVoice.current?.visit ?: return
    if (!event.target.opensLibrary) return
    LaunchedEffect(event) {
        if (!event.childHandled) {
            event.childHandled = true
            open(event.target.section)
        }
    }
}

@Composable
internal fun VoiceCarOverlayEffect(open: (search: Boolean, library: Boolean) -> Unit) {
    val event = LocalAppVoice.current?.visit ?: return
    if (!event.car) return
    LaunchedEffect(event) {
        if (!event.carHandled) {
            event.carHandled = true
            open(event.target == VoiceDestination.SEARCH, event.target.opensLibrary)
        }
    }
}

@Composable
internal fun ExpireVoiceVisit(voice: AppVoice) {
    val visit = voice.visit ?: return
    LaunchedEffect(visit) {
        delay(2_000L)
        if (voice.visit === visit) voice.visit = null
    }
}
