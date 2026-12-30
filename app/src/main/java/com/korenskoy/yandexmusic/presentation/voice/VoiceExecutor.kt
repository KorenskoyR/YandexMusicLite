package com.korenskoy.yandexmusic.presentation.voice

import android.os.SystemClock
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.PlaybackQueue
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.domain.model.RepeatMode
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import com.korenskoy.yandexmusic.presentation.main.components.MainTab
import com.korenskoy.yandexmusic.presentation.voice.VoiceResult.Companion.Done
import com.korenskoy.yandexmusic.presentation.voice.VoiceResult.Companion.End
import com.korenskoy.yandexmusic.presentation.voice.VoiceResult.Companion.Playback
import com.korenskoy.yandexmusic.presentation.voice.VoiceResult.Companion.unavailable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** One instance per dialogue, never shared across accounts or retained after an activity recreation. */
internal class VoiceExecutor(
    private val environment: () -> VoiceEnvironment,
    private val fromSearch: Boolean = false,
    private val ask: suspend (VoicePrompt) -> String?
) {
    private val initial = environment()
    private val account = initial.uid
    private val original = initial.current?.idString
    private val vm = initial.vm
    private val revision = vm.voicePlaybackRevision
    private val session = vm.voiceSessionId
    private val generation = vm.voiceAccountGeneration
    private var shown: VoiceList? = null
    private val changed = unavailable("Список изменился. Откройте его ещё раз")
    private val noTrack = unavailable("Сначала выберите трек")
    private val plusRequired = unavailable(initial.context.getString(R.string.catalogue_requires_plus))
    private val unsupported = unavailable("Это действие недоступно для текущего источника")

    fun parse(phrase: String) = VoiceGrammar.parse(phrase, fromSearch, choosing = shown != null)

    fun sameSession() =
        session == vm.voiceSessionId && generation == vm.voiceAccountGeneration &&
        account == initial.uid && original == initial.current?.idString && revision == vm.voicePlaybackRevision

    suspend fun execute(command: VoiceIntent): VoiceResult {
        if (!sameSession()) return End
        val profile = vm.activeAccount.value
        if (profile?.hasVerifiedActivePlus() != true && command.requiresCatalogue(profile?.hasDownloadAccess() == true)) return plusRequired
        // A command may need an explicit answer first, for example which artist to open.
        // Only the optional next turn is suppressed, after the chosen action has run.
        val result = dispatch(command)
        if (!command.opensScreen(fromSearch)) return result
        shown = null
        return if (result.finish) result else result.copy(finish = true)
    }

    private suspend fun dispatch(command: VoiceIntent): VoiceResult {
        val env = environment()
        return when (command) {
            is VoiceIntent.Refuse -> unavailable(command.reason)
            is VoiceIntent.Consent, is SensitiveAction -> unavailable("Сначала запросите действие")
            is VoiceIntent.Settings -> env.open(command.page)
            is VoiceIntent.Switch -> env.switch(command)
            is VoiceIntent.Scale -> env.setScale(command.percent)
            is VoiceIntent.Crossfade -> {
                env.actions.onCrossfadeChange(command.seconds)
                VoiceResult(if (command.seconds == 0) "Кроссфейд выключен" else "Кроссфейд ${command.seconds} с")
            }
            is VoiceIntent.Timer -> {
                vm.setSleepTimer(command.minutes)
                VoiceResult("Таймер на ${command.minutes} мин")
            }
            is VoiceIntent.History -> {
                shown = null
                if (command.action == VoiceHistoryAction.CLEAR) return End
                env.overlays.dismiss()
                env.history(command.action)
                if (command.action == VoiceHistoryAction.PREVIOUS) Playback else Done
            }
            is VoiceIntent.Open -> env.visit(command.target)
            is VoiceIntent.Media -> media(command)
            is VoiceIntent.Playlist -> playlist(command)
            is VoiceIntent.Select -> select(command.ordinal)
            is VoiceIntent.Spoken -> {
                if (vm.continueSpoken(command.book, command.title, command.part)) Playback else End
            }
            is VoiceIntent.Seek -> seek(command)
            is VoiceIntent.Mood -> tune { copy(mood = command.mood) }
            is VoiceIntent.Language -> tune { copy(language = command.language) }
            is VoiceIntent.Variety -> tune { copy(diversity = command.diversity) }
            is VoiceIntent.Style -> tune { copy(style = command.style) }
            is VoiceOp -> action(command)
        }
    }

    private suspend fun media(command: VoiceIntent.Media): VoiceResult {
        if (command.play) {
            return if (vm.playByVoice(command.phrase)) Playback else End
        }
        val env = environment()
        shown = null
        if (!fromSearch) env.visit(VoiceDestination.SEARCH)
        if (command.phrase.length < 2) return unavailable("Уточните название")
        val search = env.search
        search.searchImmediate(command.phrase)
        search.rememberQuery()
        // The newly opened tab owns the query and its error state. Only an in-place selection needs to wait.
        if (!fromSearch) return End
        val ready = withTimeoutOrNull(8_000L) { search.isSearching.first { !it } }
        if (!sameSession() || search.query.value != command.phrase) return End
        if (ready == null) return unavailable("Поиск ещё не завершён")
        if (search.searchError.value) return unavailable("Не удалось выполнить поиск")
        if (search.results.value.isEmpty()) return unavailable("Нет треков для выбора")
        shown = env.searchSnapshot()
        return Done
    }

    private fun select(ordinal: Int): VoiceResult {
        val previous = shown ?: return unavailable("Сначала откройте список треков")
        val env = environment()
        val tracks = env.currentResults(previous) ?: return changed
        val chosen = tracks.getOrNull(previous.offset + ordinal - 1) ?: return unavailable("В списке нет такого номера")
        if (vm.activeAccount.value?.allowsPlayback(
                personal = chosen.isLocal && chosen.localUri?.startsWith("content://") == true,
                station = chosen.isRadio
            ) != true
        ) return plusRequired
        vm.playTrack(chosen.idString, tracks, PlaylistSource.SEARCH)
        return Playback
    }

    private suspend fun enqueue(append: Boolean): VoiceResult {
        val env = environment()
        val list = shown ?: return unavailable("Сначала найдите трек или откройте список")
        if (env.current?.isRadio != false) return unsupported
        val tracks = env.currentResults(list) ?: return changed
        val candidates = tracks.drop(list.offset).take(3)
        val number = choose("Какую песню добавить?", candidates.map { it.label() }) ?: return End
        if (!sameSession() || environment().currentResults(list) == null) return changed
        val track = candidates[number]
        if (track.idString == original || track.isRadio) return unavailable("Выберите другой трек")
        vm.enqueueNext(track)
        if (append) {
            val last = vm.currentPlaylist.value.lastOrNull()?.idString
            if (last != null && last != track.idString) vm.moveInQueue(track.idString, last)
        }
        return Done
    }

    private suspend fun more(): VoiceResult {
        val list = shown ?: return unavailable("Сначала откройте список треков")
        val env = environment()
        val results = env.currentResults(list) ?: return changed
        val next = list.copy(offset = list.offset + 3)
        val tracks = results.drop(next.offset).take(3)
        if (tracks.isEmpty()) return unavailable("Больше треков нет")
        shown = next
        val choice = choose("Что включить?", tracks.map { it.label() }, alwaysAsk = true) ?: return End
        return select(choice + 1)
    }

    private suspend fun choose(title: String, names: List<String>, alwaysAsk: Boolean = false): Int? {
        if (names.isEmpty() || names.size > 3) return null
        if (names.size == 1 && !alwaysAsk) return 0
        val body = names.mapIndexed { i, name -> "${i + 1}. ${name.take(70)}" }.joinToString("\n")
        val choices = listOf("Первый", "Второй", "Третий").take(names.size)
        val reply = ask(VoicePrompt(title, body, choices)) ?: return null
        if (!sameSession()) return null
        val selected = VoiceGrammar.parse(reply, choosing = true) as? VoiceIntent.Select ?: return null
        return (selected.ordinal - 1).takeIf { it in names.indices }
    }

    private suspend fun playlist(command: VoiceIntent.Playlist): VoiceResult {
        val env = environment()
        val playlists = env.playlists
        val name = command.name.trim()
        if (name.isBlank() || name.length > 100) return unavailable("Уточните название плейлиста")
        if (command.operation == PlaylistAction.CREATE) {
            playlists.create(name)
            return Done
        }
        fun matches() = (playlists.playlists.value + if (command.operation == PlaylistAction.ADD) {
            emptyList()
        } else playlists.saved.value).filter { VoiceGrammar.normalize(it.title.orEmpty()) == VoiceGrammar.normalize(name) }
            .distinctBy { it.ownerUid to it.kindString }
        val options = matches()
        if (options.isEmpty()) return unavailable("Такого плейлиста в коллекции нет")
        if (options.size > 3) return unavailable("Нашлось больше трёх плейлистов с этим названием. Откройте коллекцию")
        val index = choose("Какой плейлист?", options.map { "${it.title.orEmpty()} · треков ${it.trackCount}" }) ?: return End
        if (!sameSession() || options != matches()) return changed
        val playlist = options[index]
        if (command.operation == PlaylistAction.ADD) {
            val current = env.current ?: return noTrack
            if (current.isLocal || current.isRadio || current.isSpoken) return unsupported
            playlists.quickAdd(playlist, current)
            return Done
        }
        env.visit(VoiceDestination.PLAYLISTS)
        playlists.open(playlist)
        if (command.operation == PlaylistAction.OPEN) return Done
        val opened = withTimeoutOrNull(8_000L) { playlists.opened.first { it?.isLoading != true } }
        if (opened == null || opened.failed || opened.tracks.isEmpty()) return unavailable("Не удалось загрузить плейлист")
        if (!sameSession() || opened.playlist != playlist) return changed
        playlists.play(shuffle = false)
        return Playback
    }

    private suspend fun action(op: VoiceOp): VoiceResult {
        val env = environment()
        val track = env.current
        return when (op) {
            VoiceOp.END, VoiceOp.CANCEL -> End
            VoiceOp.HELP -> {
                env.overlays.help = true
                Done
            }
            VoiceOp.MORE -> more()
            VoiceOp.BACK -> {
                shown = null
                if (env.overlays.help) env.overlays.help = false
                else if (env.overlays.page != null || env.overlays.carTimer) env.overlays.dismiss()
                else env.back()
                Done
            }
            VoiceOp.PAUSE, VoiceOp.RESUME -> {
                if (track == null) return noTrack
                vm.setPlayingByVoice(op == VoiceOp.RESUME)
                Playback
            }
            VoiceOp.NEXT, VoiceOp.PREVIOUS -> {
                if (track == null) return noTrack
                if (op == VoiceOp.NEXT) vm.playNext() else vm.playPrev()
                Playback
            }
            VoiceOp.NOW -> track?.let { VoiceResult(it.label()) } ?: noTrack
            VoiceOp.UP_NEXT -> env.next()?.let { VoiceResult(it.label()) } ?: unavailable("Следующий трек пока неизвестен")
            VoiceOp.ENQUEUE, VoiceOp.APPEND -> enqueue(op == VoiceOp.APPEND)
            VoiceOp.LIKE, VoiceOp.UNLIKE, VoiceOp.DISLIKE -> reaction(op, track ?: return noTrack)
            VoiceOp.UNDISLIKE -> undoDislike(track)
            VoiceOp.REPEAT_ALL, VoiceOp.REPEAT_OFF, VoiceOp.REPEAT_ONE,
            VoiceOp.SHUFFLE_OFF, VoiceOp.SHUFFLE_ON -> queueMode(op, track ?: return noTrack)
            VoiceOp.ARTIST, VoiceOp.ALBUM, VoiceOp.SHARE, VoiceOp.DOWNLOAD -> details(op, track ?: return noTrack)
            VoiceOp.TIMER_LEFT, VoiceOp.CANCEL_TIMER, VoiceOp.END_OF_TRACK -> timer(op)
            VoiceOp.PLAY_WAVE -> {
                vm.playMyVibe()
                Playback
            }
            VoiceOp.TRACK_WAVE -> {
                if (track == null) return noTrack
                if (track.isRadio || track.isLocal || track.isSpoken) return unsupported
                vm.startTrackWave(track)
                Playback
            }
            VoiceOp.SHAKE -> {
                vm.shakeWave()
                Done
            }
            VoiceOp.STYLE -> {
                val tuning = vm.waveTuning.value
                VoiceResult(if (tuning.favoriteArtistsOnly) "Только любимые исполнители" else "Стиль — ${VoiceCommands.styleName(tuning.style)}")
            }
            VoiceOp.ENTER_CAR, VoiceOp.EXIT_CAR -> {
                if (op == VoiceOp.EXIT_CAR && env.settings.carOnlyMode) return End
                env.overlays.dismiss()
                env.expand(false)
                if (op == VoiceOp.ENTER_CAR) env.switchTab(MainTab.CAR)
                else if (env.car) env.switchTab(env.previous.takeUnless { it == MainTab.CAR } ?: MainTab.HOME)
                Done
            }
            else -> env.preference(op)
        }
    }

    private fun seek(command: VoiceIntent.Seek): VoiceResult {
        val track = initial.current ?: return noTrack
        if (track.isRadio) return unsupported
        val from = if (command.relative) vm.progress.value else 0L
        val target = (from + command.seconds * 1_000L).coerceAtLeast(0L)
        val duration = track.durationMs?.takeIf { it > 0L }
        if (duration != null && target >= duration) return unavailable("Названная позиция за пределами трека")
        vm.seekTo(target)
        return Done
    }

    private fun tune(change: WaveTuning.() -> WaveTuning): VoiceResult {
        val tuning = vm.waveTuning.value
        if (tuning.favoriteArtistsOnly) return unavailable("Сначала скажите «Верни обычную волну»")
        val next = tuning.change()
        if (next != tuning) vm.setWaveTuning(next)
        return Done
    }

    private fun queueMode(op: VoiceOp, track: TrackDetailsDto): VoiceResult {
        val waveRepeat = vm.currentSource.value == com.korenskoy.yandexmusic.data.player.PlaylistSource.VIBE &&
            !track.isRadio && (op == VoiceOp.REPEAT_ONE || op == VoiceOp.REPEAT_OFF)
        if (!waveRepeat && !PlaybackQueue.supportsRepeatAndShuffle(vm.currentSource.value, track.isRadio)) return unsupported
        if (op == VoiceOp.SHUFFLE_ON || op == VoiceOp.SHUFFLE_OFF) {
            if (vm.shuffled.value != (op == VoiceOp.SHUFFLE_ON)) vm.toggleShuffle()
            return Done
        }
        val desired = when (op) {
            VoiceOp.REPEAT_ONE -> RepeatMode.ONE
            VoiceOp.REPEAT_ALL -> RepeatMode.ALL
            else -> RepeatMode.OFF
        }
        repeat(2) { if (vm.repeatMode.value != desired) vm.cycleRepeatMode() }
        return if (vm.repeatMode.value == desired) Done else unsupported
    }

    private suspend fun undoDislike(current: TrackDetailsDto?): VoiceResult {
        val recent = initial.voice.lastDislike?.takeIf { SystemClock.elapsedRealtime() - it.second in 0..30_000L }?.first
        val target = recent ?: current ?: return noTrack
        if (target.isRadio || target.isLocal || target.isSpoken) return unsupported
        if (recent != null && recent.idString != current?.idString) {
            val reply = ask(VoicePrompt("Снять дизлайк с предыдущего трека?", recent.label(), listOf("Сними дизлайк", "Отмена")))
            if (reply == null || !sameSession() || VoiceGrammar.parse(reply) != VoiceOp.UNDISLIKE) return End
        }
        if (!vm.undoDislikeByVoice(target)) return unavailable("Не удалось подтвердить и снять дизлайк")
        initial.voice.lastDislike = null
        return VoiceResult("Дизлайк снят")
    }

    private fun reaction(op: VoiceOp, track: TrackDetailsDto): VoiceResult {
        if (track.isLocal) return unsupported
        if (op == VoiceOp.DISLIKE) {
            if (track.isRadio || track.isSpoken) return unsupported
            initial.voice.lastDislike = track to SystemClock.elapsedRealtime()
            vm.dislikeTrack(track)
            return Playback
        }
        val like = op == VoiceOp.LIKE
        if (track.isRadio) {
            val station = track.idString.removePrefix("radio_")
            val radio = initial.radio
            if (like != (station in radio.favoriteStationIds.value)) radio.toggleFavorite(station)
        } else if (like != (track.likeKey in vm.likedTrackIds.value)) {
            vm.toggleLike(track)
        }
        return Done
    }

    private suspend fun details(op: VoiceOp, track: TrackDetailsDto): VoiceResult {
        if (track.isLocal || track.isRadio) return unsupported
        val env = environment()
        when (op) {
            VoiceOp.ARTIST -> {
                val artists = track.artists.filter { it.idString != null }.distinctBy { it.idString }.take(3)
                if (artists.isEmpty()) return unavailable("Исполнитель неизвестен")
                val index = choose("Какого исполнителя открыть?", artists.map { it.name.orEmpty() }) ?: return End
                val artist = artists[index]
                env.expand(false)
                env.catalog.openArtist(artist.idString ?: return unsupported, artist.name.orEmpty())
            }
            VoiceOp.ALBUM -> {
                val id = track.albumId ?: return unavailable("Альбом неизвестен")
                env.expand(false)
                env.catalog.openAlbum(id, track.albums.firstOrNull()?.title.orEmpty())
            }
            VoiceOp.SHARE -> {
                env.share(track)
                return End
            }
            VoiceOp.DOWNLOAD -> vm.downloadTrack(track)
            else -> return unsupported
        }
        return Done
    }

    private fun timer(op: VoiceOp): VoiceResult {
        when (op) {
            VoiceOp.CANCEL_TIMER -> vm.cancelSleepTimer()
            VoiceOp.END_OF_TRACK -> {
                if (initial.current?.isRadio != false) return unsupported
                vm.setSleepAtEndOfTrack()
            }
            else -> {
                val timer = vm.sleepTimer.value ?: return VoiceResult("Таймер выключен")
                val end = timer.endsAtElapsedMs ?: return VoiceResult("Таймер до конца трека")
                val minutes = ((end - SystemClock.elapsedRealtime()).coerceAtLeast(0) + 59_999) / 60_000
                return VoiceResult("Осталось $minutes мин")
            }
        }
        return Done
    }

    private fun TrackDetailsDto.label(): String =
        (listOfNotNull(title) + artists.mapNotNull { it.name }).joinToString(" · ").ifBlank { "Без названия" }
}
