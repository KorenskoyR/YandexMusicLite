package com.korenskoy.yandexmusic.presentation.voice

import com.korenskoy.yandexmusic.data.player.VoicePhrase
import com.korenskoy.yandexmusic.domain.model.WaveDiversity
import com.korenskoy.yandexmusic.domain.model.WaveLanguage
import com.korenskoy.yandexmusic.domain.model.WaveMood
import com.korenskoy.yandexmusic.domain.model.WaveStyle

/** The only input to the dispatcher is a recognised final utterance or an explicitly tapped example. */
internal sealed interface VoiceIntent {
    data class Open(val target: VoiceDestination) : VoiceIntent
    data class Settings(val page: VoicePage) : VoiceIntent
    data class Media(val phrase: String, val play: Boolean) : VoiceIntent
    data class Playlist(val name: String, val operation: PlaylistAction) : VoiceIntent
    data class Spoken(val book: Boolean, val title: String = "", val part: Int? = null) : VoiceIntent
    data class Select(val ordinal: Int) : VoiceIntent
    data class Seek(val seconds: Int, val relative: Boolean) : VoiceIntent
    data class Timer(val minutes: Int) : VoiceIntent
    data class Crossfade(val seconds: Int) : VoiceIntent
    data class Scale(val percent: Int) : VoiceIntent
    data class Switch(val feature: VoiceFeature, val enabled: Boolean) : VoiceIntent
    data class History(val action: VoiceHistoryAction) : VoiceIntent
    data class Style(val style: WaveStyle) : VoiceIntent
    data class Mood(val mood: WaveMood) : VoiceIntent
    data class Language(val language: WaveLanguage) : VoiceIntent
    data class Variety(val diversity: WaveDiversity) : VoiceIntent
    data class Consent(val action: SensitiveAction) : VoiceIntent
    data class Refuse(val reason: String) : VoiceIntent
}

internal enum class VoicePage {
    ROOT, ACCOUNT, PLAYBACK, SOUND, EQUALIZER, TASTES, INTERFACE, SCALE_INSETS, SAFE_ZONE, UI_SCALE, ABOUT,
    VOICE, JOURNAL, BACKGROUND, CONTENT, STORAGE, RESERVE, DOWNLOADS, LAUNCH, THEME, LAYOUT
}

internal enum class PlaylistAction { PLAY, ADD, CREATE, OPEN }

/** Navigation leaves the destination unobstructed. A query from the search field stays on that screen. */
internal fun VoiceIntent.opensScreen(fromSearch: Boolean): Boolean = when (this) {
    is VoiceIntent.Settings, is VoiceIntent.Open -> true
    is VoiceIntent.History -> action == VoiceHistoryAction.OPEN || action == VoiceHistoryAction.YESTERDAY
    is VoiceIntent.Playlist -> operation == PlaylistAction.OPEN || operation == PlaylistAction.PLAY
    is VoiceIntent.Media -> !play && !fromSearch
    VoiceOp.HELP, VoiceOp.BACK, VoiceOp.ARTIST, VoiceOp.ALBUM, VoiceOp.SHARE,
    VoiceOp.ENTER_CAR, VoiceOp.EXIT_CAR, VoiceOp.SHOW_TAB, VoiceOp.MANAGE_ACCOUNTS,
    VoiceOp.ADD_ACCOUNT, VoiceOp.CRASHES, VoiceOp.UPDATE -> true
    else -> false
}

/** Reject known catalogue starts before giving up the voice pause. The player rechecks the resolved source. */
internal fun VoiceIntent.requiresCatalogue(downloadsAllowed: Boolean = false): Boolean = when (this) {
    VoiceOp.PLAY_WAVE, VoiceOp.TRACK_WAVE, VoiceOp.SHAKE, VoiceOp.DOWNLOAD,
    is VoiceIntent.Style, is VoiceIntent.Language, is VoiceIntent.Variety, is VoiceIntent.Mood,
    is VoiceIntent.Spoken -> true
    is VoiceIntent.Switch -> feature == VoiceFeature.ARTISTS_ONLY
    is VoiceIntent.Playlist -> operation == PlaylistAction.PLAY
    is VoiceIntent.Media -> play && ((!downloadsAllowed && VoicePhrase.offline(phrase) == VoicePhrase.Offline.DOWNLOADED) ||
        VoicePhrase.wave(phrase) || VoicePhrase.liked(phrase))
    else -> false
}

