package com.korenskoy.yandexmusic.presentation

import com.korenskoy.yandexmusic.domain.model.AppThemeMode
import com.korenskoy.yandexmusic.domain.model.RepeatMode
import com.korenskoy.yandexmusic.domain.model.ThemeScheduleType
import com.korenskoy.yandexmusic.presentation.main.components.TamperBannerOverlay
import com.korenskoy.yandexmusic.data.updater.InstallState
import com.korenskoy.yandexmusic.data.updater.UpdateCheckResult
import com.korenskoy.yandexmusic.presentation.update.UpdateDialog
import com.korenskoy.yandexmusic.presentation.account.NoPlusScreen
import androidx.compose.foundation.layout.Column
import com.korenskoy.yandexmusic.data.download.StorageStatus
import com.korenskoy.yandexmusic.data.download.Drive
import com.korenskoy.yandexmusic.data.auth.DeviceSignIn
import com.korenskoy.yandexmusic.presentation.auth.CodeFallbackStrip
import com.korenskoy.yandexmusic.presentation.auth.PhoneSignInScreen
import com.korenskoy.yandexmusic.presentation.auth.PhoneSignInState
import com.korenskoy.yandexmusic.presentation.main.QuickNote
import com.korenskoy.yandexmusic.presentation.main.QuickMark
import com.korenskoy.yandexmusic.presentation.main.QuickAdd
import com.korenskoy.yandexmusic.presentation.car.CarPlaylists
import com.korenskoy.yandexmusic.domain.model.CarLayout
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import com.korenskoy.yandexmusic.presentation.main.components.DockClearance
import com.korenskoy.yandexmusic.presentation.main.components.FloatingGlassBottomBar
import com.korenskoy.yandexmusic.presentation.main.waveContentBottom
import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.dto.UserPlaylistDto
import com.korenskoy.yandexmusic.data.lyrics.LyricsAnswer
import com.korenskoy.yandexmusic.data.player.LinkState
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.data.repository.RadioRepository
import com.korenskoy.yandexmusic.domain.model.RadioCategory
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import com.korenskoy.yandexmusic.presentation.car.CarRadio
import com.korenskoy.yandexmusic.presentation.car.CarScreen
import com.korenskoy.yandexmusic.presentation.car.LocalCarClock
import com.korenskoy.yandexmusic.presentation.hifi.ArtworkTint
import com.korenskoy.yandexmusic.presentation.hifi.HiFiBackdrop
import com.korenskoy.yandexmusic.presentation.hifi.LocalArtworkTint
import com.korenskoy.yandexmusic.presentation.hifi.LocalLinkState
import com.korenskoy.yandexmusic.presentation.hifi.LocalLyrics
import com.korenskoy.yandexmusic.presentation.hifi.LyricsUi
import com.korenskoy.yandexmusic.presentation.main.HomeScreen
import com.korenskoy.yandexmusic.presentation.main.LibraryScreen
import com.korenskoy.yandexmusic.presentation.main.SearchScreen
import com.korenskoy.yandexmusic.presentation.main.components.MiniPlayer
import com.korenskoy.yandexmusic.presentation.main.components.SettingsActions
import com.korenskoy.yandexmusic.presentation.main.components.SettingsPage
import com.korenskoy.yandexmusic.presentation.main.components.SettingsSheet
import com.korenskoy.yandexmusic.presentation.main.components.SettingsUiState
import com.korenskoy.yandexmusic.presentation.main.components.TrackContextMenu
import com.korenskoy.yandexmusic.presentation.main.components.WaveTuneSheet
import com.korenskoy.yandexmusic.presentation.main.waveShelfOf
import com.korenskoy.yandexmusic.presentation.player.FullScreenPlayer
import com.korenskoy.yandexmusic.presentation.radio.RadioScreen
import com.korenskoy.yandexmusic.ui.theme.YandexMusicTheme
import com.korenskoy.yandexmusic.DeviceMatrixFiles
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.TimeZone
import kotlin.math.max
import kotlin.math.min

/**
 * The layout of every main screen on the screens the app meets: phones, standing and flat head units, the
 * interface scale from 50% to 200%. On each, every button is wholly on the screen (or reachable by scrolling),
 * not covered by another, at least 40 dp to hit, and no text is cut.
 *
 * Sharded into 8 test classes ([LayoutAuditPart1Test]..[LayoutAuditPart8Test]) over the complete geometry matrix
 * loaded dynamically from `devices_and_dpi.json` (with CI fallback), so `-PtestForks=8` runs all clusters cleanly.
 */
abstract class LayoutAuditBase(private val screen: String, private val qualifiers: String, private val scale: Float) {

    /** The screen's size and density, set before the activity of the compose rule starts. */
    @get:Rule(order = 0)
    val size = TestRule { base, _ ->
        object : Statement() {
            override fun evaluate() {
                RuntimeEnvironment.setQualifiers(qualifiers)
                base.evaluate()
            }
        }
    }

    @get:Rule(order = 1)
    val compose = createComposeRule()

    @Before
    fun setUp() {
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Moscow"))
    }

    private val tint = ArtworkTint(Color(0xFF3F6FC4), Color(0xFF1B2A6B))

    private fun track(id: String, title: String, artist: String = "Исполнитель") =
        TrackDetailsDto(id = JsonPrimitive(id), title = title, artists = listOf(ArtistDto(name = artist)), durationMs = 215_000, lyricsAvailable = true)

    private val tracks = listOf(
        track("1", "Первая песня", "Группа"),
        track("2", "Очень длинное название трека, которое не помещается в одну строку", "Исполнитель с длинным именем"),
        track("3", "Третья песня"),
        track("4", "Четвёртая", "Кино"),
        track("5", "Пятая песня", "Сплин"),
        track("6", "Шестая", "Земфира")
    )
    private val playlists = listOf(
        UserPlaylistDto(kind = JsonPrimitive(1003), title = "В дорогу", trackCount = 42, revision = 7),
        UserPlaylistDto(kind = JsonPrimitive(1004), title = "Спокойное", trackCount = 1, revision = 2)
    )
    private val words = (1..6).joinToString("\n\n") { verse -> (1..4).joinToString("\n") { "Строка $it куплета $verse, довольно длинная" } }
    private val lyrics = LyricsUi(known = { LyricsAnswer.Text(words) }, load = { LyricsAnswer.Text(words) })

