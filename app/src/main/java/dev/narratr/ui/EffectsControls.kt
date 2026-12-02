package dev.narratr.ui

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.narratr.R
import dev.narratr.data.*
import java.util.Locale
import kotlin.math.roundToInt

private data class EffectControl(val label: String, val icon: Int, val initial: Double, val min: Float, val max: Float, val step: Float)
private val controls = mapOf(
    EffectKind.NOISE to EffectControl("Noise reduction", R.drawable.ic_noise, NOISE_AUTO, 0f, 1f, .01f),
    EffectKind.RUMBLE to EffectControl("Rumble filter", R.drawable.ic_rumble, 80.0, 20f, 180f, 1f),
    EffectKind.EQUALIZER to EffectControl("Graphic EQ", R.drawable.ic_equalizer, 0.0, -12f, 12f, 1f),
    EffectKind.COMPRESSOR to EffectControl("Compressor", R.drawable.ic_compressor, .4, 0f, 1f, .01f),
    EffectKind.DEESSER to EffectControl("De-esser", R.drawable.ic_deesser, .4, 0f, 1f, .01f),
    EffectKind.TEMPO to EffectControl("Tempo", R.drawable.ic_tempo, 1.1, .5f, 2f, .01f),
    EffectKind.NORMALIZE to EffectControl("Normalization", R.drawable.ic_normalize, -19.0, -24f, -14f, .5f),
    EffectKind.GAIN to EffectControl("Loudness", R.drawable.ic_gain, 3.0, -12f, 12f, .5f),
)

private fun AudioEffect.readout(): String = when (kind) {
    EffectKind.GAIN -> "%+.1f dB".format(Locale.ROOT, value)
    EffectKind.NORMALIZE -> "%.1f LUFS".format(Locale.ROOT, value)
    EffectKind.TEMPO -> "%.2f×".format(Locale.ROOT, value)
    EffectKind.NOISE -> when (value) {
        NOISE_AUTO -> "Auto"
        NOISE_SPEECH_ISOLATION -> "Speech isolation"
        else -> "${(value * 100).roundToInt()}%"
    }
    EffectKind.RUMBLE -> "${value.roundToInt()} Hz"
    EffectKind.EQUALIZER -> if (eqBandsDb.all { it == 0.0 }) "Flat" else "Custom"
    EffectKind.COMPRESSOR, EffectKind.DEESSER -> "${(value * 100).roundToInt()}%"
}

@Composable
internal fun Glyph(icon: Int, label: String? = null, tint: Color = androidx.compose.material3.LocalContentColor.current,
                   modifier: Modifier = Modifier.size(20.dp)) {
    Icon(painterResource(icon), label, modifier, tint)
}

