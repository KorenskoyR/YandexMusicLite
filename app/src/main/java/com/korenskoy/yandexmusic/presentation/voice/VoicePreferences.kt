package com.korenskoy.yandexmusic.presentation.voice

import com.korenskoy.yandexmusic.data.player.SoundQuality
import com.korenskoy.yandexmusic.domain.model.AnimationMode
import com.korenskoy.yandexmusic.domain.model.AppThemeMode
import com.korenskoy.yandexmusic.domain.model.CarLayout
import com.korenskoy.yandexmusic.domain.model.CarUnderCover
import com.korenskoy.yandexmusic.domain.model.MiniOnWave
import com.korenskoy.yandexmusic.domain.model.StartMusic
import com.korenskoy.yandexmusic.domain.model.StartPage
import com.korenskoy.yandexmusic.presentation.main.components.MainTab
import com.korenskoy.yandexmusic.presentation.main.components.formatSize
import com.korenskoy.yandexmusic.presentation.main.components.titleRes

private val classicOnly = VoiceResult.unavailable("Эта настройка доступна в классическом режиме")

internal fun VoiceEnvironment.switch(command: VoiceIntent.Switch): VoiceResult {
    val (feature, on) = command
    if (settings.carOnlyMode && feature in setOf(VoiceFeature.EXPAND, VoiceFeature.SWIPE)) return classicOnly
    when (feature) {
        VoiceFeature.CONTINUE -> VoiceContinuation.set(context, on)
        VoiceFeature.ARTISTS_ONLY -> vm.setFavoriteArtistsOnly(on)
        VoiceFeature.SMOOTH -> actions.onSmoothPlaybackChange(on)
        VoiceFeature.COMPATIBLE -> actions.onCompatibleSoundChange(on)
        VoiceFeature.EXCLUDE_AAC -> actions.onExcludeAacChange(on)
        VoiceFeature.NORMALIZE -> actions.onNormalizeVolumeChange(on)
        VoiceFeature.EQUALIZER -> actions.equalizer.onEnabled(on)
        VoiceFeature.EXPLICIT -> actions.onSkipExplicitChange(on)
        VoiceFeature.AI -> actions.onSkipAiChange(on)
        VoiceFeature.ORIGINAL -> actions.onCensorBypassChange(on)
        VoiceFeature.FULLSCREEN -> actions.onFullscreenModeChange(on)
        VoiceFeature.EXPAND -> actions.onExpandPlayerChange(on)
        VoiceFeature.SWIPE -> actions.onSwipeToCloseChange(on)
        VoiceFeature.BAR -> actions.onCarSourceBarChange(on)
        VoiceFeature.CLOCK -> actions.onCarClockChange(on)
        VoiceFeature.BLUETOOTH -> actions.onBluetoothAutoplayChange(on)
        VoiceFeature.SLEEP -> actions.onPauseOnHeadUnitSleepChange(on)
        VoiceFeature.DOWNLOAD -> actions.onAutoDownloadChange(on)
        VoiceFeature.UPDATES -> actions.onAutoCheckUpdatesChange(on)
    }
    return VoiceResult.Done
}

internal fun VoiceEnvironment.setScale(percent: Int): VoiceResult {
    if (percent > maximumScale) return VoiceResult.unavailable("Для этого окна доступен масштаб до $maximumScale %")
    actions.onUiScaleManualChange(percent / 100f)
    actions.onUiScaleAutoChange(false)
    return VoiceResult.Done
}

private val classicOptions = setOf(
    VoiceOp.PAGE_WAVE, VoiceOp.PAGE_LAST, VoiceOp.PAGE_CAR, VoiceOp.MINI_ALWAYS,
    VoiceOp.MINI_LANDSCAPE, VoiceOp.MINI_PORTRAIT, VoiceOp.SHOW_TAB, VoiceOp.UNDO_TAB
)

