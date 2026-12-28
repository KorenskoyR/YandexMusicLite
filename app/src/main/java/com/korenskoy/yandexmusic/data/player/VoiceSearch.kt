package com.korenskoy.yandexmusic.data.player

import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.repository.CatalogRepository
import com.korenskoy.yandexmusic.data.repository.RadioRepository
import com.korenskoy.yandexmusic.data.repository.SearchRepository
import com.korenskoy.yandexmusic.domain.model.RadioStation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What to play for a spoken phrase — the car's microphone, Android Auto and the assistant ("play … on Yandex
 * Music Lite") all ask the same way. A named station plays that station; otherwise the search's best result
 * decides: a track plays first with the other found tracks after it, an artist plays their popular tracks, an
 * album plays the album.
 */
@Singleton
class VoiceSearch @Inject constructor(
    private val search: SearchRepository,
    private val catalog: CatalogRepository,
    private val radio: RadioRepository
) {
    sealed interface Pick {
        /** [query] is what was searched for, the phrase without "включи" and the like. */
        val query: String

        data class Station(override val query: String, val station: RadioStation) : Pick
        data class Tracks(override val query: String, val tracks: List<TrackDetailsDto>) : Pick
        data class Nothing(override val query: String) : Pick
        /** What lies on the device ("включи с флешки", "включи скачанное"): it plays without the network. */
        data class Offline(override val query: String, val target: VoicePhrase.Offline) : Pick
        data class Wave(override val query: String) : Pick
        data class Liked(override val query: String) : Pick
    }

    /** Throws on a network error, so the caller can tell "nothing found" from "no connection". */
    suspend fun pick(phrase: String, allowCatalogue: Boolean = true): Pick {
        val trimmed = phrase.trim()
        VoicePhrase.offline(phrase)?.let { return Pick.Offline(trimmed, it) }
        if (VoicePhrase.wave(phrase)) return Pick.Wave(trimmed)
        if (VoicePhrase.liked(phrase)) return Pick.Liked(trimmed)
        val spoken = VoicePhrase.of(phrase)
        val query = spoken.query
        if (query.isBlank()) {
            // Just "включи радио": resume last station if known, otherwise the first built-in
            val station = if (spoken.wantsRadio) {
                val stations = radio.getBuiltinStations()
                val lastId = radio.lastStationId.first()
                stations.firstOrNull { it.id == lastId } ?: stations.firstOrNull()
            } else {
                null
            }
            return if (station != null) Pick.Station(trimmed, station) else Pick.Nothing(trimmed)
        }
        if (!spoken.explicitMedia) {
            VoicePhrase.station(query, spoken.wantsRadio, radio.getBuiltinStations())?.let { return Pick.Station(query, it) }
        }
        if (!allowCatalogue || spoken.wantsRadio) return Pick.Nothing(query)
        val found = search.search(query)
        val tracks = when (val best = found.best) {
            is SearchRepository.Best.Track -> (listOf(best.track) + found.tracks).distinctBy { it.idString }
            is SearchRepository.Best.Artist -> best.artist.idString
                ?.let { id -> safeCatalog { catalog.artist(id).popularTracks } }
                ?.takeIf { it.isNotEmpty() } ?: found.tracks
            is SearchRepository.Best.Album -> best.album.idString
                ?.let { id -> safeCatalog { catalog.album(id).tracks } }
                ?.takeIf { it.isNotEmpty() } ?: found.tracks
            null -> found.tracks
        }.filter { !it.isRadio && it.idString.isNotEmpty() }
        return if (tracks.isEmpty()) Pick.Nothing(query) else Pick.Tracks(query, tracks)
    }

    private suspend fun <T> safeCatalog(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
        null
    }
}

/** A spoken phrase made into a search: the words of asking dropped. Pure; unit-tested. */
object VoicePhrase {
    data class Spoken(val query: String, val wantsRadio: Boolean, val explicitMedia: Boolean = false)