    /** Renders [content] as the app does: on the living background, at the interface scale. */
    private fun show(darkTheme: Boolean = true, content: @Composable () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val system = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(system.density * scale, system.fontScale),
                com.korenskoy.yandexmusic.utils.LocalInterfaceScale provides scale
            ) {
                YandexMusicTheme(darkTheme = darkTheme) {
                    CompositionLocalProvider(
                        LocalArtworkTint provides tint,
                        LocalLyrics provides lyrics,
                        LocalCarClock provides { FIXED_TIME },
                        LocalLinkState provides LinkState.GOOD
                    ) {
                        Box(Modifier.fillMaxSize()) {
                            HiFiBackdrop(tint = tint)
                            content()
                        }
                    }
                }
            }
        }
        repeat(25) {
            compose.mainClock.advanceTimeBy(100)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    // --- The screens ---

    private fun wave(playing: Boolean) = show {
        HomeScreen(
            waveTrack = tracks[0], isPlaying = playing, isLoading = false, isLiked = true, progress = { 70_000L },
            shelf = waveShelfOf(true, tracks.drop(1), emptyList()), shimmer = false,
            onPlayPause = {}, onLike = {}, onDislike = {}, onOpenPlayer = if (playing) null else ({}), onShelfClick = {}
        )
    }

    private fun player(
        lyricsOpen: Boolean,
        wheelOnLeft: Boolean = true,
        darkTheme: Boolean = true,
        repeatAndShuffle: Boolean = false
    ) = show(darkTheme = darkTheme) {
        FullScreenPlayer(
            track = tracks[1], isPlaying = true, isLiked = false, progress = { 61_000L }, queue = tracks,
            onPlayPauseClick = {}, onToggleLike = {}, onNextClick = {}, onPrevClick = {}, onSeekTo = {},
            onTrackSelect = {}, onRemoveFromQueue = {}, onCollapse = {}, onCloseAndClear = {}, onDislikeClick = {},
            sourceLabel = if (repeatAndShuffle) "Мне нравится" else "Моя волна",
            onTrackWave = {},
            offline = com.korenskoy.yandexmusic.data.download.TrackOfflineState.NONE,
            initialLyricsOpen = lyricsOpen,
            coverOnRight = wheelOnLeft,
            repeatMode = if (repeatAndShuffle) RepeatMode.ONE else RepeatMode.OFF,
            shuffled = repeatAndShuffle,
            showRepeatAndShuffle = repeatAndShuffle,
            onShareClick = {},
            isOriginalVersion = repeatAndShuffle
        )
    }

    private fun car(
        source: PlaylistSource = PlaylistSource.VIBE,
        tune: Boolean = false,
        queue: Boolean = false,
        lyricsOpen: Boolean = false,
        shuffled: Boolean = false,
        onRadio: Boolean = false,
        stationsOpen: Boolean = false,
        playlistsOpen: Boolean = false,
        layout: CarLayout = CarLayout.AUTO,
        wheelOnLeft: Boolean = true,
        underCover: com.korenskoy.yandexmusic.domain.model.CarUnderCover = com.korenskoy.yandexmusic.domain.model.CarUnderCover.QUEUE,
        darkTheme: Boolean = true,
        repeatMode: RepeatMode = RepeatMode.OFF
    ) = show(darkTheme = darkTheme) {
        val stations = RadioRepository(ApplicationProvider.getApplicationContext()).getBuiltinStations()
        val radio = CarRadio(stations, setOf(stations[0].id, stations[3].id, stations[9].id, stations[14].id), onAir = stations[0].id, onPlay = {}, onToggleFavourite = {})
        val station = TrackDetailsDto(
            id = JsonPrimitive("radio_${stations[0].id}"), title = stations[0].name,
            artists = listOf(ArtistDto(name = "Прямой эфир • ${stations[0].frequency}")), durationMs = 0, isRadio = true
        )
        val landscape = androidx.compose.ui.platform.LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        CarScreen(
            currentTrack = if (onRadio) station else tracks[1], isPlaying = true, likedTrackIds = emptySet(), onPlayPauseClick = {}, onNextClick = {},
            onPrevClick = {}, onToggleLike = {}, onDislikeClick = {}, onPlayMyVibe = {}, onPlayFavorites = {}, onPlayHits = {},
            onPlayDownloaded = {}, onPlayRadio = {}, onExit = {}, isLandscape = landscape, progress = { 82_000L }, durationMs = 215_000,
            upcoming = tracks.drop(2), source = source, initialTuneOpen = tune, initialQueueOpen = queue, initialLyricsOpen = lyricsOpen,
            shuffled = shuffled, onOpenSettings = {}, onVoiceSearch = {}, waveTuning = WaveTuning(),
            radio = radio, initialStationsOpen = stationsOpen, isLiked = onRadio,
            playlists = carPlaylists(tracks[1].idString), initialPlaylistsOpen = playlistsOpen, layout = layout,
            steeringWheelOnLeft = wheelOnLeft, underCover = underCover, repeatMode = repeatMode, onShareClick = {}
        )
    }

    /** Five playlists, each row in another state, and the note at the bottom: the fullest the panel gets. */
    private fun carPlaylists(trackId: String): CarPlaylists {
        val names = listOf("Рок", "Русское и очень длинное название для проверки", "Спокойное", "Для пробежки", "В дорогу")
        val own = names.mapIndexed { i, name -> UserPlaylistDto(kind = JsonPrimitive(1003 + i), title = name, trackCount = 10 * i + 1, revision = 1) }
        val marks = mapOf("1003" to QuickMark.ADDED, "1004" to QuickMark.ALREADY, "1005" to QuickMark.WAITING, "1006" to QuickMark.ADDING)
        return CarPlaylists(own, QuickAdd(trackId, marks, QuickNote("Добавится в «Спокойное», когда появится связь", 0)), onOpen = {}, onAdd = { _, _ -> }, onCreate = { _, _ -> })
    }

    private fun waiting() = PhoneSignInState.Waiting(
        DeviceSignIn.Code("d", "LH2EL4HK", "https://ya.ru/device", 5, 300), expiresAt = android.os.SystemClock.elapsedRealtime() + 300_000L
    )

    private val drives = listOf(
        Drive("/storage/1A2B-3C4D/Android/data/app/files", "USB-накопитель", usb = true, freeBytes = 28_400_000_000L),
        Drive("/storage/5F1E-22A0/Android/data/app/files", "USB-накопитель (2)", usb = true, freeBytes = 7_100_000_000L)
    )

    @Test
    fun audit() {
        when (screen) {
            "wave_paused" -> wave(playing = false)
            "wave_playing" -> wave(playing = true)
            "wave_tune" -> show { WaveTuneSheet(WaveTuning(), onChange = {}, onDismiss = {}) }
            // The playing wave with the mini-player shown over it ("Всегда"), laid out as MainScreen does standing
            "wave_mini" -> show {
                val landscape = androidx.compose.ui.platform.LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
                Box(Modifier.fillMaxSize()) {
                    HomeScreen(
                        waveTrack = tracks[0], isPlaying = true, isLoading = false, isLiked = true, progress = { 70_000L },
                        shelf = waveShelfOf(true, tracks.drop(1), emptyList()), shimmer = false,
                        onPlayPause = {}, onLike = {}, onDislike = {}, onOpenPlayer = null, onShelfClick = {},
                        contentBottom = waveContentBottom(waveActive = true, isLandscape = landscape, miniShown = true,
                            contentBottom = if (landscape) DockClearance else 168.dp)
                    )
                    if (!landscape) {
                        androidx.compose.foundation.layout.Column(
                            Modifier.align(androidx.compose.ui.Alignment.BottomCenter).padding(start = 16.dp, end = 16.dp, bottom = 8.dp).fillMaxWidth(),
                            horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally
                        ) {
                            MiniPlayer(track = tracks[1], isPlaying = true, progress = { 61_000L }, onPlayPauseClick = {}, onNextClick = {}, onClick = {}, onDismiss = {}, onPrevClick = {})
                            androidx.compose.foundation.layout.Spacer(Modifier.height(10.dp))
                            FloatingGlassBottomBar(currentRoute = "home", onNavigate = {})
                        }
                    }
                }
            }
            "player" -> player(lyricsOpen = false)
            "player_lyrics" -> player(lyricsOpen = true)
            "track_menu" -> show {
                TrackContextMenu(
                    track = tracks[1], inPlaylist = playlists[0], playlists = playlists, isLiked = true, startWithPlaylists = false,
                    onDismiss = {}, onPlayNext = {}, onToggleLike = {}, onAddTo = {}, onCreatePlaylist = {}, onRemoveFromPlaylist = {},
                    onOpenArtist = {}, onOpenAlbum = {}, onTrackWave = {}, offline = com.korenskoy.yandexmusic.data.download.TrackOfflineState.NONE
                )
            }
            "mini_player" -> show {
                Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.BottomCenter) {
                    MiniPlayer(
                        track = tracks[1], isPlaying = true, progress = { 61_000L }, onPlayPauseClick = {}, onNextClick = {},
                        onClick = {}, onDismiss = {}, onPrevClick = {}
                    )
                }
            }
            "settings_root" -> show {
                SettingsSheet(state = SettingsUiState(accountName = "Пользователь"), actions = SettingsActions(), onDismiss = {}, initialPage = null)
            }
            "settings_interface" -> show {
                SettingsSheet(state = SettingsUiState(), actions = SettingsActions(), onDismiss = {}, initialPage = SettingsPage.INTERFACE)
            }
            "settings_playback" -> show {
                SettingsSheet(state = SettingsUiState(crossfadeSeconds = 3, reserveMb = 100), actions = SettingsActions(), onDismiss = {}, initialPage = SettingsPage.PLAYBACK)
            }
            "library" -> show {
                LibraryScreen(
                    tracks = tracks, isLoading = false, currentTrackId = "1", isPlaying = true, likedTrackIds = setOf("1", "2"), downloadedTrackIds = setOf("2"),
                    downloadProgress = null, onTrackClick = {}, onPlayAllClick = {}, onShuffleClick = {},
                    onDownloadAllClick = {}, onCancelDownload = {}, onToggleLike = {}, playlists = playlists
                )
            }
            "search" -> show {
                SearchScreen(
                    query = "", onQueryChange = {}, results = emptyList(), weeklyHits = tracks, trendTracks = tracks,
                    isSearching = false, currentTrackId = null, isPlaying = false, likedTrackIds = emptySet(),
                    onTrackClick = { _, _ -> }, onToggleLike = {}, history = listOf("кино")
                )
            }
            "radio" -> {
                val stations = RadioRepository(ApplicationProvider.getApplicationContext()).getBuiltinStations()
                show {
                    RadioScreen(
                        stations = stations, allStations = stations, selectedCategory = RadioCategory.ALL,
                        onCategorySelect = {}, currentStationId = stations.first().id, isPlaying = true,
                        favoriteStationIds = setOf(stations[1].id), onStationClick = {}, onToggleFavorite = {}, onPlayPause = {}
                    )
                }
            }
            "car" -> car()
            "car_tune" -> car(tune = true)
            "car_queue" -> car(queue = true)
            "car_lyrics" -> car(lyricsOpen = true)
            "car_liked" -> car(source = PlaylistSource.LIBRARY, shuffled = true)
            "car_radio" -> car(source = PlaylistSource.RADIO, onRadio = true)
            "car_stations" -> car(source = PlaylistSource.RADIO, onRadio = true, stationsOpen = true)
            "car_playlists" -> car(playlistsOpen = true)
            "car_three" -> car(layout = CarLayout.THREE)
            // The wheel on the right: every car layout and panel mirrored, the player's cover on the other side
            "car_right" -> car(wheelOnLeft = false)
            "car_tune_right" -> car(tune = true, wheelOnLeft = false)
            "car_queue_right" -> car(queue = true, wheelOnLeft = false)
            "car_lyrics_right" -> car(lyricsOpen = true, wheelOnLeft = false)
            "car_liked_right" -> car(source = PlaylistSource.LIBRARY, shuffled = true, wheelOnLeft = false)
            "car_radio_right" -> car(source = PlaylistSource.RADIO, onRadio = true, wheelOnLeft = false)
            "car_stations_right" -> car(source = PlaylistSource.RADIO, onRadio = true, stationsOpen = true, wheelOnLeft = false)
            "car_playlists_right" -> car(playlistsOpen = true, wheelOnLeft = false)
            "car_three_right" -> car(layout = CarLayout.THREE, wheelOnLeft = false)
            "car_next" -> car(underCover = com.korenskoy.yandexmusic.domain.model.CarUnderCover.NEXT)
            "car_next_right" -> car(wheelOnLeft = false, underCover = com.korenskoy.yandexmusic.domain.model.CarUnderCover.NEXT)
            "account_management" -> show {
                val accs = listOf(
                    com.korenskoy.yandexmusic.domain.model.UserAccount("1", "ivan.petrov", "Иван Петров", "tok1", hasPlus = true),
                    com.korenskoy.yandexmusic.domain.model.UserAccount("2", "guest", "Гостевой", "tok2", hasPlus = false)
                )
                com.korenskoy.yandexmusic.presentation.account.AccountManagementDialog(
                    accounts = accs, activeAccount = accs[0], defaultAccountUid = accs[0].uid,
                    onSwitchAccount = {}, onRemoveAccount = {}, onAddNewAccount = {},
                    onLogoutCurrent = {}, onLogoutAll = {}, onDismiss = {}
                )
            }
            "startup_account_picker" -> show {
                val accs = listOf(
                    com.korenskoy.yandexmusic.domain.model.UserAccount("1", "ivan.petrov", "Иван Петров", "tok1", hasPlus = true),
                    com.korenskoy.yandexmusic.domain.model.UserAccount("2", "guest", "Гостевой", "tok2", hasPlus = false)
                )
                com.korenskoy.yandexmusic.presentation.account.StartupAccountPickerDialog(
                    accounts = accs, activeAccount = accs[0], onSelectAccount = { _, _ -> }, onAddNewAccount = {}
                )
            }
            "quality_details" -> show {
                com.korenskoy.yandexmusic.presentation.player.QualityDetailsDialog(
                    details = com.korenskoy.yandexmusic.data.player.PlaybackController.QualityDetails(
                        playing = "FLAC · 44.1 кГц · 16 бит",
                        offered = "flac-mp4, aac-mp4, mp3",
                        hasPlus = true
                    ),
                    onDismiss = {}
                )
            }
            "crash_log" -> show {
                val reports = listOf(
                    com.korenskoy.yandexmusic.data.crash.CrashLog.Report(
                        file = java.io.File("crash_1.txt"),
                        time = java.util.Date(FIXED_TIME),
                        summary = "IllegalStateException: Player released unexpectedly during reconnect"
                    )
                )
                com.korenskoy.yandexmusic.presentation.crash.CrashLogDialog(
                    reports = reports, onSend = {}, onClear = {}, onDismiss = {}
                )
            }
            "playlist_name_dialog" -> show {
                com.korenskoy.yandexmusic.presentation.main.components.PlaylistNameDialog(
                    title = "Новый плейлист",
                    confirmLabel = "Создать",
                    initialName = "В дорогу 2026",
                    onConfirm = {},
                    onDismiss = {}
                )
            }
            "voice_listening" -> show {
                com.korenskoy.yandexmusic.presentation.voice.VoiceListeningWindow(
                    state = com.korenskoy.yandexmusic.presentation.voice.Listening.Missed,
                    onRetry = {},
                    onOpenSettings = {},
                    onClose = {}
                )
            }
            "queue_sheet" -> show {
                com.korenskoy.yandexmusic.presentation.player.QueueSheet(
                    visible = true,
                    split = com.korenskoy.yandexmusic.presentation.player.QueueSplit(tracks[0], tracks.drop(1)),
                    isPlaying = true,
                    sourceLabel = "Моя волна",
                    isFetchingMore = false,
                    fullHeight = false,
                    onDismiss = {},
                    onTrackSelect = {},
                    onRemove = {},
                    onMove = { _, _ -> },
                    onLoadMore = {}
                )
            }
            "playlist_screen" -> show {
                com.korenskoy.yandexmusic.presentation.main.PlaylistScreen(
                    opened = com.korenskoy.yandexmusic.presentation.main.OpenedPlaylist(
                        playlist = playlists[0], tracks = tracks, isLoading = false
                    ),
                    currentTrackId = "1",
                    isPlaying = true,
                    likedTrackIds = setOf("1"),
                    downloadedTrackIds = emptySet(),
                    contentBottom = 84.dp,
                    onBack = {},
                    onPlay = {},
                    onTrackClick = {},
                    onToggleLike = {},
                    onRetry = {},
                    onRename = {},
                    onDelete = {}
                )
            }
            "catalog_album" -> show {
                val album = com.korenskoy.yandexmusic.data.dto.AlbumDto(
                    id = JsonPrimitive(100),
                    title = "Нечего терять",
                    year = 1991,
                    trackCount = tracks.size,
                    artists = listOf(ArtistDto(id = JsonPrimitive(10), name = "Янка Дягилева")),
                    volumes = listOf(tracks)
                )
                com.korenskoy.yandexmusic.presentation.catalog.CatalogPageScreen(
                    state = com.korenskoy.yandexmusic.presentation.catalog.CatalogPageState(
                        page = com.korenskoy.yandexmusic.presentation.catalog.CatalogPage.Album("100", "Нечего терять"),
                        album = album,
                        isLoading = false
                    ),
                    currentTrackId = "1",
                    isPlaying = true,
                    likedTrackIds = setOf("1"),
                    contentBottom = 84.dp,
                    actions = com.korenskoy.yandexmusic.presentation.catalog.CatalogActions(
                        onBack = {}, onRetry = {}, onOpenArtist = { _, _ -> }, onOpenAlbum = { _, _ -> },
                        onPlay = { _, _, _ -> }, onToggleLike = {}
                    )
                )
            }
            "local_music" -> show {
                val localTracks = tracks.mapIndexed { idx, t ->
                    com.korenskoy.yandexmusic.data.local.LocalTrack(
                        id = "local_m$idx",
                        uri = "content://media/external/audio/media/$idx",
                        title = t.title.orEmpty(),
                        artist = t.artists.firstOrNull()?.name,
                        album = "На устройстве",
                        durationMs = 195_000L,
                        source = if (idx % 2 == 0) com.korenskoy.yandexmusic.data.local.LocalSource.PHONE else com.korenskoy.yandexmusic.data.local.LocalSource.FLASH,
                        folder = "Music",
                        addedAt = 1_700_000_000L
                    )
                }
                com.korenskoy.yandexmusic.presentation.local.LocalMusicPage(
                    ui = com.korenskoy.yandexmusic.presentation.local.LocalMusicUi(
                        library = com.korenskoy.yandexmusic.data.local.LocalMusicRepository.Library(
                            tracks = localTracks, hasAccess = true, scanned = true
                        ),
                        toTrack = { lt -> track(lt.id, lt.title, lt.artist.orEmpty()) }
                    ),
                    currentTrackId = "local_m0",
                    isPlaying = true,
                    contentBottom = 84.dp,
                    onBack = {}
                )
            }
            "player_right" -> player(lyricsOpen = false, wheelOnLeft = false)
            "player_lyrics_right" -> player(lyricsOpen = true, wheelOnLeft = false)
            "auth_strip" -> show {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f).fillMaxWidth())
                    CodeFallbackStrip(reset = true, onSignInByCode = {})
                }
            }
            "auth_code" -> show { PhoneSignInScreen(waiting(), onNewCode = {}, onBackToPage = {}) }
            "settings_drives" -> show {
                val storage = StorageStatus(
                    cardAvailable = true, onCard = true, cardFreeBytes = 28_400_000_000L, pickerAvailable = false,
                    drives = drives, cardPath = drives[0].path, cardIsUsb = true
                )
                SettingsSheet(state = SettingsUiState(storage = storage), actions = SettingsActions(), onDismiss = {}, initialPage = SettingsPage.PLAYBACK)
            }
            "settings_about" -> show {
                SettingsSheet(state = SettingsUiState(), actions = SettingsActions(), onDismiss = {}, initialPage = SettingsPage.ABOUT)
            }
            "settings_support" -> show {
                SettingsSheet(state = SettingsUiState(), actions = SettingsActions(), onDismiss = {}, initialPage = SettingsPage.SUPPORT)
            }
            "no_plus" -> show { NoPlusScreen(account = "ivan.petrov", checking = false, onCheck = {}, onOtherAccount = {}, onSignOut = {}) }
            "update_failed" -> show {
                UpdateDialog(
                    updateInfo = UpdateCheckResult.UpdateAvailable("1.14.5", "Yandex Music Lite v1.14.5", "• 🛠 Исправления и улучшения", "https://github.com/x.apk", 9_000_000L),
                    downloadProgress = 2f, onStartDownload = {}, onInstall = {}, onDismiss = {},
                    installState = InstallState.NoAnswer, onRetry = {}, onSaveFile = {}
                )
            }
            "equalizer" -> show {
                val rock = com.korenskoy.yandexmusic.data.player.AppEqualizer.BUILT_IN.first { it.id == "rock" }
                val eq = com.korenskoy.yandexmusic.data.player.AppEqualizer.State(
                    settings = com.korenskoy.yandexmusic.data.player.eq.EqSettings(enabled = true, gains = rock.gains, bass = 3f, treble = 2f),
                    presetId = rock.id,
                    presets = com.korenskoy.yandexmusic.data.player.AppEqualizer.BUILT_IN +
                        com.korenskoy.yandexmusic.data.player.AppEqualizer.Preset("custom_1", "Моя в машине", rock.gains, custom = true)
                )
                SettingsSheet(state = SettingsUiState(appEqualizer = eq, equalizerAvailable = true), actions = SettingsActions(), onDismiss = {}, initialPage = SettingsPage.EQUALIZER)
            }
            "settings_no_drive" -> show {
                SettingsSheet(state = SettingsUiState(storage = StorageStatus(pickerAvailable = false)), actions = SettingsActions(), onDismiss = {}, initialPage = SettingsPage.PLAYBACK)
            }
            "player_repeat" -> player(lyricsOpen = false, repeatAndShuffle = true)
            "player_light" -> player(lyricsOpen = false, darkTheme = false, repeatAndShuffle = true)
            "car_repeat" -> car(source = PlaylistSource.LIBRARY, shuffled = true, repeatMode = RepeatMode.ALL)
            "car_light" -> car(source = PlaylistSource.LIBRARY, shuffled = true, darkTheme = false, repeatMode = RepeatMode.ONE)
            "search_topchart" -> show {
                SearchScreen(
                    query = "", onQueryChange = {}, results = emptyList(), weeklyHits = tracks, topChart = tracks, trendTracks = tracks,
                    isSearching = false, currentTrackId = null, isPlaying = false, likedTrackIds = emptySet(),
                    onTrackClick = { _, _ -> }, onToggleLike = {}, history = listOf("кино")
                )
            }
            "search_light" -> show(darkTheme = false) {
                SearchScreen(
                    query = "", onQueryChange = {}, results = emptyList(), weeklyHits = tracks, topChart = tracks, trendTracks = tracks,
                    isSearching = false, currentTrackId = null, isPlaying = false, likedTrackIds = emptySet(),
                    onTrackClick = { _, _ -> }, onToggleLike = {}, history = listOf("кино")
                )
            }
            "settings_schedule" -> show {
                SettingsSheet(
                    state = SettingsUiState(
                        themeMode = AppThemeMode.SCHEDULE,
                        themeScheduleType = ThemeScheduleType.CUSTOM,
                        fullscreenMode = true
                    ),
                    actions = SettingsActions(),
                    onDismiss = {},
                    initialPage = SettingsPage.INTERFACE
                )
            }
            "settings_light" -> show(darkTheme = false) {
                SettingsSheet(
                    state = SettingsUiState(
                        themeMode = AppThemeMode.SCHEDULE,
                        themeScheduleType = ThemeScheduleType.CUSTOM,
                        fullscreenMode = true
                    ),
                    actions = SettingsActions(),
                    onDismiss = {},
                    initialPage = SettingsPage.INTERFACE
                )
            }
            "radio_light" -> {
                val stations = RadioRepository(ApplicationProvider.getApplicationContext()).getBuiltinStations()
                show(darkTheme = false) {
                    RadioScreen(
                        stations = stations, allStations = stations, selectedCategory = RadioCategory.ALL,
                        onCategorySelect = {}, currentStationId = stations.first().id, isPlaying = true,
                        favoriteStationIds = setOf(stations[1].id), onStationClick = {}, onToggleFavorite = {}, onPlayPause = {}
                    )
                }
            }
            "tamper_dark" -> show(darkTheme = true) { TamperBannerOverlay() }
            "tamper_light" -> show(darkTheme = false) { TamperBannerOverlay() }
            "playback_journal" -> show(darkTheme = true) {
                val journalSnapshot = com.korenskoy.yandexmusic.data.player.PlaybackJournal.Snapshot(
                    events = listOf(
                        com.korenskoy.yandexmusic.data.player.PlaybackJournal.Event(
                            atMs = FIXED_TIME - 120_000L,
                            kind = com.korenskoy.yandexmusic.data.player.PlaybackJournal.Kind.WAVE_BATCH,
                            valueMs = 5L,
                            count = 1
                        ),
                        com.korenskoy.yandexmusic.data.player.PlaybackJournal.Event(
                            atMs = FIXED_TIME - 60_000L,
                            kind = com.korenskoy.yandexmusic.data.player.PlaybackJournal.Kind.ERROR,
                            title = "Rock FM",
                            detail = "BUFFERING_TIMEOUT"
                        )
                    ),
                    summary = com.korenskoy.yandexmusic.data.player.PlaybackJournal.Summary(playedMs = 900_000L, waveOffered = 5, errors = 1)
                )
                com.korenskoy.yandexmusic.presentation.main.components.PlaybackJournalDialog(
                    snapshot = journalSnapshot, onShare = {}, onClear = {}, onDismiss = {}
                )
            }
            "playback_journal_light" -> show(darkTheme = false) {
                val journalSnapshot = com.korenskoy.yandexmusic.data.player.PlaybackJournal.Snapshot(
                    events = listOf(
                        com.korenskoy.yandexmusic.data.player.PlaybackJournal.Event(
                            atMs = FIXED_TIME - 120_000L,
                            kind = com.korenskoy.yandexmusic.data.player.PlaybackJournal.Kind.WAVE_BATCH,
                            valueMs = 5L,
                            count = 1
                        )
                    ),
                    summary = com.korenskoy.yandexmusic.data.player.PlaybackJournal.Summary(playedMs = 900_000L, waveOffered = 5)
                )
                com.korenskoy.yandexmusic.presentation.main.components.PlaybackJournalDialog(
                    snapshot = journalSnapshot, onShare = {}, onClear = {}, onDismiss = {}
                )
            }
            "wave_tune_light" -> show(darkTheme = false) { WaveTuneSheet(WaveTuning(), onChange = {}, onDismiss = {}) }
            "car_tune_light" -> car(tune = true, darkTheme = false)
            "share_track" -> show(darkTheme = true) { com.korenskoy.yandexmusic.presentation.player.ShareTrackDialog(tracks[1], onDismiss = {}) }
            "share_track_light" -> show(darkTheme = false) { com.korenskoy.yandexmusic.presentation.player.ShareTrackDialog(tracks[1], onDismiss = {}) }
            "update_light" -> show(darkTheme = false) {
                UpdateDialog(
                    updateInfo = UpdateCheckResult.UpdateAvailable("1.17.0", "Yandex Music Lite v1.17.0", "• Исправления и улучшения", "https://github.com/x.apk", 9_000_000L),
                    downloadProgress = 1f,
                    statusMessage = "Файл сохранён",
                    hasInstallPermission = false,
                    onStartDownload = {},
                    onInstall = {},
                    onDismiss = {},
                    permissionSettingsFailed = true,
                    onSaveFile = {},
                    onShareOrSave = {},
                    onCopyLink = {}
                )
            }
            "account_management_light" -> show(darkTheme = false) {
                val accs = listOf(
                    com.korenskoy.yandexmusic.domain.model.UserAccount("1", "ivan.petrov", "Иван Петров", "tok1", hasPlus = true),
                    com.korenskoy.yandexmusic.domain.model.UserAccount("2", "guest", "Гостевой", "tok2", hasPlus = false)
                )
                com.korenskoy.yandexmusic.presentation.account.AccountManagementDialog(
                    accounts = accs, activeAccount = accs[0], defaultAccountUid = accs[0].uid,
                    onSwitchAccount = {}, onRemoveAccount = {}, onAddNewAccount = {},
                    onLogoutCurrent = {}, onLogoutAll = {}, onDismiss = {}
                )
            }
            "equalizer_light" -> show(darkTheme = false) {
                val rock = com.korenskoy.yandexmusic.data.player.AppEqualizer.BUILT_IN.first { it.id == "rock" }
                val eq = com.korenskoy.yandexmusic.data.player.AppEqualizer.State(
                    settings = com.korenskoy.yandexmusic.data.player.eq.EqSettings(enabled = true, gains = rock.gains, bass = 3f, treble = 2f),
                    presetId = rock.id,
                    presets = com.korenskoy.yandexmusic.data.player.AppEqualizer.BUILT_IN +
                        com.korenskoy.yandexmusic.data.player.AppEqualizer.Preset("custom_1", "Моя в машине", rock.gains, custom = true)
                )
                SettingsSheet(state = SettingsUiState(appEqualizer = eq, equalizerAvailable = true), actions = SettingsActions(), onDismiss = {}, initialPage = SettingsPage.EQUALIZER)
            }
            else -> error(screen)
        }
        keepPictures()
        val problems = LayoutAudit.of(compose.onAllNodes(SemanticsMatcher("all") { true }).fetchSemanticsNodes(), windowOf(), scale)
        if (problems.isNotEmpty()) fail("$screen at $qualifiers ×$scale:\n" + problems.joinToString("\n") { "  • $it" })
    }

    /** With build/audit/.on present, the screen (dialogs too) is saved there to look at (not a reference). */
    @OptIn(com.github.takahirom.roborazzi.ExperimentalRoborazziApi::class)
    private fun keepPictures() {
        val dir = java.io.File("build/audit")
        if (!java.io.File(dir, ".on").exists()) return
        val name = "${screen}_${qualifiers}_x${scale}_sdk${android.os.Build.VERSION.SDK_INT}"
        com.github.takahirom.roborazzi.captureScreenRoboImage(
            "build/audit/$name.png",
            com.github.takahirom.roborazzi.RoborazziOptions(taskType = com.github.takahirom.roborazzi.RoborazziTaskType.Record)
        )
    }

    private fun windowOf(): Rect {
        val c = RuntimeEnvironment.getApplication().resources.configuration
        val d = RuntimeEnvironment.getApplication().resources.displayMetrics.density
        return Rect(0f, 0f, c.screenWidthDp * d, c.screenHeightDp * d)
    }

    companion object {
        private const val FIXED_TIME = 1_792_567_800_000L
    }
}

