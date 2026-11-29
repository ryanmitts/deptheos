package com.deptheos.app.ui.adjust

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import uniffi.deptheos_ffi.AdjustGroupInfo
import uniffi.deptheos_ffi.AdjustHistogram
import uniffi.deptheos_ffi.AdjustPanel
import uniffi.deptheos_ffi.AdjustPhase
import uniffi.deptheos_ffi.AdjustSliderInfo
import uniffi.deptheos_ffi.AdjustValue
import uniffi.deptheos_ffi.Group
import uniffi.deptheos_ffi.Slider
import uniffi.deptheos_ffi.Tool
import uniffi.deptheos_ffi.ViewEvent
import uniffi.deptheos_ffi.cropAspectOpening

/**
 * Adjust's controls: the tool, Before, the status, and the sliders or the
 * crop. `compact` (under the photo): one slider at a time, picked by
 * heading and name; else (a column) the histogram and every heading's
 * sliders. The heading and slider are kept across a change of shape.
 */
@Composable
internal fun AdjustDeck(model: AppModel, compact: Boolean) {
    val adjust = model.adjust
    val phase = adjust.status?.phase
    val ready = phase == AdjustPhase.Ready
    var group by rememberSaveable { mutableStateOf(Group.TONE) }
    var slider by rememberSaveable { mutableStateOf<Slider?>(null) }
    val panel = adjust.open?.panel
    LaunchedEffect(panel?.groups?.map { it.group }) {
        val groups = panel?.groups?.map { it.group } ?: return@LaunchedEffect
        if (group !in groups) groups.firstOrNull()?.let { group = it }
    }
    val scroll = rememberScrollState()
    Column(
        Modifier
            .then(if (compact) Modifier.widthIn(max = 560.dp).fillMaxWidth() else Modifier.verticalScroll(scroll))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ToolPicker(model, enabled = ready, Modifier.weight(1f))
            BeforeButton(model, enabled = ready)
        }
        if (phase != null && !ready) PhaseLine(model, phase)
        val value = adjust.value
        if (model.viewer.adjustView?.tool == Tool.CROP) {
            AdjustCropDeck(model, enabled = ready)
        } else if (panel != null && value != null) {
            if (compact) {
                val info = panel.groups.firstOrNull { it.group == group } ?: panel.groups.firstOrNull()
                val shown = info?.sliders?.firstOrNull { it.slider == slider } ?: info?.sliders?.firstOrNull()
                SliderPicker(model, panel, info, shown?.slider, value, ready, pick = { group = it; slider = null }) { slider = it }
                if (shown != null) SliderRow(model, shown, value, ready)
            } else {
                adjust.open?.histogram?.let { AdjustHistogram(it, Modifier.fillMaxWidth().height(80.dp)) }
                for (info in panel.groups) {
                    Text(info.label, style = MaterialTheme.typography.titleSmall)
                    for (each in info.sliders) SliderRow(model, each, value, ready)
                    if (info.group == Group.WHITE_BALANCE) EyedropperButton(model, ready)
                }
            }
        }
    }
}

