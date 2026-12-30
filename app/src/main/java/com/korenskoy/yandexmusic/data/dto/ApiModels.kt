package com.korenskoy.yandexmusic.data.dto

import android.os.Build
import com.korenskoy.yandexmusic.data.network.TimeSync
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Locale
import java.util.TimeZone

@Serializable
data class ResponseWrapper<T>(
    @SerialName("invocationInfo") val invocationInfo: InvocationInfoDto? = null,
    @SerialName("error") val error: ErrorDto? = null,
    @SerialName("result") val result: T? = null
)

@Serializable
data class InvocationInfoDto(
    @SerialName("req-id") val reqId: String? = null,
    @SerialName("hostname") val hostname: String? = null
)

@Serializable
data class ErrorDto(
    @SerialName("name") val name: String = "",
    @SerialName("message") val message: String = ""
)

@Serializable
data class AccountStatusResponseDto(
    @SerialName("account") val account: AccountDto? = null,
    @SerialName("uid") val directUid: JsonElement? = null,
    @SerialName("default_avatar_id") val defaultAvatarId: String? = null,
    @SerialName("plus") val plus: PlusInfoDto? = null,
    @SerialName("subscription") val subscription: SubscriptionDto? = null
) {
    /** Result of evaluating Yandex Plus status and expiry from `/account/status`. */
    fun resolvePlusStatus(nowMs: Long = TimeSync.currentTimeMillis()): PlusStatusResult {
        val autoExpires = (subscription?.autoRenewable.orEmpty() + subscription?.familyAutoRenewable.orEmpty())
            .filter { it.finished != true }
            .mapNotNull { entry ->
                val raw = entry.expires
                if (raw.isNullOrBlank()) null else parseIsoMillis(raw)
            }
        val activeAutoUnbounded = (subscription?.autoRenewable.orEmpty() + subscription?.familyAutoRenewable.orEmpty())
            .any { it.finished == false && it.expires.isNullOrBlank() }
        val nonAutoEnd = subscription?.nonAutoRenewable?.end?.let(::parseIsoMillis)
        val remainderDays = subscription?.nonAutoRenewableRemainder?.days ?: 0

        val validAutoExpires = autoExpires.filter { it > nowMs }
        val hasActiveSub = activeAutoUnbounded || validAutoExpires.isNotEmpty() || (nonAutoEnd != null && nonAutoEnd > nowMs) || remainderDays > 0
        val activePlus = (plus?.hasPlus == true) || hasActiveSub
        // Identity alone, an empty object or a transient partial response cannot revoke a prior grant.
        val known = activePlus || plus?.hasPlus == false
        val expiresAt = (validAutoExpires + listOfNotNull(nonAutoEnd?.takeIf { it > nowMs })).maxOrNull()
        return PlusStatusResult(known = known, hasPlus = activePlus, expiresAtMs = expiresAt)
    }

    val hasPlus: Boolean
        get() = resolvePlusStatus().hasPlus

    /** A positive subscription detail or an explicit Plus flag, independent of account metadata. */
    val plusKnown: Boolean
        get() = resolvePlusStatus().known

    val uidLong: Long?
        get() = account?.uidLong ?: (directUid as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
    val uidString: String
        get() = account?.uidString?.takeIf { it.isNotEmpty() } ?: when (directUid) {
            is JsonPrimitive -> directUid.contentOrNull.orEmpty()
            null -> ""
            else -> directUid.toString()
        }
    val displayUserName: String
        get() = account?.displayUserName ?: if (uidString.isNotEmpty()) "UID: $uidString" else "Яндекс Аккаунт"

    val avatarUrl: String?
        get() = account?.avatarUrl ?: defaultAvatarId?.takeIf { it.isNotBlank() && it != "0/0-0" }?.let {
            "https://avatars.yandex.net/get-yapic/$it/islands-200"
        }
}

@Serializable
data class AccountDto(
    @SerialName("uid") val uid: JsonElement? = null,
    @SerialName("login") val login: String? = null,
    @SerialName("fullName") val fullName: String? = null,
    @SerialName("displayName") val displayName: String? = null,
    @SerialName("firstName") val firstName: String? = null,
    @SerialName("secondName") val secondName: String? = null,
    @SerialName("default_avatar_id") val defaultAvatarId: String? = null,
    @SerialName("defaultAvatarId") val defaultAvatarIdCamel: String? = null,
    @SerialName("avatarUrl") val directAvatarUrl: String? = null
) {
    val uidLong: Long?
        get() = (uid as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
    val uidString: String
        get() = when (uid) {
            is JsonPrimitive -> uid.contentOrNull.orEmpty()
            null -> ""
            else -> uid.toString()
        }
    val displayUserName: String
        get() {
            if (!displayName.isNullOrBlank()) return displayName
            if (!fullName.isNullOrBlank()) return fullName
            val combinedName = listOfNotNull(firstName, secondName).joinToString(" ").trim()
            if (combinedName.isNotBlank()) return combinedName
            if (!login.isNullOrBlank()) return login
            return if (uidString.isNotEmpty()) "UID: $uidString" else "Яндекс Аккаунт"
        }

    val avatarId: String?
        get() = defaultAvatarId?.takeIf { it.isNotBlank() && it != "0/0-0" }
            ?: defaultAvatarIdCamel?.takeIf { it.isNotBlank() && it != "0/0-0" }

    val avatarUrl: String?
        get() = directAvatarUrl?.takeIf { it.isNotBlank() }
            ?: avatarId?.let { "https://avatars.yandex.net/get-yapic/$it/islands-200" }
}

@Serializable
data class YandexLoginInfoDto(
    @SerialName("id") val id: String? = null,
    @SerialName("login") val login: String? = null,
    @SerialName("display_name") val displayName: String? = null,
    @SerialName("real_name") val realName: String? = null,
    @SerialName("first_name") val firstName: String? = null,
    @SerialName("last_name") val lastName: String? = null,
    @SerialName("default_avatar_id") val defaultAvatarId: String? = null,
    @SerialName("is_avatar_empty") val isAvatarEmpty: Boolean? = null
) {
    val avatarUrl: String?
        get() = if (isAvatarEmpty != true && !defaultAvatarId.isNullOrBlank() && defaultAvatarId != "0/0-0") {
            "https://avatars.yandex.net/get-yapic/$defaultAvatarId/islands-200"
        } else null
}

@Serializable
data class TrackDetailsDto(
    @SerialName("id") val id: JsonElement,
    @SerialName("title") val title: String? = null,
    @SerialName("artists") val artists: List<ArtistDto> = emptyList(),
    @SerialName("coverUri") val coverUri: String? = null,
    @SerialName("durationMs") val durationMs: Long? = null,
    @Transient val isRadio: Boolean = false,
    @SerialName("albums") val albums: List<TrackAlbumDto> = emptyList(),
    @SerialName("r128") val r128: R128Dto? = null,
    @SerialName("contentWarning") val contentWarning: String? = null,
    /** False: the service has no stream of this track (taken out of the catalogue); null when it did not say. */
    @SerialName("available") val available: Boolean? = null,
    /** A file of the user's own music (content://); kept with the session, so it plays again after a restart. */
    @SerialName("localUri") val localUri: String? = null,
    /** Whether the open "supplement" method has the words of the track; null when the server did not say. */
    @SerialName("lyricsAvailable") val lyricsAvailable: Boolean? = null,
    /** The newer words, only behind a signed method this app does not use: read, never relied on. */
    @SerialName("lyricsInfo") val lyricsInfo: LyricsInfoDto? = null,
    /** Canonical track id shared across single/album/deluxe/compilation releases. */
    @SerialName("realId") val realId: String? = null,
    @SerialName("type") val type: String? = null
) {
    /**
     * The words can be had (true), cannot (false), the server did not say (null: ask). Only [lyricsAvailable]
     * tells it: on 100 chart tracks it matched "supplement" every time, while lyricsInfo said "yes" for 74
     * tracks whose words that method does not give.
     */
    val hasLyrics: Boolean?
        get() = lyricsAvailable

    /** The user's own music on the device, not a track of the service: no likes, no wave, nothing sent anywhere. */
    val isLocal: Boolean
        get() = localUri != null || idString.startsWith("local_")

    /** Marked 18+ by the service. */
    val isExplicit: Boolean
        get() = contentWarning.equals("explicit", ignoreCase = true)

    val idString: String
        get() = if (id is JsonPrimitive) id.contentOrNull.orEmpty() else id.toString()

    /** Playlist edits address a track by the id + album pair. */
    val albumId: String?
        get() = (albums.firstOrNull()?.id as? JsonPrimitive)?.contentOrNull

    /** The shelf groups by parent. A heart belongs only to the selected part. */
    val albumKey: String?
        get() = albumId?.takeIf { it.isNotBlank() }?.let { "album:$it" }

    val likeKey: String
        get() = if (isSpoken) "part:${albumId.orEmpty()}:$idString" else idString

    val isSpoken: Boolean
        get() = spokenKind != AlbumKind.MUSIC

    val spokenKind: AlbumKind
        get() = albumKind(albums.firstOrNull()?.type ?: type, albums.firstOrNull()?.metaType)

    fun spokenAlbum(): AlbumDto? {
        val parent = albums.firstOrNull() ?: return null
        if (albumId.isNullOrBlank() || spokenKind == AlbumKind.MUSIC) return null
        return AlbumDto(
            id = parent.id, title = parent.title ?: title, coverUri = parent.coverUri ?: coverUri,
            artists = artists, type = if (spokenKind == AlbumKind.BOOK) "audiobook" else "podcast",
            metaType = "podcast", trackCount = parent.trackCount ?: 0
        )
    }
}

/** A track's credits: lines like "Исполнитель — Кино", "Использование ИИ — Трек полностью создан с использованием ИИ". */
@Serializable
data class LyricsInfoDto(
    @SerialName("hasAvailableTextLyrics") val hasAvailableTextLyrics: Boolean? = null,
    @SerialName("hasAvailableSyncLyrics") val hasAvailableSyncLyrics: Boolean? = null
)

/** The signed "tracks/{id}/lyrics" answer: gives a download URL for LRC or TEXT. */
@Serializable
data class LyricsDownloadDto(
    @SerialName("downloadUrl") val downloadUrl: String? = null
)

/** "tracks/{id}/supplement": the words of a track, open to any signed-in client. */
@Serializable
data class TrackSupplementDto(
    @SerialName("lyrics") val lyrics: SupplementLyricsDto? = null
)

@Serializable
data class SupplementLyricsDto(
    @SerialName("fullLyrics") val fullLyrics: String? = null,
    @SerialName("hasRights") val hasRights: Boolean? = null,
    @SerialName("textLanguage") val textLanguage: String? = null
)

@Serializable
data class TrackCreditsDto(
    @SerialName("credits") val credits: List<CreditDto> = emptyList()
)

@Serializable
data class CreditDto(
    @SerialName("title") val title: String? = null,
    @SerialName("value") val value: String? = null
)

/** Loudness measured by the service (EBU R128): integrated loudness in LUFS and true peak in dBTP. */
@Serializable
data class R128Dto(
    @SerialName("i") val integrated: Double? = null,
    @SerialName("tp") val truePeak: Double? = null
)

@Serializable
data class TrackAlbumDto(
    @SerialName("id") val id: JsonElement? = null,
    @SerialName("title") val title: String? = null,
    @SerialName("type") val type: String? = null,
    @SerialName("metaType") val metaType: String? = null,
    @SerialName("coverUri") val coverUri: String? = null,
    @SerialName("trackCount") val trackCount: Int? = null,
    @SerialName("trackPosition") val trackPosition: AlbumPositionDto? = null
)

@Serializable
data class AlbumPositionDto(
    @SerialName("volume") val volume: Int = 1,
    @SerialName("index") val index: Int? = null
)

/** A user's playlist from `users/{uid}/playlists/list` (without tracks) or `playlists/{kind}` (with tracks). */
@Serializable
data class UserPlaylistDto(
    @SerialName("uid") val uid: JsonElement? = null,
    @SerialName("kind") val kind: JsonElement? = null,
    @SerialName("title") val title: String? = null,
    @SerialName("trackCount") val trackCount: Int = 0,
    @SerialName("revision") val revision: Int = 0,
    @SerialName("cover") val cover: PlaylistCoverDto? = null,
    @SerialName("ogImage") val ogImage: String? = null,
    @SerialName("visibility") val visibility: String? = null,
    @SerialName("tracks") val tracks: List<PlaylistTrackDto> = emptyList()
) {
    val isPublic: Boolean
        get() = visibility == "public"

    val kindString: String
        get() = (kind as? JsonPrimitive)?.contentOrNull.orEmpty()

    /** Whose playlist this is, as the server said; null for lists cached before 1.11. */
    val ownerUid: String?
        get() = (uid as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() && it != "0" }

    /** Cover template ("avatars.yandex.net/...%%"): the custom/first-track cover, else the mosaic's first tile. */
    val coverUri: String?
        get() = cover?.uri ?: cover?.itemsUri?.firstOrNull() ?: ogImage
}

@Serializable
data class PlaylistCoverDto(
    @SerialName("uri") val uri: String? = null,
    @SerialName("itemsUri") val itemsUri: List<String> = emptyList()
)

@Serializable
data class ChartPositionDto(
    @SerialName("position") val position: Int? = null,
    @SerialName("progress") val progress: String? = null,
    @SerialName("shift") val shift: Int? = null
)

@Serializable
data class ChartInfoResponseDto(
    @SerialName("chart") val chart: UserPlaylistDto? = null
)

@Serializable
data class PlaylistTrackDto(
    @SerialName("id") val id: JsonElement? = null,
    @SerialName("albumId") val albumId: JsonElement? = null,
    @SerialName("track") val track: TrackDetailsDto? = null,
    @SerialName("chart") val chart: ChartPositionDto? = null
) {
    val trackId: String?
        get() = track?.idString ?: (id as? JsonPrimitive)?.contentOrNull

    val albumIdString: String?
        get() = (albumId as? JsonPrimitive)?.contentOrNull ?: track?.albumId
}

@Serializable
data class ArtistDto(
    @SerialName("id") val id: JsonElement? = null,
    @SerialName("name") val name: String? = null,
    @SerialName("cover") val cover: PlaylistCoverDto? = null,
    @SerialName("ogImage") val ogImage: String? = null
) {
    val idString: String?
        get() = (id as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() && it != "0" }

    val coverUri: String?
        get() = cover?.uri ?: ogImage
}

enum class AlbumKind { MUSIC, PODCAST, BOOK }

/** Both books and shows carry metaType=podcast. The specific type wins. */
private fun albumKind(type: String?, metaType: String?): AlbumKind = when {
    type == "audiobook" -> AlbumKind.BOOK
    type == "podcast" || type == "podcast-episode" || metaType == "podcast" -> AlbumKind.PODCAST
    else -> AlbumKind.MUSIC
}

/** An album page: `albums/{id}/with-tracks` (tracks in volumes, i.e. discs), or an album in a list. */
@Serializable
data class AlbumDto(
    @SerialName("id") val id: JsonElement? = null,
    @SerialName("title") val title: String? = null,
    @SerialName("coverUri") val coverUri: String? = null,
    @SerialName("year") val year: Int? = null,
    @SerialName("trackCount") val trackCount: Int = 0,
    @SerialName("artists") val artists: List<ArtistDto> = emptyList(),
    @SerialName("volumes") val volumes: List<List<TrackDetailsDto>> = emptyList(),
    @SerialName("type") val type: String? = null,
    @SerialName("metaType") val metaType: String? = null
) {
    val kind: AlbumKind
        get() = albumKind(type, metaType)

    val likeKey: String?
        get() = idString?.let { "album:$it" }

    val idString: String?
        get() = (id as? JsonPrimitive)?.contentOrNull

    val tracks: List<TrackDetailsDto>
        get() = volumes.flatten()
}

/** `users/{uid}/likes/albums`: an album in the collection; [album] only with `rich=true`. */
@Serializable
data class LikedAlbumDto(
    @SerialName("id") val id: JsonElement? = null,
    @SerialName("timestamp") val timestamp: String? = null,
    @SerialName("album") val album: AlbumDto? = null
) {
    val idString: String?
        get() = (id as? JsonPrimitive)?.contentOrNull ?: album?.idString
}

/** `users/{uid}/likes/playlists`: someone else's playlist saved to the collection. */
@Serializable
data class LikedPlaylistDto(
    @SerialName("timestamp") val timestamp: String? = null,
    @SerialName("playlist") val playlist: UserPlaylistDto? = null
)

/** `artists/{id}/brief-info`: the artist, popular tracks and albums. */
@Serializable
data class ArtistBriefDto(
    @SerialName("artist") val artist: ArtistDto? = null,
    @SerialName("popularTracks") val popularTracks: List<TrackDetailsDto> = emptyList(),
    @SerialName("albums") val albums: List<AlbumDto> = emptyList()
)

@Serializable
data class TracksResponseDto(
    @SerialName("library") val library: LibraryDto? = null,
    @SerialName("tracks") val directTracks: List<LibraryTrackDto> = emptyList(),
    @SerialName("uid") val uid: JsonElement? = null,
    @SerialName("revision") val revision: Int? = null
) {
    val allTracks: List<LibraryTrackDto>
        get() = library?.tracks?.takeIf { it.isNotEmpty() } ?: directTracks
}

@Serializable
data class LibraryDto(
    @SerialName("uid") val uid: JsonElement? = null,
    @SerialName("revision") val revision: Int? = null,
    @SerialName("tracks") val tracks: List<LibraryTrackDto> = emptyList()
)

@Serializable
data class LibraryTrackDto(
    @SerialName("id") val id: JsonElement? = null,
    @SerialName("trackId") val trackId: JsonElement? = null,
    @SerialName("albumId") val albumId: JsonElement? = null,
    @SerialName("timestamp") val timestamp: String? = null,
    @SerialName("track") val track: TrackDetailsDto? = null
) {
    val idString: String
        get() {
            if (track != null) return track.idString
            val element = id ?: trackId
            return when (element) {
                is JsonPrimitive -> element.contentOrNull.orEmpty()
                null -> ""
                else -> element.toString().trim('"')
            }
        }
}

@Serializable
data class DownloadInfoResponseDto(
    @SerialName("codec") val codec: String = "",
    @SerialName("bitrateInKbps") val bitrateInKbps: Int = 0,
    @SerialName("gain") val gain: Boolean = false,
    @SerialName("preview") val preview: Boolean = false,
    @SerialName("downloadInfoUrl") val downloadInfoUrl: String = "",
    @SerialName("direct") val direct: Boolean = false
)

@Serializable
data class SearchResponseDto(
    /** What the service thinks was meant: a track, an artist, an album… */
    @SerialName("best") val best: SearchBestDto? = null,
    @SerialName("tracks") val tracks: SearchTracksResultDto? = null,
    @SerialName("artists") val artists: SearchArtistsResultDto? = null,
    @SerialName("albums") val albums: SearchAlbumsResultDto? = null,
    @SerialName("podcasts") val podcasts: SearchAlbumsResultDto? = null,
    @SerialName("misspellResult") val misspellResult: String? = null,
    @SerialName("misspellOriginal") val misspellOriginal: String? = null,
    @SerialName("misspellCorrected") val misspellCorrected: Boolean = false
)

@Serializable
data class SearchSuggestResponseDto(
    @SerialName("best") val best: SearchBestDto? = null,
    @SerialName("suggestions") val suggestions: List<String> = emptyList()
)

@Serializable
data class GenreDto(
    @SerialName("id") val id: String = "",
    @SerialName("title") val title: String? = null,
    @SerialName("titles") val titles: Map<String, GenreTitleDto> = emptyMap(),
    @SerialName("subGenres") val subGenres: List<GenreDto> = emptyList()
) {
    fun localizedTitle(): String =
        titles["ru"]?.title?.takeIf { it.isNotBlank() }
            ?: title?.takeIf { it.isNotBlank() }
            ?: titles.values.firstOrNull()?.title.orEmpty()
}

@Serializable
data class GenreTitleDto(
    @SerialName("title") val title: String? = null,
    @SerialName("fullTitle") val fullTitle: String? = null
)

@Serializable
data class SimilarArtistsResponseDto(
    @SerialName("artist") val artist: ArtistDto? = null,
    @SerialName("similarArtists") val similarArtists: List<ArtistDto> = emptyList()
)

/** The best result of a search: [type] tells what [result] is ("track", "artist", "album", …). */
@Serializable
data class SearchBestDto(
    @SerialName("type") val type: String? = null,
    @SerialName("result") val result: JsonElement? = null
)

@Serializable
data class SearchArtistsResultDto(
    @SerialName("results") val results: List<ArtistDto> = emptyList()
)

@Serializable
data class SearchAlbumsResultDto(
    @SerialName("results") val results: List<AlbumDto> = emptyList()
)

@Serializable
data class SearchTracksResultDto(
    @SerialName("results") val results: List<TrackDetailsDto> = emptyList()
)

@Serializable
data class RotorStationTracksResponseDto(
    @SerialName("radioIsAvailable") val radioIsAvailable: Boolean? = null,
    @SerialName("sequence") val sequence: List<RotorSequenceItemDto> = emptyList(),
    @SerialName("batchId") val batchId: String? = null
)

@Serializable
data class RotorStationInfoDto(
    @SerialName("settings2") val settings2: RotorSettingsDto? = null
)

@Serializable
data class RotorSettingsDto(
    @SerialName("diversity") val diversity: String? = null,
    @SerialName("moodEnergy") val moodEnergy: String? = null,
    @SerialName("language") val language: String? = null
)

@Serializable
data class RotorSequenceItemDto(
    @SerialName("track") val track: TrackDetailsDto? = null,
    @SerialName("liked") val liked: Boolean? = null
)

@Serializable
data class RotorSessionNewRequest(
    @SerialName("seeds") val seeds: List<String>,
    @SerialName("queue") val queue: List<String> = emptyList(),
    // This request flag must be sent on the wire even with encodeDefaults disabled.
    @SerialName("includeTracksInResponse") val includeTracksInResponse: Boolean,
    @SerialName("includeWaveModel") val includeWaveModel: Boolean = false,
    @SerialName("interactive") val interactive: Boolean = true,
    @SerialName("child") val child: Boolean = false,
    @SerialName("allowExplicit") val allowExplicit: Boolean = true
)

@Serializable
data class RotorSessionTracksRequest(
    @SerialName("queue") val queue: List<String> = emptyList()
)

@Serializable
data class RotorSessionFeedbackEvent(
    @SerialName("type") val type: String,
    @SerialName("timestamp") val timestamp: String,
    @SerialName("trackId") val trackId: String? = null,
    @SerialName("totalPlayedSeconds") val totalPlayedSeconds: Double? = null
)

@Serializable
data class RotorSessionFeedbackRequest(
    @SerialName("event") val event: RotorSessionFeedbackEvent,
    @SerialName("batchId") val batchId: String? = null,
    @SerialName("from") val from: String? = null
)

@Serializable
data class RotorSessionResponseDto(
    @SerialName("radioSessionId") val radioSessionId: String? = null,
    @SerialName("batchId") val batchId: String? = null,
    @SerialName("sequence") val sequence: List<RotorSequenceItemDto> = emptyList(),
    @SerialName("terminated") val terminated: Boolean = false,
    @SerialName("unknownSession") val unknownSession: Boolean = false
)

@Serializable
data class PlusInfoDto(
    @SerialName("hasPlus") val hasPlus: Boolean? = null,
    @SerialName("isTutorialCompleted") val isTutorialCompleted: Boolean = false
)

data class PlusStatusResult(
    val known: Boolean,
    val hasPlus: Boolean,
    val expiresAtMs: Long?
)

@Serializable
data class SubscriptionDto(
    @SerialName("autoRenewable") val autoRenewable: List<AutoRenewableDto> = emptyList(),
    @SerialName("familyAutoRenewable") val familyAutoRenewable: List<AutoRenewableDto> = emptyList(),
    @SerialName("nonAutoRenewable") val nonAutoRenewable: NonAutoRenewableDto? = null,
    @SerialName("nonAutoRenewableRemainder") val nonAutoRenewableRemainder: NonAutoRenewableRemainderDto? = null,
    @SerialName("hadAnySubscription") val hadAnySubscription: Boolean = false
)

@Serializable
data class AutoRenewableDto(
    @SerialName("expires") val expires: String? = null,
    @SerialName("finished") val finished: Boolean? = null
)

@Serializable
data class NonAutoRenewableDto(
    @SerialName("start") val start: String? = null,
    @SerialName("end") val end: String? = null
)

@Serializable
data class NonAutoRenewableRemainderDto(
    @SerialName("days") val days: Int? = null
)

internal fun parseIsoMillis(raw: String?): Long? {
    val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        runCatching { return OffsetDateTime.parse(value).toInstant().toEpochMilli() }
        runCatching { return Instant.parse(value).toEpochMilli() }
    }
    val patterns = listOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
        "yyyy-MM-dd'T'HH:mm:ss"
    )
    for (pattern in patterns) {
        runCatching {
            val fmt = SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            return fmt.parse(value)?.time
        }
    }
    return null
}