    /** "включи", "поставь пожалуйста", "найди мне песню" … at the start; "пожалуйста" at the end. */
    private val asking = Regex(
        "^(?:(?:пожалуйста|алиса|окей|ок|слушай|давай|включи(?:те)?|включить|поставь(?:те)?|поставить|найди(?:те)?|найти|поищи|поиск|" +
            "сыграй(?:те)?|играй|запусти(?:те)?|хочу|послушать|послушаем)[\\s,]+)+",
        RegexOption.IGNORE_CASE
    )
    private val explicitMedia = Regex("^(?:песню|трек|альбом)\\s+", RegexOption.IGNORE_CASE)
    private val what = Regex("^(?:(?:мне|нам|песню|песни|трек|треки|музыку|альбом|исполнителя|группу|группы)\\s+)+", RegexOption.IGNORE_CASE)
    private val radioWords = Regex("^(?:(?:радио|радиостанцию|станцию)(?:\\s+|$))+", RegexOption.IGNORE_CASE)
    private val trailing = Regex("[\\s,]+пожалуйста$", RegexOption.IGNORE_CASE)

    private fun stripAsking(phrase: String): String {
        var text = phrase.trim().trimEnd('.', '!', '?', ',').trim()
        text = trailing.replace(text, "")
        return asking.replace(text, "")
    }

    fun of(phrase: String): Spoken {
        var text = stripAsking(phrase)
        val askedForMedia = explicitMedia.containsMatchIn(text)
        text = what.replace(text, "").trim()
        if (askedForMedia) return Spoken(text.ifEmpty { phrase.trim() }, wantsRadio = false, explicitMedia = true)
        val wantsRadio = radioWords.containsMatchIn(text)
        text = radioWords.replace(text, "").trim()
        return Spoken(text.ifEmpty { if (wantsRadio) "" else phrase.trim() }, wantsRadio)
    }

    private val wavePhrases = setOf("моя волна", "мою волну", "волну", "волны", "волна")
    private val likedPhrases = setOf("любимое", "любимые", "мне нравится", "любимые треки", "мои любимые", "любимую музыку", "избранное")

    fun wave(phrase: String): Boolean {
        val text = stripAsking(phrase)
        if (explicitMedia.containsMatchIn(text)) return false
        return normalize(text) in wavePhrases
    }

    fun liked(phrase: String): Boolean {
        val text = stripAsking(phrase)
        if (explicitMedia.containsMatchIn(text)) return false
        return normalize(text) in likedPhrases
    }

    /** What lies on the device, asked for by where it lies. */
    enum class Offline { DOWNLOADED, DEVICE, PHONE, SD, FLASH }

    private val offlinePhrases: Map<Offline, Set<String>> = mapOf(
        Offline.FLASH to setOf("с флешки", "с флэшки", "флешку", "флэшку", "флешка", "с usb", "с юсб", "с юэсби", "с накопителя", "из флешки"),
        Offline.SD to setOf("с карты", "с карты памяти", "с sd карты", "с sd", "с сд карты", "с сд", "с карточки", "с флеш карты", "с флешкарты"),
        Offline.PHONE to setOf("с телефона", "из телефона", "с памяти телефона", "из памяти телефона", "на телефоне"),
        Offline.DEVICE to setOf("с устройства", "на устройстве", "свою музыку", "мою музыку с устройства", "с магнитолы"),
        Offline.DOWNLOADED to setOf("скачанное", "скачанные", "скачанные треки", "скачанную", "скачанную музыку", "загруженное", "загруженные", "офлайн", "без интернета")
    )

    /**
     * "включи музыку с флешки", "поставь скачанное": the device's own music, never a search (a song called
     * "Флешка" would still be found by "включи песню флешка" — the word "песню" makes it a search).
     */
    fun offline(phrase: String): Offline? {
        var text = phrase.trim().trimEnd('.', '!', '?', ',').trim()
        text = trailing.replace(text, "")
        text = asking.replace(text, "")
        if (Regex("^(?:песню|трек|альбом)\\s", RegexOption.IGNORE_CASE).containsMatchIn(text)) return null
        text = what.replace(text, "")
        val said = normalize(text)
        return offlinePhrases.entries.firstOrNull { (_, words) -> said in words }?.key
    }