internal fun VoiceEnvironment.preference(op: VoiceOp): VoiceResult {
    if (settings.carOnlyMode && op in classicOptions) return classicOnly
    with(actions) {
        when (op) {
            VoiceOp.MANAGE_ACCOUNTS, VoiceOp.ADD_ACCOUNT, VoiceOp.CRASHES -> {
                overlays.dismiss()
                when (op) {
                    VoiceOp.MANAGE_ACCOUNTS -> onAccountManagement()
                    VoiceOp.ADD_ACCOUNT -> onAddAccount()
                    else -> onOpenCrashLog()
                }
                return VoiceResult.End
            }
            VoiceOp.UPDATE -> onCheckForUpdates()
            VoiceOp.STORAGE -> return VoiceResult(when {
                settings.storage.onUsb -> "На USB-накопителе"
                settings.storage.onCard -> "На карте памяти"
                else -> "Во внутренней памяти"
            })
            VoiceOp.CACHE_SIZE -> return VoiceResult("Кэш занимает ${formatSize(settings.reserveUsedBytes)}")
            VoiceOp.QUALITY -> return VoiceResult(context.getString(settings.soundQuality.titleRes))
            VoiceOp.CROSSFADE -> return VoiceResult("Кроссфейд ${settings.crossfadeSeconds} с")
            VoiceOp.QUALITY_AUTO -> onSoundQualityChange(SoundQuality.AUTO)
            VoiceOp.QUALITY_EXCELLENT -> onSoundQualityChange(SoundQuality.EXCELLENT)
            VoiceOp.QUALITY_OPTIMAL -> onSoundQualityChange(SoundQuality.OPTIMAL)
            VoiceOp.QUALITY_ECONOMY -> onSoundQualityChange(SoundQuality.ECONOMY)
            VoiceOp.THEME_LIGHT -> onThemeModeChange(AppThemeMode.LIGHT)
            VoiceOp.THEME_DARK -> onThemeModeChange(AppThemeMode.DARK)
            VoiceOp.THEME_AUTO -> onThemeModeChange(AppThemeMode.AUTO)
            VoiceOp.THEME_SCHEDULE -> onThemeModeChange(AppThemeMode.SCHEDULE)
            VoiceOp.AUTO_SCALE -> onUiScaleAutoChange(true)
            VoiceOp.ANIMATION_MINIMUM -> onAnimationModeChange(AnimationMode.MINIMUM)
            VoiceOp.ANIMATION_FULL -> onAnimationModeChange(AnimationMode.FULL)
            VoiceOp.ANIMATION_AUTO -> onAnimationModeChange(AnimationMode.AUTO)
            VoiceOp.MINI_ALWAYS -> onMiniOnWaveChange(MiniOnWave.ALWAYS)
            VoiceOp.MINI_LANDSCAPE -> onMiniOnWaveChange(MiniOnWave.LANDSCAPE)
            VoiceOp.MINI_PORTRAIT -> onMiniOnWaveChange(MiniOnWave.PORTRAIT)
            VoiceOp.LEFT -> onSteeringWheelChange(true)
            VoiceOp.RIGHT -> onSteeringWheelChange(false)
            VoiceOp.COLUMNS_TWO -> onCarLayoutChange(CarLayout.TWO)
            VoiceOp.COLUMNS_THREE -> onCarLayoutChange(CarLayout.THREE)
            VoiceOp.COLUMNS_AUTO -> onCarLayoutChange(CarLayout.AUTO)
            VoiceOp.COVER_QUEUE -> onCarUnderCoverChange(CarUnderCover.QUEUE)
            VoiceOp.COVER_NEXT -> onCarUnderCoverChange(CarUnderCover.NEXT)
            VoiceOp.PAGE_WAVE -> onStartPageChange(StartPage.WAVE)
            VoiceOp.PAGE_LAST -> onStartPageChange(StartPage.LAST)
            VoiceOp.PAGE_CAR -> onStartPageChange(StartPage.CAR)
            VoiceOp.START_CONTINUE -> onStartMusicChange(StartMusic.CONTINUE)
            VoiceOp.START_WAVE -> onStartMusicChange(StartMusic.WAVE)
            VoiceOp.START_OFF -> onStartMusicChange(StartMusic.OFF)
            VoiceOp.SHOW_TAB -> {
                if (!settings.hideCarTab) return VoiceResult("Вкладка уже видна")
                open(VoicePage.INTERFACE)
                onHideCarTabChange(false)
                overlays.undoTab = true
            }
            VoiceOp.UNDO_TAB -> {
                if (!overlays.undoTab) return VoiceResult.unavailable("Возврат вкладки уже нельзя отменить")
                onHideCarTabChange(true)
                overlays.undoTab = false
            }
            else -> return VoiceResult.unavailable("Эта команда сейчас недоступна")
        }
    }
    return VoiceResult.Done
}

/** Called only after a matching, unexpired confirmation for this profile has been consumed. */
internal fun VoiceEnvironment.confirmed(action: SensitiveAction): VoiceResult {
    when (action) {
        SensitiveAction.HISTORY -> history(VoiceHistoryAction.CLEAR)
        SensitiveAction.CACHE -> actions.onClearReserve()
        SensitiveAction.CAR -> {
            overlays.dismiss()
            expand(false)
            actions.onCarOnlyModeChange(true)
            switchTab(MainTab.CAR)
        }
        SensitiveAction.CLASSIC -> {
            overlays.dismiss()
            actions.onCarOnlyModeChange(false)
            switchTab(MainTab.HOME)
        }
    }
    return VoiceResult.End
}
