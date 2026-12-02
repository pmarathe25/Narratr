package dev.narratr.data

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class EffectRackTest {
    @Test fun speechIsolationSurvivesSerializationAndRespectsPassageBypass() {
        val state = TimelineState(spans = listOf(TimelineSpan("voice", 0, 100)),
            cleanup = CleanupSettings(rumbleHz = 80.0, automatic = true))
        val isolate = AudioEffect(EffectKind.NOISE, EffectScope(), NOISE_SPEECH_ISOLATION)
        val passage = TimelineLayout(state.spans).passage(30, 70)
        val book = ProjectSnapshot("p", "Speech isolation", timeline =
            state.changeEffect(isolate).changeEffect(isolate.copy(scope = passage, enabled = false)))
        val json = Json.encodeToString(ProjectSnapshot.serializer(), book)
        val restored = Json.decodeFromString(ProjectSnapshot.serializer(), json).restoreEffectInheritance().timeline
        assertEquals(isolate, restored.effectsFor(EffectScope()).getValue(EffectKind.NOISE).effect)
        assertEquals(listOf(true, false, true), restored.spans.map { it.processing?.speechIsolation })
        assertTrue(restored.spans.all { it.processing?.rumbleHz == 80.0 })
        val auto = restored.changeEffect(isolate.copy(value = NOISE_AUTO))
        assertEquals(listOf(true, false, true), auto.spans.map { it.processing?.automatic })
    }

    @Test fun gainEditsKeepThePlayheadCrossfadeAndSectionOnTheSecondOccurrence() {
        val clip = TimelineSpan("voice", 0, 100)
        val second = SourcePosition("voice", 30)
        val original = TimelineState(spans = listOf(clip, clip),
            sections = listOf(Section("intro", "Intro", 0), Section("repeat", "Repeat", 130)),
            joins = listOf(TimelineJoin(140, 4)), sectionPositions = mapOf("repeat" to second),
            listeningFrame = 130, listeningPosition = second, effects = emptyList())
        val effect = AudioEffect(EffectKind.GAIN, EffectScope(passage = listOf(SourceRange("voice", 25, 40))), 3.0)
        val edited = original.changeEffect(effect)
        for (state in listOf(edited, edited.changeEffect(effect, remove = true))) {
            assertEquals(original.listeningFrame, state.listeningFrame)
            assertEquals(original.sections, state.sections)
            assertEquals(original.joins, state.joins)
            assertEquals(original.sectionPositions, state.sectionPositions)
            assertEquals(130L, TimelineLayout(state.spans).mapFrame(TimelineLayout(original.spans), 130L))
        }
    }

    @Test fun compiledGainMatchesSourceAndSectionPrecedenceAtEveryFrame() {
        val random = kotlin.random.Random(839)
        val sources = listOf("first", "second")
        val spans = List(20) {
            val from = random.nextLong(45)
            TimelineSpan(sources.random(random), from, from + random.nextLong(1, 35))
        }
        val sections = listOf(Section("a", "A", 0), Section("b", "B", 62), Section("c", "C", 150))
        val effects = buildList {
            add(AudioEffect(EffectKind.GAIN, EffectScope(), -2.0))
            for (i in 0 until 40) {
                val parts = List(3) {
                    val from = random.nextLong(80)
                    SourceRange(sources.random(random), from, from + random.nextLong(1, 16))
                }
                add(AudioEffect(EffectKind.GAIN, EffectScope(passage = parts), random.nextInt(-3, 4).toDouble(), enabled = i % 4 != 0))
            }
            add(AudioEffect(EffectKind.GAIN, EffectScope("b"), 2.0))
        }
        val state = TimelineState(spans = spans, sections = sections, effects = effects)
        val resolved = state.resolveRack()
        val before = TimelineLayout(spans)
        val after = TimelineLayout(resolved.spans)
        assertEquals(before.duration, after.duration)
        val precedence = effects.sortedBy { it.scope.priority }
        for (frame in 0 until before.duration) {
            val source = requireNotNull(before.anchorAt(frame))
            val section = sections.last { it.frame <= frame }
            val expected = precedence.last { (_, scope) ->
                (scope.sectionId == null || scope.sectionId == section.id) &&
                    (scope.passage.isEmpty() || scope.passage.any { it.takeId == source.takeId && source.sourceFrame in it.from until it.until })
            }
            val piece = after.intersecting(frame, frame + 1).single()
            assertEquals("gain at frame $frame", if (expected.enabled) expected.value else 0.0, piece.span.gainDb, 0.0)
        }
    }

    @Test fun repeatingVisibleAudioDoesNotEraseAnOverrideOnMissingSourceAudio() {
        val scope = EffectScope(passage = listOf(SourceRange("voice", 0, 100)))
        val sectionGain = AudioEffect(EffectKind.GAIN, EffectScope("intro"), 3.0)
        val local = sectionGain.copy(scope = scope)
        val half = TimelineSpan("voice", 0, 50)
        val state = TimelineState(spans = listOf(half, half), sections = listOf(
            Section("intro", "Intro", 0), Section("next", "Next", 100),
        ), effects = listOf(sectionGain, local))
        val restored = state.resolveRack()
        assertTrue(local in restored.effectRack())
        val returned = restored.copy(spans = restored.spans + TimelineSpan("voice", 50, 100)).resolveRack()
        assertEquals(3.0, returned.spans.last().gainDb, 0.0)
    }

    @Test fun passageExtentsCountOverlappingSourceRangesOnlyOnce() {
        val layout = TimelineLayout(listOf(TimelineSpan("voice", 0, 100)))
        val scope = EffectScope(passage = listOf(
            SourceRange("voice", 20, 60),
            SourceRange("voice", 10, 30),
            SourceRange("voice", 40, 50),
            SourceRange("voice", 80, 90),
        ))
        assertEquals(listOf(FrameInterval(10, 60), FrameInterval(80, 90)), layout.intervals(scope, emptyList()))
        assertTrue(layout.intervals(EffectScope("deleted"), listOf(Section("intro", "Intro", 0))).isEmpty())
    }

    @Test fun sourceIndexRetainsRepeatedAudioAndAnchorsOnEitherSideOfCuts() {
        val ordered = listOf(TimelineSpan("a", 20, 40), TimelineSpan("b", 10, 15), TimelineSpan("a", 50, 70))
        val reordered = ordered + TimelineSpan("a", 10, 35)
        for (spans in listOf(ordered, reordered)) {
            val layout = TimelineLayout(spans)
            for (frame in 0L..75) {
                val anchor = SourcePosition("a", frame)
                assertEquals(spans.frameOf(anchor), layout.frameOf(anchor))
            }
        }
        val passage = EffectScope(passage = listOf(SourceRange("a", 25, 30)))
        assertEquals(listOf(FrameInterval(5, 10), FrameInterval(60, 65)), TimelineLayout(reordered).intervals(passage, emptyList()))
        val sections = listOf(Section("a", "A", 0), Section("b", "B", 50), Section("c", "C", 50))
        assertEquals(0, sections.sectionIndexAt(49))
        assertEquals(2, sections.sectionIndexAt(50))
    }

    @Test fun onlyCommittedPassageEffectsCreateSelectionMarkersAndUndoEntries() {
        val baseline = TimelineState(spans = listOf(TimelineSpan("voice", 0, 100)), effects = emptyList())
        val bookGain = AudioEffect(EffectKind.GAIN, EffectScope(), -2.0)
        val book = ProjectSnapshot("p", "Audition", timeline = baseline.changeEffect(bookGain))
        val scope = TimelineLayout(book.timeline.spans).passage(20, 70)
        val inherited = bookGain.copy(scope = scope)
        val bypass = inherited.copy(enabled = false)
        val preview = book.timeline.changeEffect(bypass)
        assertTrue(book.timeline.effectSelections.isEmpty())
        assertTrue(book.undo.isEmpty())
        assertSame(book, book.withEdit(book.timeline.changeEffect(inherited)))
        assertSame(book, book.withEdit(book.timeline.changeEffect(inherited, remove = true)))
        val committed = book.withEdit(preview)
        assertEquals(listOf(book.timeline), committed.undo)
        assertEquals(listOf(scope), committed.timeline.effectSelections)
        assertEquals(listOf(SelectionMarker(scope, 1)), committed.timeline.selectionMarkers)
        assertEquals(bypass, committed.timeline.effectsFor(scope).getValue(EffectKind.GAIN).effect)
        assertSame(committed, committed.withEdit(committed.timeline.changeEffect(bypass)))
    }

    @Test fun oldGestureOnlyRangesDisappearWhileEditedRangesKeepTheirIdentity() {
        val state = TimelineState(spans = listOf(TimelineSpan("voice", 0, 100)), effects = emptyList())
        val layout = TimelineLayout(state.spans)
        val gestures = (0..8).map { layout.passage(it.toLong(), 20) }
        val edited = layout.passage(30, 50)
        val effect = AudioEffect(EffectKind.GAIN, edited, -2.0, enabled = false)
        val old = ProjectSnapshot("p", "Earlier book", timeline = state.changeEffect(effect).copy(
            effectSelections = gestures + edited,
            selectionMarkers = (gestures + edited).mapIndexed { index, scope -> SelectionMarker(scope, index + 1) }))
        val json = Json { ignoreUnknownKeys = true }
        val blob = json.encodeToString(ProjectSnapshot.serializer(), old).replace("\"effectSelections\"", "\"savedSelections\"")
        val migrated = json.decodeFromString(ProjectSnapshot.serializer(), blob).restoreEffectInheritance().timeline
        assertEquals(listOf(edited), migrated.effectSelections)
        assertEquals(listOf(SelectionMarker(edited, 10)), migrated.markersForSelections())
        assertEquals(BandStyle.Bypassed, migrated.selectionEffectBands(layout).single().style)
        val restored = migrated.changeEffect(effect, remove = true)
        assertEquals(migrated.selectionMarkers, restored.selectionMarkers)
        assertEquals(listOf(edited), restored.effectSelections)
    }

    @Test fun matchingDefaultsInheritAndLocalBypassesStayIndependentAcrossParentChanges() {
        val state = TimelineState(spans = listOf(TimelineSpan("a", 0, 100)),
            sections = listOf(Section("one", "One", 0), Section("two", "Two", 50)), effects = emptyList())
        val section = EffectScope("one")
        val passage = TimelineLayout(state.spans).passage(10, 30)
        val eq = AudioEffect(EffectKind.EQUALIZER, EffectScope(), 0.0, eqBandsDb = listOf(2.0, 0.0, 0.0, 0.0, 0.0))
        val old = state.copy(effects = listOf(eq, eq.copy(scope = section), eq.copy(scope = passage)))
        assertEquals(ScopedEffect(eq), old.effectsFor(section)[eq.kind])
        assertEquals(ScopedEffect(eq), old.effectsFor(passage)[eq.kind])
        val changed = eq.copy(eqBandsDb = listOf(4.0, 0.0, 0.0, 0.0, 0.0))
        val updated = old.changeEffect(changed)
        assertEquals(listOf(changed), updated.effectRack())
        assertEquals(listOf(passage), updated.effectSelections)
        assertEquals(old.markersForSelections(), updated.selectionMarkers)
        assertEquals(ScopedEffect(changed), updated.effectsFor(passage)[eq.kind])
        val customized = eq.copy(scope = section)
        val sectionEq = updated.changeEffect(customized).changeEffect(customized.copy(scope = passage))
        assertEquals(ScopedEffect(customized), sectionEq.effectsFor(passage)[eq.kind])
        val off = customized.copy(scope = passage, enabled = false)
        val disabled = sectionEq.changeEffect(off).changeEffect(customized.copy(enabled = false))
        assertEquals(ScopedEffect(off), disabled.effectsFor(passage)[eq.kind])
        val enabledParent = disabled.changeEffect(customized)
        assertNull(enabledParent.spans.first { it.sourceStart == 10L }.voice)
        assertEquals(ScopedEffect(customized), enabledParent.changeEffect(off.copy(enabled = true)).effectsFor(passage)[eq.kind])
        val noOp = state.changeEffect(eq)
        assertSame(noOp, noOp.changeEffect(eq.copy(scope = passage)))
        val restored = ProjectSnapshot("p", "Earlier rack", timeline = old).restoreEffectInheritance().timeline
        assertEquals(listOf(passage), restored.effectSelections)
        assertEquals(listOf(BandStyle.Plain), restored.selectionEffectBands(TimelineLayout(restored.spans)).map { it.style })
    }

    @Test fun equalSettingsAcrossDifferentOriginsAreUniformAndConflictingOverlapsStayLocal() {
        val state = TimelineState(spans = listOf(TimelineSpan("a", 0, 100)),
            sections = listOf(Section("one", "One", 0), Section("two", "Two", 50)), effects = emptyList())
        val layout = TimelineLayout(state.spans)
        val cross = layout.passage(30, 80)
        val gain = AudioEffect(EffectKind.GAIN, EffectScope("one"), 3.0)
        val second = gain.copy(scope = EffectScope("two"))
        val chapters = state.changeEffect(gain).changeEffect(second)
        assertEquals(ScopedEffect(gain), chapters.effectsFor(cross)[gain.kind])
        assertEquals(chapters, chapters.changeEffect(gain.copy(scope = cross)))
        assertTrue(chapters.changeEffect(second.copy(gainBeforeMastering = true)).effectsFor(cross).getValue(gain.kind).mixed)
        val partial = layout.passage(50, 80)
        val mixedOrigins = state.changeEffect(gain).changeEffect(gain.copy(scope = partial))
        assertEquals(ScopedEffect(gain, multipleOrigins = true), mixedOrigins.effectsFor(cross)[gain.kind])

        val book = gain.copy(scope = EffectScope(), value = 2.0)
        val covering = gain.copy(scope = layout.passage(10, 40))
        val override = book.copy(scope = cross)
        val overlapping = state.changeEffect(book).changeEffect(covering).changeEffect(override)
        assertEquals(ScopedEffect(override), overlapping.effectsFor(cross)[gain.kind])
        assertEquals(2.0, overlapping.spans.first { it.sourceStart == 30L }.gainDb, .0)
        assertTrue(overlapping.changeEffect(override, remove = true).effectsFor(cross).getValue(gain.kind).mixed)
    }

    @Test fun restoringMatchingLocalNormalizationReusesTheParentsMeasurementExtent() {
        val section = Section("one", "One", 0L)
        val book = AudioEffect(EffectKind.NORMALIZE, EffectScope(), -19.0)
        val old = TimelineState(spans = listOf(TimelineSpan("a", 0, 100, normalizationIndex = 1)),
            sections = listOf(section), effects = listOf(book, book.copy(scope = EffectScope(section.id))))
        val restored = ProjectSnapshot("p", "Legacy", timeline = old, undo = listOf(old)).restoreEffectInheritance()
        assertEquals(listOf(book), restored.timeline.effects)
        assertEquals(0, restored.timeline.spans.single().normalizationIndex)
        assertEquals(restored.timeline, restored.undo.single())
    }

    @Test fun legacyRangeAndMasteringControlsUpdateResolvedRackAcrossLaterEdits() {
        val state = TimelineState(spans = listOf(TimelineSpan("a", 0, 100)),
            sections = listOf(Section("one", "One", 0), Section("two", "Two", 50)), effects = emptyList())
        val whole = EffectScope()
        val section = EffectScope("two")
        val baseline = state.changeEffect(AudioEffect(EffectKind.TEMPO, whole, .5))
            .changeEffect(AudioEffect(EffectKind.TEMPO, section, 2.0))
        val duration = baseline.durationFrames
        val bypassed = TimelineEditor.setTempoEnabled(baseline, 0, duration, false)
        assertEquals(100L, bypassed.durationFrames)
        val restored = TimelineEditor.setTempoEnabled(bypassed, 0, bypassed.durationFrames, true)
        assertEquals(duration, restored.durationFrames)
        val cleaned = restored.withCleanup(CleanupSettings(80.0, .4), null)
            .withCleanup(CleanupSettings(100.0, 0.0), "two").withNormalization(-21.0)
        val local = TimelineEditor.setCleanupEnabled(cleaned, 0, cleaned.durationFrames, false)
        assertTrue(local.spans.all { it.processing == null && it.normalizationIndex != null })
        val trimmed = TimelineEditor.gain(local, 0, local.durationFrames, 3.0).withNormalization(null)
        val rebuilt = trimmed.resolveRack()
        assertTrue(rebuilt.spans.all { it.gainDb == 3.0 && it.normalizationIndex == null && it.processing == null })
        assertEquals(-21.0, cleaned.effectRack().single { it.kind == EffectKind.NORMALIZE }.value, .0)
        assertEquals(100.0, cleaned.spans.last().processing!!.rumbleHz, .0)
        assertEquals(0.0, cleaned.spans.last().processing!!.noiseReduction, .0)
    }

    @Test fun waveformBandsTrackOnlyPassageEditsAndRespectOverlappingBypass() {
        val original = TimelineState(spans = listOf(TimelineSpan("voice", 0, 100)))
        val layout = TimelineLayout(original.spans)
        val book = original.changeEffect(AudioEffect(EffectKind.GAIN, EffectScope(), 2.0))
        assertTrue(book.selectionEffectBands(layout).isEmpty())
        val range = layout.passage(10, 80)
        val gain = book.changeEffect(AudioEffect(EffectKind.GAIN, range, 3.0))
        val overlap = gain.changeEffect(AudioEffect(EffectKind.GAIN, layout.passage(30, 60), 4.0, enabled = false))
        assertEquals(listOf(SelectionEffectBand(10, 30, 1, 0, BandStyle.Enabled),
            SelectionEffectBand(30, 60, 1, 0, BandStyle.Overridden),
            SelectionEffectBand(60, 80, 1, 0, BandStyle.Enabled),
            SelectionEffectBand(30, 60, 2, 1, BandStyle.Bypassed)), overlap.selectionEffectBands(TimelineLayout(overlap.spans)))
        val faster = gain.changeEffect(AudioEffect(EffectKind.TEMPO, range, 2.0))
        assertEquals(listOf(SelectionEffectBand(10, 45, 1, 0, BandStyle.Enabled)), faster.selectionEffectBands(TimelineLayout(faster.spans)))
    }

    @Test fun selectionNumbersSurviveOtherEditsAndAdjacentRangesRemainDistinct() {
        val timeline = TimelineState(spans = listOf(TimelineSpan("voice", 0, 100)))
        val layout = TimelineLayout(timeline.spans)
        val first = layout.passage(20, 40)
        val second = layout.passage(40, 60)
        val earlier = layout.passage(0, 20)
        val saved = timeline.copy(effectSelections = listOf(first, second)).withMarkerIdentities()
        val inserted = saved.copy(effectSelections = listOf(earlier) + saved.effectSelections).withMarkerIdentities()
        val remaining = inserted.copy(effectSelections = inserted.effectSelections - first).withMarkerIdentities()
        assertEquals(mapOf(earlier to 3, second to 2), remaining.selectionMarkers.associate { it.scope to it.number })
        val enabled = saved.changeEffect(AudioEffect(EffectKind.GAIN, first, 2.0))
            .changeEffect(AudioEffect(EffectKind.GAIN, second, 2.0))
        assertEquals(listOf(SelectionEffectBand(20, 40, 1, 0, BandStyle.Enabled),
            SelectionEffectBand(40, 60, 2, 0, BandStyle.Enabled)), enabled.selectionEffectBands(layout))
        assertEquals(listOf(BandStyle.Plain, BandStyle.Plain), saved.selectionEffectBands(layout).map { it.style })
        assertEquals(enabled, Json.decodeFromString<TimelineState>(Json.encodeToString(TimelineState.serializer(), enabled)))
    }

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

    @Test fun optionalVoiceEffectsComposeAcrossScopesAndRetainHiddenSettings() {
        val section = Section("two", "Second", 100)
        val state = TimelineState(spans = listOf(TimelineSpan("a", 0, 200)),
            sections = listOf(Section("one", "First", 0), section))
        val scope = TimelineLayout(state.spans).passage(120, 150)
        val eq = AudioEffect(EffectKind.EQUALIZER, EffectScope(), 0.0, eqBandsDb = listOf(2.0, 4.0, 0.0, 0.0, -1.0))
        val compressor = AudioEffect(EffectKind.COMPRESSOR, EffectScope(section.id), .4)
        val deEsser = AudioEffect(EffectKind.DEESSER, scope, .75)
        assertTrue(state.effectRack().none { it.kind in setOf(eq.kind, compressor.kind, deEsser.kind) })
        val edited = state.changeEffect(eq).changeEffect(compressor).changeEffect(deEsser)
        assertEquals(listOf(0.0, .4, .4, .4), edited.spans.map { it.voice?.compression })
        assertEquals(listOf(0.0, 0.0, .75, 0.0), edited.spans.map { it.voice?.deEssing })
        assertTrue(edited.spans.all { it.voice?.eqBandsDb == eq.eqBandsDb })
        val bypass = eq.copy(scope = scope, enabled = false)
        val hidden = edited.changeEffect(bypass)
        assertEquals(FLAT_EQ_BANDS_DB, hidden.spans.first { it.sourceStart == 120L }.voice?.eqBandsDb)
        assertEquals(eq.eqBandsDb, hidden.effectsFor(scope).getValue(eq.kind).effect.eqBandsDb)
        assertEquals(edited, hidden.changeEffect(bypass, remove = true))
        assertTrue(!Json.encodeToString(compressor).contains("eqBandsDb"))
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
