package com.korenskoy.yandexmusic.presentation.voice

import com.korenskoy.yandexmusic.domain.model.WaveDiversity
import com.korenskoy.yandexmusic.domain.model.WaveLanguage
import com.korenskoy.yandexmusic.domain.model.WaveMood
import com.korenskoy.yandexmusic.domain.model.WaveStyle

/** The parser and the in-app reference share one index. Keep examples separate from untrusted search text. */
internal data class VoiceExample(val section: String, val phrase: String)

internal object VoiceCommands {
    private val fixed = mutableMapOf<String, VoiceIntent>()
    private val guide = mutableListOf<VoiceExample>()
    val examples: List<VoiceExample> get() = guide

    private class Group(private val title: String) {
        fun add(intent: VoiceIntent, phrase: String, vararg synonyms: String) {
            register(intent, phrase)
            for (text in synonyms) register(intent, text)
            guide.add(VoiceExample(title, phrase))
        }

        fun add(intent: VoiceIntent, phrases: List<String>) {
            for (text in phrases) register(intent, text)
            guide.add(VoiceExample(title, phrases.first()))
        }

        private fun register(intent: VoiceIntent, text: String) {
            val key = VoiceGrammar.normalize(text)
            val previous = fixed.put(key, intent)
            check(previous == null || previous == intent) { "Conflicting built-in speech commands" }
        }
    }

    private val styles = mapOf(
        WaveStyle.ROCK to "рок",
        WaveStyle.RAP to "рэп",
        WaveStyle.POP to "поп",
        WaveStyle.ELECTRONIC to "электроника",
        WaveStyle.RUS_ROCK to "русский рок",
        WaveStyle.JAZZ to "джаз",
        WaveStyle.CLASSICAL to "классика",
        WaveStyle.METAL to "метал",
        WaveStyle.INDIE to "инди",
        WaveStyle.CHANSON to "шансон"
    )

    fun styleName(style: WaveStyle): String = styles[style] ?: "любой"

    init {
        Group("Окна").navigation()
        Group("Моя волна").wave()
        Group("Плеер").player()
        Group("История").history()
        Group("Настройки").settings()
        Group("Интерфейс").interfaceOptions()
        with(Group("Стиль волны")) {
            for ((style, word) in styles) {
                add(VoiceIntent.Style(style), "Поставь стиль $word", "Включи $word в моей волне", "Включи $word в волне", "Стиль $word")
            }
            add(VoiceIntent.Style(WaveStyle.CLASSICAL), "Включи классику в волне", "Включи классику в моей волне")
            add(VoiceIntent.Style(WaveStyle.ANY), "Верни любой стиль", "Сними фильтр стиля")
        }
        with(Group("Переключатели")) {
            codec(VoiceFeature.COMPATIBLE, listOf("FLAC", "флак", "флэк"))
            codec(VoiceFeature.EXCLUDE_AAC, listOf("AAC", "аас", "а а си", "эй эй си", "а а с"))
            for (feature in VoiceFeature.entries) {
                fun phrases(prefix: String) = feature.names.map { "$prefix $it" }
                val on = phrases("Включи")
                val off = phrases("Выключи") + phrases("Отключи")
                add(VoiceIntent.Switch(feature, true), on)
                add(VoiceIntent.Switch(feature, false), off)
            }
        }
        for (request in SensitiveAction.entries) {
            fixed[VoiceGrammar.normalize(request.response)] = VoiceIntent.Consent(request)
        }
        listOf(
            "Найди песню Пауза", "Включи альбом Группа крови", "Включи радио Маяк", "Слушать с флешки",
            "Включи второй", "С начала", "Вперёд на минуту", "Перейди на две минуты десять секунд",
            "Таймер на двадцать минут", "Кроссфейд пять секунд", "Масштаб сто процентов",
            "Включи плейлист Дорога", "Добавь в плейлист Дорога", "Создай плейлист Поездка",
            "Продолжи книгу Дом у маяка", "Включи четвёртую главу", "Продолжи подкаст Город на слух",
            "Включи восемнадцатый выпуск"
        ).forEach { guide.add(VoiceExample("С названиями и числами", it)) }
    }

    fun match(normalized: String): VoiceIntent? = fixed[normalized]

    // The switches express a ban, so "enable AAC" turns the AAC switch off.
    private fun Group.codec(feature: VoiceFeature, names: List<String>) {
        fun phrases(vararg prefixes: String) = prefixes.flatMap { prefix -> names.map { "$prefix $it" } }
        add(VoiceIntent.Switch(feature, true), phrases("Не используй", "Не использовать", "Отключи", "Выключи", "Запрети"))
        add(VoiceIntent.Switch(feature, false), phrases("Разреши", "Используй", "Включи"))
    }

