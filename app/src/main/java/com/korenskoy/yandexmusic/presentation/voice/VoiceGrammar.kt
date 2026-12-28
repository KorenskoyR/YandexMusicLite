package com.korenskoy.yandexmusic.presentation.voice

import com.korenskoy.yandexmusic.data.player.VoicePhrase
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository

/** Strict full-phrase matches precede search. Never scan a song title for embedded commands. */
internal object VoiceGrammar {
    private val punctuation = Regex("[^\\p{L}\\p{N}]+")
    private val polite = Regex("^(?:(?:пожалуйста|давай|алиса|окей|ок)[\\s,]+)+|[\\s,]+пожалуйста$", RegexOption.IGNORE_CASE)
    private val find = Regex("^(?:найди(?:те)?|найти|поищи|поиск)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val play = Regex("^(?:включи(?:те|ть)?|сыграй(?:те)?|поставь(?:те)?|играй|слушать|послушать|запусти(?:те)?)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val collection = Regex("^(включи|поставь|открой|добавь в|создай)\\s+плейлист\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val continuation = Regex("^(?:продолжи|продолжить|дослушать)\\s+(книгу|подкаст)(?:\\s+(.+))?$", RegexOption.IGNORE_CASE)
    private val part = Regex("^(?:включи |поставь )?([а-я0-9 ]+) (главу|выпуск)$")
    private val ordinal = Regex("^(?:включи |поставь |выбери )?([а-я0-9]+)(?: трек| вариант| песню)?$")
    private val negative = Regex("[-−]\\s*\\d")
    private val spokenNumber = Regex("^(?:номер )?([а-я0-9]+)(?: й| я| ю| ый| ой| ий)?$")
    private val seek = Regex("^(назад|вперед|перейди|перемотай вперед|перемотай назад|перемотай)(?: на)? (.+)$")
    private val crossfade = Regex("^(?:поставь |установи )?кросс ?фейд(?: на)? (.+?)(?: секунд(?:у|ы)?| сек| с)?$")
    private val scale = Regex("^(?:поставь |установи )?масштаб(?: интерфейса)?(?: на)? (.+?)(?: процент(?:ов|а)?)?$")
    private val timer = Regex("^(?:поставь |установи )?таймер(?: сна)?(?: на)? (.+)$")
    private val units = Regex("час(?:а|ов)?|минут(?:у|ы)?|мин|секунд(?:у|ы)?|сек")
    private val protected = Regex("^(?:не |удали|удалить|очист|сброс|подтверж|переключи|скрой|открой|покажи|добавь|запрети|отключи|выключи|измени|проверь|верни|пауза |останови|выйди|пропускай|скачай|установи|кросс ?фейд|таймер|масштаб)")
    private val unsupportedSetting = Regex(
        "^(?:поставь|включи|включить|установи|измени|поменяй|настрой) " +
            "(?:настройк|режим|масштаб|безопасн|громкост|автозапуск|кросс ?фейд|качество|таймер|очист|удал|парол|цвет|фильтр|тему|панель|интерфейс)"
    )
    private val start = setOf("с начала", "сначала", "начни сначала", "включи с начала", "поставь с начала")
    private val reject = VoiceIntent.Refuse("Уточните команду или скажите «Что можно сказать»")
    private val cardinal = listOf(
        "ноль", "один", "два", "три", "четыре", "пять", "шесть", "семь", "восемь", "девять",
        "десять", "одиннадцать", "двенадцать", "тринадцать", "четырнадцать", "пятнадцать",
        "шестнадцать", "семнадцать", "восемнадцать", "девятнадцать"
    ).withIndex().associate { it.value to it.index } + mapOf(
        "одну" to 1, "одна" to 1, "две" to 2, "двадцать" to 20, "тридцать" to 30,
        "сорок" to 40, "пятьдесят" to 50, "шестьдесят" to 60, "семьдесят" to 70,
        "восемьдесят" to 80, "девяносто" to 90, "сто" to 100, "двести" to 200
    )
    private val ordinalNames = listOf(
        "первый", "второй", "третий", "четвертый", "пятый", "шестой", "седьмой", "восьмой", "девятый",
        "десятый", "одиннадцатый", "двенадцатый", "тринадцатый", "четырнадцатый", "пятнадцатый",
        "шестнадцатый", "семнадцатый", "восемнадцатый", "девятнадцатый", "двадцатый"
    )
    private val ordinals = buildMap {
        ordinalNames.forEachIndexed { index, name ->
            put(name, index + 1)
            put(if (name == "третий") "третью" else name.dropLast(2) + "ую", index + 1)
        }
    }

    fun normalize(text: String): String = punctuation.replace(text.lowercase().replace('ё', 'е'), " ").trim()

    fun parse(phrase: String, fromSearch: Boolean = false, choosing: Boolean = false): VoiceIntent {
        if (phrase.length > 512) return reject
        val raw = polite.replace(phrase.trim().trimEnd('!', '?', '.', ','), "").trim()
        val key = normalize(raw)
        if (key.isEmpty()) return reject
        if (choosing) parseChoice(raw, key)?.let { return it }
        VoiceCommands.match(key)?.let { return it }
        find.matchEntire(raw)?.let { return VoiceIntent.Media(VoicePhrase.query(raw), play = false) }
        if (play.matches(raw) && VoicePhrase.of(raw).explicitMedia) return VoiceIntent.Media(raw, play = true)
        parseTitle(raw, key)?.let { return it }
        if (key.startsWith("не ") || key.startsWith("подтверждаю ")) return reject
        parseValue(key, raw)?.let { return it }
        if (protected.containsMatchIn(key) || unsupportedSetting.containsMatchIn(key)) return reject
        val explicit = play.matchEntire(raw)
        val media = if (key.startsWith("слушать ")) explicit?.groupValues?.get(1) ?: raw else raw
        return if (!fromSearch || explicit != null) VoiceIntent.Media(media, play = true)
        else VoiceIntent.Media(VoicePhrase.query(raw), play = false)
    }

    // A provider can return «два», «2» or «2-й». A number by itself is still a music query outside a list.
    private fun parseChoice(raw: String, key: String): VoiceIntent? {
        val word = spokenNumber.matchEntire(key)?.groupValues?.get(1) ?: return null
        val index = ordinalOf(word) ?: number(word) ?: return null
        return if (index > 0 && !negative.containsMatchIn(raw)) VoiceIntent.Select(index) else reject
    }

    private fun parseTitle(raw: String, key: String): VoiceIntent? {
        collection.matchEntire(raw)?.let { m ->
            val action = when (normalize(m.groupValues[1])) {
                "добавь в" -> PlaylistAction.ADD
                "создай" -> PlaylistAction.CREATE
                "открой" -> PlaylistAction.OPEN
                else -> PlaylistAction.PLAY
            }
            return VoiceIntent.Playlist(m.groupValues[2].trim(), action)
        }
        continuation.matchEntire(raw)?.let {
            return VoiceIntent.Spoken(normalize(it.groupValues[1]) == "книгу", it.groupValues[2].trim())
        }
        part.matchEntire(key)?.let {
            if (negative.containsMatchIn(raw)) return reject
            val value = ordinalOf(it.groupValues[1]) ?: return reject
            return VoiceIntent.Spoken(it.groupValues[2] == "главу", part = value)
        }
        return null
    }

    private fun parseValue(key: String, raw: String): VoiceIntent? {
        if (key in start) return VoiceIntent.Seek(0, relative = false)
        if (key == "отключи кроссфейд" || key == "выключи кроссфейд") return VoiceIntent.Crossfade(0)
        ordinal.matchEntire(key)?.let { m ->
            val word = m.groupValues[1]
            if (word in ordinals || word.all { it.isDigit() } && key != word) {
                if (negative.containsMatchIn(raw)) return reject
                val n = ordinalOf(word) ?: return reject
                return VoiceIntent.Select(n)
            }
        }
        val minus = negative.containsMatchIn(raw)
        crossfade.matchEntire(key)?.let {
            val seconds = number(it.groupValues[1])
            return if (!minus && seconds != null && seconds in 0..SettingsRepository.MAX_CROSSFADE_SECONDS) {
                VoiceIntent.Crossfade(seconds)
            } else VoiceIntent.Refuse("Кроссфейд можно установить от 0 до 12 секунд")
        }
        scale.matchEntire(key)?.let {
            val percent = number(it.groupValues[1])
            return if (!minus && percent != null && percent in 50..200) VoiceIntent.Scale(percent)
            else VoiceIntent.Refuse("Назовите масштаб от 50 до 200 процентов")
        }
        timer.matchEntire(key)?.let {
            val seconds = duration(it.groupValues[1]) ?: return reject
            return if (!minus && seconds in 60..86_400 && seconds % 60 == 0) VoiceIntent.Timer(seconds / 60)
            else VoiceIntent.Refuse("Назовите целое число минут от 1 до 1440")
        }
        seek.matchEntire(key)?.let {
            val seconds = duration(it.groupValues[2]) ?: return reject
            val verb = it.groupValues[1]
            if (minus) return reject
            return VoiceIntent.Seek(if (verb.endsWith("назад")) -seconds else seconds, verb.endsWith("назад") || verb.endsWith("вперед"))
        }
        return null
    }

    private fun ordinalOf(word: String): Int? =
        (ordinals[word] ?: word.toIntOrNull())?.takeIf { it in 1..10_000 }

    private fun number(raw: String): Int? {
        raw.toIntOrNull()?.let { return it.takeIf { value -> value in 0..86_400 } }
        var result = 0
        var limit = 1000
        for (word in raw.split(' ')) {
            val next = cardinal[word] ?: return null
            if (next >= limit || next == 0 && result != 0) return null
            limit = when {
                next >= 100 -> 100
                next >= 20 -> 10
                else -> 0
            }
            result += next
        }
        return result
    }

    private fun duration(raw: String): Int? {
        var result = 0L
        var previous = 3601
        val words = mutableListOf<String>()
        for (word in raw.split(' ')) {
            if (!units.matches(word)) {
                words += word
                continue
            }
            val scale = when {
                word.startsWith("час") -> 3600
                word.startsWith("мин") -> 60
                else -> 1
            }
            if (scale >= previous) return null
            val amount = if (words.isEmpty()) 1 else number(words.joinToString(" ")) ?: return null
            result += amount.toLong() * scale
            previous = scale
            words.clear()
        }
        return result.takeIf { words.isEmpty() && it <= 86_400L }?.toInt()
    }
}
