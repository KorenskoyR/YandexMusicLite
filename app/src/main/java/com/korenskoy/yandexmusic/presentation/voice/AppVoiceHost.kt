package com.korenskoy.yandexmusic.presentation.voice

import android.Manifest
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.korenskoy.yandexmusic.MainActivity
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.BackgroundWork
import com.korenskoy.yandexmusic.presentation.catalog.CatalogViewModel
import com.korenskoy.yandexmusic.presentation.hifi.ActionWindow
import com.korenskoy.yandexmusic.presentation.hifi.GlassPillButton
import com.korenskoy.yandexmusic.presentation.main.MainViewModel
import com.korenskoy.yandexmusic.presentation.main.PlaylistsViewModel
import com.korenskoy.yandexmusic.presentation.main.SearchViewModel
import com.korenskoy.yandexmusic.presentation.main.components.MainTab
import com.korenskoy.yandexmusic.presentation.main.components.PlaybackJournalDialog
import com.korenskoy.yandexmusic.presentation.main.components.SettingsActions
import com.korenskoy.yandexmusic.presentation.main.components.SettingsPage
import com.korenskoy.yandexmusic.presentation.main.components.SettingsSheet
import com.korenskoy.yandexmusic.presentation.main.components.SettingsUiState
import com.korenskoy.yandexmusic.presentation.player.SleepTimerWindow
import com.korenskoy.yandexmusic.presentation.radio.RadioViewModel
import com.korenskoy.yandexmusic.utils.DisplayScale
import com.korenskoy.yandexmusic.utils.LocalDisplayScaleInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

internal val LocalVoiceOverlays = staticCompositionLocalOf<VoiceOverlays?> { null }

@Composable
internal fun rememberAppVoice(profileId: String?): AppVoice {
    val route = rememberVoiceRoute()
    val voice = remember(profileId) { AppVoice(route) }
    androidx.compose.runtime.SideEffect { voice.available = route != VoiceRoute.NONE && profileId != null }
    return voice
}

@Composable
internal fun AppVoiceHost(
    voice: AppVoice,
    vm: MainViewModel,
    search: SearchViewModel,
    playlists: PlaylistsViewModel,
    catalog: CatalogViewModel,
    radio: RadioViewModel,
    tab: MainTab,
    previous: MainTab,
    switchTab: (MainTab) -> Unit,
    expand: (Boolean) -> Unit,
    share: (TrackDetailsDto) -> Unit,
    history: (VoiceHistoryAction) -> Unit,
    settingsHost: @Composable () -> Pair<SettingsUiState, SettingsActions>
) {
    ExpireVoiceVisit(voice)
    val context = LocalContext.current
    val activity = LocalActivity.current as? MainActivity ?: return
    val overlays = remember(voice) { VoiceOverlays() }
    val request = voice.request
    var retry by remember(voice) { mutableStateOf<VoiceRequest?>(null) }
    retry?.let { previousRequest ->
        val close = { retry = null }
        val again = {
            retry = null
            voice.request = previousRequest.retry()
        }
        previousRequest.error?.let {
            VoiceListeningWindow(it, again, { close(); VoiceInput.openAppSettings(context) }, close)
        }
        if (previousRequest.more) {
            ActionWindow(stringResource(R.string.voice_control_heading), "voiceMore", close) {
                GlassPillButton(stringResource(R.string.voice_control_more_listen), onClick = again)
                GlassPillButton(stringResource(R.string.voice_cancel), onClick = close)
            }
        }
    }
    if (request == null && !overlays.visible) return
    val (settings, actions) = settingsHost()
    val scale = LocalDisplayScaleInfo.current
    val maximum = scale?.let {
        (100 * DisplayScale.manualCeiling(it.windowWidthPx, it.windowHeightPx, it.reportedDpi)).roundToInt()
    } ?: 200
    val env = VoiceEnvironment(
        context, vm, search, playlists, catalog, radio, settings, actions, tab, previous,
        switchTab, expand, share, history, { activity.onBackPressedDispatcher.onBackPressed() }, maximum, voice, overlays
    )
    VoiceWindows(env)
    if (request != null) key(request) {
        val latest = rememberUpdatedState(env)
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            request.permission.complete(ok)
        }
        DisposableEffect(request, lifecycle) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP && !request.external) request.interrupted = true
            }
            lifecycle.addObserver(observer)
            onDispose {
                lifecycle.removeObserver(observer)
                request.interrupted = true
            }
        }
        LaunchedEffect(request) {
            try {
                retry = null
                val route = VoiceInput.route(context)
                if (route == VoiceRoute.RECOGNIZER && !VoiceInput.micGranted(context)) {
                    request.external = true
                    permission.launch(Manifest.permission.RECORD_AUDIO)
                    val granted = request.permission.await()
                    request.external = false
                    if (!granted) {
                        request.error = Listening.NoMic
                        return@LaunchedEffect
                    }
                }
                withTimeoutOrNull(1_500L) { lifecycle.currentStateFlow.first { it == Lifecycle.State.RESUMED } }
                    ?: return@LaunchedEffect
                if (!request.interrupted) request.run(activity, lifecycle, { latest.value }, route)
            } finally {
                if (voice.request === request) {
                    val retryRequested = request.error != null || request.more
                    if (retryRequested && request.canListen && !request.interrupted) retry = request
                    voice.request = null
                }
            }
        }
        request.hearing?.let { hearing ->
            VoiceCommandWindow(
                hearing, request.prompt, env.car, settings.carSourceBar,
                onPhrase = request::answer, onClose = { request.answer(null) }
            )
        }
    }
}