    private fun Group.navigation() {
        add(VoiceIntent.Open(VoiceDestination.HOME), "Домой", "На главную", "Открой главную", "Вернись на главную")
        add(VoiceIntent.Open(VoiceDestination.MENU), "Открой главное меню", "Открой меню", "Меню")
        add(VoiceIntent.Open(VoiceDestination.PLAYER), "Открой плеер", "Покажи плеер")
        add(VoiceIntent.Open(VoiceDestination.QUEUE), "Покажи очередь", "Открой очередь", "Очередь")
        add(VoiceIntent.Open(VoiceDestination.TUNE), "Настрой волну", "Открой настройки волны", "Настроить волну", "Настройки моей волны", "Настрой мою волну")
        add(VoiceIntent.Open(VoiceDestination.SEARCH), "Открой поиск", "Поиск")
        add(VoiceIntent.Open(VoiceDestination.LIBRARY), "Открой мою музыку", "Открой медиатеку", "Моя музыка")
        add(VoiceIntent.Open(VoiceDestination.LIKED), "Покажи любимые треки", "Открой любимые треки", "Открой избранное", "Открой мне нравится")
        add(VoiceIntent.Open(VoiceDestination.DOWNLOADS), "Покажи скачанные", "Открой скачанные", "Открой загрузки")
        add(VoiceIntent.Open(VoiceDestination.LOCAL_FILES), "Открой мои аудиофайлы", "Открой музыку с устройства", "Покажи музыку с устройства")
        add(VoiceIntent.Open(VoiceDestination.PLAYLISTS), "Открой плейлисты", "Мои плейлисты")
        add(VoiceIntent.Open(VoiceDestination.ALBUMS), "Открой альбомы", "Мои альбомы")
        add(VoiceIntent.Open(VoiceDestination.BOOKS), "Открой книги", "Мои книги")
        add(VoiceIntent.Open(VoiceDestination.PODCASTS), "Открой подкасты", "Мои подкасты")
        add(VoiceIntent.Open(VoiceDestination.RADIO), "Открой радио", "Покажи радиостанции")
        add(VoiceIntent.Open(VoiceDestination.QUALITY), "Покажи качество трека", "Какое качество сейчас", "Какой формат трека", "Качество звука сейчас")
        add(VoiceIntent.Open(VoiceDestination.DELIVERY), "Открой связь и воспроизведение", "Связь и воспроизведение", "Откуда играет музыка")
        add(VoiceIntent.Open(VoiceDestination.LYRICS), "Открой текст песни", "Покажи текст", "Текст песни")
        add(VoiceIntent.Open(VoiceDestination.TIMER), "Открой таймер сна", "Покажи таймер")
        add(VoiceOp.HELP, "Что можно сказать", "Ещё команды", "Что можно сделать на этом экране", "Голосовые команды", "Что ты умеешь", "Какие есть команды")
        add(VoiceOp.MORE, "Покажи ещё", "Ещё")
        add(VoiceOp.BACK, "Назад", "Закрой окно", "Вернись назад", "Вернись", "Закрой меню", "Закрыть")
        add(VoiceOp.END, "Готово", "Спасибо", "Всё", "Закончи диалог")
        add(VoiceOp.CANCEL, "Отмена", "Отмени", "Не надо", "Ничего не делай")
    }

