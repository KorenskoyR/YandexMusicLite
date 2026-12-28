package com.korenskoy.yandexmusic.data.network

import com.korenskoy.yandexmusic.data.dto.AccountStatusResponseDto
import com.korenskoy.yandexmusic.data.dto.DownloadInfoResponseDto
import com.korenskoy.yandexmusic.data.dto.ResponseWrapper
import com.korenskoy.yandexmusic.data.dto.SearchResponseDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.dto.TracksResponseDto
import com.korenskoy.yandexmusic.domain.repository.AccountSession
import retrofit2.http.GET
import retrofit2.http.Path

interface YandexMusicApi {

    @GET("account/status")
    suspend fun getAccountStatus(@retrofit2.http.Tag session: AccountSession? = null): ResponseWrapper<AccountStatusResponseDto>

    @GET("https://login.yandex.ru/info?format=json")
    suspend fun getYandexLoginInfo(@retrofit2.http.Tag session: AccountSession? = null): com.korenskoy.yandexmusic.data.dto.YandexLoginInfoDto

    @retrofit2.http.FormUrlEncoded
    @retrofit2.http.POST("tracks")
    suspend fun getTracksMetadata(
        @retrofit2.http.Field("track-ids") trackIds: List<String>,
        @retrofit2.http.Tag session: AccountSession? = null
    ): ResponseWrapper<List<TrackDetailsDto>>

    @GET("tracks")
    suspend fun getTracksMetadataQuery(
        @retrofit2.http.Query("track-ids") trackIds: String
    ): ResponseWrapper<List<TrackDetailsDto>>

    @retrofit2.http.Headers("Cache-Control: no-cache")
    @GET("users/{userId}/{collection}/tracks")
    suspend fun getReactionState(
        @Path("userId") userId: String,
        @Path("collection") collection: String,
        @retrofit2.http.Tag session: AccountSession,
        @retrofit2.http.Query("rich-tracks") richTracks: Boolean = false
    ): ResponseWrapper<TracksResponseDto>

    @GET("users/{userId}/likes/tracks")
    suspend fun getLikedTracks(
        @Path("userId") userId: String,
        @retrofit2.http.Query("rich-tracks") richTracks: Boolean = true,
        @retrofit2.http.Query("if-modified-since-revision") ifModifiedSinceRevision: Int? = null,
        @retrofit2.http.Tag session: AccountSession? = null
    ): ResponseWrapper<TracksResponseDto>

