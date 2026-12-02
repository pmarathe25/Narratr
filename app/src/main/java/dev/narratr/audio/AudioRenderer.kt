package dev.narratr.audio

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.narratr.data.FrameInterval
import dev.narratr.data.TimelineJoin
import dev.narratr.data.coalesced
import dev.narratr.data.EffectScope
import dev.narratr.data.TimelineLayout
import dev.narratr.data.TakeKind
import dev.narratr.data.assembleTake
import dev.narratr.data.keepVersion
import dev.narratr.data.prepareTake
import dev.narratr.data.intervals
import dev.narratr.data.CleanupSettings
import dev.narratr.data.ProjectSnapshot
import dev.narratr.data.SAMPLE_RATE
import dev.narratr.data.SourceTake
import dev.narratr.data.TimelineSpan
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow

/** The frame-coordinate renderer used by playback, previews, waveform reads and exports. */
@OptIn(UnstableApi::class)
class AudioRenderer internal constructor(private val filesDir: File, private val context: Context?) {
    constructor(filesDir: File) : this(filesDir, null)
    internal constructor(context: Context) : this(context.filesDir, context.applicationContext)

    /** The output array is valid for the duration of [emit]. */
    fun render(
        book: ProjectSnapshot,
        start: Long = 0,
        endExclusive: Long = book.durationFrames,
        cleaned: Boolean = true,
        mastering: MasteringProfile? = null,
        checkActive: () -> Unit = {},
        emit: (ShortArray, Int) -> Unit,
    ) {
        require(start in 0..endExclusive && endExclusive <= book.durationFrames)
        if (start == endExclusive) return
        val active = {
            checkActive()
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Audio rendering stopped")
        }
        RenderSession(filesDir, book, cleaned, active, context).use { session ->
            session.renderPcm(start, endExclusive, mastering, emit)
        }
    }

    /** Long visual overviews use source peaks at edited positions without running the playback DSP. */
    internal fun waveformOverview(book: ProjectSnapshot, start: Long, end: Long, columns: Int,
                                  measurePeaks: WaveformPeaks? = context?.let(HexagonWaveform::processor),
                                  checkActive: () -> Unit): FloatArray =
        PcmFiles(filesDir, book.takes).use { files ->
            checkActive()
            sampleOverviewPeaks(TimelineLayout(book.timeline.spans), start, end, columns, checkActive, measurePeaks) {
                    takeId, frame, buffer, count, offset ->
                files.read(files[takeId], frame, buffer, count, offset)
            }
        }

    /** Measure the assembled, cleaned book once and reuse this profile for every export mode. */
    fun scanMastering(book: ProjectSnapshot, checkActive: () -> Unit = {}): MasteringProfile =
        RenderSession(filesDir, book, true, checkActive, context).use { it.scanMastering() }