internal object LayoutAuditMatrix {
    internal val QUALIFIER_REGEX = Regex("""^w\d+dp-h\d+dp-(port|land)-.+$""")
    private val json = Json { ignoreUnknownKeys = true }

    private val SCREENS = listOf(
        "wave_paused", "wave_playing", "wave_mini", "wave_tune", "player", "player_lyrics", "track_menu", "mini_player",
        "settings_root", "settings_interface", "settings_playback", "library", "search", "radio",
        "car", "car_tune", "car_queue", "car_lyrics", "car_liked", "car_radio", "car_stations",
        "car_playlists", "car_three", "car_right", "car_tune_right", "car_queue_right", "car_lyrics_right",
        "car_liked_right", "car_radio_right", "car_stations_right", "car_playlists_right", "car_three_right",
        "car_next", "car_next_right", "account_management", "startup_account_picker", "quality_details",
        "crash_log", "playlist_name_dialog", "voice_listening", "queue_sheet", "playlist_screen",
        "catalog_album", "local_music",
        "player_right", "player_lyrics_right", "auth_strip", "auth_code", "settings_drives", "settings_no_drive",
        "settings_about", "settings_support", "no_plus", "update_failed", "equalizer",
        "player_repeat", "player_light", "car_repeat", "car_light", "search_topchart", "search_light",
        "settings_schedule", "settings_light", "radio_light", "tamper_dark", "tamper_light",
        "playback_journal", "playback_journal_light", "wave_tune_light", "car_tune_light",
        "share_track", "share_track_light", "update_light", "account_management_light", "equalizer_light"
    )