@Serializable
data class FileInfoResponseDto(
    @SerialName("downloadInfo") val downloadInfo: LosslessDownloadInfoDto? = null,
    @SerialName("download_info") val downloadInfoSnake: LosslessDownloadInfoDto? = null,
    @SerialName("result") val result: FileInfoResultDto? = null,
    @SerialName("error") val error: ErrorDto? = null,
    @SerialName("name") val errorName: String? = null,
    @SerialName("message") val errorMessage: String? = null,
    @SerialName("quality") val directQuality: String? = null,
    @SerialName("codec") val directCodec: String? = null,
    @SerialName("bitrate") val directBitrate: Int? = null,
    @SerialName("transport") val directTransport: String? = null,
    @SerialName("key") val directKey: String? = null,
    @SerialName("urls") val directUrls: List<String> = emptyList(),
    @SerialName("url") val directUrl: String? = null,
    @SerialName("size") val directSize: Long? = null,
    @SerialName("gain") val directGain: Boolean = false,
    @SerialName("trackId") val directTrackId: String? = null
) {
    val activeDownloadInfo: LosslessDownloadInfoDto?
        get() = downloadInfo ?: downloadInfoSnake ?: result?.activeDownloadInfo ?: if (!directCodec.isNullOrBlank()) {
            LosslessDownloadInfoDto(
                quality = directQuality,
                codec = directCodec,
                bitrate = directBitrate,
                transport = directTransport,
                key = directKey,
                urls = directUrls,
                url = directUrl,
                size = directSize,
                gain = directGain,
                trackId = directTrackId
            )
        } else null

    val failureReason: String?
        get() = errorMessage ?: errorName ?: error?.message ?: result?.errorMessage ?: result?.errorName
}

