package com.korenskoy.yandexmusic.data.player.eq

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import kotlinx.coroutines.CoroutineDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.CoroutineContext

class EqualizerUpdateTest {
    private val work = ArrayDeque<Runnable>()
    private val dispatcher = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            work.addLast(block)
        }
    }
    private val loud = EqSettings(enabled = true, preamp = 6f, noClipping = false)
    private val quiet = loud.copy(preamp = -6f)
    private var current = loud
    private val processor = EqualizerProcessor({ current }, null, dispatcher)

    private fun configure(rate: Int = 48_000) {
        processor.configure(AudioFormat(rate, 2, C.ENCODING_PCM_FLOAT))
        processor.flush(StreamMetadata.DEFAULT)
    }

    private fun feed(): Float {
        val input = ByteBuffer.allocateDirect(2048 * 4).order(ByteOrder.nativeOrder())
        repeat(2048) { input.putFloat(0.125f) }
        input.flip()
        processor.queueInput(input)
        val output = processor.output.order(ByteOrder.nativeOrder())
        assertEquals(0, input.remaining())
        assertEquals(input.limit(), output.remaining())
        return output.getFloat(output.limit() - 4)
    }

    // Run the interleaving inside the first CPU-bound solve, after cancellation can no longer prevent it.
    private fun duringCalculation(action: () -> Unit) {
        var onRead: (() -> Unit)? = null
        current = EqSettings(enabled = true, gains = object : AbstractList<Float>() {
            override val size = 10
            override fun get(index: Int): Float {
                val callback = onRead
                onRead = null
                callback?.invoke()
                return if (index == 0) 4f else 0f
            }
        })
        feed()
        onRead = action
        work.removeFirst().run()
        assertTrue("The background calculation must read the bands", onRead == null)
    }

    @Test
    fun aCancelledCalculationFinishingLastCannotHideTheNewestGain() {
        configure()
        assertEquals(0.2494078f, feed(), 0.00001f)
        duringCalculation {
            current = quiet
            feed()
            work.removeFirst().run()
        }
        assertEquals(0.0626484f, feed(), 0.00001f)
        assertTrue(work.isEmpty())
    }

    @Test
    fun equivalentSnapshotsUseOneCalculation() {
        configure()
        feed()
        current = quiet
        feed()
        current = quiet.copy()
        feed()
        assertEquals(1, work.size)
        work.removeFirst().run()
        assertEquals(0.0626484f, feed(), 0.00001f)
    }

    @Test
    fun returningToTheActivePresetDiscardsThePendingRequest() {
        configure()
        feed()
        duringCalculation {
            current = loud
            assertEquals(0.2494078f, feed(), 0.00001f)
        }
        current = EqSettings()
        assertEquals(0.125f, feed(), 0.00001f)
        current = quiet
        feed()
        work.removeFirst().run()
        assertEquals(0.0626484f, feed(), 0.00001f)
    }

    @Test
    fun lateWorkCannotReplaceTheFirstChainAfterResetOrRateChange() {
        configure()
        feed()
        for (rate in listOf(44_100, 48_000)) {
            duringCalculation {
                if (rate == 48_000) processor.reset()
                configure(rate)
                current = quiet
                assertEquals(0.0626484f, feed(), 0.00001f)
                current = loud
                feed()
                work.removeFirst().run()
            }
            assertEquals(0.2494078f, feed(), 0.00001f)
            processor.flush(StreamMetadata.DEFAULT)
            assertEquals(0.2494078f, feed(), 0.00001f)
            assertTrue(work.isEmpty())
        }
    }

    @Test
    fun switchingOffDuringASolveKeepsDryAudioUntilTheNextRequest() {
        configure()
        feed()
        duringCalculation {
            current = EqSettings()
            assertEquals(0.125f, feed(), 0.00001f)
        }
        assertEquals(0.125f, feed(), 0.00001f)
        current = quiet
        feed()
        work.removeFirst().run()
        assertEquals(0.0626484f, feed(), 0.00001f)
        assertTrue(work.isEmpty())
    }

    @Test
    fun aPreviousRequestForTheSameSettingsCannotReplaceANewerOne() {
        configure()
        feed()
        duringCalculation {
            val same = current
            current = loud
            feed()
            current = same
            feed()
            assertEquals(1, work.size)
        }
        // The first worker finished, but its request was dropped when we returned to loud.
        assertEquals(0.2494078f, feed(), 0.00001f)
        work.removeFirst().run()
        repeat(4) { feed() }
        assertTrue("The newer calculation must take effect", feed() < 0.2f)
        assertTrue(work.isEmpty())
    }
}
