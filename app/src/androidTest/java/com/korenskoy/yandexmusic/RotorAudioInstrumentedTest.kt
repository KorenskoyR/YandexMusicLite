package com.korenskoy.yandexmusic

import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.korenskoy.yandexmusic.data.dto.RotorSessionNewRequest
import com.korenskoy.yandexmusic.data.dto.RotorSessionResponseDto
import com.korenskoy.yandexmusic.data.dto.RotorSessionTracksRequest
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.player.PlaybackController
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.di.NetworkModule
import com.korenskoy.yandexmusic.domain.model.WaveStyle
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import com.korenskoy.yandexmusic.domain.repository.AccountSession
import com.korenskoy.yandexmusic.domain.repository.PlayerRepository
import com.korenskoy.yandexmusic.presentation.main.MainViewModel
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Explicitly opted-in test profile on a disposable emulator only. Decode two pages per
 * style as finite queues so we do not change the account's Wave settings or send skips.
 * Only counts leave the device. Playback here is distinct from testing the Wave UI.
 */
@RunWith(AndroidJUnit4::class)
class RotorAudioInstrumentedTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val json = NetworkModule.provideJson()

    private fun report(summary: String) {
        inst.sendStatus(0, Bundle().apply { putString("stream", "\nrotorAudio $summary\n") })
    }

    private fun property(name: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand("getprop $name"))
            .bufferedReader().use { it.readText().trim() }

    private suspend fun pages(owner: AccountSession, api: RotorProbeApi, style: WaveStyle): List<TrackDetailsDto> {
        val tuning = WaveTuning(style = style)
        val request = RotorSessionNewRequest(
            seeds = tuning.toRotorSeeds(), queue = emptyList(), includeTracksInResponse = true,
            child = tuning.isChildMode, allowExplicit = tuning.allowExplicit
        )
        owner.checkCurrent()
        val raw = checkNotNull(api.recommendations(owner, json.encodeToJsonElement(request).jsonObject).result)
        val page = json.decodeFromJsonElement<RotorSessionResponseDto>(raw)
        check(!page.terminated && !page.unknownSession)
        val first = page.sequence.mapNotNull { it.track }
        check(first.isNotEmpty())
        owner.checkCurrent()
        val more = api.more(owner, checkNotNull(page.radioSessionId), RotorSessionTracksRequest(first.map { it.idString }))
        val second = json.decodeFromJsonElement<RotorSessionResponseDto>(checkNotNull(more.result))
        owner.checkCurrent()
        check(!second.terminated && !second.unknownSession)
        val all = first + second.sequence.mapNotNull { it.track }
        val distinct = all.distinctBy { it.idString }
        report("${style.name} first=${first.size} second=${all.size - first.size} unique=${distinct.size}")
        return distinct.take(10)
    }

    @Test
    fun renderRecommendations() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("rotorProbe") == "decode" && args.getString("ymlLab") == "disposable")
        check(property("ro.boot.qemu") == "1")
        val name = property("ro.boot.qemu.avd_name")
        check(name.startsWith("YMLBase_") && name == args.getString("testAvd"))
        val entry = EntryPointAccessors.fromApplication(
            inst.targetContext.applicationContext, ListeningProbeAccess::class.java
        )
        val api = entry.retrofit().create(RotorProbeApi::class.java)
        val owner = checkNotNull(entry.listeningSync().session())
        val styles = listOf(WaveStyle.ANY, WaveStyle.CLASSICAL, WaveStyle.CHANSON) +
            WaveStyle.entries.filter { it !in setOf(WaveStyle.ANY, WaveStyle.CLASSICAL, WaveStyle.CHANSON) }
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var controller: PlaybackController
            activity.onActivity {
                val vm = ViewModelProvider(it)[MainViewModel::class.java]
                controller = vm.javaClass.getDeclaredField("playbackController").run {
                    isAccessible = true
                    get(vm) as PlaybackController
                }
            }
            val repo = controller.javaClass.getDeclaredField("playerRepository").run {
                isAccessible = true
                get(controller) as PlayerRepository
            }
            withTimeout(20_000) { controller.isSessionRestored.first { it } }
            var misses = 0
            var total = 0
            var automatic = 0
            val heard = mutableSetOf<String>()
            try {
                for (style in styles) {
                    val queue = pages(owner, api, style)
                    var rendered = 0
                    for ((index, track) in queue.withIndex()) {
                        owner.checkCurrent()
                        // Include the boundary between the two pages. Seek within the outgoing
                        // item, then let the production queue decide whether and when to advance.
                        val auto = (style == WaveStyle.CLASSICAL || style == WaveStyle.CHANSON) &&
                            index in 1..6 && repo.soundingTrackId.value == queue[index - 1].idString
                        inst.runOnMainSync {
                            if (auto) {
                                val duration = repo.getPlayer().duration
                                check(duration > 20_000)
                                controller.seekTo(duration - 12_000)
                            } else {
                                controller.playTrack(
                                    track.idString, queue, PlaylistSource.SEARCH, crossfade = false,
                                    respectShufflePin = false, queueIndex = index
                                )
                            }
                        }
                        val advanced = withTimeoutOrNull(30_000) {
                            repo.soundingTrackId.first { it == track.idString }
                            val start = repo.progress.value
                            repo.progress.first {
                                it >= start + 2_000 && repo.soundingTrackId.value == track.idString &&
                                    repo.currentTrackId.value == track.idString && repo.isPlaying.value && !repo.isBuffering.value
                            }
                        }
                        if (advanced != null) {
                            rendered++
                            if (auto) automatic++
                            heard.add(track.idString)
                        } else {
                            misses++
                            report("${style.name} missed=${index + 1} auto=$auto")
                        }
                        total++
                        check(misses < 3)
                    }
                    inst.runOnMainSync { controller.pause() }
                    report("${style.name} rendered=$rendered attempted=${queue.size} uniqueTotal=${heard.size}")
                    delay(200)
                }
                report("total=$total missed=$misses distinct=${heard.size} automatic=$automatic")
                check(misses == 0 && total == styles.size * 10 && automatic == 12)
            } finally {
                inst.runOnMainSync { controller.stopAndClear() }
            }
        }
        owner.checkCurrent()
        Unit
    }
}
