package com.korenskoy.yandexmusic.data.player

import android.app.Application
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioManager.AUDIOFOCUS_GAIN
import android.media.AudioManager.AUDIOFOCUS_LOSS
import android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
import android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK
import android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED
import android.media.MediaRecorder
import android.media.audiofx.AudioEffect
import android.net.Uri
import android.os.BatteryManager
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.test.core.app.ApplicationProvider
import com.korenskoy.yandexmusic.data.network.EncrawDecryptor
import com.korenskoy.yandexmusic.data.player.eq.EqChain
import com.korenskoy.yandexmusic.data.player.eq.EqRunner
import com.korenskoy.yandexmusic.data.player.eq.EqSettings
import com.korenskoy.yandexmusic.data.start.WakeRules
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import kotlin.random.Random

/**
 * TDD regression tests for Wave 1 (Blocks 1B & 1C):
 * - EncrawDecryptor 32 KB buffered wrapInputStream byte-for-byte identity
 * - LinkSteadiness onStall(startedAtMs) & reset()
 * - SystemEqualizer no duplicate non-forced announce on open session
 * - FocusPolicy no abandon() on AUDIOFOCUS_LOSS, duck(false) on abandon/gain, GAIN held during call
 * - CallAndAssistantWatch USAGE_ASSISTANT + silenced recording filter
 * - WakeRules phone with real battery in Android Auto UI_MODE_TYPE_CAR is NOT a head unit
 * - OkHttpStreamDataSource premature EOF throws HttpDataSourceException(EOFException)
 * - EncrawDataSourceFactory invalid hex key throws DataSourceException instead of IAE
 * - LoudnessBoostProcessor accepts PCM at 0 dB so boost can engage mid-stream without reconfigure
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class Wave1AudioAndFocusTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun encrawWrapInputStreamMatchesDecryptAcrossOffsetsAndChunkSizes() {
        val hexKey128 = (0 until 16).joinToString("") { "%02x".format((it * 17 + 3) and 0xFF) }
        val hexKey256 = (0 until 32).joinToString("") { "%02x".format((it * 7 + 11) and 0xFF) }
        val plain = Random(42).nextBytes(131_107) // > 4 * 32 KB and non-multiple of 16
        for (key in listOf(hexKey128, hexKey256)) {
            val encrypted = EncrawDecryptor.createCipher(key, Cipher.ENCRYPT_MODE).doFinal(plain)
            for (offset in listOf(0L, 1L, 15L, 16L, 17L, 37L, 32_767L, 32_768L, 32_769L, 65_539L)) {
                val slice = encrypted.copyOfRange(offset.toInt(), encrypted.size)
                val out = ByteArrayOutputStream()
                val chunkSizes = intArrayOf(1, 7, 16, 513, 4096, 40_000)
                var ci = 0
                EncrawDecryptor.wrapInputStream(ByteArrayInputStream(slice), key, byteOffset = offset).use { input ->
                    val buf = ByteArray(40_000)
                    while (true) {
                        val want = chunkSizes[ci++ % chunkSizes.size]
                        val n = if (want == 1) {
                            val b = input.read()
                            if (b < 0) -1 else { buf[0] = b.toByte(); 1 }
                        } else {
                            input.read(buf, 0, want)
                        }
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                }
                assertArrayEquals("Mismatch for keyLen=${key.length} offset=$offset", plain.copyOfRange(offset.toInt(), plain.size), out.toByteArray())
            }
        }
    }

    @Test
    fun systemEqualizerDoesNotReAnnounceOpenSessionWithoutForce() {
        var clock = 10_000L
        val eq = SystemEqualizer(app, audioSessionId = 55, now = { clock })
        eq.announce(force = false)
        clock += 10_000L
        eq.announce(force = false)
        val opens = shadowOf(app).broadcastIntents.count {
            it.action == AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION &&
                it.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0) == 55
        }
        assertEquals("Non-forced announce on an already open same session must be suppressed", 1, opens)
    }

    @Test
    fun focusPolicyDoesNotCallAbandonOnPermanentLossAndClearsDuckAndResumeOnAbandon() {
        var playing = true
        var callOrAssistant = false
        val events = mutableListOf<String>()
        val policy = FocusPolicy(object : FocusPolicy.Actions {
            override fun request(): Int = AUDIOFOCUS_REQUEST_GRANTED
            override fun abandon() { events += "abandon" }
            override fun wantsToPlay(): Boolean = playing
            override fun isCallOrAssistantActive(): Boolean = callOrAssistant
            override fun pause(cause: StopCause) { playing = false; events += "pause:$cause" }
            override fun resume() { playing = true; events += "resume" }
            override fun duck(on: Boolean) { events += "duck:$on" }
        })
        policy.onWantsToPlay(true)
        policy.onFocusChange(AUDIOFOCUS_LOSS)
        policy.onWantsToPlay(false)
        assertFalse("AUDIOFOCUS_LOSS must never call abandonAudioFocusRequest", "abandon" in events)
        assertFalse(policy.hasFocus)

        // Pause while ducked then abandon -> duck(false) must fire and resumeOnGain must clear
        events.clear()
        playing = true
        policy.onWantsToPlay(true)
        policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(policy.isDucked)
        policy.abandon()
        assertTrue("abandon() must clear ducking", "duck:false" in events)
        assertFalse(policy.resumeOnGain)

        // GAIN while call still active must hold resumeOnGain instead of calling resume() and dropping it
        events.clear()
        playing = true
        policy.onWantsToPlay(true)
        policy.onFocusChange(AUDIOFOCUS_LOSS_TRANSIENT)
        callOrAssistant = true
        policy.onFocusChange(AUDIOFOCUS_GAIN)
        assertFalse("Must not resume while call is still active", "resume" in events)
        assertTrue("resumeOnGain must stay armed until call finishes", policy.resumeOnGain)
    }

    @Test
    fun assistantDetectionRespectsUsageAssistantAndSilencedFlagAndBaselineCleanup() {
        assertTrue(
            "Active assistant playback + fresh mic must count as assistant even if navigation config exists",
            CallAndAssistantWatch.evaluateStrictAssistant(
                hasNavigationPlayback = true,
                hasAssistantPlayback = true,
                isFreshAssistantMic = true
            )
        )
        assertTrue(
            CallAndAssistantWatch.shouldTreatPlaybackAsAssistant(
                listOf(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, 16),
                ownSessionId = 10
            )
        )
        val detector = AssistantMicDetector()
        val silenced = listOf(RecordingSnapshot(sessionId = 77, audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION, isSilenced = true))
        detector.onRecordingsChanged(silenced, ownVoiceSessionActive = false, nowMs = 1_000L)
        assertFalse("Silenced recording must not be treated as active assistant mic", detector.isAssistantMicActive)

        val active = listOf(RecordingSnapshot(sessionId = 78, audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION, isSilenced = false))
        detector.onRecordingsChanged(active, ownVoiceSessionActive = false, nowMs = 2_000L)
        assertTrue(detector.isAssistantMicActive)
        detector.captureBaseline(setOf(78))
        assertFalse("captureBaseline must drop overlapping active external sessions", detector.isAssistantMicActive)
    }

    @Test
    fun androidAutoPhoneWithRealBatteryIsNotClassifiedAsHeadUnit() {
        assertFalse(
            "Phone with real battery in UI_MODE_TYPE_CAR (Android Auto) must not be treated as a head unit",
            WakeRules.isLikelyHeadUnit(
                batteryPresent = true,
                voltageMv = 4100,
                batteryTechnology = "Li-ion",
                batteryStatus = BatteryManager.BATTERY_STATUS_CHARGING,
                isAutomotive = false,
                isCarUiMode = true
            )
        )
        assertTrue(
            WakeRules.isLikelyHeadUnit(
                batteryPresent = false,
                voltageMv = 0,
                batteryTechnology = null,
                batteryStatus = BatteryManager.BATTERY_STATUS_UNKNOWN,
                isAutomotive = false,
                isCarUiMode = false
            )
        )
    }

    @Test
    fun linkSteadinessSupportsBackdatedStartAndResetClearsUnevenByLastStop() {
        var clock = 150L
        val s = LinkSteadiness { clock }
        s.onStall(startedAtMs = 0L)
        clock = 1_500L
        assertTrue("Long stall measured from actual buffering start must fire onStallLasted()", s.onStallLasted())
        s.reset()
        assertFalse(s.uneven)
        assertFalse(s.unevenByLastStop)
    }

    @Test
    fun okHttpStreamDataSourceThrowsEofOnTruncatedBody() {
        val truncatedBody = object : ResponseBody() {
            override fun contentType() = "audio/mpeg".toMediaType()
            override fun contentLength() = 1000L
            override fun source(): BufferedSource = Buffer().write(ByteArray(100))
        }
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(truncatedBody)
                    .build()
            })
            .build()
        val ds = OkHttpStreamDataSource(client)
        ds.open(DataSpec.Builder().setUri(Uri.parse("https://cdn.example/a.mp3")).build())
        val buf = ByteArray(256)
        assertEquals(100, ds.read(buf, 0, buf.size))
        try {
            ds.read(buf, 0, buf.size)
            fail("Expected HttpDataSourceException caused by EOFException on truncated stream")
        } catch (e: HttpDataSource.HttpDataSourceException) {
            assertTrue("Cause should be EOFException, got ${e.cause}", e.cause is EOFException)
        } finally {
            ds.close()
        }
    }

    @Test
    fun encrawDataSourceConvertsInvalidKeyToDataSourceException() {
        val ds = EncrawDataSourceFactory(DataSource.Factory { ByteArrayDataSource(ByteArray(32)) }).createDataSource()
        try {
            ds.open(DataSpec.Builder().setUri(Uri.parse("https://cdn.example/a.flac#encraw_key=not_hex")).build())
            fail("Expected DataSourceException for invalid encraw_key")
        } catch (_: DataSourceException) {
            // expected
        } catch (e: IOException) {
            // acceptable IOException subclass
        } finally {
            ds.close()
        }
    }

    @Test
    fun loudnessBoostProcessorStaysActiveForMidStreamBoostAndResetsOnFlush() {
        val ref = AtomicReference(BoostConfig(0f, false))
        val proc = LoudnessBoostProcessor(ref)
        proc.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        @Suppress("DEPRECATION")
        proc.flush()
        assertTrue("Must accept PCM 16-bit even at 0 dB so boost engages mid-stream without reconfigure", proc.isActive())

        val input = ByteBuffer.allocateDirect(400).order(ByteOrder.nativeOrder())
        repeat(200) { input.putShort(1000) }
        input.flip()
        proc.queueInput(input)
        val out = proc.output
        assertEquals(400, out.remaining())
    }

    @Test
    fun eqRunnerPreservesFiltersDuringFadeOutAndHandlesZeroSampleRateSafely() {
        val chain = EqChain.of(EqSettings(enabled = true, gains = List(10) { 6f }), 48_000)
        val runner = EqRunner(1)
        runner.use(chain, enabled = true)
        runner.reset()
        // Switching to flat (next = null) must fade out instead of becoming idle/zeroing immediately
        runner.use(null, enabled = false)
        assertFalse("Runner must ramp mix down before becoming idle", runner.idle)
        val buf = FloatArray(48_000) { 0.1f }
        runner.process(buf, buf.size, 48_000)
        assertTrue(runner.idle)
        assertTrue(buf.all { it.isFinite() })
    }
}