    private fun Group.wave() {
        add(VoiceOp.PLAY_WAVE, "Включи мою волну", "Включи волну", "Запусти мою волну")
        add(VoiceOp.TRACK_WAVE, "Включи волну по этому треку", "Включи волну по треку", "Волна по треку")
        add(VoiceOp.SHAKE, "Встряхни мою волну", "Обнови подборку в волне", "Встряхнуть мою волну", "Встряхни волну", "Обнови мою волну")
        add(VoiceOp.STYLE, "Какой сейчас стиль волны", "Какой стиль волны")
        add(VoiceIntent.Switch(VoiceFeature.ARTISTS_ONLY, true), "Оставь в волне только любимых исполнителей", "Включи только любимых артистов", "Только любимые исполнители")
        add(VoiceIntent.Switch(VoiceFeature.ARTISTS_ONLY, false), "Верни обычную волну", "Верни обычную мою волну", "Верни мою волну")
        add(VoiceIntent.Variety(WaveDiversity.FAVORITE), "Включи любимое в волне", "Любимое в волне")
        add(VoiceIntent.Variety(WaveDiversity.DISCOVER), "Включи новинки в волне", "Включи новое в волне")
        add(VoiceIntent.Variety(WaveDiversity.POPULAR), "Включи популярное в волне")
        add(VoiceIntent.Variety(WaveDiversity.KIDS), "Включи детскую волну", "Включи детский режим волны")
        add(VoiceIntent.Variety(WaveDiversity.ANY), "Верни любой характер волны", "Выключи детскую волну")
        add(VoiceIntent.Mood(WaveMood.ANY), "Верни любое настроение")
        add(VoiceIntent.Mood(WaveMood.CALM), "Поставь спокойное настроение", "Включи спокойную волну")
        add(VoiceIntent.Mood(WaveMood.ACTIVE), "Поставь бодрое настроение", "Включи бодрую волну")
        add(VoiceIntent.Mood(WaveMood.FUN), "Поставь весёлое настроение", "Включи весёлую волну")
        add(VoiceIntent.Mood(WaveMood.SAD), "Поставь грустное настроение", "Включи грустную волну")
        add(VoiceIntent.Language(WaveLanguage.RUSSIAN), "Только песни на русском в волне", "Поставь русский язык волны", "Включи песни на русском в волне")
        add(VoiceIntent.Language(WaveLanguage.FOREIGN), "Включи иностранные песни в волне", "Поставь иностранный язык волны")
        add(VoiceIntent.Language(WaveLanguage.NO_WORDS), "Включи музыку без слов в волне", "Без слов в волне")
        add(VoiceIntent.Language(WaveLanguage.ANY), "Верни любой язык")
    }

    private fun Group.player() {
        add(VoiceOp.PAUSE, "Пауза", "Поставь на паузу", "Поставь музыку на паузу", "Останови музыку", "Приостанови воспроизведение", "Стоп")
        add(VoiceOp.RESUME, "Продолжи", "Продолжить", "Возобнови воспроизведение", "Продолжи воспроизведение", "Сними с паузы", "Играй")
        add(VoiceOp.NEXT, "Следующая песня", "Следующий трек", "Следующий", "Следующая", "Дальше", "Вперёд", "Пропусти песню")
        add(VoiceOp.PREVIOUS, "Предыдущий трек", "Предыдущая песня", "Предыдущий", "Предыдущая")
        add(VoiceOp.NOW, "Что сейчас играет", "Что играет", "Какая песня играет")
        add(VoiceOp.UP_NEXT, "Что дальше", "Что будет играть дальше")
        add(VoiceOp.ENQUEUE, "Поставь эту песню следующей", "Играть следующим", "Включи следом")
        add(VoiceOp.APPEND, "Добавь в конец очереди", "В конец очереди")
        add(VoiceOp.LIKE, "Поставь лайк", "Нравится", "Лайк", "Мне нравится", "Добавь в избранное")
        add(VoiceOp.UNLIKE, "Убери лайк", "Сними лайк", "Удали из избранного")
        add(VoiceOp.DISLIKE, "Поставь дизлайк", "Дизлайк", "Мне не нравится", "Не нравится")
        add(VoiceOp.UNDISLIKE, "Сними дизлайк", "Убери дизлайк")
        add(VoiceOp.REPEAT_ONE, "Повторяй этот трек", "Повтор одного трека", "Повторяй песню")
        add(VoiceOp.REPEAT_ALL, "Повторяй весь плейлист", "Включи повтор всех треков")
        add(VoiceOp.REPEAT_OFF, "Выключи повтор", "Отключи повтор")
        add(VoiceOp.SHUFFLE_ON, "Перемешай плейлист", "Включи перемешивание", "Перемешай очередь")
        add(VoiceOp.SHUFFLE_OFF, "Выключи перемешивание", "Отключи перемешивание")
        add(VoiceOp.ARTIST, "Открой исполнителя", "Открой артиста", "Покажи исполнителей", "Покажи исполнителя")
        add(VoiceOp.ALBUM, "Открой альбом", "Покажи альбом")
        add(VoiceOp.SHARE, "Поделиться треком", "Поделись песней", "Поделись треком")
        add(VoiceOp.DOWNLOAD, "Скачай этот трек", "Скачай песню", "Скачай трек")
        add(VoiceOp.TIMER_LEFT, "Сколько осталось до выключения", "Сколько осталось на таймере")
        add(VoiceOp.CANCEL_TIMER, "Отмени таймер", "Выключи таймер сна", "Отмени таймер сна")
        add(VoiceOp.END_OF_TRACK, "Выключи в конце трека", "Таймер до конца песни")
    }

