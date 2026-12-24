package com.korenskoy.yandexmusic.data.repository

import com.korenskoy.yandexmusic.data.dto.AlbumDto
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.dto.SearchBestDto
import com.korenskoy.yandexmusic.data.dto.SearchResponseDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/** Track search, shared by the search screen and voice search in Android Auto. */
@Singleton
class SearchRepository @Inject constructor(
    private val api: YandexMusicApi,
    private val json: Json
) {
    /** Throws on a network error. Lazy lists key items by id, so duplicates from the API are dropped. */
    suspend fun searchTracks(text: String): List<TrackDetailsDto> = search(text).tracks

    /** Music, shows and books with Yandex typo correction and a single suggest fallback. */
    suspend fun search(text: String): SearchResults {
        val trimmed = text.trim()
        val primary = toResults(api.search(text = text, nocorrect = false).result, trimmed)
        if (!primary.isEmpty || trimmed.length < 2) return primary

        val suggestion = suggest(trimmed).suggestions.firstOrNull { !it.equals(trimmed, ignoreCase = true) }
            ?: return primary
        val fallback = runCatching {
            toResults(api.search(text = suggestion, nocorrect = false).result, suggestion)
        }.getOrNull() ?: return primary

        return if (!fallback.isEmpty) {
            fallback.copy(
                correctedQuery = fallback.correctedQuery ?: suggestion,
                originalQuery = trimmed
            )
        } else {
            primary
        }
    }

    /** Prefix autocomplete suggestions for the live search strip. Returns empty on network failure. */
    suspend fun suggest(part: String): SuggestResult {
        val trimmed = part.trim()
        if (trimmed.length < 2) return SuggestResult()
        val dto = runCatching { api.searchSuggest(trimmed).result }.getOrNull() ?: return SuggestResult()
        val suggestions = dto.suggestions
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
        return SuggestResult(
            best = dto.best?.let(::bestOf),
            suggestions = suggestions
        )
    }

    private fun toResults(result: SearchResponseDto?, query: String): SearchResults {
        val tracks = result?.tracks?.results.orEmpty().distinctBy { it.idString }
        val artists = result?.artists?.results.orEmpty().filter { it.idString != null }.distinctBy { it.idString }.take(MAX_ROW)
        // The all-search response puts both podcasts and audiobooks under "podcasts".
        // Keep their row limit independent so ten music results cannot hide a book.
        val music = result?.albums?.results.orEmpty().validAlbums()
        val spoken = result?.podcasts?.results.orEmpty().validAlbums().map {
            if (it.metaType == null) it.copy(metaType = "podcast") else it
        }
        val albums = (music + spoken).distinctBy { it.idString }
        val best = result?.best?.let(::bestOf)
        val corrected = result?.misspellResult?.trim()?.takeIf {
            it.isNotEmpty() && (result.misspellCorrected || !it.equals(query, ignoreCase = true))
        }
        val original = result?.misspellOriginal?.trim()?.takeIf { it.isNotEmpty() }
        return SearchResults(
            best = best,
            tracks = tracks,
            artists = artists,
            albums = albums,
            correctedQuery = corrected,
            originalQuery = if (corrected != null) (original ?: query) else original
        )
    }

    private fun List<AlbumDto>.validAlbums() =
        filterNot { it.idString.isNullOrBlank() }.distinctBy { it.idString }.take(MAX_ROW)

    /** Shows and books open their episode or chapter list, just like an album. */
    private fun bestOf(best: SearchBestDto): Best? {
        val result = best.result ?: return null
        return runCatching {
            when (best.type) {
                "track" -> json.decodeFromJsonElement(TrackDetailsDto.serializer(), result).takeIf { it.idString.isNotEmpty() }?.let(Best::Track)
                "artist" -> json.decodeFromJsonElement(ArtistDto.serializer(), result).takeIf { it.idString != null }?.let(Best::Artist)
                "album", "podcast", "audiobook" -> json.decodeFromJsonElement(AlbumDto.serializer(), result)
                    .takeUnless { it.idString.isNullOrBlank() }
                    ?.let { album -> Best.Album(album.copy(type = album.type ?: best.type)) }
                else -> null
            }
        }.getOrNull()
    }

    sealed interface Best {
        data class Track(val track: TrackDetailsDto) : Best
        data class Artist(val artist: ArtistDto) : Best
        data class Album(val album: AlbumDto) : Best
    }

    data class SuggestResult(
        val best: Best? = null,
        val suggestions: List<String> = emptyList()
    )

    data class SearchResults(
        val best: Best? = null,
        val tracks: List<TrackDetailsDto> = emptyList(),
        val artists: List<ArtistDto> = emptyList(),
        val albums: List<AlbumDto> = emptyList(),
        val correctedQuery: String? = null,
        val originalQuery: String? = null
    ) {
        val isEmpty: Boolean
            get() = best == null && tracks.isEmpty() && artists.isEmpty() && albums.isEmpty()
    }

    private companion object {
        const val MAX_ROW = 10
    }
}