    private data class Region(val start: Long, val end: Long, val target: Int?)
    private data class ProfileKey(
        val takes: List<SourceTake>,
        val spans: List<TimelineSpan>,
        val joins: List<TimelineJoin>,
        val legacyCleanup: CleanupSettings?,
        val legacySections: List<Pair<Long, CleanupSettings?>>,
        val extent: List<FrameInterval>,
        val targetLufs: Double,
    )
    private val profiles = object : LinkedHashMap<ProfileKey, MasteringProfile>(8, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ProfileKey, MasteringProfile>?) = size > 12
    }

    /** Preview and export use the same measurement for every part of a normalization scope. */
    internal fun renderMastered(
        book: ProjectSnapshot,
        checkActive: () -> Unit,
        onMeasured: () -> Unit,
        start: Long = 0,
        end: Long = book.durationFrames,
        emit: (ShortArray, Int) -> Unit,
    ) {
        val timeline = book.timeline
        val rack = timeline.effects
        val regions = buildList<Region> {
            var cursor = 0L
            for (span in timeline.spans) {
                val until = cursor + span.frameCount
                if (until == cursor) continue
                val target = if (rack == null) timeline.normalizationLufs?.let { -1 } else span.normalizationIndex
                if (isNotEmpty() && last().target == target) this[lastIndex] = last().copy(end = until)
                else add(Region(cursor, until, target))
                cursor = until
            }
        }
        val audible = regions.filter { it.start < end && it.end > start }
        val targetIds = audible.mapNotNull { it.target }.distinct()
        RenderSession(filesDir, book, true, checkActive, context).use { session ->
            if (targetIds.isEmpty()) {
                onMeasured()
                audible.firstOrNull()?.let { region ->
                    session.renderPcm(maxOf(start, region.start), minOf(end, region.end), mastering = null, emit = emit)
                }
                return
            }
            // Output gain must stay audible even on a normalized whole book. Older gain
            // edits retain their original place before the loudness measurement.
            val meterSpans = if (rack == null) timeline.spans else timeline.spans.map { span ->
                span.copy(gainDb = span.gainDb - span.outputGainDb, outputGainDb = 0.0,
                    normalizationIndex = null, matchGainDb = 0.0)
            }.coalesced()
            val legacySections = if (rack == null && timeline.sections.any { it.cleanup != null })
                timeline.sections.map { it.frame to it.cleanup } else emptyList()
            val measureBook = if (meterSpans == timeline.spans) book else book.copy(timeline = timeline.copy(spans = meterSpans))
            val measured = mutableMapOf<Int, MasteringProfile>()
            val layout = TimelineLayout(timeline.spans)
            val extents = targetIds.associateWith { target ->
                layout.intervals(rack?.getOrNull(target)?.scope ?: EffectScope(), timeline.sections)
            }
            fun measure(meter: RenderSession) {
                for (target in targetIds) {
                    val lufs = if (target < 0) requireNotNull(timeline.normalizationLufs) else requireNotNull(rack)[target].value
                    val extent = extents.getValue(target)
                    val key = ProfileKey(book.takes, meterSpans, timeline.joins, timeline.cleanup.takeIf { rack == null },
                        legacySections, extent, lufs)
                    measured[target] = synchronized(profiles) { profiles[key] } ?: run {
                        measureMastering(lufs) { sink ->
                            extent.forEach { meter.render(it.start, it.end, sink) }
                        }.also { synchronized(profiles) { profiles[key] = it } }
                    }
                }
            }
            if (measureBook === book) measure(session)
            else RenderSession(filesDir, measureBook, true, checkActive, context).use(::measure)
            val maxTrim = timeline.spans.groupBy { it.normalizationIndex }.mapValues { (_, spans) -> spans.maxOf { it.outputGainDb } }
            onMeasured()
            for (region in audible) {
                val profile = measured[region.target]?.let { profile ->
                    val boost = maxTrim[region.target] ?: 0.0
                    if (!profile.useLimiter && boost > 0 && profile.outputPeakDbtp + boost > -2.0)
                        profile.copy(useLimiter = true) else profile
                }
                val extent = extents[region.target]?.firstOrNull { region.start in it.start until it.end }
                session.renderPcm(maxOf(start, region.start), minOf(end, region.end),
                    profile, emit, extent?.start ?: region.start, extent?.end ?: region.end)
            }
        }
    }

    /** Match the replacement to active speech in the surrounding six seconds. */
    fun estimateRetakeGain(
        book: ProjectSnapshot,
        start: Long,
        endExclusive: Long,
        retake: SourceTake,
    ): Double {
        require(start in 0..endExclusive && endExclusive <= book.durationFrames)
        val surroundings = SpeechLevel()
        val replacement = SpeechLevel()
        val takes = if (book.takes.any { it.id == retake.id }) book.takes else book.takes + retake
        val project = book.copy(takes = takes)
        val checkActive = {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Level matching stopped")
        }
        fun measureExcerpts(from: Long, to: Long, read: (Long, Long) -> Unit) {
            val excerpt = 15L * SAMPLE_RATE
            read(from, minOf(from + excerpt, to))
            if (to - from > excerpt) read(maxOf(from + excerpt, to - excerpt), to)
        }
        RenderSession(filesDir, project, true, checkActive, context).use { session ->
            val contextFrames = 3L * SAMPLE_RATE
            session.render((start - contextFrames).coerceAtLeast(0), start, surroundings::accept)
            session.render(endExclusive, endExclusive + minOf(contextFrames, book.durationFrames - endExclusive), surroundings::accept)
            if (retake.kind != TakeKind.RETAKE || !retake.finished || start == endExclusive || retake.frameCount == 0L) {
                session.useSectionAt(start)
                measureExcerpts(0, retake.frameCount) { from, to -> session.source(retake, from, to, replacement::accept) }
            } else {
                // Measure the same mapped passage effects as an audition, before level matching or edge fades.
                val group = project.takeGroups.firstOrNull { group -> group.versions.any { it.id == retake.id } }
                val prepared = if (group != null) project else project.prepareTake(retake.id, start, endExclusive)
                val groupId = group?.id ?: prepared.pendingRetakes.getValue(retake.id)
                val neutral = prepared.keepVersion(retake.id, groupId, 0.0, 0, levelMatched = false)
                val proposal = neutral.assembleTake(groupId, retake.id, refresh = true)
                RenderSession(filesDir, proposal.book, true, checkActive, context).use { preview ->
                    measureExcerpts(proposal.start, proposal.end) { from, to ->
                        preview.render(from, to, replacement::accept)
                    }
                }
            }
        }
        val originalEnergy = surroundings.energy()
        val newEnergy = replacement.energy()
        if (originalEnergy == 0.0 || newEnergy == 0.0) return 0.0
        return (10 * log10(originalEnergy / newEnergy)).coerceIn(-12.0, 12.0)
    }
}