internal enum class VoiceFeature(val label: String, vararg val names: String) {
    CONTINUE("Продолжение диалога", "продолжение диалога", "продолжать диалог"),
    ARTISTS_ONLY("Только любимые исполнители", "только любимых исполнителей", "фильтр любимых исполнителей"),
    SMOOTH("Не прерывать музыку", "плавное воспроизведение", "не прерывать музыку"),
    COMPATIBLE("Не использовать FLAC", "совместимый звук", "запрет FLAC"),
    EXCLUDE_AAC("Не использовать AAC", "запрет AAC"),
    NORMALIZE("Выравнивание громкости", "выравнивание громкости", "нормализацию", "нормализацию громкости"),
    EQUALIZER("Эквалайзер приложения", "эквалайзер приложения"),
    EXPLICIT("Пропуск треков с ненормативной лексикой", "пропуск треков с ненормативной лексикой"),
    AI("Пропуск треков, созданных ИИ", "пропуск треков созданных ии"),
    ORIGINAL("Оригинальные версии", "оригинальные версии"),
    FULLSCREEN("Полноэкранный режим", "полноэкранный режим"),
    EXPAND("Разворачивать плеер", "разворачивание плеера"),
    SWIPE("Закрывать смахиванием", "закрытие смахиванием"),
    BAR("Панель источников", "панель источников", "нижнюю панель источников"),
    CLOCK("Часы в машине", "часы в машине", "часы в авто"),
    BLUETOOTH("Автовоспроизведение по Bluetooth", "автовоспроизведение по блютусу", "автовоспроизведение по bluetooth"),
    SLEEP("Пауза при засыпании магнитолы", "паузу при засыпании магнитолы"),
    DOWNLOAD("Автозагрузка", "автозагрузку"),
    UPDATES("Проверка обновлений", "автоматическую проверку обновлений", "автопроверку обновлений")
}

/** Consent is distinct from a request. A standalone confirmation can never be executed. */
internal enum class SensitiveAction(
    val title: String,
    val effect: String,
    val response: String
) : VoiceIntent {
    CACHE("Очистить кэш?", "Удалятся временные копии. Скачанная музыка останется.", "Подтверждаю очистку кэша"),
    HISTORY("Очистить историю?", "Будет очищена история этого профиля на устройстве.", "Подтверждаю очистку истории на устройстве"),
    CAR("Перейти в режим «В авто»?", "При запуске всегда будет открываться автомобильный экран.", "Подтверждаю переход в режим В авто"),
    CLASSIC("Выйти из авто?", "При следующем запуске откроется классический режим.", "Подтверждаю переход в классический режим")
}

internal enum class VoiceOp : VoiceIntent {
    HELP, MORE, END, BACK, CANCEL,
    PAUSE, RESUME, NEXT, PREVIOUS, NOW, UP_NEXT, ENQUEUE, APPEND, LIKE, UNLIKE, DISLIKE, UNDISLIKE,
    REPEAT_ONE, REPEAT_ALL, REPEAT_OFF, SHUFFLE_ON, SHUFFLE_OFF, ARTIST, ALBUM, SHARE, DOWNLOAD,
    TIMER_LEFT, CANCEL_TIMER, END_OF_TRACK, PLAY_WAVE, TRACK_WAVE, SHAKE, STYLE,
    ENTER_CAR, EXIT_CAR, SHOW_TAB, UNDO_TAB, MANAGE_ACCOUNTS, ADD_ACCOUNT,
    UPDATE, CRASHES, STORAGE, CACHE_SIZE, QUALITY, CROSSFADE,
    QUALITY_AUTO, QUALITY_EXCELLENT, QUALITY_OPTIMAL, QUALITY_ECONOMY,
    THEME_LIGHT, THEME_DARK, THEME_AUTO, THEME_SCHEDULE, AUTO_SCALE,
    ANIMATION_MINIMUM, ANIMATION_FULL, ANIMATION_AUTO,
    MINI_ALWAYS, MINI_LANDSCAPE, MINI_PORTRAIT, LEFT, RIGHT, COLUMNS_TWO, COLUMNS_THREE, COLUMNS_AUTO,
    COVER_QUEUE, COVER_NEXT, PAGE_WAVE, PAGE_LAST, PAGE_CAR, START_CONTINUE, START_WAVE, START_OFF
}