/** Adjust or Crop, the engine's view's tool. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ToolPicker(model: AppModel, enabled: Boolean, modifier: Modifier = Modifier) {
    val tool = model.viewer.adjustView?.tool ?: Tool.SLIDERS
    val tools = listOf(Tool.SLIDERS to R.string.adjust_tool_sliders, Tool.CROP to R.string.adjust_tool_crop)
    SingleChoiceSegmentedButtonRow(modifier) {
        tools.forEachIndexed { i, (each, label) ->
            SegmentedButton(
                selected = tool == each,
                onClick = {
                    if (each == Tool.CROP && tool != Tool.CROP) {
                        model.adjust.eyedropping = false
                        // Free over a crop already made, so its first drag keeps its shape.
                        model.adjust.value?.reframe()?.let { model.adjust.aspect = cropAspectOpening(it) }
                    }
                    model.viewer.on(ViewEvent.Tool(each))
                },
                shape = SegmentedButtonDefaults.itemShape(i, tools.size),
                enabled = enabled,
                // The fill says which; a check would crowd the words in a column.
                icon = {},
            ) { Text(stringResource(label), maxLines = 1) }
        }
    }
}

/** Held: the render without its adjustments. */
@Composable
private fun BeforeButton(model: AppModel, enabled: Boolean) {
    val held = model.viewer.adjustView?.before == true
    val label = stringResource(R.string.adjust_before)
    val hint = stringResource(R.string.adjust_before_hint)
    Surface(
        shape = CircleShape,
        color = if (held) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.12f),
        contentColor = if (held) MaterialTheme.colorScheme.onPrimary else Color.White.copy(alpha = if (enabled) 1f else 0.38f),
        modifier = Modifier
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures(onPress = {
                    model.viewer.on(ViewEvent.HoldBefore(true))
                    // Let go however the press ends, a restart of the gesture too.
                    try {
                        tryAwaitRelease()
                    } finally {
                        model.viewer.on(ViewEvent.HoldBefore(false))
                    }
                })
            }
            .semantics {
                role = Role.Button
                contentDescription = label
                stateDescription = hint
            },
    ) {
        Text(
            label,
            Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun PhaseLine(model: AppModel, phase: AdjustPhase) {
    val style = MaterialTheme.typography.bodySmall
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    when (phase) {
        AdjustPhase.Opening -> Text(stringResource(R.string.adjust_opening), style = style, color = color)
        AdjustPhase.Away -> Text(stringResource(R.string.adjust_away), style = style, color = color)
        is AdjustPhase.Failed -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text(phase.message, Modifier.weight(1f), style = style, color = color)
            TextButton(onClick = { model.adjust.retry() }) { Text(stringResource(R.string.adjust_try_again)) }
        }
        AdjustPhase.Ready -> Unit
    }
}

/** The heading as a menu, its sliders by name (a dot on each moved from its start), and the eyedropper. */
@Composable
private fun SliderPicker(
    model: AppModel,
    panel: AdjustPanel,
    info: AdjustGroupInfo?,
    shown: Slider?,
    value: AdjustValue,
    enabled: Boolean,
    pick: (Group) -> Unit,
    choose: (Slider) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val heading = stringResource(R.string.adjust_heading)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box {
            AssistChip(
                onClick = { menu = true },
                label = { Text(info?.label ?: "") },
                trailingIcon = { Icon(painterResource(R.drawable.ic_expand_more), null, Modifier.size(18.dp)) },
                enabled = enabled,
                modifier = Modifier.semantics { contentDescription = heading; stateDescription = info?.label ?: "" },
            )
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                for (each in panel.groups) {
                    DropdownMenuItem(text = { Text(each.label) }, onClick = {
                        menu = false
                        pick(each.group)
                    })
                }
            }
        }
        Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for (each in info?.sliders.orEmpty()) {
                FilterChip(
                    selected = each.slider == shown,
                    onClick = { choose(each.slider) },
                    enabled = enabled,
                    label = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(each.label)
                            if (!value.isDefault(each.slider)) {
                                Box(Modifier.padding(start = 4.dp).size(5.dp).background(LocalContentColor.current, CircleShape))
                            }
                        }
                    },
                )
            }
        }
        if (panel.groups.any { it.group == Group.WHITE_BALANCE }) EyedropperButton(model, enabled)
    }
}

@Composable
private fun EyedropperButton(model: AppModel, enabled: Boolean) {
    val adjust = model.adjust
    IconToggleButton(checked = adjust.eyedropping, onCheckedChange = { adjust.eyedropping = it }, enabled = enabled) {
        Icon(painterResource(R.drawable.ic_eyedropper), stringResource(R.string.adjust_eyedropper))
    }
}

/**
 * One slider: its name, its value as the engine words it, and the track
 * in the engine's positions (the kelvin track's bend is its). A drag sets
 * until let go, then commits; a double tap on the name resets it.
 * TalkBack reads the value and steps it one step at a time, each step a
 * change.
 */