    // Generated from the same ordered device matrix used locally. Keep CI sharding identical.
    internal val FALLBACK_SIZES = listOf(
            "w360dp-h800dp-port-xhdpi" to 1f,
            "w393dp-h873dp-port-xxhdpi" to 1f,
            "w412dp-h915dp-port-xxhdpi" to 1f,
            "w384dp-h854dp-port-xhdpi" to 1f,
            "w360dp-h780dp-port-xxhdpi" to 1f,
            "w360dp-h640dp-port-xhdpi" to 1f,
            "w320dp-h568dp-port-hdpi" to 1f,
            "w412dp-h915dp-port-xxhdpi" to 1.2f,
            "w800dp-h360dp-land-xhdpi" to 1f,
            "w873dp-h393dp-land-xxhdpi" to 1f,
            "w915dp-h412dp-land-xxhdpi" to 1f,
            "w673dp-h841dp-port-xxhdpi" to 1f,
            "w600dp-h960dp-port-xhdpi" to 1f,
            "w600dp-h1024dp-port-hdpi" to 1f,
            "w800dp-h1280dp-port-xhdpi" to 1f,
            "w1280dp-h800dp-land-xhdpi" to 1f,
            "w1366dp-h1024dp-land-xhdpi" to 1f,
            "w636dp-h752dp-port-xhdpi" to 1f,
            "w1024dp-h600dp-land-mdpi" to 1f,
            "w1024dp-h600dp-land-mdpi" to 0.8f,
            "w1280dp-h720dp-land-mdpi" to 1f,
            "w853dp-h480dp-land-hdpi" to 1f,
            "w1280dp-h800dp-land-mdpi" to 1f,
            "w1333dp-h800dp-land-hdpi" to 1f,
            "w1000dp-h600dp-land-xhdpi" to 1f,
            "w1920dp-h720dp-land-mdpi" to 1f,
            "w1920dp-h720dp-land-mdpi" to 0.8f,
            "w1280dp-h480dp-land-mdpi" to 1f,
            "w1280dp-h480dp-land-mdpi" to 1.2f,
            "w1600dp-h720dp-land-mdpi" to 1f,
            "w800dp-h480dp-land-mdpi" to 1f,
            "w1920dp-h1080dp-land-mdpi" to 1f,
            "w1422dp-h582dp-land-hdpi" to 1f,
            "w1280dp-h720dp-land-xhdpi" to 1f,
            "w720dp-h960dp-port-xhdpi" to 1f,
            "w720dp-h1280dp-port-hdpi" to 1f,
            "w768dp-h1024dp-port-mdpi" to 1f,
            "w960dp-h1280dp-port-mdpi" to 1f,
            "w426dp-h720dp-port-mdpi" to 1f,
            "w640dp-h720dp-port-mdpi" to 1f,
            "w853dp-h720dp-land-mdpi" to 1f,
            "w960dp-h720dp-land-mdpi" to 1f,
            "w512dp-h600dp-port-mdpi" to 1f,
            "w700dp-h560dp-land-mdpi" to 1f,
            "w1550dp-h349dp-land-mdpi" to 1f,
            "w420dp-h500dp-port-mdpi" to 1f,
            "w480dp-h420dp-land-mdpi" to 1f,
            "w412dp-h450dp-port-xxhdpi" to 1f,
            "w412dp-h300dp-land-xxhdpi" to 1f,
            "w457dp-h412dp-land-xxhdpi" to 1f,
            "w300dp-h412dp-port-xxhdpi" to 1f,
            "w386dp-h352dp-land-xhdpi" to 1f,
            "w500dp-h500dp-port-xhdpi" to 1f,
            "w700dp-h700dp-port-xhdpi" to 1f,
            "w800dp-h640dp-land-xhdpi" to 1f,
            "w800dp-h426dp-land-xhdpi" to 1f,
            "w768dp-h720dp-land-mdpi" to 1f,
            "w1152dp-h720dp-land-mdpi" to 1f,
            "w1280dp-h288dp-land-mdpi" to 1f,
            "w1024dp-h240dp-land-mdpi" to 1f,
            "w1100dp-h700dp-land-xhdpi" to 1f,
            "w444dp-h800dp-port-hdpi" to 1f,
            "w667dp-h400dp-land-hdpi" to 1f,
            "w672dp-h720dp-port-mdpi" to 1f,
            "w1248dp-h720dp-land-mdpi" to 1f,
            "w320dp-h240dp-land-mdpi" to 1f,
            "w420dp-h300dp-land-hdpi" to 1f,
            "w1600dp-h600dp-land-hdpi" to 1f,
            "w1440dp-h810dp-land-xhdpi" to 1f,
            "w1080dp-h1920dp-port-mdpi" to 1f,
            "w756dp-h813dp-port-xxxhdpi" to 1f,
            "w360dp-h374dp-port-xhdpi" to 1f,
            "w853dp-h533dp-land-xxhdpi" to 1f,
            "w640dp-h400dp-land-xhdpi" to 1f,
            "w340dp-h520dp-port-xxhdpi" to 1f,
            "w768dp-h640dp-land-mdpi" to 1f,
            "w900dp-h460dp-land-mdpi" to 1.35f,
            "w2000dp-h1200dp-land-mdpi" to 1f,
            "w1143dp-h686dp-land-xhdpi" to 1f,
            "w667dp-h800dp-port-hdpi" to 1f,
            "w467dp-h800dp-port-hdpi" to 1f,
            "w867dp-h800dp-land-hdpi" to 1f,
            "w1024dp-h576dp-land-hdpi" to 1f,
            "w1280dp-h480dp-land-hdpi" to 1f,
            "w1024dp-h600dp-land-mdpi" to 1.2f,
            "w640dp-h480dp-land-mdpi" to 1f,
            "w1024dp-h384dp-land-hdpi" to 1f,
            "w1600dp-h600dp-land-mdpi" to 1f,
            "w800dp-h1333dp-port-hdpi" to 1f,
            "w720dp-h640dp-land-hdpi" to 1f,
            "w768dp-h512dp-land-mdpi" to 1f,
            "w1440dp-h540dp-land-mdpi" to 1f,
            "w960dp-h540dp-land-mdpi" to 1f,
            "w1706dp-h480dp-land-hdpi" to 1f,
            "w1560dp-h700dp-land-mdpi" to 1f,
            "w1040dp-h467dp-land-hdpi" to 1f,
            "w1280dp-h640dp-land-mdpi" to 1f,
            "w1258dp-h1152dp-land-hdpi" to 1f,
            "w944dp-h864dp-land-xhdpi" to 1f,
            "w864dp-h944dp-port-xhdpi" to 1f,
            "w833dp-h1041dp-port-hdpi" to 1f,
            "w1600dp-h800dp-land-hdpi" to 1f,
            "w1280dp-h1024dp-land-mdpi" to 1f,
            "w1536dp-h960dp-land-xhdpi" to 1f,
            "w1280dp-h800dp-land-hdpi" to 1f,
            "w1600dp-h1000dp-land-xhdpi" to 1f,
            "w800dp-h1280dp-port-hdpi" to 1f,
            "w880dp-h360dp-land-xhdpi" to 1f,
            "w640dp-h853dp-port-hdpi" to 1f,
            "w1280dp-h1080dp-land-mdpi" to 1f,
            "w640dp-h1080dp-port-mdpi" to 1f,
            "w427dp-h720dp-port-hdpi" to 1f,
            "w576dp-h720dp-port-mdpi" to 1f,
            "w480dp-h720dp-port-mdpi" to 1f,
            "w320dp-h480dp-port-hdpi" to 1f,
            "w1344dp-h720dp-land-mdpi" to 1f,
            "w280dp-h500dp-port-hdpi" to 1f,
            "w320dp-h711dp-port-xxxhdpi" to 1f,
            "w360dp-h800dp-port-xhdpi" to 1.2f,
            "w444dp-h986dp-port-xxhdpi" to 1f,
            "w480dp-h1040dp-port-xxxhdpi" to 1f,
            "w412dp-h1005dp-port-xxhdpi" to 1f,
            "w1005dp-h412dp-land-xxhdpi" to 1f,
            "w345dp-h848dp-port-xxhdpi" to 1f,
            "w841dp-h701dp-land-xxhdpi" to 1f,
            "w355dp-h352dp-port-xxxhdpi" to 1f,
            "w191dp-h360dp-port-xhdpi" to 1f,
            "w1061dp-h744dp-land-xxxhdpi" to 1f,
            "w601dp-h1007dp-port-tvdpi" to 1f,
            "w711dp-h1138dp-port-xxhdpi" to 1f,
            "w1138dp-h711dp-land-xxhdpi" to 1f,
            "w1440dp-h960dp-land-xhdpi" to 1f,
            "w1400dp-h1000dp-land-xhdpi" to 1f,
            "w1480dp-h924dp-land-xhdpi" to 1f,
            "w924dp-h1480dp-port-xhdpi" to 1f,
            "w1720dp-h720dp-land-xhdpi" to 1f,
            "w1920dp-h1080dp-land-xhdpi" to 1f,
            "w1906dp-h1620dp-land-mdpi" to 1f,
            "w2400dp-h900dp-land-hdpi" to 1f,
            "w853dp-h683dp-land-mdpi" to 1f,
            "w1463dp-h914dp-land-200dpi" to 1f,
            "w2880dp-h810dp-land-xhdpi" to 1f,
            "w1728dp-h1080dp-land-xhdpi" to 1f,
            "w1200dp-h600dp-land-hdpi" to 1f,
            "w1152dp-h1258dp-port-hdpi" to 1f,
            "w800dp-h1067dp-port-mdpi" to 1f,
            "w1600dp-h900dp-land-hdpi" to 1f,
            "w1550dp-h582dp-land-198dpi" to 1f,
            "w1706dp-h658dp-land-hdpi" to 1f,
            "w1280dp-h494dp-land-hdpi" to 1f,
            "w1706dp-h960dp-land-hdpi" to 1f,
            "w360dp-h812dp-port-xhdpi" to 1f,
            "w360dp-h806dp-port-xhdpi" to 1f,
            "w360dp-h825dp-port-xhdpi" to 1f,
            "w393dp-h895dp-port-xhdpi" to 1f,
            "w384dp-h832dp-port-xhdpi" to 1f,
            "w360dp-h803dp-port-xxhdpi" to 1f,
            "w412dp-h892dp-port-450dpi" to 1f,
            "w407dp-h904dp-port-440dpi" to 1f,
            "w421dp-h927dp-port-xxhdpi" to 1f,
            "w360dp-h804dp-port-xxhdpi" to 1f,
            "w420dp-h933dp-port-xxhdpi" to 1f,
            "w413dp-h924dp-port-xxhdpi" to 1f,
            "w408dp-h900dp-port-xxhdpi" to 1f,
            "w420dp-h948dp-port-xxhdpi" to 1f,
            "w448dp-h997dp-port-420dpi" to 1f,
            "w400dp-h890dp-port-440dpi" to 1f,
            "w412dp-h905dp-port-xxhdpi" to 1f,
            "w405dp-h896dp-port-440dpi" to 1f,
            "w412dp-h798dp-port-420dpi" to 1f,
            "w372dp-h828dp-port-xxhdpi" to 1f,
            "w370dp-h830dp-port-440dpi" to 1f,
            "w720dp-h780dp-port-440dpi" to 1f,
            "w336dp-h744dp-port-440dpi" to 1f,
            "w683dp-h744dp-port-440dpi" to 1f,
            "w800dp-h1340dp-port-mdpi" to 1f,
            "w533dp-h893dp-port-tvdpi" to 1f,
            "w533dp-h853dp-port-xhdpi" to 1f,
            "w600dp-h1000dp-port-hdpi" to 1f,
            "w1200dp-h800dp-land-xhdpi" to 1f,
            "w1400dp-h920dp-land-xhdpi" to 1f,
            "w1100dp-h720dp-land-xhdpi" to 1f,
            "w960dp-h600dp-land-xhdpi" to 1f,
            "w1500dp-h960dp-land-xhdpi" to 1f,
            "w1000dp-h714dp-land-xhdpi" to 1f,
            "w1472dp-h920dp-land-280dpi" to 1f,
            "w800dp-h500dp-land-hdpi" to 1f,
            "w1400dp-h876dp-land-xhdpi" to 1f,
            "w1500dp-h938dp-land-xhdpi" to 1f,
            "w600dp-h800dp-port-300dpi" to 1f,
            "w360dp-h720dp-port-300dpi" to 1f,
            "w360dp-h820dp-port-xhdpi" to 1f,
            "w426dp-h933dp-port-xxhdpi" to 1f,
            "w418dp-h920dp-port-xxhdpi" to 1f,
            "w340dp-h755dp-port-510dpi" to 1f,
            "w412dp-h960dp-port-420dpi" to 1f,
            "w748dp-h832dp-port-420dpi" to 1f,
            "w396dp-h360dp-land-440dpi" to 1f,
            "w1219dp-h813dp-land-400dpi" to 1f,
            "w1280dp-h854dp-land-400dpi" to 1f,
            "w1120dp-h736dp-land-xhdpi" to 1f,
            "w412dp-h924dp-port-420dpi" to 1f,
            "w412dp-h920dp-port-420dpi" to 1f,
            "w361dp-h804dp-port-xxhdpi" to 1f,
            "w344dp-h882dp-port-420dpi" to 1f,
            "w690dp-h829dp-port-420dpi" to 1f,
            "w360dp-h840dp-port-xhdpi" to 1f,
            "w393dp-h910dp-port-440dpi" to 1f,
            "w808dp-h907dp-port-440dpi" to 1f,
            "w378dp-h896dp-port-420dpi" to 1f,
            "w686dp-h1143dp-port-hdpi" to 1f,
            "w1204dp-h860dp-land-xhdpi" to 1f,
            "w412dp-h824dp-port-xhdpi" to 1f,
            "w2293dp-h960dp-land-mdpi" to 1f,
            "w412dp-h732dp-port-mdpi" to 1f,
            "w1128dp-h752dp-land-mdpi" to 1f,
            "w393dp-h927dp-port-440dpi" to 1f,
            "w727dp-h835dp-port-440dpi" to 1f,
            "w393dp-h873dp-port-440dpi" to 1f,
            "w412dp-h915dp-port-420dpi" to 1f,
            "w412dp-h915dp-port-420dpi" to 1.2f,
            "w873dp-h393dp-land-440dpi" to 1f,
            "w915dp-h412dp-land-420dpi" to 1f,
            "w673dp-h841dp-port-440dpi" to 1f,
            "w1280dp-h480dp-land-hdpi" to 1.2f,
            "w1422dp-h582dp-land-198dpi" to 1f,
            "w412dp-h450dp-port-420dpi" to 1f,
            "w412dp-h300dp-land-420dpi" to 1f,
            "w457dp-h412dp-land-420dpi" to 1f,
            "w300dp-h412dp-port-420dpi" to 1f,
            "w756dp-h813dp-port-xxhdpi" to 1f,
            "w1143dp-h686dp-land-280dpi" to 1f,
            "w1024dp-h576dp-land-200dpi" to 1f,
            "w1024dp-h384dp-land-200dpi" to 1f,
            "w880dp-h360dp-land-321dpi" to 1f,
            "w320dp-h711dp-port-540dpi" to 1f,
            "w444dp-h986dp-port-440dpi" to 1f,
            "w480dp-h1040dp-port-xxhdpi" to 1f,
            "w412dp-h1005dp-port-420dpi" to 1f,
            "w1005dp-h412dp-land-420dpi" to 1f,
            "w345dp-h848dp-port-440dpi" to 1f,
            "w841dp-h701dp-land-420dpi" to 1f,
            "w355dp-h352dp-land-xxhdpi" to 1f,
            "w1061dp-h744dp-land-xxhdpi" to 1f,
            "w711dp-h1138dp-port-360dpi" to 1f,
            "w1138dp-h711dp-land-360dpi" to 1f,
            "w689dp-h600dp-land-200dpi" to 1f,
            "w690dp-h600dp-land-200dpi" to 1f,
            "w691dp-h600dp-land-200dpi" to 1f,
            "w647dp-h600dp-land-200dpi" to 1f,
            "w648dp-h600dp-land-200dpi" to 1f,
            "w649dp-h600dp-land-200dpi" to 1f,
            "w1079dp-h360dp-land-200dpi" to 1f,
            "w1080dp-h360dp-land-200dpi" to 1f,
            "w1081dp-h360dp-land-200dpi" to 1f,
            "w1025dp-h360dp-land-200dpi" to 1f,
            "w1026dp-h360dp-land-200dpi" to 1f,
            "w1027dp-h360dp-land-200dpi" to 1f,
            "w992dp-h479dp-land-200dpi" to 1f,
            "w992dp-h480dp-land-200dpi" to 1f,
            "w992dp-h481dp-land-200dpi" to 1f,
            "w359dp-h792dp-port-200dpi" to 1f,
            "w360dp-h792dp-port-200dpi" to 1f,
            "w361dp-h792dp-port-200dpi" to 1f,
            "w744dp-h359dp-land-200dpi" to 1f,
            "w744dp-h360dp-land-200dpi" to 1f,
            "w744dp-h361dp-land-200dpi" to 1f,
            "w319dp-h684dp-port-200dpi" to 1f,
            "w320dp-h684dp-port-200dpi" to 1f,
            "w321dp-h684dp-port-200dpi" to 1f,
            "w385dp-h368dp-land-200dpi" to 1f,
            "w386dp-h368dp-land-200dpi" to 1f,
            "w387dp-h368dp-land-200dpi" to 1f,
            "w398dp-h351dp-land-200dpi" to 1f,
            "w398dp-h352dp-land-200dpi" to 1f,
            "w398dp-h353dp-land-200dpi" to 1f,
            "w599dp-h953dp-port-200dpi" to 1f,
            "w600dp-h953dp-port-200dpi" to 1f,
            "w601dp-h953dp-port-200dpi" to 1f,
            "w537dp-h814dp-port-200dpi" to 1f,
            "w538dp-h814dp-port-200dpi" to 1f,
            "w539dp-h814dp-port-200dpi" to 1f,
            "w721dp-h930dp-port-200dpi" to 1f,
            "w722dp-h930dp-port-200dpi" to 1f,
            "w723dp-h930dp-port-200dpi" to 1f,
            "w905dp-h705dp-land-200dpi" to 1f,
            "w906dp-h705dp-land-200dpi" to 1f,
            "w907dp-h705dp-land-200dpi" to 1f,
            "w615dp-h616dp-port-200dpi" to 1f,
            "w616dp-h616dp-port-200dpi" to 1f,
            "w617dp-h616dp-land-200dpi" to 1f,
            "w355dp-h352dp-land-xxxhdpi" to 1f,
            "w1280dp-h720dp-land-mdpi" to 0.5f,
            "w1280dp-h720dp-land-mdpi" to 0.75f,
            "w1280dp-h720dp-land-mdpi" to 1.25f,
            "w1280dp-h720dp-land-mdpi" to 1.5f,
            "w1280dp-h720dp-land-mdpi" to 2f,
            "w1024dp-h600dp-land-mdpi" to 0.5f,
            "w1024dp-h600dp-land-mdpi" to 0.95f,
            "w1024dp-h600dp-land-mdpi" to 1.05f,
            "w1024dp-h600dp-land-mdpi" to 1.5f,
            "w1024dp-h600dp-land-mdpi" to 2f,
            "w800dp-h1280dp-port-hdpi" to 0.75f,
            "w800dp-h1280dp-port-hdpi" to 1.1f,
            "w800dp-h1280dp-port-hdpi" to 1.5f,
            "w800dp-h1280dp-port-hdpi" to 1.75f,
            "w800dp-h1280dp-port-hdpi" to 2f,
            "w412dp-h915dp-port-420dpi" to 0.75f,
            "w412dp-h915dp-port-420dpi" to 0.9f,
            "w412dp-h915dp-port-420dpi" to 1.1f,
            "w412dp-h915dp-port-420dpi" to 1.25f,
            "w412dp-h915dp-port-420dpi" to 1.4f
        )

