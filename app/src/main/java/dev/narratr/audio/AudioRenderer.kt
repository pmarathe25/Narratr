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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow

// Noise changes invalidate cleaned PCM and all downstream products that contain it.
private const val NOISE_CACHE_VERSION = "noise7"
// The stored mic measurements are still valid when only the suppression mask or PCM repair changes.
private const val NOISE_PROFILE_VERSION = "profile6"
private fun CleanupSettings?.reducesNoise() = this != null && (automatic || speechIsolation || noiseReduction > 0.0)

/** The frame-coordinate renderer used by playback, previews, waveform reads and exports. */
@OptIn(UnstableApi::class)
class AudioRenderer private constructor(private val filesDir: File, private val context: Context?, private val cacheDir: File?) {
    constructor(filesDir: File) : this(filesDir, null, null)
    internal constructor(filesDir: File, cacheDir: File) : this(filesDir, null, cacheDir)
    internal constructor(filesDir: File, context: Context) : this(filesDir, context, null)
    internal constructor(context: Context) : this(context.filesDir, context.applicationContext, context.cacheDir)

    private val noiseProfiles = renderCache<SourceNoiseKey, NoiseProfile?>(24)

    private fun session(book: ProjectSnapshot, cleaned: Boolean, active: () -> Unit) =
        RenderSession(filesDir, book, cleaned, active, cacheDir?.let { RenderDiskCache(it, book.id) }, noiseProfiles, context)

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
        session(book, cleaned, active).use { session ->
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
        session(book, true, checkActive).use { it.scanMastering() }

    private data class Region(val start: Long, val end: Long, val target: Int?)
    @Serializable
    private data class MeterInput(
        val takes: List<SourceTake>,
        val spans: List<TimelineSpan>,
        val joins: List<TimelineJoin>,
        val legacyCleanup: CleanupSettings?,
        val legacySections: List<Pair<Long, CleanupSettings?>>,
    )
    private val profiles = renderCache<String, MasteringProfile>(24)

    private fun cachedProfile(key: String, disk: RenderDiskCache?): MasteringProfile? {
        synchronized(profiles) { profiles[key] }?.let { return it }
        return disk?.readProfile(key)?.also { synchronized(profiles) { profiles[key] = it } }
    }

    /** An exact measurement supersedes the listening estimate for every part of its scope. */
    internal fun renderMastered(
        book: ProjectSnapshot,
        checkActive: () -> Unit,
        onMeasured: () -> Unit,
        start: Long = 0,
        end: Long = book.durationFrames,
        playback: Boolean = false,
        onListeningEstimate: (Boolean) -> Unit = {},
        emit: (ShortArray, Int) -> Unit,
    ) {
        val timeline = book.timeline
        val rack = timeline.effects
        val disk = cacheDir?.let { RenderDiskCache(it, book.id) }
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
        session(book, true, checkActive).use { session ->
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
            val extents = mutableMapOf<Int, List<FrameInterval>>()
            fun extentOf(target: Int) = extents.getOrPut(target) {
                layout.intervals(rack?.getOrNull(target)?.scope ?: EffectScope(), timeline.sections)
            }
            val input = MeterInput(book.takes, meterSpans, timeline.joins, timeline.cleanup.takeIf { rack == null }, legacySections)
            val usesNoise = input.legacyCleanup.reducesNoise() || legacySections.any { it.second.reducesNoise() } ||
                meterSpans.any { it.cleanupEnabled != false && it.processing.reducesNoise() }
            val signalKey = RenderDiskCache.digest(Json.encodeToString(input)) + if (usesNoise) "-$NOISE_CACHE_VERSION" else ""
            fun measure(target: Int, meter: RenderSession): MasteringProfile {
                val extent = extentOf(target)
                val lufs = if (target < 0) requireNotNull(timeline.normalizationLufs) else requireNotNull(rack)[target].value
                val key = "level-$signalKey-" + RenderDiskCache.digest(Json.encodeToString(extent) + ":" + lufs)
                cachedProfile(key, disk)?.let { return it }
                val sampled = playback && extent.sumOf { it.end - it.start } > 60L * SAMPLE_RATE
                val storageKey = if (sampled) "sample-$key" else key
                if (sampled) cachedProfile(storageKey, disk)?.let { return it }
                val ranges = if (sampled) playbackExcerpts(extent) else extent
                val profile = measureMastering(lufs) { sink ->
                    ranges.forEach { meter.render(it.start, it.end, sink) }
                }.let { if (sampled) it.copy(useLimiter = true, estimated = true) else it }
                disk?.writeProfile(storageKey, profile)
                synchronized(profiles) { profiles[storageKey] = profile }
                return profile
            }
            val maxTrim = timeline.spans.groupBy { it.normalizationIndex }.mapValues { (_, spans) -> spans.maxOf { it.outputGainDb } }
            // Defer measurement of later scopes until playback reaches them.
            val separateMeter = if (measureBook === book) null else session(measureBook, true, checkActive)
            separateMeter.use {
                val meter = separateMeter ?: session
                if (!playback) targetIds.forEach { measured[it] = measure(it, meter) }
                for ((index, region) in audible.withIndex()) {
                    val profile = region.target?.let { target ->
                        measured.getOrPut(target) { measure(target, meter) }
                    }?.let { profile ->
                        val boost = maxTrim[region.target] ?: 0.0
                        if (!profile.useLimiter && boost > 0 && profile.outputPeakDbtp + boost > -2.0)
                            profile.copy(useLimiter = true) else profile
                    }
                    if (playback) onListeningEstimate(profile?.estimated == true)
                    if (index == 0) onMeasured()
                    val extent = extents[region.target]?.firstOrNull { region.start in it.start until it.end }
                    session.renderPcm(maxOf(start, region.start), minOf(end, region.end),
                        profile, emit, extent?.start ?: region.start, extent?.end ?: region.end)
                }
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
        session(project, true, checkActive).use { session ->
            val context = 3L * SAMPLE_RATE
            session.render((start - context).coerceAtLeast(0), start, surroundings::accept)
            session.render(endExclusive, endExclusive + minOf(context, book.durationFrames - endExclusive), surroundings::accept)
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
                session(proposal.book, true, checkActive).use { preview ->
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

/** Three one-second samples in scope coordinates. The same edit has the same listening level on every seek. */
private fun playbackExcerpts(extent: List<FrameInterval>): List<FrameInterval> {
    val length = extent.sumOf { it.end - it.start }
    val window = SAMPLE_RATE.toLong()
    return buildList {
        for (quarter in 1..3) {
            val start = length / 4 * quarter - window / 2
            val end = start + window
            var offset = 0L
            for (part in extent) {
                val next = offset + (part.end - part.start)
                if (offset >= end) break
                if (next > start) {
                    add(FrameInterval(part.start + maxOf(0L, start - offset), part.start + (minOf(end, next) - offset)))
                }
                offset = next
            }
        }
    }
}

private data class SourceNoiseKey(val take: SourceTake, val room: SourceTake?, val rumbleHz: Double)

@OptIn(UnstableApi::class)
private class RenderSession(
    filesDir: File,
    book: ProjectSnapshot,
    private val cleaned: Boolean,
    private val checkActive: () -> Unit,
    private val disk: RenderDiskCache?,
    private val sharedProfiles: MutableMap<SourceNoiseKey, NoiseProfile?>,
    private val context: Context?,
) : AutoCloseable {
    private val files = PcmFiles(filesDir, book.takes, MicClickRepair.INPUT_CAPACITY)
    private val clickRepair by lazy(LazyThreadSafetyMode.NONE) { MicClickRepair() }
    private val speechMixes = mutableMapOf<NoiseProfileKey, Float>()
    private val speechEnhancement = lazy(LazyThreadSafetyMode.NONE) {
        context?.let(DeepFilterEngine::open)?.let { SpeechEnhancement(it, checkActive) }
    }
    private val timeline = book.timeline
    private val sectionBoundaries = if (cleaned && timeline.effects == null && timeline.sections.any { it.cleanup != null })
        timeline.sections.map { it.frame }.toLongArray() else LongArray(0)
    private var cleanup = effectiveCleanup(timeline.cleanup)
    private fun effectiveCleanup(settings: CleanupSettings) =
        settings.takeIf { cleaned && it.configured }

    private data class NoiseProfileKey(val takeId: String, val rumbleHz: Double)
    private data class NoiseRenderKey(val takeId: String, val settings: CleanupSettings)
    private data class NoiseBlockKey(val render: NoiseRenderKey, val start: Long)
    private val noiseProfiles = renderCache<NoiseProfileKey, NoiseProfile?>(24)
    private val roomProfiles = renderCache<NoiseProfileKey, NoiseProfile?>(24)
    private val noiseReducers = renderCache<NoiseRenderKey, SpectralNoiseReduction>(4)
    // Chunk paths and lengths identify immutable source PCM, including a replaced room-tone recording.
    private val sourceKeys = mutableMapOf<String, String>()
    private fun sourceKey(take: SourceTake) = sourceKeys.getOrPut(take.id) {
        RenderDiskCache.digest(Json.encodeToString(take to take.roomToneTakeId?.let(files::find)))
    }
    private val noiseDiskKeys = mutableMapOf<NoiseRenderKey, String>()
    private val noiseBlocks = renderCache<NoiseBlockKey, FloatArray>(8)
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
        var lastSpan: TimelineSpan? = null
        var lastCleanup: CleanupSettings? = null
        var processor: VoiceProcessor? = null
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
                processor = null
                cursor = stop
                continue
            }
            val gain = 10.0.pow(span.gainDb / 20).toFloat()
            val adjusted: (FloatArray, Int) -> Unit = { samples, count ->
                if (gain != 1f) for (i in 0 until count) samples[i] *= gain
                emit(samples, count)
            }
            // Adjacent gain and mastering edits share both the source signal and its filter history.
            val previous = lastSpan
            val carry = processor.takeIf {
                previous != null && span.continuesFrom(previous) && previous.voice == span.voice && lastCleanup == cleanup
            }
            processor = if (span.playbackRate == 1.0) {
                processVoice(span, span.sourceStart + localStart, span.sourceStart + localEnd, adjusted, carry) { from, to, sink ->
                    source(take, from, to, sink, cleanSpan)
                }
            } else {
                // Gain and mastering boundaries must not restart the time stretcher.
                if (tempoSpan < 0 || index !in tempoSpan..tempoLastSpan) {
                    var first = index
                    var last = index
                    while (first > 0 && spans[first].continuesFrom(spans[first - 1])) first--
                    while (last < spans.lastIndex && spans[last + 1].continuesFrom(spans[last])) last++
                    tempoSpan = first
                    tempoLastSpan = last
                    tempo = tempo(span.copy(sourceStart = spans[first].sourceStart, sourceEnd = spans[last].sourceEnd), take)
                }
                val offset = starts[index] - starts[tempoSpan]
                processVoice(span, offset + localStart, offset + localEnd, adjusted, carry, checkNotNull(tempo)::render)
            }
            lastSpan = span
            lastCleanup = cleanup
            cursor = stop
        }
    }

    private fun TimelineSpan.continuesFrom(previous: TimelineSpan) =
        takeId == previous.takeId && sourceStart == previous.sourceEnd && playbackRate == previous.playbackRate &&
            processing == previous.processing && cleanupEnabled == previous.cleanupEnabled

    private fun processVoice(span: TimelineSpan, start: Long, end: Long, emit: (FloatArray, Int) -> Unit,
                             previous: VoiceProcessor? = null,
                             read: (Long, Long, (FloatArray, Int) -> Unit) -> Unit): VoiceProcessor? {
        val settings = span.voice
        if (!cleaned || settings == null) {
            read(start, end, emit)
            return null
        }
        val processor = previous ?: VoiceProcessor(settings)
        // Restore filter and detector history on seeks, including across gain-only boundaries.
        var position = if (previous == null) (start - 2L * SAMPLE_RATE).coerceAtLeast(0) else start
        read(position, end) { samples, count ->
            val skip = (start - position).coerceIn(0, count.toLong()).toInt()
            for (i in 0 until count) {
                val output = processor.process(samples[i])
                if (i >= skip) samples[i - skip] = output
            }
            if (count > skip) emit(samples, count - skip)
            position += count
        }
        return processor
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
        if (settings != null && (settings.automatic || settings.speechIsolation || settings.noiseReduction > 0.0)) {
            reduceNoise(take, settings, start, end, emit)
            return
        }
        filteredSource(take, start, end, settings?.rumbleHz ?: 0.0, 0f, emit)
    }

    private fun filteredSource(
        take: SourceTake, start: Long, end: Long, rumbleHz: Double, clickAmount: Float, emit: (FloatArray, Int) -> Unit,
    ) {
        val rumble = warmRumble(take, start, rumbleHz, clickAmount)
        val values = sourceBuffer
        var cursor = start
        while (cursor < end) {
            val count = minOf(AUDIO_BLOCK.toLong(), end - cursor).toInt()
            readFiltered(take, cursor, values, 0, count, rumble, clickAmount)
            emit(values, count)
            cursor += count
        }
    }

    private fun reduceNoise(
        take: SourceTake, settings: CleanupSettings,
        start: Long, end: Long, emit: (FloatArray, Int) -> Unit,
    ) {
        val key = NoiseRenderKey(take.id, settings)
        val prefix = disk?.let {
            noiseDiskKeys.getOrPut(key) { "$NOISE_CACHE_VERSION-" + sourceKey(take) + "-" + RenderDiskCache.digest(Json.encodeToString(settings)) }
        }
        val values = sourceBuffer
        var cursor = start
        while (cursor < end) {
            checkActive()
            val blockStart = cursor / NOISE_RENDER_BLOCK * NOISE_RENDER_BLOCK
            val block = noiseBlocks.getOrPut(NoiseBlockKey(key, blockStart)) {
                val count = minOf(NOISE_RENDER_BLOCK.toLong(), take.frameCount - blockStart).toInt()
                val fileKey = "$prefix-$blockStart"
                if (prefix != null) disk.read(fileKey, 1, count * 4)?.let { bytes ->
                    if (bytes.size == 1 && bytes[0] == 0.toByte()) return@getOrPut FloatArray(count)
                    if (bytes.size == count * 4) {
                        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                        return@getOrPut FloatArray(count).also { samples -> buffer.get(samples) }
                    }
                }
                val result = renderNoiseBlock(take, key, blockStart, count)
                if (prefix != null) {
                    val bytes = if (result.all { it == 0f }) byteArrayOf(0) else {
                        val buffer = ByteBuffer.allocate(count * 4).order(ByteOrder.LITTLE_ENDIAN)
                        buffer.asFloatBuffer().put(result)
                        buffer.array()
                    }
                    disk.write(fileKey, bytes)
                }
                result
            }
            val blockEnd = minOf(end, blockStart + block.size)
            while (cursor < blockEnd) {
                checkActive()
                val offset = (cursor - blockStart).toInt()
                val count = minOf(AUDIO_BLOCK.toLong(), blockEnd - cursor).toInt()
                block.copyInto(values, 0, offset, offset + count)
                emit(values, count)
                cursor += count
            }
        }
    }

    private fun renderNoiseBlock(take: SourceTake, key: NoiseRenderKey, blockStart: Long, count: Int): FloatArray {
        val settings = key.settings
        val automatic = settings.automatic || settings.speechIsolation
        val clickAmount = if (automatic) 1f else settings.noiseReduction.toFloat()
        val profile = noiseProfile(take, settings.rumbleHz)
        val amount = if (automatic) profile?.automaticAmount() ?: 0f else settings.noiseReduction.toFloat()
        val reducer = if (profile != null && amount > 0f) noiseReducers.getOrPut(key) {
            SpectralNoiseReduction(profile, amount, automatic)
        } else null
        fun steady(from: Long, frames: Int): FloatArray {
            fun read(at: Long, samples: FloatArray, offset: Int, length: Int) {
                val rumble = warmRumble(take, at, settings.rumbleHz, clickAmount)
                readFiltered(take, at, samples, offset, length, rumble, clickAmount)
            }
            return reducer?.render(from, frames, take.frameCount, ::read, checkActive)
                ?: FloatArray(frames).also { read(from, it, 0, frames) }
        }
        val result = steady(blockStart, count)
        if (automatic && context != null && DenoiseNative.available) {
            val calibrated = profile?.source == NoiseProfileSource.ROOM_TONE
            val mix = speechMixes.getOrPut(NoiseProfileKey(take.id, settings.rumbleHz)) {
                automaticSpeechIsolationMix(take.frameCount, calibrated) { from, samples ->
                    steady(from, samples.size).copyInto(samples)
                }
            }
            val strength = if (settings.speechIsolation) maxOf(mix, speechIsolationMix(calibrated)) else mix
            if (strength > 0f) {
                var offset = 0
                speechEnhancement.value?.render(take, settings.rumbleHz, blockStart, blockStart + count,
                    sourceBuffer, reader = { from ->
                        val rumble = warmRumble(take, from, settings.rumbleHz, clickAmount)
                        val read: (Long, FloatArray, Int) -> Unit = { at, samples, size ->
                            readFiltered(take, at, samples, 0, size, rumble, clickAmount)
                        }
                        read
                    }) { samples, size ->
                    for (i in 0 until size) {
                        val isolated = samples[i]
                        if (isolated.isFinite()) result[offset + i] += strength * (isolated - result[offset + i])
                    }
                    offset += size
                }
            }
        }
        return result
    }

    private fun noiseProfile(take: SourceTake, rumbleHz: Double): NoiseProfile? {
        val key = NoiseProfileKey(take.id, rumbleHz)
        if (key in noiseProfiles) return noiseProfiles[key]
        val room = take.roomToneTakeId?.let(files::find)?.takeIf { it.frameCount > 0L }
        val shared = SourceNoiseKey(take, room, rumbleHz)
        synchronized(sharedProfiles) {
            if (shared in sharedProfiles) return sharedProfiles[shared].also { noiseProfiles[key] = it }
        }
        val diskKey = disk?.let { "profile-$NOISE_PROFILE_VERSION-" + sourceKey(take) + "-" + rumbleHz.toBits() }
        val profile = diskKey?.let { disk.readNoiseProfile(it) } ?: measureNoiseProfile(take, room, rumbleHz)?.also {
            if (diskKey != null) disk.writeNoiseProfile(diskKey, it)
        }
        synchronized(sharedProfiles) { sharedProfiles[shared] = profile }
        noiseProfiles[key] = profile
        return profile
    }

    private fun measureNoiseProfile(take: SourceTake, room: SourceTake?, rumbleHz: Double): NoiseProfile? {
        val reference = room?.let {
            try { measureRoomProfile(it, rumbleHz) } catch (_: java.io.IOException) { null }
        }
        val starts = roomProbeStarts(take.frameCount)
        if (reference != null || starts.size >= 6) {
            val measurement = NoiseProfileMeasurement(retainSteadyAudio = true,
                detectGatedNoise = reference?.quietEnoughForGate != false)
            measureNoiseWindows(take, rumbleHz, ROOM_PROBE_FRAMES, starts, measurement)
            measurement.gatedProfile(reference?.referenceLevel)?.let { return it }
            val fallback = if (reference == null) measurement.confirmedQuietProfile(checkActive)
                else measurement.alignRoomProfile(reference, checkActive)
            if (measurement.hasGateEvidence(reference?.referenceLevel)) {
                // Sparse syllables can fall between the first probes. Check the gaps once,
                // keeping every observation independent and the work bounded on long books.
                val extra = starts.zipWithNext().mapNotNull { (a, b) ->
                    if (b - a >= 2L * ROOM_PROBE_FRAMES) a + (b - a) / 2 else null
                }
                if (extra.isNotEmpty()) {
                    measureNoiseWindows(take, rumbleHz, ROOM_PROBE_FRAMES, extra, measurement)
                    measurement.gatedProfile(reference?.referenceLevel)?.let { return it }
                }
            }
            if (fallback != null) {
                if (fallback.referenceLevel >= 1e-10f) return fallback
                return inferNoiseProfile(take, rumbleHz, requireDiffuse = true) ?: fallback
            }
        }
        return inferNoiseProfile(take, rumbleHz)
    }

    private fun measureRoomProfile(room: SourceTake, rumbleHz: Double): NoiseProfile? {
        val key = NoiseProfileKey(room.id, rumbleHz)
        if (key in roomProfiles) return roomProfiles[key]
        val length = minOf(room.frameCount, 15L * SAMPLE_RATE).toInt()
        val samples = FloatArray(length)
        val rumble = rumbleHz.takeIf { it > 0.0 }?.let(::RumbleFilter)
        readFiltered(room, 0L, samples, 0, length, rumble, 1f)
        return measureRoomNoise(samples, checkActive).also { roomProfiles[key] = it }
    }

    private fun inferNoiseProfile(take: SourceTake, rumbleHz: Double, requireDiffuse: Boolean = false): NoiseProfile? {
        if (take.frameCount == 0L) return null
        val length = minOf(take.frameCount, NOISE_PROFILE_GROUP.toLong()).toInt()
        val last = take.frameCount - length
        val windows = (take.frameCount / length).coerceIn(1, 20).toInt()
        val starts = List(windows) { last / maxOf(1, windows - 1) * it }
        return measureNoiseWindows(take, rumbleHz, length, starts).profile(inferred = true, requireDiffuse = requireDiffuse)
    }

    private fun measureNoiseWindows(
        take: SourceTake, rumbleHz: Double, length: Int, starts: List<Long>,
        measurement: NoiseProfileMeasurement = NoiseProfileMeasurement(),
    ): NoiseProfileMeasurement {
        val values = FloatArray(length)
        for (start in starts) {
            readFiltered(take, start, values, 0, length, warmRumble(take, start, rumbleHz, 1f), 1f)
            measurement.add(values, length)
        }
        return measurement
    }

    private fun warmRumble(take: SourceTake, start: Long, hz: Double, clickAmount: Float = 0f): RumbleFilter? {
        if (hz == 0.0) return null
        val filter = RumbleFilter(hz)
        var cursor = (start - SAMPLE_RATE / 2L).coerceAtLeast(0)
        while (cursor < start) {
            checkActive()
            val count = minOf(AUDIO_BLOCK.toLong(), start - cursor).toInt()
            readInput(take, cursor, count, clickAmount)
            for (index in 0 until count) filter.process(normalized(intermediate[index]).toDouble())
            cursor += count
        }
        return filter
    }

    private fun readFiltered(
        take: SourceTake, start: Long, values: FloatArray, offset: Int, count: Int, rumble: RumbleFilter?,
        clickAmount: Float = 0f,
    ) {
        var done = 0
        while (done < count) {
            checkActive()
            val frames = minOf(AUDIO_BLOCK, count - done)
            readInput(take, start + done, frames, clickAmount)
            for (index in 0 until frames) {
                val value = normalized(intermediate[index])
                values[offset + done + index] = rumble?.process(value.toDouble())?.toFloat() ?: value
            }
            done += frames
        }
    }

    private fun readInput(take: SourceTake, start: Long, frames: Int, clickAmount: Float) {
        if (clickAmount > 0f) clickRepair.read(files, take, start, intermediate, frames, clickAmount)
        else files.read(take, start, intermediate, frames)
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
            checkActive = checkActive,
            disk = disk,
            cacheKey = disk?.let {
                val settings = cleanup.takeIf { cleanSpan }
                val prefix = if (settings.reducesNoise()) "tempo-$NOISE_CACHE_VERSION-" else "tempo-"
                prefix + sourceKey(take) + "-" + RenderDiskCache.digest(
                    "${span.sourceStart}:${span.sourceEnd}:${span.playbackRate}:" +
                        Json.encodeToString(settings))
            },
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
            processVoice(span, first, last, collect, read = tempo(handleSpan, take)::render)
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