    private fun Group.history() {
        add(VoiceIntent.History(VoiceHistoryAction.OPEN), "Открой историю", "Открой историю прослушивания", "Покажи историю")
        add(VoiceIntent.History(VoiceHistoryAction.YESTERDAY), "Что играло вчера", "Что я слушал вчера")
        add(VoiceIntent.History(VoiceHistoryAction.PREVIOUS), "Поставь предыдущую песню из истории", "Включи предыдущую из истории")
        add(VoiceIntent.History(VoiceHistoryAction.PAUSE), "Приостанови запись истории", "Выключи запись истории")
        add(VoiceIntent.History(VoiceHistoryAction.RESUME), "Возобнови запись истории", "Включи запись истории")
        add(SensitiveAction.HISTORY, "Очисти историю", "Очисти историю прослушивания")
    }

    private fun Group.settings() {
        add(VoiceIntent.Settings(VoicePage.ROOT), "Открой настройки", "Настройки", "Покажи настройки")
        add(VoiceIntent.Settings(VoicePage.PLAYBACK), "Открой настройки звука", "Открой воспроизведение", "Открой настройки воспроизведения")
        add(VoiceIntent.Settings(VoicePage.SOUND), "Открой настройки качества", "Открой качество звука")
        add(VoiceIntent.Settings(VoicePage.ACCOUNT), "Покажи подписку", "Открой настройки аккаунта", "Открой подписку")
        add(VoiceIntent.Settings(VoicePage.EQUALIZER), "Открой эквалайзер", "Покажи настройки эквалайзера", "Открой настройки эквалайзера")
        add(VoiceIntent.Settings(VoicePage.TASTES), "Открой музыкальные предпочтения", "Настрой мои вкусы")
        add(VoiceIntent.Settings(VoicePage.INTERFACE), "Открой настройки интерфейса", "Открой интерфейс")
        add(VoiceIntent.Settings(VoicePage.SCALE_INSETS), "Открой масштаб и отступы")
        add(VoiceIntent.Settings(VoicePage.SAFE_ZONE), "Открой безопасную зону экрана", "Открой безопасную зону")
        add(VoiceIntent.Settings(VoicePage.UI_SCALE), "Открой масштаб интерфейса")
        add(VoiceIntent.Settings(VoicePage.ABOUT), "Открой раздел о приложении", "Открой помощь", "О приложении")
        add(VoiceIntent.Settings(VoicePage.VOICE), "Открой настройки голосового управления", "Покажи службы распознавания", "Открой настройку кнопки руля", "Открой голосовое управление")
        add(VoiceIntent.Settings(VoicePage.JOURNAL), "Открой журнал воспроизведения", "Покажи журнал")
        add(VoiceIntent.Settings(VoicePage.BACKGROUND), "Покажи работу в фоне", "Открой работу в фоне")
        add(VoiceIntent.Settings(VoicePage.CONTENT), "Открой настройки содержания", "Открой содержание", "Покажи фильтры")
        add(VoiceIntent.Settings(VoicePage.STORAGE), "Открой выбор накопителя", "Покажи настройки карты памяти")
        add(VoiceIntent.Settings(VoicePage.RESERVE), "Открой настройки резерва", "Открой настройки кэша")
        add(VoiceIntent.Settings(VoicePage.DOWNLOADS), "Открой настройки загрузок", "Открой обновление качества загрузок")
        add(VoiceIntent.Settings(VoicePage.LAUNCH), "Открой настройки запуска", "Открой настройку автозапуска")
        add(VoiceIntent.Settings(VoicePage.THEME), "Открой расписание темы", "Открой настройки темы")
        add(VoiceIntent.Settings(VoicePage.LAYOUT), "Открой настройки раскладки", "Открой настройку под обложкой")
        add(VoiceOp.QUALITY, "Какое качество выбрано", "Какое качество выбрано в настройках")
        add(VoiceOp.QUALITY_AUTO, "Поставь качество Авто", "Включи автоматическое качество")
        add(VoiceOp.QUALITY_EXCELLENT, "Поставь отличное качество")
        add(VoiceOp.QUALITY_OPTIMAL, "Поставь оптимальное качество")
        add(VoiceOp.QUALITY_ECONOMY, "Поставь экономное качество")
        add(VoiceOp.CROSSFADE, "Какой сейчас кроссфейд", "Сколько секунд кроссфейд")
        add(VoiceIntent.Switch(VoiceFeature.EXPLICIT, true), "Пропускай треки с ненормативной лексикой", "Пропускай песни с матом")
        add(VoiceIntent.Switch(VoiceFeature.EXPLICIT, false), "Не пропускай треки с ненормативной лексикой", "Не пропускай песни с матом")
        add(VoiceIntent.Switch(VoiceFeature.AI, true), "Пропускай треки, созданные ИИ", "Пропускай треки созданные искусственным интеллектом")
        add(VoiceIntent.Switch(VoiceFeature.AI, false), "Не пропускай треки, созданные ИИ", "Не пропускай треки созданные искусственным интеллектом")
        add(VoiceOp.STORAGE, "Где хранится музыка", "Где хранятся загрузки")
        add(VoiceOp.CACHE_SIZE, "Сколько места занимает кэш", "Какой размер кэша")
        add(SensitiveAction.CACHE, "Очисти кэш", "Очисти кеш", "Очистить кэш", "Очистить кеш")
        add(VoiceOp.MANAGE_ACCOUNTS, "Открой управление аккаунтами", "Смени аккаунт")
        add(VoiceOp.ADD_ACCOUNT, "Добавь аккаунт", "Открой вход по коду")
        add(VoiceOp.CRASHES, "Покажи журнал сбоев", "Открой журнал ошибок")
        add(VoiceOp.UPDATE, "Проверь обновления", "Проверь обновление")
    }

