package dev.narratr.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import java.util.concurrent.atomic.AtomicBoolean

/** Playback of an immutable project or tentative edit. Callbacks run on the playback thread. */
class TimelinePlayback(private val renderer: AudioRenderer) {
    @Volatile private var worker: Thread? = null
    private var cleanupChoice: AtomicBoolean? = null

    @Synchronized
    fun start(
        book: ProjectSnapshot,
        start: Long,
        endExclusive: Long = book.durationFrames,
        cleaned: Boolean = true,
        onPosition: (Long) -> Unit = {},
        onDone: (Throwable?) -> Unit = {},
    ) {
        require(start in 0..endExclusive && endExclusive <= book.durationFrames)
        stop()
        val choice = AtomicBoolean(cleaned)
        cleanupChoice = choice
        val playback = Thread({
            val self = Thread.currentThread()
            val failure = runCatching {
                if (start < endExclusive) {
                    play(book, start, endExclusive, choice) { frame ->
                        if (worker === self) onPosition(frame)
                    }
                }
            }.exceptionOrNull()
            synchronized(this) {
                if (worker === self) {
                    worker = null
                    cleanupChoice = null
                    onDone(failure)
                }
            }
        }, "Narratr playback")
        worker = playback
        playback.start()
    }

    @Synchronized
    fun setCleaned(cleaned: Boolean) {
        cleanupChoice?.set(cleaned)
    }

    @Synchronized
    fun stop() {
        val old = worker
        worker = null
        cleanupChoice = null
        old?.interrupt()
    }

    private fun play(
        book: ProjectSnapshot,
        start: Long,
        end: Long,
        choice: AtomicBoolean,
        onPosition: (Long) -> Unit,
    ) {
        val channel = AudioFormat.CHANNEL_OUT_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioTrack.getMinBufferSize(SAMPLE_RATE, channel, encoding)
        check(minimum > 0) { "Mono 48 kHz playback is unavailable" }
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setChannelMask(channel)
                    .setSampleRate(SAMPLE_RATE)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(minimum, AUDIO_BLOCK * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        try {
            check(track.state == AudioTrack.STATE_INITIALIZED) { "Audio playback could not start" }
            var rawPrevious = 0L
            var wraps = 0L
            var lastReported = start
            fun playedFrames(): Long {
                val raw = track.playbackHeadPosition.toLong() and 0xffffffffL
                if (raw < rawPrevious) wraps++
                rawPrevious = raw
                return (wraps * 0x100000000L + raw).coerceAtMost(end - start)
            }
            fun report() {
                val frame = start + playedFrames()
                if (frame - lastReported >= SAMPLE_RATE / 30) {
                    onPosition(frame)
                    lastReported = frame
                }
            }
            track.play()
            onPosition(start)
            renderer.renderPlayback(book, start, end, choice) { samples, offset, count ->
                val amount = track.write(samples, offset, count, AudioTrack.WRITE_NON_BLOCKING)
                check(amount >= 0) { "Audio output failed ($amount)" }
                report()
                if (amount == 0) Thread.sleep(8)
                amount
            }
            var stalls = 0
            var previous = -1L
            while (true) {
                val played = playedFrames()
                if (played >= end - start) break
                stalls = if (played == previous) stalls + 1 else 0
                check(stalls < 250) { "Audio output stopped advancing" }
                previous = played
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
}
