package com.korenskoy.yandexmusic.presentation.voice

import com.korenskoy.yandexmusic.domain.model.WaveStyle
import com.korenskoy.yandexmusic.presentation.main.components.MainTab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCommandTest {
    private fun command(text: String) = VoiceGrammar.parse(text)

    @Test
    fun anchoredCommandsDoNotConsumeTrackTitlesOrSendSensitiveRepliesToSearch() {
        assertEquals(VoiceOp.PAUSE, command("Пожалуйста, ПАУЗА!"))
        assertEquals(VoiceIntent.Media("Пауза", false), command("Найди песню Пауза"))
        assertEquals(VoiceIntent.Media("Включи песню Очисти кэш", true), command("Включи песню Очисти кэш"))
        assertEquals(VoiceIntent.Media("Дальше действовать будем мы", false), VoiceGrammar.parse("Дальше действовать будем мы", true))
        assertEquals(VoiceIntent.Media("Включи Кино", true), VoiceGrammar.parse("Включи Кино", true))
        assertEquals(VoiceIntent.Media("Кино", false), VoiceGrammar.parse("Кино", true))
        assertEquals(VoiceIntent.Media("Кино", true), VoiceGrammar.parse("Кино"))
        assertTrue(command("не удаляй") is VoiceIntent.Refuse)
        assertTrue(command("очисти историю и включи песню") is VoiceIntent.Refuse)
        assertTrue(command("подтверждаю очистку всего") is VoiceIntent.Refuse)
        assertEquals(VoiceIntent.Consent(SensitiveAction.CACHE), command("Подтверждаю очистку кэша"))
    }

    @Test
    fun unknownSettingsAreNotCatalogueSearchesAndSongNamesCannotSelectRadio() {
        for (phrase in listOf("Включи режим удаления", "Поставь качество 700", "Поменяй настройки мои")) {
            assertTrue(command(phrase) is VoiceIntent.Refuse)
        }
        assertTrue(command("Включи песню Режим полёта") is VoiceIntent.Media)
        val song = com.korenskoy.yandexmusic.data.player.VoicePhrase.of("Включи песню Рекорд")
        assertTrue(song.explicitMedia)
        assertFalse(song.wantsRadio)
        assertEquals("Рекорд", song.query)
        val first = com.korenskoy.yandexmusic.domain.model.RadioStation(
            "blue", "Синий дождь", "", "", "", com.korenskoy.yandexmusic.domain.model.RadioCategory.TALK
        )
        val second = first.copy(id = "summer", name = "Летний дождь")
        assertNull(com.korenskoy.yandexmusic.data.player.VoicePhrase.station("дождь", true, listOf(first, second)))
    }

    @Test
    fun codecFiltersAcceptNaturalCommandsWithoutReversingTheOldSwitch() {
        assertEquals(VoiceIntent.Switch(VoiceFeature.COMPATIBLE, true), command("Включи совместимый звук"))
        assertEquals(VoiceIntent.Switch(VoiceFeature.COMPATIBLE, true), command("Не используй FLAC"))
        assertEquals(VoiceIntent.Switch(VoiceFeature.COMPATIBLE, false), command("Разреши флак"))
        val excluded = command("Не используй AAC")
        val permitted = command("Разреши AAC")
        assertEquals(VoiceIntent.Switch(VoiceFeature.EXCLUDE_AAC, true), excluded)
        assertEquals(VoiceIntent.Switch(VoiceFeature.EXCLUDE_AAC, false), permitted)
        assertEquals(excluded, command("Отключи а а си"))
        assertEquals(permitted, command("Включи AAC"))
        assertEquals(VoiceIntent.Media("Включи песню AAC", true), command("Включи песню AAC"))
    }

    @Test
    fun commandCoverageAndExamplesCannotDriftSilently() {
        val examples = VoiceCommands.examples.map { it.phrase }
        val parsed = examples.map { command(it) }
        assertTrue(examples.size > 100)
        assertEquals(VoiceOp.entries.toSet(), parsed.filterIsInstance<VoiceOp>().toSet())
        assertEquals(VoicePage.entries.toSet(), parsed.filterIsInstance<VoiceIntent.Settings>().map { it.page }.toSet())
        assertEquals(WaveStyle.entries.toSet(), parsed.filterIsInstance<VoiceIntent.Style>().map { it.style }.toSet())
        for (feature in VoiceFeature.entries) {
            assertTrue(parsed.contains(VoiceIntent.Switch(feature, true)))
            assertTrue(parsed.contains(VoiceIntent.Switch(feature, false)))
        }
        for (action in SensitiveAction.entries) {
            assertTrue(parsed.contains(action))
            assertEquals(VoiceIntent.Consent(action), command(action.response))
        }
        assertTrue(examples.zip(parsed).filter { it.second is VoiceIntent.Refuse }.toString(), parsed.none { it is VoiceIntent.Refuse })
    }

    @Test
    fun recognizerCanTranscribeTheReplyAsADigitAndKeepExplicitTitlesIntact() {
        assertEquals(VoiceIntent.Media("Кино", false), command("Поищи Кино"))
        assertEquals(VoiceIntent.Media("Кино", false), command("Поиск Кино"))
        assertEquals(VoiceIntent.Media("Включи песню Вторую главу", true), command("Включи песню Вторую главу"))
        assertEquals(VoiceIntent.Media("2", false), VoiceGrammar.parse("2", true))
        for (reply in listOf("2", "2-й", "второй", "номер два")) {
            assertEquals(VoiceIntent.Select(2), VoiceGrammar.parse(reply, choosing = true))
        }
        assertEquals(VoiceIntent.Select(2), command("Выбери 2"))
        assertTrue(command("Выбери -2") is VoiceIntent.Refuse)
        assertTrue(command("Включи -2 главу") is VoiceIntent.Refuse)
    }

    @Test
    fun numericParametersHaveUnitsAndBounds() {
        assertEquals(VoiceIntent.Crossfade(5), command("Кроссфейд пять секунд"))
        assertEquals(VoiceIntent.Crossfade(12), command("Кроссфейд 12 с"))
        assertEquals(VoiceIntent.Scale(125), command("Масштаб сто двадцать пять процентов"))
        assertEquals(VoiceIntent.Scale(100), command("Масштаб 100%"))
        assertEquals(VoiceIntent.Seek(-20, true), command("Назад на двадцать секунд"))
        assertEquals(VoiceIntent.Seek(60, true), command("Вперёд на минуту"))
        assertEquals(VoiceIntent.Seek(130, false), command("Перейди на две минуты десять секунд"))
        assertEquals(VoiceIntent.Timer(90), command("Таймер на час тридцать минут"))
        assertEquals(VoiceIntent.Spoken(true, part = 4), command("Включи четвёртую главу"))
        assertEquals(VoiceIntent.Spoken(false, part = 18), command("Включи восемнадцатый выпуск"))
        assertEquals(VoiceIntent.Select(2), command("Включи второй"))
        val invalid = listOf(
            "Кроссфейд 13 секунд", "Кроссфейд -3 секунды", "Масштаб 49%", "Масштаб 201%",
            "Таймер на 1 минуту 2 минуты", "Таймер на -1 минуту", "Таймер на 99999999999999 минут"
        )
        invalid.forEach { assertTrue(it, command(it) is VoiceIntent.Refuse) }
    }

    @Test
    fun catalogueGateLeavesRadioAndPersonalSourcesAvailableForThePlayerToResolve() {
        for (phrase in listOf(
            "Включи скачанные", "Включи Мою волну", "Включи только любимых исполнителей",
            "Включи плейлист Дорога", "Продолжи книгу", "Встряхни мою волну"
        )) assertTrue(phrase, command(phrase).requiresCatalogue())
        for (phrase in listOf(
            "Включи музыку с телефона", "Слушать с флешки", "Включи радио Маяк", "Продолжи", "Открой настройки"
        )) assertFalse(phrase, command(phrase).requiresCatalogue())
    }

    @Test
    fun artistOnlyAndOrdinaryWaveAreDistinctFromTheFavouriteMood() {
        assertEquals(VoiceIntent.Switch(VoiceFeature.ARTISTS_ONLY, true), command("Включи только любимых исполнителей"))
        assertEquals(VoiceIntent.Switch(VoiceFeature.ARTISTS_ONLY, false), command("Верни обычную волну"))
        assertTrue(command("Включи любимое в волне") is VoiceIntent.Variety)
        assertEquals(VoiceIntent.Style(WaveStyle.CHANSON), command("Включи шансон в моей волне"))
        assertEquals(VoiceIntent.Style(WaveStyle.CLASSICAL), command("Поставь стиль классика"))
    }

    @Test
    fun allNavigationTargetsEndTheOptionalDialogueAtEitherEntryPoint() {
        val commands = VoicePage.entries.map { VoiceIntent.Settings(it) } +
            VoiceDestination.entries.map { VoiceIntent.Open(it) } +
            listOf(
                "Открой историю", "Что играло вчера", "Открой плейлист Дорога", "Ещё команды", "Назад",
                "Открой исполнителя", "Открой альбом", "Поделиться треком", "Открой В авто", "Выйти из авто",
                "Покажи вкладку В авто", "Открой управление аккаунтами", "Добавь аккаунт", "Покажи журнал сбоев",
                "Проверь обновления"
            ).map(::command)
        for (intent in commands) {
            assertTrue(intent.toString(), intent.opensScreen(fromSearch = false))
            assertTrue(intent.toString(), intent.opensScreen(fromSearch = true))
        }
        val query = command("Найди Кино")
        assertTrue(query.opensScreen(fromSearch = false))
        assertFalse(query.opensScreen(fromSearch = true))
        assertFalse(command("Покажи ещё").opensScreen(fromSearch = true))
        assertFalse(command("Выбери 2").opensScreen(fromSearch = true))
    }

    @Test
    fun searchSelectionRequiresTheSameScreenQueryAndOrderedResults() {
        val ids = listOf("1", "3", "7")
        for (tab in listOf(MainTab.SEARCH, MainTab.CAR)) {
            val list = VoiceList(tab, ids, "Кино")
            assertTrue(list.matches(tab, "Кино", ids))
            assertFalse(list.matches(MainTab.HOME, "Кино", ids))
            assertFalse(list.matches(tab, "Группа крови", ids))
            assertFalse(list.matches(tab, "Кино", ids.reversed()))
            assertFalse(list.matches(tab, "Кино", ids.dropLast(1)))
            assertFalse(VoiceList(tab, emptyList(), "").matches(tab, "", emptyList()))
        }
    }

    @Test
    fun everyExplicitConfirmationStillWorksWithOptionalFollowUpsDisabled() {
        for (action in SensitiveAction.entries) {
            val dialogue = VoiceDialogue("A", continuous = false)
            assertTrue(dialogue.accept(dialogue.listen(), "A"))
            dialogue.request(action, now = 0L)
            assertTrue(dialogue.accept(dialogue.listen(), "A"))
            assertEquals(action, dialogue.confirm(command(action.response), now = 1L))
            assertFalse(dialogue.advance(stop = false))
        }
    }

    @Test
    fun dialogueConsumesEachTokenOnceAndAllowsOnlyTheBoundConfirmation() {
        val conversation = VoiceDialogue("A", true)
        repeat(2) {
            val token = conversation.listen()
            assertTrue(conversation.accept(token, "A"))
            assertFalse(conversation.accept(token, "A"))
            assertTrue(conversation.advance(stop = false))
        }
        val third = conversation.listen()
        assertTrue(conversation.accept(third, "A"))
        conversation.request(SensitiveAction.CACHE, now = 55L)
        val reply = conversation.listen()
        assertFalse(conversation.accept(third, "A"))
        assertTrue(conversation.accept(reply, "A"))
        assertEquals(SensitiveAction.CACHE, conversation.confirm(command("Подтверждаю очистку кэша"), now = 880L))
        assertNull(conversation.confirm(command("Подтверждаю очистку кэша"), now = 890L))
        assertFalse(conversation.advance(stop = false))
        assertEquals(3, conversation.completed)
        assertTrue(conversation.closed)
    }

    @Test
    fun oneShotClarificationCannotBeReplayedOrTransferred() {
        for ((account, phrase, time) in listOf(
            Triple("A", "Готово", 20L), Triple("A", "да", 21L),
            Triple("A", "Подтверждаю очистку истории на устройстве", 22L),
            Triple("B", "Подтверждаю очистку кэша", 23L),
            Triple("A", "Подтверждаю очистку кэша", VoiceDialogue.CONSENT_MS)
        )) {
            val session = VoiceDialogue("A", false)
            assertTrue(session.accept(session.listen(), "A"))
            session.request(SensitiveAction.CACHE, 0)
            session.accept(session.listen(), account)
            assertNull(session.confirm(command(phrase), time))
            assertTrue(session.closed)
        }
        assertFalse(VoiceDialogue("A", false).advance(false))
        assertFalse(VoiceDialogue("A", true).advance(true))
    }

    @Test
    fun releaseGuidePhrasesHaveExplicitResults() {
        val examples = listOf(
            "Включи только любимых исполнителей",
            "Оставь в волне только любимых исполнителей",
            "Верни обычную волну",
            "Выключи фильтр любимых исполнителей",
            "Выключи только любимых исполнителей",
            "Встряхни мою волну",
            "Обнови подборку в волне",
            "Включи Мою волну",
            "Включи волну по этому треку",
            "Настрой волну",
            "Открой настройки волны",
            "Какой сейчас стиль волны",
            "Поставь стиль классика",
            "Включи шансон в моей волне",
            "Верни любой стиль",
            "Включи классику в волне",
            "Поставь стиль рок",
            "Поставь стиль рэп",
            "Поставь стиль поп",
            "Поставь стиль электроника",
            "Поставь стиль русский рок",
            "Поставь стиль джаз",
            "Поставь стиль метал",
            "Поставь стиль инди",
            "Поставь стиль шансон",
            "Включи новинки в волне",
            "Поставь спокойное настроение",
            "Включи детскую волну",
            "Включи любимое в волне",
            "Включи популярное в волне",
            "Верни любой характер волны",
            "Верни любое настроение",
            "Поставь бодрое настроение",
            "Поставь весёлое настроение",
            "Поставь грустное настроение",
            "Только песни на русском в волне",
            "Включи музыку без слов в волне",
            "Верни любой язык",
            "Включи иностранные песни в волне",
            "Открой главное меню",
            "Открой поиск",
            "Открой плеер",
            "Назад",
            "Закрой окно",
            "Домой",
            "Что можно сказать",
            "Ещё команды",
            "Что можно сделать на этом экране",
            "Найди песню Пауза",
            "Найди исполнителя Кино",
            "Включи альбом Группа крови",
            "Первый",
            "Включи второй",
            "Покажи ещё",
            "Отмена",
            "Включи продолжение диалога",
            "Выключи продолжение диалога",
            "Готово",
            "Открой настройки голосового управления",
            "Покажи службы распознавания",
            "Открой настройку кнопки руля",
            "Пауза",
            "Продолжи",
            "Следующая песня",
            "Предыдущий трек",
            "С начала",
            "Назад на двадцать секунд",
            "Вперёд на минуту",
            "Перейди на две минуты десять секунд",
            "Что сейчас играет",
            "Что дальше",
            "Покажи качество трека",
            "Открой связь и воспроизведение",
            "Покажи очередь",
            "Поставь эту песню следующей",
            "Добавь в конец очереди",
            "Поставь лайк",
            "Убери лайк",
            "Поставь дизлайк",
            "Сними дизлайк",
            "Повторяй этот трек",
            "Повторяй весь плейлист",
            "Выключи повтор",
            "Перемешай плейлист",
            "Выключи перемешивание",
            "Открой текст песни",
            "Открой исполнителя",
            "Открой альбом",
            "Поделиться треком",
            "Таймер сна на двадцать минут",
            "Сколько осталось до выключения",
            "Отмени таймер",
            "Открой таймер сна",
            "Выключи в конце трека",
            "Открой мою музыку",
            "Покажи любимые треки",
            "Открой плейлисты",
            "Открой альбомы",
            "Покажи исполнителей",
            "Включи плейлист Дорога",
            "Добавь в плейлист Дорога",
            "Создай плейлист Поездка",
            "Открой плейлист Дорога",
            "Открой историю",
            "Что играло вчера",
            "Поставь предыдущую песню из истории",
            "Приостанови запись истории",
            "Возобнови запись истории",
            "Очисти историю",
            "Подтверждаю очистку истории на устройстве",
            "Открой книги",
            "Продолжи книгу Дом у маяка",
            "Включи четвёртую главу",
            "Открой подкасты",
            "Продолжи подкаст Город на слух",
            "Включи восемнадцатый выпуск",
            "Открой радио",
            "Включи радио Маяк",
            "Открой мои аудиофайлы",
            "Слушать с флешки",
            "Включи музыку с телефона",
            "Включи музыку с карты памяти",
            "Включи музыку с устройства",
            "Покажи скачанные",
            "Скачай этот трек",
            "Открой настройки загрузок",
            "Включи скачанные",
            "Открой настройки звука",
            "Открой воспроизведение",
            "Какое качество выбрано",
            "Поставь качество Авто",
            "Открой настройки",
            "Открой настройки качества",
            "Поставь отличное качество",
            "Поставь оптимальное качество",
            "Поставь экономное качество",
            "Включи совместимый звук",
            "Выключи выравнивание громкости",
            "Включи плавное воспроизведение",
            "Выключи плавное воспроизведение",
            "Выключи совместимый звук",
            "Включи выравнивание громкости",
            "Какой сейчас кроссфейд",
            "Кроссфейд пять секунд",
            "Отключи кроссфейд",
            "Открой эквалайзер",
            "Выключи эквалайзер приложения",
            "Покажи настройки эквалайзера",
            "Включи эквалайзер приложения",
            "Открой музыкальные предпочтения",
            "Пропускай треки с ненормативной лексикой",
            "Пропускай треки, созданные ИИ",
            "Открой настройки содержания",
            "Не пропускай треки с ненормативной лексикой",
            "Не пропускай треки, созданные ИИ",
            "Включи пропуск треков с ненормативной лексикой",
            "Выключи пропуск треков с ненормативной лексикой",
            "Включи пропуск треков, созданных ИИ",
            "Выключи пропуск треков, созданных ИИ",
            "Включи оригинальные версии",
            "Выключи оригинальные версии",
            "Открой настройки интерфейса",
            "Включи тёмную тему",
            "Включи светлую тему",
            "Открой расписание темы",
            "Включи системную тему",
            "Включи тему по расписанию",
            "Открой масштаб и отступы",
            "Масштаб сто процентов",
            "Включи автоматический масштаб",
            "Открой безопасную зону экрана",
            "Открой масштаб интерфейса",
            "Включи полноэкранный режим",
            "Поставь минимум анимаций",
            "Показывай мини-плеер на волне",
            "Разворачивай плеер при запуске трека",
            "Включи все анимации",
            "Включи автоматические анимации",
            "Показывай мини-плеер на волне только лёжа",
            "Показывай мини-плеер на волне только стоя",
            "Не разворачивай плеер при запуске трека",
            "Выключи полноэкранный режим",
            "Включи разворачивание плеера",
            "Выключи разворачивание плеера",
            "Включи закрытие смахиванием",
            "Выключи закрытие смахиванием",
            "Открой В авто",
            "Выйти из авто",
            "Верни классический режим",
            "Переключи в классический режим",
            "Подтверждаю переход в классический режим",
            "Переключи в режим В авто",
            "Подтверждаю переход в режим В авто",
            "Покажи вкладку В авто",
            "Отмени возврат вкладки",
            "Скрой панель источников",
            "Покажи панель источников",
            "Включи панель источников",
            "Выключи панель источников",
            "Руль справа",
            "Руль слева",
            "Покажи часы в машине",
            "Открой настройки раскладки",
            "Открой настройку под обложкой",
            "Скрой часы в машине",
            "Поставь две колонки",
            "Поставь три колонки",
            "Поставь автоматическую раскладку",
            "Показывай очередь под обложкой",
            "Показывай следующий трек под обложкой",
            "Включи часы в машине",
            "Выключи часы в машине",
            "Открой настройки запуска",
            "При запуске открывай Мою волну",
            "Открывай последнюю страницу",
            "При запуске продолжай музыку",
            "При запуске открывай В авто",
            "При запуске включай Мою волну",
            "При запуске не включай музыку",
            "Включи автовоспроизведение по блютусу",
            "Открой настройку автозапуска",
            "Включи паузу при засыпании магнитолы",
            "Выключи автовоспроизведение по блютусу",
            "Выключи паузу при засыпании магнитолы",
            "Сколько места занимает кэш",
            "Открой настройки резерва",
            "Где хранится музыка",
            "Открой выбор накопителя",
            "Включи автозагрузку",
            "Покажи настройки карты памяти",
            "Открой обновление качества загрузок",
            "Выключи автозагрузку",
            "Очисти кэш",
            "Подтверждаю очистку кэша",
            "Открой управление аккаунтами",
            "Добавь аккаунт",
            "Открой вход по коду",
            "Покажи подписку",
            "Открой помощь",
            "Открой журнал воспроизведения",
            "Покажи работу в фоне",
            "Покажи журнал сбоев",
            "Открой раздел о приложении",
            "Проверь обновления",
            "Включи автоматическую проверку обновлений",
            "Выключи автоматическую проверку обновлений"
        )
        assertEquals(246, examples.distinct().size)
        val ordinaryMedia = setOf(
            "Найди песню Пауза", "Найди исполнителя Кино", "Включи альбом Группа крови",
            "Включи радио Маяк", "Слушать с флешки", "Включи музыку с телефона",
            "Включи музыку с карты памяти", "Включи музыку с устройства", "Включи скачанные"
        )
        for (phrase in examples) {
            val intent = command(phrase)
            assertFalse(phrase, intent is VoiceIntent.Refuse)
            assertEquals(phrase, phrase in ordinaryMedia, intent is VoiceIntent.Media)
        }
    }
}
