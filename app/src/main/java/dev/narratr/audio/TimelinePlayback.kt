package dev.narratr.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

/** Playback of an immutable project or tentative edit. Callbacks run on the playback thread. */
class TimelinePlayback(context: Context, private val renderer: AudioRenderer) {
    private val audioManager = checkNotNull(context.getSystemService(AudioManager::class.java))
    private val outputLock = ReentrantLock()
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    @Volatile private var worker: Thread? = null

    @Volatile internal var estimatedLevel = false
        private set

    @Synchronized
    fun start(
        book: ProjectSnapshot,
        start: Long,
        endExclusive: Long = book.durationFrames,
        cleaned: Boolean = true,
        transient: Boolean = false,
        onReady: () -> Unit = {},
        onPosition: (Long) -> Unit = {},
        onDone: (Throwable?) -> Unit = {},
    ) {
        require(start in 0..endExclusive && endExclusive <= book.durationFrames)
        stop()
        val playback = Thread({
            val self = Thread.currentThread()
            val failure = runCatching {
                if (start < endExclusive) {
                    outputLock.lockInterruptibly()
                    try {
                        withAudioFocus(transient) {
                            play(book, start, endExclusive, cleaned, onReady) { frame ->
                                if (worker === self) onPosition(frame)
                            }
                        }
                    } finally {
                        outputLock.unlock()
                    }
                }
            }.exceptionOrNull()
            synchronized(this) {
                if (worker === self) {
                    worker = null
                    onDone(failure)
                }
            }
        }, "Narratr playback")
        worker = playback
        playback.start()
    }

    @Synchronized
    fun stop() {
        val old = worker
        worker = null
        old?.interrupt()
    }

    private fun withAudioFocus(transient: Boolean, play: () -> Unit) {
        val playback = Thread.currentThread()
        val focusLost = AtomicBoolean()
        val request = AudioFocusRequest.Builder(
            if (transient) AudioManager.AUDIOFOCUS_GAIN_TRANSIENT else AudioManager.AUDIOFOCUS_GAIN,
        ).setAudioAttributes(attributes)
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener { change ->
                if (change < 0) {
                    focusLost.set(true)
                    playback.interrupt()
                }
            }.build()
        check(audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            "Audio is in use. Try playing again when it is available."
        }
        try {
            play()
        } catch (error: InterruptedException) {
            if (focusLost.get()) throw IOException("Playback paused because another app needed audio.", error)
            throw error
        } finally {
            audioManager.abandonAudioFocusRequest(request)
        }
    }

    private fun play(
        book: ProjectSnapshot,
        start: Long,
        end: Long,
        cleaned: Boolean,
        onReady: () -> Unit,
        onPosition: (Long) -> Unit,
    ) {
        val channel = AudioFormat.CHANNEL_OUT_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioTrack.getMinBufferSize(SAMPLE_RATE, channel, encoding)
        check(minimum > 0) { "Mono 48 kHz playback is unavailable" }
        val track = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setChannelMask(channel)
                    .setSampleRate(SAMPLE_RATE)
                    .build(),
            )
            // Keep a few blocks queued while the next cleanup or tempo window is being rendered.
            .setBufferSizeInBytes(maxOf(minimum, 4 * AUDIO_BLOCK * Short.SIZE_BYTES))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        try {
            check(track.state == AudioTrack.STATE_INITIALIZED) { "Audio playback could not start" }
            val audibleFrames = end - start
            var written = 0L
            var rawPrevious = 0L
            var wraps = 0L
            var lastReported = start
            fun playedFrames(): Long {
                val raw = track.playbackHeadPosition.toLong() and 0xffffffffL
                if (raw < rawPrevious) {
                    if (rawPrevious - raw <= 0x80000000L) {
                        return minOf(wraps * 0x100000000L + rawPrevious, written, audibleFrames)
                    }
                    wraps++
                }
                rawPrevious = raw
                return minOf(wraps * 0x100000000L + raw, written, audibleFrames)
            }
            fun report() {
                val frame = start + playedFrames()
                if (frame - lastReported >= SAMPLE_RATE / 30) {
                    onPosition(frame)
                    lastReported = frame
                }
            }
            var started = false
            val write: (ShortArray, Int) -> Unit = { samples, count ->
                var offset = 0
                var stallStart: Long? = null
                while (offset < count) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    if (!started) {
                        track.play()
                        started = true
                        onReady()
                        onPosition(start)
                    }
                    val amount = track.write(samples, offset, count - offset, AudioTrack.WRITE_NON_BLOCKING)
                    check(amount >= 0) { "Audio output failed ($amount)" }
                    offset += amount
                    written += amount
                    report()
                    if (amount == 0) {
                        val now = SystemClock.elapsedRealtime()
                        val since = stallStart ?: now.also { stallStart = it }
                        check(now - since < STALL_TIMEOUT_MS) {
                            "Audio output stopped accepting data"
                        }
                        Thread.sleep(8)
                    } else {
                        stallStart = null
                    }
                }
            }
            estimatedLevel = false
            if (cleaned) {
                renderer.renderMastered(book, { if (Thread.interrupted()) throw InterruptedException() },
                    onMeasured = {}, start = start, end = end, playback = true,
                    onListeningEstimate = { estimatedLevel = it }, emit = write)
            } else {
                renderer.render(book, start, end, cleaned = false, emit = write)
            }
            check(written == audibleFrames) { "Playback could not read the full audio range" }
            // A streaming track can wait for a full buffer before starting. Let even a tiny excerpt drain.
            val padding = (track.bufferSizeInFrames - audibleFrames).coerceAtLeast(0L).toInt()
            if (padding > 0) {
                val silence = ShortArray(minOf(AUDIO_BLOCK, padding))
                val filled = audibleFrames + padding
                while (written < filled) write(silence, minOf(silence.size.toLong(), filled - written).toInt())
            }
            var previous = -1L
            var lastAdvance = SystemClock.elapsedRealtime()
            while (true) {
                val played = playedFrames()
                if (played >= audibleFrames) break
                if (played != previous) {
                    lastAdvance = SystemClock.elapsedRealtime()
                    previous = played
                }
                check(SystemClock.elapsedRealtime() - lastAdvance < STALL_TIMEOUT_MS) { "Audio output stopped advancing" }
                report()
                Thread.sleep(8)
            }
            onPosition(end)
        } finally {
            try {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.pause()
            } finally {
                track.release()
            }
        }
    }

    private companion object {
        const val STALL_TIMEOUT_MS = 2_000L
    }
}
