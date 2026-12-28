package com.korenskoy.yandexmusic.domain.model

/** What plays by itself when the app starts. */
enum class StartMusic { OFF, CONTINUE, WAVE }

/** How the app launches when the device boots or wakes from sleep. */
enum class AutoStartMode { OFF, FOREGROUND, BACKGROUND_IDLE, BACKGROUND_PLAY }

/** Which page the app opens on. [LAST] is where it was closed, the car mode included. */
enum class StartPage { LAST, WAVE, CAR }

/** [AUTO] picks the light mode on weak devices, in battery saver and with animations off. */
enum class AnimationMode { AUTO, FULL, MINIMUM }

/** My Wave tuning: legacy settings2 wire names plus Rotor Sessions v2 seeds (Kids & Style). */
enum class WaveDiversity(val wire: String, val seedTag: String? = null, val isKids: Boolean = false) {
    FAVORITE("favorite", "settingDiversity:favorite"),
    DISCOVER("discover", "settingDiversity:discover"),
    POPULAR("popular", "settingDiversity:popular"),
    KIDS("default", "genre:forchildren", isKids = true),
    ANY("default", null)
}

enum class WaveMood(val wire: String) { ACTIVE("active"), FUN("fun"), CALM("calm"), SAD("sad"), ANY("all") }

enum class WaveLanguage(val wire: String) { RUSSIAN("russian"), FOREIGN("not-russian"), NO_WORDS("without-words"), ANY("any") }

/** Music style seed tags verified against Yandex Rotor API. */
enum class WaveStyle(val wire: String, val seedTag: String?) {
    ANY("any", null),
    ROCK("rock", "genre:allrock"),
    RAP("rap", "genre:rap"),
    POP("pop", "genre:pop"),
    ELECTRONIC("electronic", "genre:electronics"),
    RUS_ROCK("rusrock", "genre:rusrock"),
    JAZZ("jazz", "genre:jazz"),
    CLASSICAL("classical", "genre:classicalmusic"),
    METAL("metal", "genre:metal"),
    INDIE("indie", "genre:indie"),
    CHANSON("shanson", "genre:shanson")
}

data class WaveTuning(
    val diversity: WaveDiversity = WaveDiversity.ANY,
    val mood: WaveMood = WaveMood.ANY,
    val language: WaveLanguage = WaveLanguage.ANY,
    val style: WaveStyle = WaveStyle.ANY,
    /** A local selection from liked artists' popular songs. Ordinary preferences stay intact. */
    val favoriteArtistsOnly: Boolean = false
) {
    val isDefault: Boolean
        get() = diversity == WaveDiversity.ANY &&
            mood == WaveMood.ANY &&
            language == WaveLanguage.ANY &&
            style == WaveStyle.ANY && !favoriteArtistsOnly

    val isChildMode: Boolean
        get() = diversity.isKids

    val allowExplicit: Boolean
        get() = !isChildMode

    /** Builds exact Rotor Sessions seed tags for [baseSeed] (`user:onyourwave` or `track:<id>`). */
    fun toRotorSeeds(baseSeed: String = "user:onyourwave", preferredGenres: Set<String> = emptySet()): List<String> = buildList {
        add(baseSeed)
        diversity.seedTag?.let(::add)
        if (mood != WaveMood.ANY) add("settingMoodEnergy:${mood.wire}")
        if (language != WaveLanguage.ANY) add("settingLanguage:${language.wire}")
        style.seedTag?.let(::add)
        val includeGenres = baseSeed == "user:onyourwave" && !isChildMode && style == WaveStyle.ANY
        if (includeGenres && preferredGenres.isNotEmpty()) {
            preferredGenres
                .map { it.trim().lowercase().removePrefix("genre:") }
                .filter { GENRE_TAG_REGEX.matches(it) }
                .distinct()
                .sorted()
                .forEach { add("genre:$it") }
        }
    }.distinct()

    fun toStorageString(): String = listOf(diversity.name, mood.name, language.name, style.name).joinToString("|") +
        if (favoriteArtistsOnly) "|artists" else ""

    companion object {
        private val GENRE_TAG_REGEX = Regex("^[a-z0-9_-]{1,48}$")

        fun fromWire(diversity: String?, mood: String?, language: String?, style: String? = null) = WaveTuning(
            diversity = WaveDiversity.entries.firstOrNull { !it.isKids && it.wire == diversity } ?: WaveDiversity.ANY,
            mood = WaveMood.entries.firstOrNull { it.wire == mood } ?: WaveMood.ANY,
            language = WaveLanguage.entries.firstOrNull { it.wire == language } ?: WaveLanguage.ANY,
            style = WaveStyle.entries.firstOrNull { it.wire == style } ?: WaveStyle.ANY
        )

        fun fromStorageString(raw: String?): WaveTuning? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.split('|')
            if (parts.size < 3) return null
            val div = WaveDiversity.entries.firstOrNull { it.name == parts[0] } ?: WaveDiversity.ANY
            val mood = WaveMood.entries.firstOrNull { it.name == parts[1] } ?: WaveMood.ANY
            val lang = WaveLanguage.entries.firstOrNull { it.name == parts[2] } ?: WaveLanguage.ANY
            val st = parts.getOrNull(3)?.let { s -> WaveStyle.entries.firstOrNull { it.name == s } } ?: WaveStyle.ANY
            return WaveTuning(div, mood, lang, st, favoriteArtistsOnly = parts.getOrNull(4) == "artists")
        }
    }
}
