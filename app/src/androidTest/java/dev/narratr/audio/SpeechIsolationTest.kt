package dev.narratr.audio

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.data.AudioEffect
import dev.narratr.data.EffectKind
import dev.narratr.data.EffectScope
import dev.narratr.data.NOISE_AUTO
import dev.narratr.data.NOISE_SPEECH_ISOLATION
import dev.narratr.data.PcmChunk
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SourceTake
import dev.narratr.data.TakeKind
import dev.narratr.data.TimelineSpan
import dev.narratr.data.TimelineState
import dev.narratr.data.changeEffect
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
class SpeechIsolationTest {
    @Test fun autoUsesThePackagedModelForPersistentStatic() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("auto-static-", ".pcm", context.cacheDir)
        try {
            val frames = 6 * ROOM_PROBE_FRAMES
            val random = Random(106)
            val pcm = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
            repeat(frames) { pcm.putShort(random.nextInt(-1600, 1601).toShort()) }
            file.writeBytes(pcm.array())
            val take = SourceTake("voice", TakeKind.RECORDING,
                listOf(PcmChunk(file.name, frames.toLong())), finished = true)
            val state = TimelineState(spans = listOf(TimelineSpan(take.id, 0, take.frameCount)),
                normalizationLufs = null).changeEffect(AudioEffect(EffectKind.NOISE, EffectScope(), NOISE_AUTO))
            val book = ProjectSnapshot("auto-static", "Auto static", listOf(take), state)
            fun firstBlock(renderer: AudioRenderer): ShortArray {
                val samples = ShortArray(AUDIO_BLOCK)
                var written = 0
                renderer.render(book, endExclusive = samples.size.toLong()) { block, count ->
                    block.copyInto(samples, written, 0, count)
                    written += count
                }
                assertEquals(samples.size, written)
                return samples
            }
            val steady = firstBlock(AudioRenderer(context.cacheDir))
            val automatic = firstBlock(AudioRenderer(context.cacheDir, context))
            assertFalse("Auto must use the packaged model for static", steady.contentEquals(automatic))
        } finally {
            file.delete()
        }
    }

    @Test fun packagedModelProcessesPcmAndMatchesTheMasteredExportPreview() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        checkNotNull(DeepFilterEngine.open(context)) { "Packaged model did not load" }.use { it.reset() }
        val file = File.createTempFile("isolation-", ".pcm", context.cacheDir)
        try {
            val frames = 21_523
            val random = Random(19)
            val input = ShortArray(frames) { frame ->
                val voice = if (frame in 6_124..16_123) 7_000 * sin(2 * PI * 183 * frame / 48_000) else 0.0
                (voice + random.nextInt(-830, 831)).toInt().toShort()
            }
            val pcm = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
            pcm.asShortBuffer().put(input)
            file.writeBytes(pcm.array())
            val take = SourceTake("voice", TakeKind.RECORDING,
                listOf(PcmChunk(file.name, frames.toLong())), finished = true)
            val state = TimelineState(spans = listOf(TimelineSpan(take.id, 0, take.frameCount)),
                normalizationLufs = -19.0)
                .changeEffect(AudioEffect(EffectKind.NOISE, EffectScope(), NOISE_SPEECH_ISOLATION))
            val book = ProjectSnapshot("isolation", "Speech isolation", listOf(take), state)
            val renderer = AudioRenderer(context.cacheDir, context)
            val rendered = ShortArray(frames)
            var written = 0
            renderer.renderMastered(book, checkActive = {}, onMeasured = {}) { samples, count ->
                samples.copyInto(rendered, written, 0, count)
                written += count
            }
            assertEquals(frames, written)
            assertFalse("Speech isolation must alter noisy samples", input.contentEquals(rendered))
            val fallback = ShortArray(frames)
            written = 0
            AudioRenderer(context.cacheDir).renderMastered(book, checkActive = {}, onMeasured = {}) { samples, count ->
                samples.copyInto(fallback, written, 0, count)
                written += count
            }
            assertFalse("Speech isolation must use the packaged model", fallback.contentEquals(rendered))
            val from = 12_351
            val preview = ShortArray(frames - from)
            written = 0
            renderer.renderMastered(book, checkActive = {}, onMeasured = {}, start = from.toLong()) { samples, count ->
                samples.copyInto(preview, written, 0, count)
                written += count
            }
            assertEquals(preview.size, written)
            assertArrayEquals(rendered.copyOfRange(from, frames), preview)
        } finally {
            file.delete()
        }
    }
}
