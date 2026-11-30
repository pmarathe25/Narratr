package dev.narratr.audio

import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.narratr.MainActivity
import dev.narratr.data.PcmChunk
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.SourceTake
import dev.narratr.data.TakeKind
import dev.narratr.data.TimelineSpan
import dev.narratr.data.TimelineState
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TimelinePlaybackTest {
    @Test fun audioShorterThanTheOutputBufferCompletesAtTheExpectedFrame() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        val file = File.createTempFile("short-playback-", ".pcm", context.cacheDir)
        val playback = TimelinePlayback(context, AudioRenderer(context.cacheDir))
        try {
            val start = 600L
            val end = 720L
            file.writeBytes(ByteArray(2 * end.toInt()))
            val take = SourceTake("voice", TakeKind.RECORDING, listOf(PcmChunk(file.name, end)), finished = true)
            val book = ProjectSnapshot("test", "Short playback", listOf(take), TimelineState(
                spans = listOf(TimelineSpan(take.id, 0, end)),
            ))
            val stopped = CountDownLatch(1)
            val positions = mutableListOf<Long>()
            val failure = AtomicReference<Throwable?>()
            playback.start(book, start, end, cleaned = false, onPosition = { positions += it }, onDone = {
                failure.set(it)
                stopped.countDown()
            })
            assertTrue("Short playback did not finish", stopped.await(15, TimeUnit.SECONDS))
            assertNull(failure.get())
            assertEquals(listOf(start, end), positions)
        } finally {
            playback.stop()
            file.delete()
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun losingAudioFocusStopsPlaybackBeforeTheEnd() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        val file = File.createTempFile("audio-focus-", ".pcm", context.cacheDir)
        val manager = checkNotNull(context.getSystemService(AudioManager::class.java))
        val playback = TimelinePlayback(context, AudioRenderer(context.cacheDir))
        val competingRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setOnAudioFocusChangeListener { }
            .build()
        try {
            val frames = 60L * SAMPLE_RATE
            RandomAccessFile(file, "rw").use { it.setLength(2 * frames) }
            val take = SourceTake("voice", TakeKind.RECORDING, listOf(PcmChunk(file.name, frames)), finished = true)
            val book = ProjectSnapshot("test", "Focus", listOf(take), TimelineState(
                spans = listOf(TimelineSpan(take.id, 0, frames)),
            ))
            val playing = CountDownLatch(1)
            val stopped = CountDownLatch(1)
            val failure = AtomicReference<Throwable?>()
            playback.start(book, 0, onPosition = { playing.countDown() }, onDone = {
                failure.set(it)
                stopped.countDown()
            })
            assertTrue("Playback did not start: ${failure.get()}", playing.await(15, TimeUnit.SECONDS))
            assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, manager.requestAudioFocus(competingRequest))
            assertTrue(stopped.await(15, TimeUnit.SECONDS))
            assertEquals("Playback paused because another app needed audio.", failure.get()?.message)
        } finally {
            playback.stop()
            manager.abandonAudioFocusRequest(competingRequest)
            file.delete()
            instrumentation.runOnMainSync { activity.finish() }
        }
    }
}