    /** The search text alone: for the search page's field. */
    fun query(phrase: String): String = of(phrase).query.ifBlank { phrase.trim() }

    private val stationAliases: Map<String, Set<String>> = mapOf(
        "record" to setOf("рекорд", "радио рекорд"),
        "maximum" to setOf("максимум", "радио максимум"),
        "radio_jazz" to setOf("джаз", "радио джаз"),
        "relax_fm" to setOf("релакс фм", "релакс эфэм", "радио релакс"),
        "dfm" to setOf("дфм", "ди фм", "диэфэм", "ди эф эм"),
        "like_fm" to setOf("лайк фм", "лайк эфэм"),
        "rock_fm" to setOf("рок фм", "рок эфэм"),
        "energy" to setOf("энерджи", "энэрджи", "энергия", "нрж", "nrj", "energy"),
        "monte_carlo" to setOf("монте карло", "радио монте карло"),
        "comedy_radio" to setOf("камеди радио", "комеди радио", "камеди", "комеди"),
        "business_fm" to setOf("бизнес фм", "бизнес эфэм"),
        "radio_ultra" to setOf("ультра", "радио ультра"),
        "studio_21" to setOf("студио 21", "студия 21"),
        "detskoe_radio" to setOf("детское радио", "дети фм", "дети эфэм", "радио для детей")
    )

    private val shortRadioAliases: Map<String, Set<String>> = mapOf(
        "relax_fm" to setOf("релакс"),
        "like_fm" to setOf("лайк"),
        "business_fm" to setOf("бизнес"),
        "studio_21" to setOf("студио", "студия"),
        "detskoe_radio" to setOf("детское", "для детей", "дети")
    )

    private val directAliases: Set<String> = setOf(
        "радио рекорд", "радио максимум", "радио джаз", "радио релакс", "радио монте карло",
        "радио ультра", "камеди радио", "комеди радио", "релакс фм", "релакс эфэм",
        "лайк фм", "лайк эфэм", "рок фм", "рок эфэм", "бизнес фм", "бизнес эфэм",
        "дфм", "ди фм", "диэфэм", "ди эф эм", "энерджи", "энэрджи", "нрж", "nrj",
        "монте карло", "студио 21", "студия 21", "рекорд", "максимум",
        "детское радио", "дети фм", "дети эфэм", "радио для детей"
    )

    /**
     * The station a phrase names. Asked for a station ("включи радио Европа Плюс"), a part of its name or Russian
     * alias is enough; exact matches win over substrings (so "радио рок" picks "Радио Рок" over "Русский Рок").
     * Without the word "радио", only its whole name or an unambiguous alias matches, so "включи рок" stays a search.
     */
    fun station(query: String, wantsRadio: Boolean, stations: List<RadioStation>): RadioStation? {
        val whole = normalize(query)
        if (whole.isEmpty()) return null
        stations.firstOrNull { normalize(it.name) == whole }?.let { return it }
        if (whole in directAliases) {
            stations.firstOrNull { whole in stationAliases[it.id].orEmpty() }?.let { return it }
        }
        if (!wantsRadio) return null
        // "радио Европа": a part of the name, the word "радио" aside ("Новое Радио" counts as "новое" only here)
        val part = withoutRadio(whole)
        if (part.isEmpty()) return null
        stations.firstOrNull { withoutRadio(normalize(it.name)) == part }?.let { return it }
        stations.firstOrNull {
            part in stationAliases[it.id].orEmpty() || part in shortRadioAliases[it.id].orEmpty()
        }?.let { return it }
        return stations.singleOrNull { withoutRadio(normalize(it.name)).contains(part) }
    }

    private fun normalize(text: String): String =
        text.lowercase().replace('ё', 'е').replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    private fun withoutRadio(text: String): String =
        text.split(' ').filter { it != "радио" && it != "radio" }.joinToString(" ")
}