@Composable
internal fun ScopeBar(active: ScopeTab, enabled: Boolean, hasAudio: Boolean, hasSections: Boolean,
                      onBook: () -> Unit, onSection: () -> Unit, onSelection: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(PanelRaised, RoundedCornerShape(12.dp)).padding(4.dp)) {
        listOf(Triple(ScopeTab.Book, R.drawable.ic_library, onBook), Triple(ScopeTab.Section, R.drawable.ic_section, onSection),
            Triple(ScopeTab.Selection, R.drawable.ic_range, onSelection)).forEach { (tab, icon, click) ->
            val allowed = enabled && (tab == ScopeTab.Book || if (tab == ScopeTab.Section) hasSections else hasAudio)
            Row(Modifier.weight(1f).clip(RoundedCornerShape(9.dp))
                .background(if (active == tab) Paper else Color.Transparent)
                .clickable(enabled = allowed, role = Role.Tab, onClick = click)
                .semantics { selected = active == tab }.heightIn(min = 48.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
                val color = if (active == tab) Panel else if (allowed) Paper else Muted.copy(alpha = .6f)
                Glyph(icon, tint = color, modifier = Modifier.size(16.dp))
                Text(tab.name, color = color, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
internal fun EffectRack(book: ProjectSnapshot, scope: EffectScope?, range: Selection, scopeLabel: String,
                        enabled: Boolean, model: StudioModel, onOpenAtPlayhead: () -> Long, onChange: (AudioEffect, Boolean) -> Unit,
                        scopeControls: @Composable () -> Unit) {
    val rack = remember(book.timeline.effects, book.timeline.spans, book.timeline.sections, book.timeline.cleanup,
        book.timeline.normalizationLufs) { book.timeline.effectRack() }
    val visible = remember(rack, book.timeline.spans, book.timeline.sections, scope) {
        scope?.let { book.timeline.effectsFor(it) }.orEmpty()
    }
    val rows = controls.keys.mapNotNull(visible::get)

    var adding by remember(scope) { mutableStateOf(false) }
    var detail by rememberSaveable(scope) { mutableStateOf<EffectKind?>(null) }
    var previewStart by rememberSaveable(scope) { mutableLongStateOf(range.start) }
    fun openEffect(kind: EffectKind) {
        val playhead = onOpenAtPlayhead()
        previewStart = when {
            playhead in range.start until range.end -> playhead
            playhead == range.end -> maxOf(range.start, range.end - EFFECT_PREVIEW_FRAMES)
            else -> range.start
        }
        detail = kind
    }
    val available = controls.keys - visible.keys
    val editable = enabled && scope != null
    Column(Modifier.fillMaxWidth().padding(top = 14.dp).clip(RoundedCornerShape(16.dp)).background(Panel)) {
        Box(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 8.dp)) { scopeControls() }
        HorizontalDivider(color = FineLine)
        Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 2.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("Effects", Modifier.weight(1f), color = Paper, style = MaterialTheme.typography.titleLarge)
            Box {
                TextButton(enabled = editable && available.isNotEmpty(), onClick = { adding = true }) {
                    Icon(Icons.Default.Add, null, Modifier.size(17.dp))
                    Text("Add effect")
                }
                DropdownMenu(adding, { adding = false }) {
                    available.forEach { kind ->
                        val control = controls.getValue(kind)
                        DropdownMenuItem(text = { Text(control.label) }, leadingIcon = { Glyph(control.icon) },
                            onClick = { adding = false; openEffect(kind) })
                    }
                }
            }
        }
        if (scope != null && rows.isEmpty()) {
            Text("No effects", Modifier.padding(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 16.dp),
                color = Muted, style = MaterialTheme.typography.bodyMedium)
        }
        rows.forEachIndexed { index, setting ->
            val fx = setting.effect
            val control = controls.getValue(fx.kind)
            val from = when {
                setting.mixed -> null
                setting.multipleOrigins -> "From multiple scopes"
                fx.scope == scope -> null
                fx.scope.passage.isNotEmpty() -> "From selection"
                fx.scope.sectionId != null -> "From section"
                else -> "From book"
            }
            val readout = if (setting.mixed) "Mixed" else fx.readout()
            Row(Modifier.fillMaxWidth().padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).clickable(enabled = editable, role = Role.Button, onClickLabel = "Adjust ${control.label}") {
                    openEffect(fx.kind)
                }.heightIn(min = 56.dp).padding(horizontal = 14.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    Glyph(control.icon, tint = if (fx.enabled) Accent else Muted)
                    Column(Modifier.weight(1f)) {
                        Text(control.label, color = if (fx.enabled) Paper else Muted, style = MaterialTheme.typography.titleSmall)
                        if (from != null) Text(from, color = Muted, style = MaterialTheme.typography.labelSmall)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(readout, color = Muted, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelMedium)
                        Icon(Icons.Default.ArrowDropDown, null, Modifier.size(15.dp), tint = Muted)
                    }
                }
                Switch(checked = fx.enabled && !setting.mixed,
                    onCheckedChange = { checked -> scope?.let { onChange(fx.copy(scope = it, enabled = checked), false) } },
                    enabled = editable, modifier = Modifier.semantics {
                        contentDescription = "Enable ${control.label}"
                        if (setting.mixed) stateDescription = "Mixed"
                    })
            }
            if (index < rows.lastIndex) HorizontalDivider(Modifier.padding(start = 45.dp, end = 12.dp), color = FineLine)
        }
    }
    val kind = detail ?: return
    if (scope == null || !enabled) return
    val control = controls.getValue(kind)
    val existing = remember(rack, scope, kind) { rack.find { it.kind == kind && it.scope == scope } }
    val inherited = visible[kind]?.effect
    var value by rememberSaveable(kind, scope) { mutableDoubleStateOf(inherited?.value ?: control.initial) }
    var gains by rememberSaveable(kind, scope) { mutableStateOf((inherited?.eqBandsDb ?: FLAT_EQ_BANDS_DB).toDoubleArray()) }
    val effect = AudioEffect(kind, scope, value, existing?.enabled ?: inherited?.enabled ?: true,
        inherited?.gainBeforeMastering ?: false,
        eqBandsDb = gains.toList())
    fun close() { model.stopPlayback(); detail = null }
    AlertDialog(onDismissRequest = ::close, icon = { Glyph(control.icon) }, title = { Text(control.label) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(scopeLabel, color = Muted, style = MaterialTheme.typography.labelMedium)
                if (kind == EffectKind.EQUALIZER) {
                    GraphicEqualizer(effect.eqBandsDb, onBand = { index, gain ->
                        gains = gains.copyOf().also { it[index] = gain }
                    }, onReset = { gains = FLAT_EQ_BANDS_DB.toDoubleArray() })
                } else if (kind != EffectKind.NOISE || value >= 0) {
                    Text(effect.readout(), style = MaterialTheme.typography.headlineLarge, color = Paper)
                    when (kind) {
                        EffectKind.COMPRESSOR -> Text("Evens out louder phrases.", color = Muted)
                        EffectKind.DEESSER -> Text("Softens sharp S and SH sounds.", color = Muted)
                        else -> Unit
                    }
                }
                if (kind == EffectKind.NOISE) {
                    var manualStrength by rememberSaveable(scope) { mutableDoubleStateOf(if (value < 0) .5 else value) }
                    NoiseModes(value) { choice ->
                        if (value >= 0) manualStrength = value
                        value = if (choice >= 0) manualStrength else choice
                    }
                }
                if (kind != EffectKind.EQUALIZER && (value >= 0 || kind != EffectKind.NOISE)) Slider(
                    value = value.toFloat().coerceIn(control.min, control.max),
                    onValueChange = { value = ((it.toDouble() / control.step).roundToInt() * control.step.toDouble() * 100).roundToInt() / 100.0 },
                    valueRange = control.min..control.max, modifier = Modifier.semantics { contentDescription = control.label })
                if (range.length > 0) {
                    val start = previewStart.coerceIn(range.start, range.end - 1)
                    Text("Preview from ${clock(start, true).dropLast(2)}", style = MaterialTheme.typography.labelMedium, color = Muted)
                    EffectPlaybackButtons(model, effect) { adjusted ->
                        model.previewEffect(book, effect.copy(enabled = adjusted), Selection(start, range.end))
                    }
                }
                if (existing != null) TextButton(onClick = { close(); onChange(existing, true) }) {
                    val resetLabel = when {
                        scope.passage.isNotEmpty() -> "Use section or book settings"
                        scope.sectionId != null -> "Use book settings"
                        else -> "Remove effect"
                    }
                    val bookScope = scope == EffectScope()
                    val ink = if (bookScope) RecordingRed else Accent
                    Glyph(if (bookScope) R.drawable.ic_delete_project else R.drawable.ic_undo,
                        tint = ink, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(resetLabel, color = ink)
                }
            }
        }, confirmButton = { TextButton(onClick = {
            close()
            if (visible[kind]?.mixed == true || effect != inherited?.copy(scope = scope)) onChange(effect, false)
        }) { Text(if (inherited == null) "Add" else "Save") } },
        dismissButton = { TextButton(onClick = ::close) { Text("Cancel") } })
}

@Composable
private fun NoiseModes(value: Double, onValue: (Double) -> Unit) {
    Column(Modifier.selectableGroup()) {
        for ((choice, label) in listOf(NOISE_AUTO to "Auto", 0.5 to "Manual",
            NOISE_SPEECH_ISOLATION to "Speech isolation")) {
            val selected = if (choice >= 0) value >= 0 else choice == value
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .selectable(selected, role = Role.RadioButton, onClick = { if (!selected) onValue(choice) }),
                verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected, onClick = null)
                Spacer(Modifier.width(12.dp))
                Text(label)
            }
        }
    }
    when (value) {
        NOISE_AUTO -> Text("Adds speech isolation when broadband noise remains after filtering.", color = Muted)
        NOISE_SPEECH_ISOLATION -> Text("Uses a model to reduce hiss and changing noise during speech.", color = Muted)
    }
}
