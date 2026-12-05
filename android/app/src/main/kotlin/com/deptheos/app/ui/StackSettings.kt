package com.deptheos.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.Method
import com.deptheos.app.model.RenderMode
import com.deptheos.app.model.aboutBase
import com.deptheos.app.model.askRevert
import com.deptheos.app.model.baseRender
import com.deptheos.app.model.changeSettings
import com.deptheos.app.model.chooseMethod
import com.deptheos.app.model.leftOutRows
import com.deptheos.app.model.resetSettings
import com.deptheos.app.model.showLeftOut
import com.deptheos.app.model.showing
import com.deptheos.app.model.shownRender
import com.deptheos.app.model.stackHint
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import uniffi.deptheos_ffi.Algorithm
import uniffi.deptheos_ffi.AlignMode
import uniffi.deptheos_ffi.SettingHelp
import uniffi.deptheos_ffi.SettingRange
import uniffi.deptheos_ffi.StackSettings
import uniffi.deptheos_ffi.Words

/** A change since the base: the dot on a setting, a row of Render Info, the base's thumbnail. */
internal val EditedColor = Color(0xFFC3C8CF)

/**
 * Stack Settings, always the working version's (ADR-142): its title with
 * what Stack stacks and Stack, then a run's progress and Cancel, or the
 * change line with Revert and why Stack is off; the method, its main
 * slider with Depth's others under Advanced, the frames the result shown
 * left out, alignment, and Reset Settings. A setting changed since the
 * base has a dot, a slider a tick at the render shown's value; the lines
 * under each say what moving it does, in the engine's words. The ranges
 * and defaults are the engine's (ADR-150). Nothing changes while the
 * stack is held.
 */
@Composable
fun StackSettings(model: AppModel) {
    val words = model.words ?: return
    val stacking = model.running.stack
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.sheet_stack_settings), style = MaterialTheme.typography.titleLarge)
            Text(
                stackedFrames(model),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (stacking == null) StackButton(model)
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 32.dp)) {
        if (stacking != null) {
            Box(Modifier.padding(16.dp)) { StackProgressRow(model, stacking) }
        } else {
            StatusLines(model)
        }
        MethodSection(model, words)
        LeftOutLine(model, words)
        AlignmentSection(model, words)
        HorizontalDivider(Modifier.padding(top = 8.dp))
        TextButton(
            onClick = { model.resetSettings() },
            enabled = !model.held,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            Text(stringResource(R.string.reset_settings))
        }
    }
}

/** "62 of 66 frames": what Stack stacks. */
@Composable
private fun stackedFrames(model: AppModel): String {
    val rows = model.rows
    val included = rows.count { it.included }
    return if (rows.size == 1 && included == 1) {
        pluralStringResource(R.plurals.frames_count, 1, 1)
    } else {
        pluralStringResource(R.plurals.frames_included, rows.size, included, rows.size)
    }
}