@OptIn(UnstableApi::class)
private class RenderSession(
    filesDir: File,
    book: ProjectSnapshot,
    private val cleaned: Boolean,
    private val checkActive: () -> Unit,
    private val context: Context?,
) : AutoCloseable {
    private val files = PcmFiles(filesDir, book.takes)
    private val timeline = book.timeline
    private val sectionBoundaries = if (cleaned && timeline.effects == null && timeline.sections.any { it.cleanup != null })
        timeline.sections.map { it.frame }.toLongArray() else LongArray(0)
    private var cleanup = effectiveCleanup(timeline.cleanup)
    private fun effectiveCleanup(settings: CleanupSettings) =
        settings.takeIf { cleaned && it.configured }

    private data class NoiseProfileKey(val takeId: String, val rumbleHz: Double, val repairClicks: Boolean)
    private data class TakeNoiseProfile(val profile: NoiseProfile?, val calibrated: Boolean)
    private data class NoiseRenderKey(val source: NoiseProfileKey, val amount: Float)
    private data class NoiseBlockKey(val render: NoiseRenderKey, val start: Long)
    private val noiseProfiles = renderCache<NoiseProfileKey, TakeNoiseProfile>(24)
    private val roomProfiles = renderCache<NoiseProfileKey, NoiseProfile?>(24)
    private val noiseReducers = renderCache<NoiseRenderKey, SpectralNoiseReduction>(4)
    private val noiseBlocks = renderCache<NoiseBlockKey, FloatArray>(8)
    private val automaticSpeechMixes = renderCache<NoiseProfileKey, Float>(24)
    private val speechEnhancement = lazy(LazyThreadSafetyMode.NONE) {
        context?.let(DeepFilterEngine::open)?.let { SpeechEnhancement(it, checkActive) }
    }
    private val steadyBuffer by lazy(LazyThreadSafetyMode.NONE) { FloatArray(AUDIO_BLOCK) }
    private val spans = book.timeline.spans
    private val starts = LongArray(spans.size + 1).apply {
        spans.forEachIndexed { index, span -> this[index + 1] = Math.addExact(this[index], span.frameCount) }
    }
    private val duration = starts.last()
    private val joins = book.timeline.joins.sortedBy { it.frame }.let { sorted ->
        sorted.mapIndexedNotNull { index, join ->
            val previous = sorted.getOrNull(index - 1)?.frame ?: 0L
            val next = sorted.getOrNull(index + 1)?.frame ?: duration
            val left = (join.frame - previous) / if (index == 0) 1L else 2L
            val right = (next - join.frame) / if (index == sorted.lastIndex) 1L else 2L
            val width = minOf(join.fadeFrames, left, right, SAMPLE_RATE / 2L)
            if (width <= 0) null else Join(join.frame, width.toInt())
        }
    }
    private val intermediate = ShortArray(AUDIO_BLOCK)
    private val warmupBuffer by lazy(LazyThreadSafetyMode.NONE) { FloatArray(AUDIO_BLOCK) }
    private val outputBuffer by lazy(LazyThreadSafetyMode.NONE) { ShortArray(AUDIO_BLOCK) }
    private val sourceBuffer by lazy(LazyThreadSafetyMode.NONE) { FloatArray(AUDIO_BLOCK) }
    private val fadeBuffer by lazy(LazyThreadSafetyMode.NONE) { FloatArray(AUDIO_BLOCK) }
    private val tempoInput by lazy(LazyThreadSafetyMode.NONE) {
        ByteBuffer.allocateDirect(AUDIO_BLOCK * 2).order(ByteOrder.nativeOrder())
    }
    private var fadeSamples = FloatArray(0)
    private var tempo: Tempo? = null
    private var tempoSpan = -1
    private var tempoLastSpan = -1

    fun scanMastering(): MasteringProfile = measureMastering(timeline.normalizationLufs ?: -19.0) { emit -> render(0, duration, emit) }

    fun renderPcm(start: Long, end: Long, mastering: MasteringProfile?, emit: (ShortArray, Int) -> Unit,
                  regionStart: Long = 0, regionEnd: Long = duration) {
        if (mastering?.useLimiter != true) {
            val gain = (mastering?.gain ?: 1f) * (mastering?.correction ?: 1f)
            render(start, end, { samples, count ->
                val pcm = outputBuffer
                for (index in 0 until count) pcm[index] = pcm16(samples[index] * gain)
                emit(pcm, count)
            }, raw = emit.takeIf { gain == 1f })
            return
        }

        val block = LIMIT_BLOCK.toLong()
        var position = regionStart + (((start - regionStart) / block - 2).coerceAtLeast(0)) * block
        val alignedEnd = end + minOf(regionEnd - end, 2 * block - (end - regionStart) % block)
        val limiter = MasteringStream(mastering.gain) { samples, count ->
            val from = (start - position).coerceIn(0, count.toLong()).toInt()
            val to = (end - position).coerceIn(0, count.toLong()).toInt()
            if (from < to) {
                val pcm = outputBuffer
                for (index in from until to) pcm[index - from] = pcm16(samples[index] * mastering.correction)
                emit(pcm, to - from)
            }
            position += count
        }
        render(position, alignedEnd, limiter::accept)
        limiter.finish()
    }

    fun render(start: Long, end: Long, emit: (FloatArray, Int) -> Unit, raw: ((ShortArray, Int) -> Unit)? = null) {
        var cursor = start
        var index = firstJoinAfter(start)
        while (cursor < end && index < joins.size) {
            val join = joins[index++]
            if (join.start >= end) break
            if (cursor < join.start) base(cursor, join.start, raw, emit)
            fade(join, maxOf(cursor, join.start), minOf(end, join.end), emit)
            cursor = join.end
        }
        if (cursor < end) base(cursor, end, raw, emit)
    }

    private fun sectionIndex(frame: Long): Int {
        var low = 0
        var high = sectionBoundaries.size
        while (low < high) {
            val mid = low + (high - low) / 2
            if (sectionBoundaries[mid] <= frame) low = mid + 1 else high = mid
        }
        return low - 1
    }

    fun useSectionAt(frame: Long) {
        if (timeline.effects != null && duration > 0)
            selectCleanup(spans[intervalAt(starts, frame.coerceIn(0, duration - 1))].processing)
        else useSection(sectionIndex(frame))
    }

    private fun useSection(index: Int) {
        if (timeline.effects == null) selectCleanup(timeline.sections.getOrNull(index)?.cleanup ?: timeline.cleanup)
    }

    private fun selectCleanup(settings: CleanupSettings?) {
        val next = settings?.let(::effectiveCleanup)
        if (next == cleanup) return
        cleanup = next
        // Each noise profile is keyed by its source and measurement settings.
        tempoSpan = -1
    }

    private fun firstJoinAfter(frame: Long): Int {
        var low = 0
        var high = joins.size
        while (low < high) {
            val middle = low + (high - low) / 2
            if (joins[middle].end <= frame) low = middle + 1 else high = middle
        }
        return low
    }

    private fun base(start: Long, end: Long, raw: ((ShortArray, Int) -> Unit)? = null, emit: (FloatArray, Int) -> Unit) {
        var cursor = start
        while (cursor < end) {
            val index = intervalAt(starts, cursor)
            val span = spans[index]
            val section = sectionIndex(cursor)
            if (timeline.effects != null) selectCleanup(span.processing)
            else useSection(section)
            val take = files[span.takeId]
            val localStart = cursor - starts[index]
            val stop = minOf(end, starts[index + 1], sectionBoundaries.getOrNull(section + 1) ?: end)
            val localEnd = stop - starts[index]
            val cleanSpan = cleanup != null && (span.cleanupEnabled != false)
            if (raw != null && !cleanSpan && (!cleaned || span.voice == null) && span.playbackRate == 1.0 && span.gainDb == 0.0) {
                var sourceFrame = span.sourceStart + localStart
                val sourceEnd = span.sourceStart + localEnd
                while (sourceFrame < sourceEnd) {
                    checkActive()
                    val count = minOf(AUDIO_BLOCK.toLong(), sourceEnd - sourceFrame).toInt()
                    files.read(take, sourceFrame, intermediate, count)
                    raw(intermediate, count)
                    sourceFrame += count
                }
                cursor = stop
                continue
            }
            val gain = 10.0.pow(span.gainDb / 20).toFloat()
            val adjusted: (FloatArray, Int) -> Unit = { samples, count ->
                if (gain != 1f) for (i in 0 until count) samples[i] *= gain
                emit(samples, count)
            }
            if (span.playbackRate == 1.0) {
                processVoice(span, span.sourceStart + localStart, span.sourceStart + localEnd, adjusted) { from, to, sink ->
                    source(take, from, to, sink, cleanSpan)
                }
            } else {
                // Gain and mastering boundaries must not restart the time stretcher.
                if (tempoSpan < 0 || index !in tempoSpan..tempoLastSpan) {
                    fun continuous(left: TimelineSpan, right: TimelineSpan) =
                        left.takeId == right.takeId && left.sourceEnd == right.sourceStart &&
                            left.playbackRate == right.playbackRate && left.processing == right.processing &&
                            left.cleanupEnabled == right.cleanupEnabled
                    var first = index
                    var last = index
                    while (first > 0 && continuous(spans[first - 1], spans[first])) first--
                    while (last < spans.lastIndex && continuous(spans[last], spans[last + 1])) last++
                    tempoSpan = first
                    tempoLastSpan = last
                    tempo = tempo(span.copy(sourceStart = spans[first].sourceStart, sourceEnd = spans[last].sourceEnd), take)
                }
                val offset = starts[index] - starts[tempoSpan]
                processVoice(span, offset + localStart, offset + localEnd, adjusted, checkNotNull(tempo)::render)
            }
            cursor = stop
        }
    }

    private fun processVoice(span: TimelineSpan, start: Long, end: Long, emit: (FloatArray, Int) -> Unit,
                             read: (Long, Long, (FloatArray, Int) -> Unit) -> Unit) {
        val settings = span.voice
        if (!cleaned || settings == null) {
            read(start, end, emit)
            return
        }
        val processor = VoiceProcessor(settings)
        // Restore filter and detector history on seeks, including across gain-only boundaries.
        var position = (start - 2L * SAMPLE_RATE).coerceAtLeast(0)
        read(position, end) { samples, count ->
            val skip = (start - position).coerceIn(0, count.toLong()).toInt()
            for (i in 0 until count) {
                val output = processor.process(samples[i])
                if (i >= skip) samples[i - skip] = output
            }
            if (count > skip) emit(samples, count - skip)
            position += count
        }
    }

    fun source(
        take: SourceTake,
        start: Long,
        end: Long,
        emit: (FloatArray, Int) -> Unit,
        cleanupEnabled: Boolean = true,
    ) {
        if (start == end) return
        val settings = cleanup?.takeIf { cleanupEnabled }
        val rumbleHz = settings?.rumbleHz ?: 0.0
        val automatic = settings?.automatic == true || settings?.speechIsolation == true
        val manual = settings?.noiseReduction?.toFloat() ?: 0f
        val source = NoiseProfileKey(take.id, rumbleHz, repairClicks = automatic)
        val measured = if (automatic || manual > 0f) noiseProfile(take, source) else null
        val profile = measured?.profile
        val amount = if (automatic) profile?.automaticAmount() ?: 0f else manual
        val rumble = if (profile == null || amount == 0f) warmRumble(take, start, source) else null
        fun readSteady(at: Long, samples: FloatArray, count: Int, filter: RumbleFilter? = rumble) {
            if (profile != null && amount > 0f) readNoiseReduced(take, source, profile, amount, at, samples, count)
            else readFiltered(take, at, samples, 0, count, filter, source.repairClicks)
        }

        val calibrated = measured?.calibrated == true
        val estimatedMix = if (automatic && context != null && DenoiseNative.available) {
            automaticSpeechMixes.getOrPut(source) {
                automaticSpeechIsolationMix(take.frameCount, calibrated) { at, samples ->
                    val probeRumble = if (profile == null || amount == 0f) warmRumble(take, at, source) else null
                    readSteady(at, samples, samples.size, probeRumble)
                }
            }
        } else 0f
        val modelMix = if (settings?.speechIsolation == true) maxOf(estimatedMix, speechIsolationMix(calibrated))
            else estimatedMix
        if (modelMix > 0f) {
            speechEnhancement.value?.let { enhancement ->
                val steady = steadyBuffer
                var position = start
                enhancement.render(take, rumbleHz, start, end, sourceBuffer, reader = { from ->
                    val modelRumble = warmRumble(take, from, source)
                    val read: (Long, FloatArray, Int) -> Unit = { at, samples, count ->
                        readFiltered(take, at, samples, 0, count, modelRumble, source.repairClicks)
                    }
                    read
                }) { samples, count ->
                    readSteady(position, steady, count)
                    for (i in 0 until count) {
                        val isolated = samples[i]
                        samples[i] = if (isolated.isFinite()) steady[i] + modelMix * (isolated - steady[i]) else steady[i]
                    }
                    emit(samples, count)
                    position += count
                }
                return
            }
        }
        val values = sourceBuffer
        var cursor = start
        while (cursor < end) {
            val count = minOf(AUDIO_BLOCK.toLong(), end - cursor).toInt()
            readSteady(cursor, values, count)
            emit(values, count)
            cursor += count
        }
    }

    private fun readNoiseReduced(
        take: SourceTake, source: NoiseProfileKey, profile: NoiseProfile, amount: Float,
        start: Long, values: FloatArray, frames: Int,
    ) {
        val key = NoiseRenderKey(source, amount)
        val reducer = noiseReducers.getOrPut(key) { SpectralNoiseReduction(profile, amount) }
        var written = 0
        while (written < frames) {
            checkActive()
            val cursor = start + written
            val blockStart = cursor / NOISE_RENDER_BLOCK * NOISE_RENDER_BLOCK
            val block = noiseBlocks.getOrPut(NoiseBlockKey(key, blockStart)) {
                val count = minOf(NOISE_RENDER_BLOCK.toLong(), take.frameCount - blockStart).toInt()
                reducer.render(blockStart, count, take.frameCount, read = { from, samples, offset, length ->
                    readFiltered(take, from, samples, offset, length, warmRumble(take, from, source), source.repairClicks)
                }, checkActive = checkActive)
            }
            val offset = (cursor - blockStart).toInt()
            val count = minOf(frames - written, block.size - offset)
            block.copyInto(values, written, offset, offset + count)
            written += count
        }
    }

    private fun noiseProfile(take: SourceTake, source: NoiseProfileKey): TakeNoiseProfile =
        noiseProfiles.getOrPut(source) {
            val room = take.roomToneTakeId?.let(files::find)?.takeIf { it.frameCount > 0L }
            val measured = room?.let { measureRoomProfile(it, source.copy(takeId = it.id)) }
            if (measured == null) TakeNoiseProfile(inferNoiseProfile(take, source), calibrated = false)
            else {
                val starts = roomProbeStarts(take.frameCount)
                val profile = measureNoiseWindows(take, source, ROOM_PROBE_FRAMES, starts, retainSteadyAudio = true)
                    .alignRoomProfile(measured, checkActive)
                TakeNoiseProfile(profile, calibrated = true)
            }
        }

    private fun measureRoomProfile(room: SourceTake, key: NoiseProfileKey): NoiseProfile? {
        if (key in roomProfiles) return roomProfiles[key]
        val length = minOf(room.frameCount, 15L * SAMPLE_RATE).toInt()
        val samples = FloatArray(length)
        val rumble = warmRumble(room, 0L, key)
        try {
            readFiltered(room, 0L, samples, 0, length, rumble, key.repairClicks)
        } catch (_: IOException) {
            // Room tone is optional. A missing or truncated sample can be replaced by take analysis.
            roomProfiles[key] = null
            return null
        }
        return measureRoomNoise(samples, checkActive).also { roomProfiles[key] = it }
    }

    private fun inferNoiseProfile(take: SourceTake, source: NoiseProfileKey): NoiseProfile? {
        if (take.frameCount == 0L) return null
        val probes = roomProbeStarts(take.frameCount)
        if (probes.size >= 6) {
            val confirmed = measureNoiseWindows(take, source, ROOM_PROBE_FRAMES, probes, retainSteadyAudio = true)
                .confirmedQuietProfile(checkActive)
            if (confirmed != null) return confirmed
        }
        val length = minOf(take.frameCount, NOISE_PROFILE_GROUP.toLong()).toInt()
        val last = take.frameCount - length
        val windows = (take.frameCount / length).coerceIn(1, 20).toInt()
        val starts = List(windows) { last / maxOf(1, windows - 1) * it }
        return measureNoiseWindows(take, source, length, starts).profile(inferred = true)
    }

    private fun measureNoiseWindows(
        take: SourceTake, source: NoiseProfileKey, length: Int, starts: List<Long>,
        retainSteadyAudio: Boolean = false,
    ): NoiseProfileMeasurement {
        val measurement = NoiseProfileMeasurement(retainSteadyAudio)
        val values = FloatArray(length)
        for (start in starts) {
            readFiltered(take, start, values, 0, length, warmRumble(take, start, source), source.repairClicks)
            measurement.add(values, length)
        }
        return measurement
    }

    private fun warmRumble(take: SourceTake, start: Long, source: NoiseProfileKey): RumbleFilter? {
        if (source.rumbleHz == 0.0) return null
        val filter = RumbleFilter(source.rumbleHz)
        var cursor = (start - SAMPLE_RATE / 2L).coerceAtLeast(0)
        while (cursor < start) {
            val count = minOf(AUDIO_BLOCK.toLong(), start - cursor).toInt()
            readFiltered(take, cursor, warmupBuffer, 0, count, filter, source.repairClicks)
            cursor += count
        }
        return filter
    }

    private fun readFiltered(
        take: SourceTake, start: Long, values: FloatArray, offset: Int, count: Int, rumble: RumbleFilter?,
        deClick: Boolean,
    ) {
        val blockSize = if (deClick) AUDIO_BLOCK - 2 * CLICK_REPAIR_CONTEXT else AUDIO_BLOCK
        var done = 0
        while (done < count) {
            checkActive()
            val frames = minOf(blockSize, count - done)
            val at = start + done
            val out = offset + done
            if (deClick) {
                val before = minOf(CLICK_REPAIR_CONTEXT.toLong(), at).toInt()
                val after = minOf(CLICK_REPAIR_CONTEXT.toLong(), take.frameCount - at - frames).toInt()
                val valid = before + frames + after
                files.read(take, at - before, intermediate, valid)
                repairClicks(intermediate, valid, before, frames, values, out)
                if (rumble != null) for (i in out until out + frames) {
                    values[i] = rumble.process(values[i].toDouble()).toFloat()
                }
            } else {
                files.read(take, at, intermediate, frames)
                for (i in 0 until frames) {
                    val value = normalized(intermediate[i])
                    values[out + i] = rumble?.process(value.toDouble())?.toFloat() ?: value
                }
            }
            done += frames
        }
    }

    private fun tempo(span: TimelineSpan, take: SourceTake): Tempo {
        val cleanSpan = cleanup != null && (span.cleanupEnabled != false)
        return Tempo(
            rate = span.playbackRate,
            sourceFrames = span.sourceEnd - span.sourceStart,
            editedFrames = span.frameCount,
            sourceAt = { span.sourceAt(it) - span.sourceStart },
            // A high-pass filter can overshoot before Sonic's PCM16 conversion.
            inputScale = if (cleanSpan) 0.5f else 1f,
            inputBuffer = tempoInput,
        ) { from, to, sink ->
            source(take, span.sourceStart + from, span.sourceStart + to, sink, cleanSpan)
        }
    }

    private fun fade(join: Join, start: Long, end: Long, emit: (FloatArray, Int) -> Unit) {
        if (fadeSamples.size < join.width * 2) fadeSamples = FloatArray(join.width * 2)
        val samples = fadeSamples
        var offset = 0
        base(join.start, join.end) { values, count ->
            values.copyInto(samples, offset, 0, count)
            offset += count
        }
        val incoming = handle(join.center, join.width, before = true)
        val outgoing = handle(join.center, join.width, before = false)
        // When neither take has a handle, use only a short boundary-sample blend.
        val fallback = if (incoming.isEmpty() && outgoing.isEmpty()) minOf(join.width, SAMPLE_RATE / 500) else 0
        val left = maxOf(incoming.size, fallback)
        val right = maxOf(outgoing.size, fallback)
        val blendStart = join.width - left
        val blendEnd = join.width + right
        val output = fadeBuffer
        var position = start
        while (position < end) {
            val count = minOf(AUDIO_BLOCK.toLong(), end - position).toInt()
            for (index in 0 until count) {
                val frame = (position + index - join.start).toInt()
                output[index] = if (frame in blendStart until blendEnd) {
                    val phase = (frame - blendStart) / maxOf(1, left + right - 1).toDouble()
                    val weight = ((1 - cos(PI * phase)) / 2).toFloat()
                    val before = if (frame < join.width) samples[frame] else
                        outgoing.getOrElse(frame - join.width) { samples[join.width - 1] }
                    val after = if (frame >= join.width) samples[frame] else
                        incoming.getOrElse(frame - blendStart) { samples[join.width] }
                    before + weight * (after - before)
                } else {
                    samples[frame]
                }
            }
            emit(output, count)
            position += count
        }
    }

    private fun handle(center: Long, width: Int, before: Boolean): FloatArray {
        val adjacentFrame = if (before) center else center - 1
        val index = intervalAt(starts, adjacentFrame)
        val span = spans[index]
        if (timeline.effects != null) selectCleanup(span.processing)
        else useSection(sectionIndex(adjacentFrame))
        val take = files[span.takeId]
        val cut = span.sourceAt(center - starts[index])
        val sourceWidth = ceil(width * span.playbackRate).toLong() + 1
        val context = if (span.playbackRate == 1.0) 0L else SAMPLE_RATE / 10L
        val sourceStart = (cut - if (before) sourceWidth else context).coerceAtLeast(0L)
        val sourceEnd = cut + minOf(take.frameCount - cut, if (before) context else sourceWidth)
        if ((before && sourceStart == cut) || (!before && sourceEnd == cut)) return FloatArray(0)
        val handleSpan = span.copy(sourceStart = sourceStart, sourceEnd = sourceEnd)
        val anchor = handleSpan.outputOffset(cut)
        val first = if (before) (anchor - width).coerceAtLeast(0L) else anchor
        val last = if (before) anchor else anchor + minOf(width.toLong(), handleSpan.frameCount - anchor)
        val result = FloatArray((last - first).toInt())
        val gain = 10.0.pow(span.gainDb / 20).toFloat()
        var count = 0
        val collect: (FloatArray, Int) -> Unit = { values, frames ->
            for (frame in 0 until frames) result[count++] = values[frame] * gain
        }
        if (span.playbackRate == 1.0) {
            processVoice(span, sourceStart + first, sourceStart + last, collect) { from, to, sink ->
                source(take, from, to, sink, span.cleanupEnabled != false)
            }
        } else {
            processVoice(span, first, last, collect, tempo(handleSpan, take)::render)
        }
        return result
    }

    override fun close() {
        try {
            if (speechEnhancement.isInitialized()) speechEnhancement.value?.close()
        } finally {
            files.close()
        }
    }

    private data class Join(val center: Long, val width: Int) {
        val start: Long get() = center - width
        val end: Long get() = center + width
    }
}

private fun <K, V> renderCache(capacity: Int) = object : LinkedHashMap<K, V>(capacity, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>): Boolean = size > capacity
}

private class SpeechLevel {
    private val blocks = mutableListOf<Double>()
    private var sum = 0.0
    private var frames = 0

    fun accept(samples: FloatArray, count: Int) {
        for (index in 0 until count) {
            sum += samples[index].toDouble() * samples[index]
            frames++
            if (frames == SAMPLE_RATE / 20) {
                blocks += sum / frames
                sum = 0.0
                frames = 0
            }
        }
    }

    fun energy(): Double {
        if (frames > 0) blocks += sum / frames
        val peak = blocks.maxOrNull() ?: return 0.0
        val threshold = maxOf(0.00001, peak / 100)
        val active = blocks.filter { it >= threshold }
        return if (active.isEmpty()) 0.0 else active.average()
    }
}