@Composable
private fun VoiceWindows(env: VoiceEnvironment) {
    val overlays = env.overlays
    val context = env.context
    if (overlays.carTimer) {
        val timer by env.vm.sleepTimer.collectAsStateWithLifecycle()
        val track by env.vm.currentTrack.collectAsStateWithLifecycle()
        SleepTimerWindow(
            timer != null, track?.isRadio == false,
            env.vm::setSleepTimer, env.vm::setSleepAtEndOfTrack, env.vm::cancelSleepTimer
        ) { overlays.carTimer = false }
    }
    overlays.page?.let { requested ->
        if (requested == VoicePage.JOURNAL || requested == VoicePage.BACKGROUND) {
            PlaybackJournalDialog(
                env.settings.journal, env.actions.onShareJournal, env.actions.onClearJournal, overlays::dismiss,
                onAllowBackground = {
                    runCatching { context.startActivity(BackgroundWork.settingsIntent(context)) }
                        .recoverCatching { context.startActivity(BackgroundWork.appDetailsIntent(context)) }
                }
            )
        } else {
            CompositionLocalProvider(LocalVoiceOverlays provides overlays) {
                SettingsSheet(env.settings, env.actions, overlays::dismiss, initialPage = requested.settingsPage())
            }
        }
    }
    if (overlays.help) VoiceCommandGuide { overlays.help = false }
}

private fun VoicePage.settingsPage(): SettingsPage? = when (this) {
    VoicePage.ROOT -> null
    VoicePage.ACCOUNT -> SettingsPage.ACCOUNT
    VoicePage.PLAYBACK, VoicePage.CONTENT, VoicePage.LAUNCH, VoicePage.STORAGE,
    VoicePage.RESERVE, VoicePage.DOWNLOADS -> SettingsPage.PLAYBACK
    VoicePage.SOUND -> SettingsPage.SOUND
    VoicePage.EQUALIZER -> SettingsPage.EQUALIZER
    VoicePage.TASTES -> SettingsPage.TASTES
    VoicePage.VOICE, VoicePage.INTERFACE, VoicePage.THEME, VoicePage.LAYOUT -> SettingsPage.INTERFACE
    VoicePage.UI_SCALE -> SettingsPage.UI_SCALE
    VoicePage.SCALE_INSETS -> SettingsPage.SCALE_INSETS
    VoicePage.SAFE_ZONE -> SettingsPage.SAFE_ZONE
    VoicePage.ABOUT, VoicePage.JOURNAL, VoicePage.BACKGROUND -> SettingsPage.ABOUT
}

/** No layout cost in ordinary settings. Bring the heading and the first controls into the viewport together. */
@Composable
internal fun VoiceSectionAnchor(vararg pages: VoicePage) {
    val page = LocalVoiceOverlays.current?.page ?: return
    if (page !in pages) return
    val anchor = remember { BringIntoViewRequester() }
    val region = with(LocalDensity.current) { Rect(0f, 0f, 1f, 260.dp.toPx()) }
    Spacer(Modifier.height(1.dp).bringIntoViewRequester(anchor))
    LaunchedEffect(page) {
        delay(300L)
        anchor.bringIntoView(region)
    }
}