    internal data class LoadedMatrix(
        val sourceFile: java.io.File?,
        val jsonProfiles: List<Pair<String, Float>>,
        val allSizes: List<Pair<String, Float>>
    )

    internal fun loadDevicesJson(file: java.io.File): List<Pair<String, Float>> {
        val root = json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
        val devices = requireNotNull(root["devices"]) { "Missing 'devices' array in ${file.path}" }.jsonArray
        require(devices.isNotEmpty()) { "Empty 'devices' array in ${file.path}" }
        val loaded = linkedSetOf<Pair<String, Float>>()
        val duplicates = mutableListOf<String>()
        for ((index, element) in devices.withIndex()) {
            val entry = element.jsonObject
            val qualifiers = entry["qualifiers"]?.jsonPrimitive?.contentOrNull?.trim()
                ?: error("Missing 'qualifiers' at devices[$index] in ${file.path}")
            require(QUALIFIER_REGEX.matches(qualifiers)) {
                "Invalid qualifiers '$qualifiers' at devices[$index] in ${file.path}"
            }
            val scaleElement = entry["scale"]
            val scale = if (scaleElement == null) {
                1f
            } else {
                scaleElement.jsonPrimitive.floatOrNull
                    ?: error("Invalid numeric 'scale' at devices[$index] ($qualifiers) in ${file.path}")
            }
            require(scale in 0.5f..2f && scaleElement?.jsonPrimitive?.isString != true) {
                "Invalid UI scale $scale at devices[$index] ($qualifiers) in ${file.path}"
            }
            val pair = qualifiers to scale
            if (!loaded.add(pair)) {
                duplicates.add("$qualifiers x$scale (index $index)")
            }
        }
        check(duplicates.isEmpty() && loaded.size == devices.size) {
            "Expected ${devices.size} unique (qualifiers, scale) profiles in ${file.path}, got ${loaded.size}; duplicates: ${duplicates.joinToString()}"
        }
        return loaded.toList()
    }