    private fun Group.interfaceOptions() {
        add(VoiceOp.THEME_DARK, "Включи тёмную тему")
        add(VoiceOp.THEME_LIGHT, "Включи светлую тему")
        add(VoiceOp.THEME_AUTO, "Включи системную тему", "Включи автоматическую тему")
        add(VoiceOp.THEME_SCHEDULE, "Включи тему по расписанию")
        add(VoiceOp.AUTO_SCALE, "Включи автоматический масштаб", "Поставь автомасштаб")
        add(VoiceOp.ANIMATION_MINIMUM, "Поставь минимум анимаций", "Минимум анимаций")
        add(VoiceOp.ANIMATION_FULL, "Включи все анимации")
        add(VoiceOp.ANIMATION_AUTO, "Включи автоматические анимации")
        add(VoiceOp.MINI_ALWAYS, "Показывай мини-плеер на волне")
        add(VoiceOp.MINI_LANDSCAPE, "Показывай мини-плеер на волне только лёжа")
        add(VoiceOp.MINI_PORTRAIT, "Показывай мини-плеер на волне только стоя")
        add(VoiceIntent.Switch(VoiceFeature.EXPAND, true), "Разворачивай плеер при запуске трека")
        add(VoiceIntent.Switch(VoiceFeature.EXPAND, false), "Не разворачивай плеер при запуске трека")
        add(VoiceOp.ENTER_CAR, "Открой В авто", "Открой автомобильный экран")
        add(VoiceOp.EXIT_CAR, "Выйти из авто", "Выйди из авто", "Верни классический режим")
        add(SensitiveAction.CAR, "Переключи в режим В авто", "Включи постоянный режим в авто")
        add(SensitiveAction.CLASSIC, "Переключи в классический режим")
        add(VoiceOp.SHOW_TAB, "Покажи вкладку В авто")
        add(VoiceOp.UNDO_TAB, "Отмени возврат вкладки")
        add(VoiceIntent.Switch(VoiceFeature.BAR, true), "Покажи панель источников", "Покажи нижнюю панель источников")
        add(VoiceIntent.Switch(VoiceFeature.BAR, false), "Скрой панель источников", "Скрой нижнюю панель источников")
        add(VoiceOp.LEFT, "Руль слева")
        add(VoiceOp.RIGHT, "Руль справа")
        add(VoiceIntent.Switch(VoiceFeature.CLOCK, true), "Покажи часы в машине")
        add(VoiceIntent.Switch(VoiceFeature.CLOCK, false), "Скрой часы в машине")
        add(VoiceOp.COLUMNS_TWO, "Поставь две колонки")
        add(VoiceOp.COLUMNS_THREE, "Поставь три колонки")
        add(VoiceOp.COLUMNS_AUTO, "Поставь автоматическую раскладку")
        add(VoiceOp.COVER_QUEUE, "Показывай очередь под обложкой")
        add(VoiceOp.COVER_NEXT, "Показывай следующий трек под обложкой")
        add(VoiceOp.PAGE_WAVE, "При запуске открывай Мою волну")
        add(VoiceOp.PAGE_LAST, "Открывай последнюю страницу")
        add(VoiceOp.PAGE_CAR, "При запуске открывай В авто")
        add(VoiceOp.START_CONTINUE, "При запуске продолжай музыку")
        add(VoiceOp.START_WAVE, "При запуске включай Мою волну")
        add(VoiceOp.START_OFF, "При запуске не включай музыку")
    }
}
