package dev.narratr.data

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class EffectRackTest {
    @Test fun overlappingScopesSurviveTempoAndBypassWithTheirValuesIntact() {
        val original = TimelineState(spans = listOf(TimelineSpan("a", 0, 200), TimelineSpan("b", 0, 200)),
            sections = listOf(Section("one", "One", 0), Section("two", "Two", 200)), normalizationLufs = null)
        val scope = TimelineLayout(original.spans).passage(150, 250)
        val room = AudioEffect(EffectKind.NOISE, EffectScope(), -1.0)
        val rumble = AudioEffect(EffectKind.RUMBLE, EffectScope("two"), 80.0)
        val tempo = AudioEffect(EffectKind.TEMPO, scope, 2.0)
        val gain = AudioEffect(EffectKind.GAIN, scope, -4.0)
        val state = listOf(room, rumble, tempo, gain).fold(original) { timeline, fx -> timeline.changeEffect(fx) }
        assertEquals(350L, state.durationFrames)
        assertEquals(175L, state.sections.last().frame)
        assertEquals(listOf(0.0, -4.0, -4.0, 0.0), state.spans.map { it.gainDb })
        assertEquals(listOf(0.0, 0.0, 80.0, 80.0), state.spans.map { it.processing?.rumbleHz })
        assertEquals(scope, TimelineLayout(state.spans).passage(150, 200))
        val muted = state.changeEffect(room.copy(scope = scope, enabled = false))
        assertEquals(listOf(true, false, false, true), muted.spans.map { it.processing?.automatic == true })
        val bypass = muted.changeEffect(tempo.copy(enabled = false))
        assertEquals(400L, bypass.durationFrames)
        assertEquals(200L, bypass.sections.last().frame)
        val restored = Json.decodeFromString<TimelineState>(Json.encodeToString(bypass))
            .changeEffect(tempo).changeEffect(room.copy(scope = scope), remove = true)
        assertEquals(state, restored)
        val noTempo = restored.changeEffect(tempo, remove = true)
        assertEquals(400L, noTempo.durationFrames)
        assertEquals(gain, noTempo.effectRack().single { it.kind == EffectKind.GAIN })
    }

    @Test fun passageRackReflectsEnclosingOverlappingAndPartiallyCoveredEdits() {
        val state = TimelineState(spans = listOf(TimelineSpan("a", 0, 100)),
            sections = listOf(Section("one", "One", 0), Section("two", "Two", 50)), normalizationLufs = null)
        val layout = TimelineLayout(state.spans)
        val broad = AudioEffect(EffectKind.GAIN, layout.passage(10, 80), 3.0)
        val narrow = AudioEffect(EffectKind.GAIN, layout.passage(40, 70), -2.0)
        val section = AudioEffect(EffectKind.RUMBLE, EffectScope("two"), 80.0)
        val edited = state.changeEffect(broad).changeEffect(narrow).changeEffect(section)

        val inside = edited.effectsFor(layout.passage(45, 48))
        assertEquals(ScopedEffect(narrow), inside[EffectKind.GAIN])
        assertNull(inside[EffectKind.RUMBLE])
        val crossing = edited.effectsFor(layout.passage(20, 60))
        assertEquals(ScopedEffect(broad, mixed = true), crossing[EffectKind.GAIN])
        assertEquals(ScopedEffect(section, mixed = true), crossing[EffectKind.RUMBLE])
        assertTrue(edited.effectsFor(broad.scope).getValue(EffectKind.GAIN).mixed)
        assertNull(edited.effectsFor(EffectScope("two"))[EffectKind.GAIN])
        assertEquals(ScopedEffect(section), edited.effectsFor(EffectScope("two"))[EffectKind.RUMBLE])

        val bypass = broad.copy(enabled = false)
        val bypassed = edited.changeEffect(bypass)
        assertEquals(ScopedEffect(bypass), bypassed.effectsFor(broad.scope)[EffectKind.GAIN])
        assertTrue(bypassed.spans.all { it.gainDb == 0.0 })
        val removed = bypassed.changeEffect(bypass, remove = true)
        assertEquals(ScopedEffect(narrow), removed.effectsFor(narrow.scope)[EffectKind.GAIN])
        assertEquals(-2.0, removed.spans.first { it.sourceStart == 40L }.gainDb, .0)
    }

    @Test fun legacyCleanupBypassRestoresTheCorrectParameterOnEitherSideOfASectionBoundary() {
        val state = TimelineState(
            spans = listOf(TimelineSpan("a", 0, 100, cleanupEnabled = false)),
            sections = listOf(Section("one", "One", 0), Section("two", "Two", 50, CleanupSettings(90.0, .3))),
            cleanup = CleanupSettings(automatic = true), normalizationLufs = null)
        val layout = TimelineLayout(state.spans)
        val first = layout.passage(0, 50)
        val second = layout.passage(50, 100)
        val before = state.effectsFor(first)
        assertEquals(ScopedEffect(AudioEffect(EffectKind.NOISE, first, -1.0, enabled = false)), before[EffectKind.NOISE])
        assertNull(before[EffectKind.RUMBLE])
        val rumble = state.effectsFor(second).getValue(EffectKind.RUMBLE).effect
        assertEquals(AudioEffect(EffectKind.RUMBLE, second, 90.0, enabled = false), rumble)
        val migrated = state.changeEffect(rumble.copy(enabled = true))
        assertNull(migrated.spans.first().processing)
        assertEquals(CleanupSettings(90.0), migrated.spans.last().processing)
        assertEquals(.3, migrated.effectsFor(second).getValue(EffectKind.NOISE).effect.value, .0)
    }

    @Test fun olderBookRetainsItsPerSpanGainTempoAndSectionCleanupOnFirstEdit() {
        val state = TimelineState(
            spans = listOf(TimelineSpan("a", 0, 80, rate = .8, gainDb = 3.0), TimelineSpan("a", 80, 180, cleanupEnabled = false)),
            sections = listOf(Section("s", "S", 0, CleanupSettings(70.0, .5))), normalizationLufs = -21.0)
        val migrated = state.changeEffect(AudioEffect(EffectKind.TEMPO, EffectScope(), 1.0))
        assertEquals(state.durationFrames, migrated.durationFrames)
        assertEquals(listOf(.8, 1.0), migrated.spans.map { it.playbackRate })
        assertEquals(listOf(3.0, 0.0), migrated.spans.map { it.gainDb })
        assertEquals(state.sections.single().cleanup, migrated.spans.first().processing)
        assertNull(migrated.spans.last().processing)
        assertEquals(-21.0, migrated.effects!![migrated.spans.first().normalizationIndex!!].value, .0)
    }
}