    internal val loaded: LoadedMatrix by lazy {
        val jsonFile = DeviceMatrixFiles.findDevicesJson()
        if (jsonFile == null) {
            // Only CI without the gitignored .gemini/ directory falls back to the synced list.
            return@lazy LoadedMatrix(sourceFile = null, jsonProfiles = emptyList(), allSizes = FALLBACK_SIZES)
        }
        // Fail loudly on any parse/schema/count error when devices_and_dpi.json exists on disk.
        val fromJson = loadDevicesJson(jsonFile)
        check(fromJson == FALLBACK_SIZES) {
            "Local geometry matrix differs from the CI list. Check count, order, qualifiers and scales in $jsonFile"
        }
        LoadedMatrix(sourceFile = jsonFile, jsonProfiles = fromJson, allSizes = fromJson)
    }

    internal val ALL_SIZES: List<Pair<String, Float>>
        get() = loaded.allSizes

    fun casesForShard(shardIndex: Int, shardCount: Int = 8): List<Array<Any>> {
        val shardSizes = ALL_SIZES.filterIndexed { index, _ -> index % shardCount == shardIndex }
        return SCREENS.flatMap { s -> shardSizes.map { (q, k) -> arrayOf<Any>(s, q, k) } }
    }
}

@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28, 30, 33, 35, 36], application = Application::class)
class LayoutAuditPart1Test(screen: String, qualifiers: String, scale: Float) : LayoutAuditBase(screen, qualifiers, scale) {
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} {1} x{2}")
        fun cases(): List<Array<Any>> = LayoutAuditMatrix.casesForShard(0, 8)
    }
}