@Composable
private fun SliderRow(model: AppModel, info: AdjustSliderInfo, value: AdjustValue, enabled: Boolean) {
    val adjust = model.adjust
    val current = value.get(info.slider)
    val text = value.text(info.slider)
    // The thumb follows the finger while dragging, not the engine; else the value.
    val position = value.position(info.slider, current).toFloat()
    val track = remember(info.slider) { SliderState(position) }
    var dragging by remember(info.slider) { mutableStateOf(false) }
    SideEffect { if (!dragging) track.value = position }
    val reset = stringResource(R.string.adjust_reset)
    val steps = if (info.step > 0) ((info.max - info.min) / info.step).toInt() - 1 else 0
    Column(
        Modifier.clearAndSetSemantics {
            contentDescription = info.label
            stateDescription = text
            progressBarRangeInfo = ProgressBarRangeInfo(
                current.toFloat(),
                info.min.toFloat()..info.max.toFloat(),
                steps.coerceAtLeast(0),
            )
            if (enabled) {
                setProgress { target ->
                    adjust.set(info.slider, target.toDouble().coerceIn(info.min, info.max))
                    adjust.commit()
                    true
                }
                customActions = listOf(CustomAccessibilityAction(reset) { adjust.reset(info.slider); true })
            }
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                info.label,
                Modifier.pointerInput(info.slider, enabled) {
                    if (enabled) detectTapGestures(onDoubleTap = { adjust.reset(info.slider) })
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text,
                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                color = if (value.isDefault(info.slider)) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            )
        }
        Slider(
            track,
            onValueChange = { p ->
                dragging = true
                track.value = p
                adjust.set(info.slider, value.valueAt(info.slider, p.toDouble()))
            },
            onValueChangeFinished = {
                dragging = false
                adjust.commit()
            },
            enabled = enabled,
            modifier = Modifier.height(32.dp),
        )
    }
}

/** The histogram of the picture under its crop: luminance filled, the channels over it, and a mark at each end that clips. */
@Composable
internal fun AdjustHistogram(histogram: AdjustHistogram, modifier: Modifier) {
    val label = stringResource(R.string.adjust_histogram)
    val clipping = stringResource(
        when {
            histogram.shadowsClipped && histogram.highlightsClipped -> R.string.adjust_clipped_both
            histogram.shadowsClipped -> R.string.adjust_clipped_shadows
            histogram.highlightsClipped -> R.string.adjust_clipped_highlights
            else -> R.string.adjust_clipped_none
        },
    )
    Canvas(
        modifier
            .background(Color.Black.copy(alpha = 0.3f), RoundedCornerShape(6.dp))
            .semantics { contentDescription = label; stateDescription = clipping },
    ) {
        val bins = histogram.luminance
        val peak = (bins.drop(1).dropLast(1).maxOrNull()?.toFloat() ?: 1f).coerceAtLeast(1f)
        fun path(of: List<UInt>): Path = Path().apply {
            moveTo(0f, size.height)
            val last = (of.size - 1).coerceAtLeast(1)
            of.forEachIndexed { i, n ->
                lineTo(size.width * i / last, size.height * (1 - minOf(n.toFloat() / peak, 1f)))
            }
            lineTo(size.width, size.height)
            close()
        }
        drawPath(path(histogram.luminance), Color.White.copy(alpha = 0.25f))
        for ((channel, color) in listOf(histogram.red to Color.Red, histogram.green to Color.Green, histogram.blue to Color.Blue)) {
            drawPath(path(channel), color.copy(alpha = 0.7f), style = Stroke(width = 1.dp.toPx()))
        }
        val mark = Size(8.dp.toPx(), 8.dp.toPx())
        if (histogram.shadowsClipped) drawRect(Color.Cyan, Offset.Zero, mark)
        if (histogram.highlightsClipped) drawRect(Color(0xFFFF9500), Offset(size.width - mark.width, 0f), mark)
    }
}