    @GET("users/{userId}/likes/tracks")
    suspend fun getLikedTracksRaw(
        @Path("userId") userId: String,
        @retrofit2.http.Query("rich-tracks") richTracks: Boolean = false,
        @retrofit2.http.Query("if-modified-since-revision") ifModifiedSinceRevision: Int? = null,
        @retrofit2.http.Tag session: AccountSession? = null
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @GET("users/{userId}/playlists/{kind}")
    suspend fun getPlaylistRaw(
        @Path("userId") userId: String,
        @Path("kind") kind: String = "3",
        @retrofit2.http.Tag session: AccountSession? = null
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @GET("users/{userId}/playlists/list")
    suspend fun getPlaylistsListRaw(
        @Path("userId") userId: String
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @GET("users/{userId}/playlists/list")
    suspend fun getUserPlaylists(
        @Path("userId") userId: String,
        @retrofit2.http.Tag session: AccountSession? = null
    ): ResponseWrapper<List<com.korenskoy.yandexmusic.data.dto.UserPlaylistDto>>

    /** Albums in the collection, newest first; with [rich] each one comes whole, without it only ids. */
    @GET("users/{userId}/likes/albums")
    suspend fun getLikedAlbums(
        @Path("userId") userId: String,
        @retrofit2.http.Query("rich") rich: Boolean,
        @retrofit2.http.Tag session: AccountSession? = null
    ): ResponseWrapper<List<com.korenskoy.yandexmusic.data.dto.LikedAlbumDto>>

    /** Other people's playlists saved to the collection. */
    @GET("users/{userId}/likes/playlists")
    suspend fun getLikedPlaylists(
        @Path("userId") userId: String,
        @retrofit2.http.Tag session: AccountSession? = null
    ): ResponseWrapper<List<com.korenskoy.yandexmusic.data.dto.LikedPlaylistDto>>

    @retrofit2.http.POST("users/{userId}/likes/albums/add-multiple")
    @retrofit2.http.FormUrlEncoded
    suspend fun likeAlbum(
        @Path("userId") userId: String,
        @retrofit2.http.Field("album-ids") albumIds: String,
        @retrofit2.http.Tag session: AccountSession? = null
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @retrofit2.http.POST("users/{userId}/likes/albums/remove")
    @retrofit2.http.FormUrlEncoded
    suspend fun unlikeAlbum(
        @Path("userId") userId: String,
        @retrofit2.http.Field("album-ids") albumIds: String,
        @retrofit2.http.Tag session: AccountSession? = null
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @GET("users/{userId}/playlists/{kind}")
    suspend fun getUserPlaylist(
        @Path("userId") userId: String,
        @Path("kind") kind: String,
        @retrofit2.http.Tag session: AccountSession? = null
    ): ResponseWrapper<com.korenskoy.yandexmusic.data.dto.UserPlaylistDto>

    @retrofit2.http.POST("users/{userId}/playlists/create")
    @retrofit2.http.FormUrlEncoded
    suspend fun createPlaylist(
        @Path("userId") userId: String,
        @retrofit2.http.Field("title") title: String,
        @retrofit2.http.Field("visibility") visibility: String = "private",
        @retrofit2.http.Tag session: AccountSession? = null
    ): ResponseWrapper<com.korenskoy.yandexmusic.data.dto.UserPlaylistDto>

    @retrofit2.http.POST("users/{userId}/playlists/{kind}/name")
    @retrofit2.http.FormUrlEncoded
    suspend fun renamePlaylist(
        @Path("userId") userId: String,
        @Path("kind") kind: String,
        @retrofit2.http.Field("value") title: String,
        @retrofit2.http.Tag session: AccountSession? = null
    ): ResponseWrapper<com.korenskoy.yandexmusic.data.dto.UserPlaylistDto>

    /** [value]: "public" or "private". */
    @retrofit2.http.POST("users/{userId}/playlists/{kind}/visibility")
    @retrofit2.http.FormUrlEncoded
    suspend fun setPlaylistVisibility(
        @Path("userId") userId: String,
        @Path("kind") kind: String,
        @retrofit2.http.Field("value") value: String,
        @retrofit2.http.Tag session: AccountSession? = null
    ): ResponseWrapper<com.korenskoy.yandexmusic.data.dto.UserPlaylistDto>

    @retrofit2.http.POST("users/{userId}/playlists/{kind}/delete")
    suspend fun deletePlaylist(
        @Path("userId") userId: String,
        @Path("kind") kind: String,
        @retrofit2.http.Tag session: AccountSession? = null
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    /** [diff] is a JSON list of insert/delete operations against [revision] (see `PlaylistDiff`). */
    @retrofit2.http.POST("users/{userId}/playlists/{kind}/change-relative")
    @retrofit2.http.FormUrlEncoded
    suspend fun changePlaylist(
        @Path("userId") userId: String,
        @Path("kind") kind: String,
        @retrofit2.http.Field("diff") diff: String,
        @retrofit2.http.Field("revision") revision: Int,
        @retrofit2.http.Tag session: AccountSession? = null
    ): ResponseWrapper<com.korenskoy.yandexmusic.data.dto.UserPlaylistDto>

    /** The signed lyrics endpoint: LRC (timed lines) or TEXT; answers with a downloadUrl. */
    @GET("tracks/{trackId}/lyrics")
    suspend fun getTrackLyrics(
        @Path("trackId") trackId: String,
        @retrofit2.http.Query("format") format: String,
        @retrofit2.http.Query("timeStamp") timeStamp: Long,
        @retrofit2.http.Query("sign") sign: String
    ): ResponseWrapper<com.korenskoy.yandexmusic.data.dto.LyricsDownloadDto>

    /** The words of a track (plain text, no timing); an open method, nothing to sign. */
    @GET("tracks/{trackId}/supplement")
    suspend fun getTrackSupplement(@Path("trackId") trackId: String): ResponseWrapper<com.korenskoy.yandexmusic.data.dto.TrackSupplementDto>

    /** "Сведения о треке": roles, label and, for some tracks, "Использование ИИ". Asked in Russian. */
    @GET("tracks/{trackId}/credits")
    suspend fun getTrackCredits(
        @Path("trackId") trackId: String,
        @retrofit2.http.Header("Accept-Language") language: String = "ru"
    ): ResponseWrapper<com.korenskoy.yandexmusic.data.dto.TrackCreditsDto>

    @GET("tracks/{trackId}/download-info")
    suspend fun getTrackDownloadInfo(
        @Path("trackId") trackId: String
    ): ResponseWrapper<List<DownloadInfoResponseDto>>

    @GET("get-file-info")
    suspend fun getFileInfo(
        @retrofit2.http.Header("X-Yandex-Music-Client") clientHeader: String,
        @retrofit2.http.Header("User-Agent") userAgent: String,
        @retrofit2.http.Query("trackId") trackId: String,
        @retrofit2.http.Query("quality") quality: String = "lossless",
        @retrofit2.http.Query("codecs") codecs: String = LosslessSigner.DEFAULT_CODECS,
        @retrofit2.http.Query("transports") transports: String = "raw",
        @retrofit2.http.Query("ts") ts: Long,
        @retrofit2.http.Query("sign") sign: String
    ): com.korenskoy.yandexmusic.data.dto.FileInfoResponseDto

    @GET
    suspend fun getRawUrl(@retrofit2.http.Url url: String): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @GET("artists/{artistId}/brief-info")
    suspend fun getArtistBriefInfo(
        @Path("artistId") artistId: String
    ): ResponseWrapper<com.korenskoy.yandexmusic.data.dto.ArtistBriefDto>

    @GET("albums/{albumId}/with-tracks")
    suspend fun getAlbumWithTracks(
        @Path("albumId") albumId: String,
        @retrofit2.http.Tag session: AccountSession? = null
    ): ResponseWrapper<com.korenskoy.yandexmusic.data.dto.AlbumDto>

    @GET("landing3/chart")
    suspend fun getChart(): ResponseWrapper<com.korenskoy.yandexmusic.data.dto.ChartInfoResponseDto>

    @GET("search")
    suspend fun search(
        @retrofit2.http.Query("text") text: String,
        @retrofit2.http.Query("type") type: String = "all",
        @retrofit2.http.Query("page") page: Int = 0,
        @retrofit2.http.Query("nocorrect") nocorrect: Boolean = false
    ): ResponseWrapper<SearchResponseDto>

    @GET("search/suggest")
    suspend fun searchSuggest(
        @retrofit2.http.Query("part") part: String
    ): ResponseWrapper<com.korenskoy.yandexmusic.data.dto.SearchSuggestResponseDto>

    @GET("users/{userId}/likes/artists")
    suspend fun getLikedArtistsRaw(
        @Path("userId") userId: String,
        @retrofit2.http.Query("with-timestamps") withTimestamps: Boolean = true
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @retrofit2.http.POST("users/{userId}/likes/artists/add-multiple")
    @retrofit2.http.FormUrlEncoded
    suspend fun likeArtists(
        @Path("userId") userId: String,
        @retrofit2.http.Field("artist-ids") artistIds: String
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @retrofit2.http.POST("users/{userId}/likes/artists/remove")
    @retrofit2.http.FormUrlEncoded
    suspend fun unlikeArtists(
        @Path("userId") userId: String,
        @retrofit2.http.Field("artist-ids") artistIds: String
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @GET("genres")
    suspend fun getGenres(): ResponseWrapper<List<com.korenskoy.yandexmusic.data.dto.GenreDto>>

    @GET("artists/{artistId}/similar")
    suspend fun getSimilarArtists(
        @Path("artistId") artistId: String
    ): ResponseWrapper<com.korenskoy.yandexmusic.data.dto.SimilarArtistsResponseDto>

    @retrofit2.http.POST("users/{userId}/likes/tracks/add-multiple")
    @retrofit2.http.FormUrlEncoded
    suspend fun likeTrack(
        @Path("userId") userId: String,
        @retrofit2.http.Field("track-ids") trackIds: String,
        @retrofit2.http.Tag session: AccountSession? = null
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @retrofit2.http.POST("users/{userId}/likes/tracks/remove")
    @retrofit2.http.FormUrlEncoded
    suspend fun unlikeTrack(
        @Path("userId") userId: String,
        @retrofit2.http.Field("track-ids") trackIds: String,
        @retrofit2.http.Tag session: AccountSession? = null
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @retrofit2.http.POST("users/{userId}/dislikes/tracks/add-multiple")
    @retrofit2.http.FormUrlEncoded
    suspend fun dislikeTrack(
        @Path("userId") userId: String,
        @retrofit2.http.Field("track-ids") trackIds: String,
        @retrofit2.http.Tag session: AccountSession? = null
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @retrofit2.http.POST("users/{userId}/dislikes/tracks/remove")
    @retrofit2.http.FormUrlEncoded
    suspend fun removeDislikeTrack(
        @Path("userId") userId: String,
        @retrofit2.http.Field("track-ids") trackIds: String,
        @retrofit2.http.Tag session: AccountSession
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    /** Tracks of a rotor station: "user:onyourwave" (My Wave) or "track:<id>" (a wave by a track). */
    @GET("rotor/station/{station}/tracks")
    suspend fun getStationTracks(
        @Path("station", encoded = true) station: String,
        @retrofit2.http.Query("queue") queue: String? = null,
        /** The station's settings (character, mood, language) apply to what it offers. */
        @retrofit2.http.Query("settings2") settings2: Boolean = true
    ): ResponseWrapper<com.korenskoy.yandexmusic.data.dto.RotorStationTracksResponseDto>

    /** What was heard: a JSON body (see RotorFeedback), the batch the track came in as a parameter. */
    @retrofit2.http.POST("rotor/station/{station}/feedback")
    suspend fun sendStationFeedback(
        @Path("station", encoded = true) station: String,
        @retrofit2.http.Body feedback: kotlinx.serialization.json.JsonObject,
        @retrofit2.http.Query("batch-id") batchId: String? = null
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    /** The station and the user's settings for it (character, mood, language). */
    @GET("rotor/station/{station}/info")
    suspend fun getStationInfo(
        @Path("station", encoded = true) station: String
    ): ResponseWrapper<List<com.korenskoy.yandexmusic.data.dto.RotorStationInfoDto>>

    @retrofit2.http.POST("rotor/station/{station}/settings2")
    suspend fun setStationSettings(
        @Path("station", encoded = true) station: String,
        @retrofit2.http.Body settings: kotlinx.serialization.json.JsonObject
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>

    @retrofit2.http.POST("rotor/session/new")
    suspend fun createRotorSession(
        @retrofit2.http.Body body: com.korenskoy.yandexmusic.data.dto.RotorSessionNewRequest
    ): ResponseWrapper<com.korenskoy.yandexmusic.data.dto.RotorSessionResponseDto>

    @retrofit2.http.POST("rotor/session/{sessionId}/tracks")
    suspend fun getRotorSessionTracks(
        @Path("sessionId") sessionId: String,
        @retrofit2.http.Body body: com.korenskoy.yandexmusic.data.dto.RotorSessionTracksRequest
    ): ResponseWrapper<com.korenskoy.yandexmusic.data.dto.RotorSessionResponseDto>

    @retrofit2.http.POST("rotor/session/{sessionId}/feedback")
    suspend fun sendRotorSessionFeedback(
        @Path("sessionId") sessionId: String,
        @retrofit2.http.Body body: com.korenskoy.yandexmusic.data.dto.RotorSessionFeedbackRequest
    ): ResponseWrapper<kotlinx.serialization.json.JsonElement>
}