@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28, 30, 33, 35, 36], application = Application::class)
class LayoutAuditPart2Test(screen: String, qualifiers: String, scale: Float) : LayoutAuditBase(screen, qualifiers, scale) {
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} {1} x{2}")
        fun cases(): List<Array<Any>> = LayoutAuditMatrix.casesForShard(1, 8)
    }
}

@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28, 30, 33, 35, 36], application = Application::class)
class LayoutAuditPart3Test(screen: String, qualifiers: String, scale: Float) : LayoutAuditBase(screen, qualifiers, scale) {
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} {1} x{2}")
        fun cases(): List<Array<Any>> = LayoutAuditMatrix.casesForShard(2, 8)
    }
}

@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28, 30, 33, 35, 36], application = Application::class)
class LayoutAuditPart4Test(screen: String, qualifiers: String, scale: Float) : LayoutAuditBase(screen, qualifiers, scale) {
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} {1} x{2}")
        fun cases(): List<Array<Any>> = LayoutAuditMatrix.casesForShard(3, 8)
    }
}

@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28, 30, 33, 35, 36], application = Application::class)
class LayoutAuditPart5Test(screen: String, qualifiers: String, scale: Float) : LayoutAuditBase(screen, qualifiers, scale) {
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} {1} x{2}")
        fun cases(): List<Array<Any>> = LayoutAuditMatrix.casesForShard(4, 8)
    }
}