/** The change line with Revert, and why Stack is off; nothing with nothing to say. */
@Composable
private fun StatusLines(model: AppModel) {
    val hint = model.stackHint
    val showing = model.showing
    val line = showing?.changeLine
    if (line == null && hint == null) return
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (line != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // Edited since the base; another render's line says how far it is.
                if (showing.aboutBase) EditedDot(Modifier.padding(end = 8.dp), spoken = false)
                // The engine's words.
                Text(line, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                showing.revert?.let { revert ->
                    TextButton(
                        onClick = { model.askRevert(revert) },
                        enabled = !model.busy && model.mode is RenderMode.Viewing,
                    ) {
                        Text(stringResource(R.string.revert))
                    }
                }
            }
        }
        if (hint != null) {
            // The engine's words.
            Text(hint, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The base's and the render shown's settings, for the dots and the ticks. */
private class Compared(val base: StackSettings?, val shown: StackSettings?)

@Composable
private fun compared(model: AppModel): Compared {
    val renders = model.history.renders
    val base = model.baseRender?.let { id -> renders.firstOrNull { it.id == id } }?.settings
    val shown = model.shownRender?.let { id -> renders.firstOrNull { it.id == id } }?.settings
    return Compared(base, shown)
}

/** The method's switch and its sliders, its description and what the sliders do. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MethodSection(model: AppModel, words: Words) {
    val settings = model.settings
    val algorithm = settings.algorithm
    val method = Method.of(algorithm)
    val compared = compared(model)
    val base = compared.base?.algorithm
    val shown = compared.shown?.algorithm
    val ranges = model.methodValues.ranges
    val enabled = !model.held
    var advanced by rememberSaveable { mutableStateOf(false) }
    SectionHeader(stringResource(R.string.stack_method), edited = base != null && Method.of(base) != method)
    val methods = listOf(
        Method.PYRAMID to R.string.method_pyramid,
        Method.DEPTH to R.string.method_depth,
        Method.WAVELET to R.string.method_wavelet,
    )
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        methods.forEachIndexed { index, (kind, label) ->
            SegmentedButton(
                selected = method == kind,
                onClick = { model.chooseMethod(kind) },
                shape = SegmentedButtonDefaults.itemShape(index, methods.size),
                enabled = enabled,
            ) {
                Text(stringResource(label))
            }
        }
    }
    val change = { to: Algorithm -> model.changeSettings { it.copy(algorithm = to) } }
    when (algorithm) {
        is Algorithm.Pyramid -> SettingSlider(
            name = stringResource(R.string.setting_smoothness),
            value = algorithm.smoothness,
            range = ranges.smoothness,
            old = (base as? Algorithm.Pyramid)?.smoothness,
            tick = (shown as? Algorithm.Pyramid)?.smoothness,
            ends = R.string.setting_smoothness_low to R.string.setting_smoothness_high,
            enabled = enabled,
        ) { change(algorithm.copy(smoothness = it)) }
        is Algorithm.Depth -> {
            val was = base as? Algorithm.Depth
            val ticks = shown as? Algorithm.Depth
            SettingSlider(
                name = stringResource(R.string.setting_smoothing),
                value = algorithm.smoothing,
                range = ranges.smoothing,
                old = was?.smoothing,
                tick = ticks?.smoothing,
                ends = R.string.setting_smoothing_low to R.string.setting_smoothing_high,
                enabled = enabled,
            ) { change(algorithm.copy(smoothing = it)) }
            AdvancedRow(
                open = advanced,
                edited = changed(was?.radius, algorithm.radius) ||
                    changed(was?.blendRange, algorithm.blendRange) ||
                    (was != null && was.confidenceEdges != algorithm.confidenceEdges),
            ) { advanced = !advanced }
            if (advanced) {
                SettingSlider(
                    name = stringResource(R.string.setting_radius),
                    value = algorithm.radius,
                    range = ranges.radius,
                    old = was?.radius,
                    tick = ticks?.radius,
                    ends = R.string.setting_radius_low to R.string.setting_radius_high,
                    enabled = enabled,
                ) { change(algorithm.copy(radius = it)) }
                SettingSlider(
                    name = stringResource(R.string.setting_blend_range),
                    value = algorithm.blendRange,
                    range = ranges.blendRange,
                    old = was?.blendRange,
                    tick = ticks?.blendRange,
                    ends = R.string.setting_blend_range_low to R.string.setting_blend_range_high,
                    enabled = enabled,
                ) { change(algorithm.copy(blendRange = it)) }
                SwitchRow(
                    stringResource(R.string.setting_confidence_edges),
                    edited = was != null && was.confidenceEdges != algorithm.confidenceEdges,
                    checked = algorithm.confidenceEdges,
                    enabled = enabled,
                ) { on -> change(algorithm.copy(confidenceEdges = on)) }
            }
        }
        // The consistency filter stays as it is: set from the command line only.
        is Algorithm.Wavelet -> SettingSlider(
            name = stringResource(R.string.setting_denoise),
            value = algorithm.denoise,
            range = ranges.denoise,
            old = (base as? Algorithm.Wavelet)?.denoise,
            tick = (shown as? Algorithm.Wavelet)?.denoise,
            ends = R.string.setting_denoise_low to R.string.setting_denoise_high,
            enabled = enabled,
        ) { change(algorithm.copy(denoise = it)) }
    }
    val helps = when (method) {
        Method.PYRAMID -> listOf(SettingHelp.SMOOTHNESS)
        Method.DEPTH -> if (advanced) listOf(SettingHelp.SMOOTHING, SettingHelp.RADIUS, SettingHelp.BLEND_RANGE, SettingHelp.CONFIDENCE_EDGES) else listOf(SettingHelp.SMOOTHING)
        Method.WAVELET -> listOf(SettingHelp.DENOISE)
    }
    // The engine's words: what the method is good for, and what moving the sliders shown does.
    Footer(words.algorithmDescription(algorithm) + "\n" + help(words, helps))
}

/** Depth's Radius, Blend Range and edges switch, shown or hidden in place. */
@Composable
private fun AdvancedRow(open: Boolean, edited: Boolean, toggle: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = toggle)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SettingName(stringResource(R.string.setting_advanced), edited, Modifier.weight(1f))
        Text(
            stringResource(R.string.setting_advanced_holds),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
        Icon(
            painterResource(R.drawable.ic_expand_more),
            contentDescription = null,
            modifier = Modifier.padding(start = 4.dp).rotate(if (open) 180f else 0f),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** "2 frames left out · Show": Show shows the first in the frames. */
@Composable
private fun LeftOutLine(model: AppModel, words: Words) {
    val count = model.leftOutRows.size
    if (count == 0) return
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(R.drawable.ic_error_outline),
            contentDescription = null,
            tint = Color(0xFFFF9F0A),
            modifier = Modifier.padding(end = 8.dp).size(20.dp),
        )
        // The engine's words.
        Text(words.leftOutLine(count.toUInt()), Modifier.weight(1f))
        TextButton(onClick = { model.showLeftOut() }, enabled = !model.held) {
            Text(stringResource(R.string.left_out_show))
        }
    }
}

/** Align frames, the aligner and the crop, with what each does. */
@Composable
private fun AlignmentSection(model: AppModel, words: Words) {
    val settings = model.settings
    val was = compared(model).base
    val enabled = !model.held
    SectionHeader(
        stringResource(R.string.stack_alignment),
        edited = was != null && (was.align != settings.align || was.alignMethod != settings.alignMethod || was.crop != settings.crop),
    )
    SwitchRow(
        stringResource(R.string.setting_align_frames),
        edited = was != null && was.align != settings.align,
        checked = settings.align,
        enabled = enabled,
    ) { on -> model.changeSettings { it.copy(align = on) } }
    AlignerRow(model, words, edited = was != null && was.alignMethod != settings.alignMethod, enabled = enabled && settings.align)
    SwitchRow(
        stringResource(R.string.setting_crop),
        edited = was != null && was.crop != settings.crop,
        checked = settings.crop,
        enabled = enabled && settings.align,
    ) { on -> model.changeSettings { it.copy(crop = on) } }
    Footer(help(words, listOf(SettingHelp.ALIGNER, SettingHelp.CROP)))
}

/** ECC or Grid search, by the engine's names for them. */
@Composable
private fun AlignerRow(model: AppModel, words: Words, edited: Boolean, enabled: Boolean) {
    var open by remember { mutableStateOf(false) }
    val chosen = model.settings.alignMethod
    Box {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled) { open = true }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SettingName(stringResource(R.string.setting_aligner), edited, Modifier.weight(1f), enabled)
            Text(
                words.alignMethodLabel(chosen),
                color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Icon(painterResource(R.drawable.ic_expand_more), contentDescription = null, Modifier.padding(start = 4.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (method in listOf(AlignMode.ECC, AlignMode.GRID)) {
                DropdownMenuItem(
                    text = { Text(words.alignMethodLabel(method)) },
                    onClick = {
                        open = false
                        model.changeSettings { it.copy(alignMethod = method) }
                    },
                    leadingIcon = {
                        Icon(
                            painterResource(if (method == chosen) R.drawable.ic_check_circle else R.drawable.ic_radio_button_unchecked),
                            contentDescription = null,
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun SwitchRow(label: String, edited: Boolean, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SettingName(label, edited, Modifier.weight(1f).padding(end = 12.dp), enabled)
        // The row toggles it, so TalkBack has one target.
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

/** The engine's help lines, one sentence a setting. */
private fun help(words: Words, settings: List<SettingHelp>): String =
    settings.joinToString(" ") { words.settingHelp(it) }

@Composable
private fun SectionHeader(text: String, edited: Boolean) {
    Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        if (edited) EditedDot(Modifier.padding(start = 6.dp))
    }
}

@Composable
private fun Footer(text: String) {
    Text(
        text,
        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** A setting's name, with the dot once changed since the base. */
@Composable
private fun SettingName(text: String, edited: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(
            text,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (edited) EditedDot(Modifier.padding(start = 6.dp))
    }
}

/** A change since the base; read as "Changed" unless words beside it say so. */
@Composable
internal fun EditedDot(modifier: Modifier = Modifier, spoken: Boolean = true) {
    val changed = stringResource(R.string.edited_changed)
    Box(
        modifier
            .size(6.dp)
            .background(EditedColor, CircleShape)
            .then(if (spoken) Modifier.semantics { contentDescription = changed } else Modifier.clearAndSetSemantics { }),
    )
}

/**
 * A slider with its name and value in the engine's range, on its step;
 * with `old`, a dot once moved from the base's value; with `tick`, a tick
 * at the render shown's value; under it, what each end does.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingSlider(
    name: String,
    value: Float,
    range: SettingRange,
    old: Float?,
    tick: Float?,
    ends: Pair<Int, Int>,
    enabled: Boolean,
    onChange: (Float) -> Unit,
) {
    val changed = changed(old, value)
    val ticked = tick?.takeIf { abs(it - value) > 0.0001f }
    val shown = shown(value, range)
    val changedWord = stringResource(R.string.edited_changed)
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SettingName(name, changed, Modifier.weight(1f), enabled)
            Text(shown, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val at = value.coerceIn(range.min, range.max)
        val state = remember(range) { SliderState(at, 0, range.min..range.max) }
        // The working version's value is the one shown.
        SideEffect { state.value = at }
        Slider(
            state = state,
            onValueChange = { onChange(stepped(it, range)) },
            enabled = enabled,
            modifier = Modifier.semantics {
                contentDescription = name
                stateDescription = if (changed) "$shown, $changedWord" else shown
            },
            track = { state ->
                // The track is laid out between the thumb's ends, so its width is the range's.
                BoxWithConstraints(contentAlignment = Alignment.CenterStart) {
                    SliderDefaults.Track(sliderState = state, enabled = enabled)
                    if (ticked != null) {
                        val fraction = ((ticked - range.min) / maxOf(range.max - range.min, 0.0001f)).coerceIn(0f, 1f)
                        // Not the edited color: it marks the render shown.
                        Box(
                            Modifier
                                .offset(x = maxWidth * fraction - 1.dp)
                                .width(2.dp)
                                .height(12.dp)
                                .background(MaterialTheme.colorScheme.onSurfaceVariant),
                        )
                    }
                }
            },
        )
        Row {
            Text(
                stringResource(ends.first),
                Modifier.weight(1f),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                stringResource(ends.second),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun changed(old: Float?, value: Float): Boolean = old?.let { abs(it - value) > 0.0001f } ?: false

/** On the range's step from its lowest: a continuous slider, so a long range draws no ticks. */
private fun stepped(value: Float, range: SettingRange): Float {
    if (range.step <= 0f) return value
    val steps = ((value - range.min) / range.step).roundToInt()
    return (range.min + steps * range.step).coerceIn(range.min, range.max)
}

/** In the user's locale, as the step shows it: "4", "2.5". */
private fun shown(value: Float, range: SettingRange): String =
    String.format(Locale.getDefault(), if (range.step < 1f) "%.1f" else "%.0f", value)