@Serializable
data class FileInfoResultDto(
    @SerialName("downloadInfo") val downloadInfo: LosslessDownloadInfoDto? = null,
    @SerialName("download_info") val downloadInfoSnake: LosslessDownloadInfoDto? = null,
    @SerialName("quality") val directQuality: String? = null,
    @SerialName("codec") val directCodec: String? = null,
    @SerialName("bitrate") val directBitrate: Int? = null,
    @SerialName("transport") val directTransport: String? = null,
    @SerialName("key") val directKey: String? = null,
    @SerialName("urls") val directUrls: List<String> = emptyList(),
    @SerialName("url") val directUrl: String? = null,
    @SerialName("size") val directSize: Long? = null,
    @SerialName("gain") val directGain: Boolean = false,
    @SerialName("trackId") val directTrackId: String? = null,
    @SerialName("name") val errorName: String? = null,
    @SerialName("message") val errorMessage: String? = null
) {
    val activeDownloadInfo: LosslessDownloadInfoDto?
        get() = downloadInfo ?: downloadInfoSnake ?: if (!directCodec.isNullOrBlank()) {
            LosslessDownloadInfoDto(
                quality = directQuality,
                codec = directCodec,
                bitrate = directBitrate,
                transport = directTransport,
                key = directKey,
                urls = directUrls,
                url = directUrl,
                size = directSize,
                gain = directGain,
                trackId = directTrackId
            )
        } else null
}

@Serializable
data class LosslessDownloadInfoDto(
    @SerialName("quality") val quality: String? = null,
    @SerialName("codec") val codec: String? = null,
    @SerialName("bitrate") val bitrate: Int? = null,
    @SerialName("transport") val transport: String? = null,
    @SerialName("key") val key: String? = null,
    @SerialName("urls") val urls: List<String> = emptyList(),
    @SerialName("url") val url: String? = null,
    @SerialName("size") val size: Long? = null,
    @SerialName("gain") val gain: Boolean = false,
    @SerialName("trackId") val trackId: String? = null
) {
    val isLossless: Boolean
        get() = codec?.lowercase() in listOf("flac", "flac-mp4")

    val isPreview: Boolean
        get() = quality.equals("preview", ignoreCase = true) || quality.equals("smart_preview", ignoreCase = true)

    val streamUrls: List<String>
        get() {
            val list = mutableListOf<String>()
            for (u in urls) {
                if (u.isNotBlank() && u !in list) list.add(u)
            }
            url?.takeIf { it.isNotBlank() && it !in list }?.let { list.add(it) }
            return list
        }
}