@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28, 30, 33, 35, 36], application = Application::class)
class LayoutAuditPart6Test(screen: String, qualifiers: String, scale: Float) : LayoutAuditBase(screen, qualifiers, scale) {
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} {1} x{2}")
        fun cases(): List<Array<Any>> = LayoutAuditMatrix.casesForShard(5, 8)
    }
}

@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28, 30, 33, 35, 36], application = Application::class)
class LayoutAuditPart7Test(screen: String, qualifiers: String, scale: Float) : LayoutAuditBase(screen, qualifiers, scale) {
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} {1} x{2}")
        fun cases(): List<Array<Any>> = LayoutAuditMatrix.casesForShard(6, 8)
    }
}

@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28, 30, 33, 35, 36], application = Application::class)
class LayoutAuditPart8Test(screen: String, qualifiers: String, scale: Float) : LayoutAuditBase(screen, qualifiers, scale) {
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} {1} x{2}")
        fun cases(): List<Array<Any>> = LayoutAuditMatrix.casesForShard(7, 8)
    }
}

/** What the audit looks for in the semantics of a screen. Pure over the nodes; the messages name the culprits. */
internal object LayoutAudit {
    private const val MIN_TARGET_DP = 40f
    private const val TOLERANCE_PX = 1.5f

    /** [scale]: the interface scale the user chose; a target is 40 dp of the design, so 32 dp at 80%. */
    fun of(nodes: List<SemanticsNode>, window: Rect, scale: Float = 1f): List<String> {
        val density = nodes.firstOrNull()?.layoutInfo?.density?.density ?: 1f
        val problems = mutableListOf<String>()
        val clickable = nodes.filter { it.config.getOrNull(SemanticsActions.OnClick) != null && it.config.getOrNull(SemanticsProperties.Disabled) == null }
        // A scrim (a click-catcher over the whole window) puts everything before it underneath: only what is above counts
        val scrimIndex = clickable.indexOfLast { area(it.boundsInRoot) >= 0.9f * area(window) }
        val top = if (scrimIndex >= 0) clickable.drop(scrimIndex + 1) else clickable
        for (node in top) {
            val name = nameOf(node)
            val whole = Rect(node.positionInRoot, node.size.let { androidx.compose.ui.geometry.Size(it.width.toFloat(), it.height.toFloat()) })
            if (!scrolls(node)) {
                if (!contains(window, whole)) problems += "$name sticks out of the screen: ${rectDp(whole, density)}"
                else if (area(node.boundsInRoot) < 0.97f * area(whole)) problems += "$name is cut by its container: ${rectDp(node.boundsInRoot, density)} of ${rectDp(whole, density)}"
            }
            // Scrolled out of view (a panel that scrolls on a short screen): its touch area is not known here, it is
            // checked where it is in view
            if (scrolls(node) && area(node.boundsInRoot) < 0.97f * area(whole)) continue
            val grow = node.touchBoundsInRoot.let { max(0f, it.width - node.boundsInRoot.width) to max(0f, it.height - node.boundsInRoot.height) }
            val w = (whole.width + grow.first) / density
            val h = (whole.height + grow.second) / density
            if (min(w, h) < MIN_TARGET_DP * scale - 0.5f) problems += "$name is only ${"%.0f".format(w)}×${"%.0f".format(h)} dp to hit"
        }
        // Two buttons over each other: neither inside the other in the tree, their visible parts meet
        for (i in top.indices) for (j in i + 1 until top.size) {
            val a = top[i]
            val b = top[j]
            if (related(a, b)) continue
            val meet = a.boundsInRoot.intersect(b.boundsInRoot)
            if (meet.width > 2 * density && meet.height > 2 * density) {
                problems += "${nameOf(a)} and ${nameOf(b)} overlap by ${"%.0f".format(meet.width / density)}×${"%.0f".format(meet.height / density)} dp"
            }
        }
        // Cut text: a line taller or wider than the place it got (an ellipsis is not a cut)
        for (node in nodes) {
            val action = node.config.getOrNull(SemanticsActions.GetTextLayoutResult) ?: continue
            val results = mutableListOf<TextLayoutResult>()
            action.action?.invoke(results)
            val layout = results.firstOrNull() ?: continue
            // A text too long for its place ends in an ellipsis on purpose; cut off without one, it is the problem
            val over = layout.didOverflowHeight
            if (over && layout.lineCount > 0 && !layout.isLineEllipsized(layout.lineCount - 1) && node.boundsInRoot.height > 0f) {
                problems += "text «${layout.layoutInput.text.text.take(40)}» is cut off"
            }
            // A button says what it does in full: "Те…" is no label (a track's long title may end in "…")
            // (a card with a title and an artist is content, not a label: only a button with one line of words)
            val button = node.config.getOrNull(SemanticsProperties.Role) == Role.Button && node.config.getOrNull(SemanticsActions.OnClick) != null &&
                node.config.getOrNull(SemanticsProperties.Text)?.size == 1
            if (button && layout.lineCount > 0 && layout.isLineEllipsized(layout.lineCount - 1)) {
                problems += "button label «${layout.layoutInput.text.text.take(40)}» is cut to an ellipsis"
            }
        }
        return problems.distinct()
    }

    private fun scrolls(node: SemanticsNode): Boolean {
        var p = node.parent
        while (p != null) {
            if (p.config.getOrNull(SemanticsActions.ScrollBy) != null) return true
            p = p.parent
        }
        return false
    }

    private fun related(a: SemanticsNode, b: SemanticsNode): Boolean = ancestor(a, b) || ancestor(b, a)

    private fun ancestor(a: SemanticsNode, of: SemanticsNode): Boolean {
        var p = of.parent
        while (p != null) {
            if (p.id == a.id) return true
            p = p.parent
        }
        return false
    }

    private fun contains(outer: Rect, inner: Rect) =
        inner.left >= outer.left - TOLERANCE_PX && inner.top >= outer.top - TOLERANCE_PX &&
            inner.right <= outer.right + TOLERANCE_PX && inner.bottom <= outer.bottom + TOLERANCE_PX

    private fun area(r: Rect) = max(0f, r.width) * max(0f, r.height)

    private fun rectDp(r: Rect, d: Float) = "[${(r.left / d).toInt()},${(r.top / d).toInt()} ${(r.width / d).toInt()}×${(r.height / d).toInt()} dp]"

    private fun nameOf(node: SemanticsNode): String {
        val c = node.config
        val label = c.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()
            ?: c.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text
            ?: c.getOrNull(SemanticsActions.OnClick)?.label
            ?: c.getOrNull(SemanticsProperties.TestTag)
            ?: "#${node.id}"
        return "«${label.take(40)}»"
    }
}
