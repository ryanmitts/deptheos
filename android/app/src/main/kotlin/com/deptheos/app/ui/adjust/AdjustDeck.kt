package com.deptheos.app.ui.adjust

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.ui.HudBackground
import com.deptheos.app.ui.HudBorder
import com.deptheos.app.ui.touchHeight
import kotlin.math.abs
import uniffi.deptheos_ffi.AdjustGroupInfo
import uniffi.deptheos_ffi.AdjustHistogram
import uniffi.deptheos_ffi.AdjustPhase
import uniffi.deptheos_ffi.AdjustSliderInfo
import uniffi.deptheos_ffi.AdjustValue
import uniffi.deptheos_ffi.Flip
import uniffi.deptheos_ffi.Group
import uniffi.deptheos_ffi.Slider
import uniffi.deptheos_ffi.Tool
import uniffi.deptheos_ffi.Turn
import uniffi.deptheos_ffi.ViewEvent
import uniffi.deptheos_ffi.cropAspectOpening

/**
 * Adjust's controls in a column beside the photo: the tool, Before, status,
 * histogram, and every heading's sliders.
 */
@Composable
internal fun AdjustDeck(model: AppModel) {
    val adjust = model.adjust
    val phase = adjust.status?.phase
    val ready = phase == AdjustPhase.Ready
    val panel = adjust.open?.panel
    val scroll = rememberScrollState()
    Column(
        Modifier
            .verticalScroll(scroll)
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
            adjust.open?.histogram?.let { AdjustHistogram(model, it, Modifier.fillMaxWidth().height(80.dp)) }
            for (info in panel.groups) {
                Text(info.label, style = MaterialTheme.typography.titleSmall)
                for (each in info.sliders) SliderRow(model, each, value, ready)
                if (info.group == Group.WHITE_BALANCE) EyedropperButton(model, ready)
            }
        }
    }
}

/**
 * Portrait overlay drawer above the bottom group bar: shows all sliders of the
 * selected group (or Crop's controls). While dragging any slider, the drawer's
 * background, header, and other sliders fade out while the active slider stays
 * put in a dark HUD pill over the photo.
 */
@Composable
internal fun AdjustCompactDrawer(
    model: AppModel,
    group: Group,
    draggingSlider: Slider?,
    onDragging: (Slider?) -> Unit,
    onCollapse: () -> Unit,
) {
    val adjust = model.adjust
    val phase = adjust.status?.phase
    val ready = phase == AdjustPhase.Ready
    val panel = adjust.open?.panel
    val value = adjust.value
    val isDragging = draggingSlider != null
    val holdingBefore = model.viewer.adjustView?.before == true
    val chromeAlpha by animateFloatAsState(
        targetValue = if (isDragging) 0f else 1f,
        animationSpec = tween(durationMillis = if (isDragging) 140 else 180),
        label = "adjustDrawerChromeAlpha",
    )
    val drawerAlpha by animateFloatAsState(
        targetValue = if (holdingBefore) 0f else 1f,
        animationSpec = tween(durationMillis = 120),
        label = "adjustDrawerBeforeAlpha",
    )
    val shape = RoundedCornerShape(22.dp)
    Box(
        Modifier
            .widthIn(max = 560.dp)
            .fillMaxWidth()
            .graphicsLayer { alpha = drawerAlpha },
    ) {
        // Translucent dark backdrop behind the whole drawer; dissolves while dragging.
        Box(
            Modifier
                .matchParentSize()
                .graphicsLayer { alpha = chromeAlpha }
                .clip(shape)
                .background(HudBackground)
                .border(1.dp, HudBorder, shape),
        )
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (phase != null && !ready) {
                Box(Modifier.padding(horizontal = 10.dp)) { PhaseLine(model, phase) }
            }
            if (model.viewer.adjustView?.tool == Tool.CROP) {
                Column(Modifier.padding(horizontal = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    DrawerHeader(stringResource(R.string.adjust_tool_crop), showEyedropper = false, model, ready, onCollapse)
                    AdjustCropDeck(model, enabled = ready)
                }
            } else if (panel != null && value != null) {
                val info = panel.groups.firstOrNull { it.group == group } ?: panel.groups.firstOrNull()
                if (info != null) {
                    Box(Modifier.padding(horizontal = 10.dp).graphicsLayer { alpha = chromeAlpha }) {
                        DrawerHeader(
                            title = info.label,
                            showEyedropper = info.group == Group.WHITE_BALANCE,
                            model = model,
                            enabled = ready && !isDragging,
                            onCollapse = onCollapse,
                        )
                    }
                    GroupSliders(model, info, value, ready, draggingSlider, onDragging)
                }
            }
        }
    }
}

@Composable
private fun DrawerHeader(
    title: String,
    showEyedropper: Boolean,
    model: AppModel,
    enabled: Boolean,
    onCollapse: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        if (showEyedropper) EyedropperButton(model, enabled)
        Spacer(Modifier.weight(1f))
        IconButton(onClick = onCollapse, enabled = enabled, modifier = Modifier.size(36.dp)) {
            Icon(painterResource(R.drawable.ic_expand_more), stringResource(R.string.adjust_hide_sliders))
        }
    }
}

@Composable
private fun GroupSliders(
    model: AppModel,
    info: AdjustGroupInfo,
    value: AdjustValue,
    enabled: Boolean,
    draggingSlider: Slider?,
    onDragging: (Slider?) -> Unit,
) {
    val isDragging = draggingSlider != null
    val scroll = rememberScrollState()
    val containerModifier = if (info.sliders.size > 4) {
        Modifier
            .fillMaxWidth()
            .heightIn(max = 272.dp)
            .verticalScroll(scroll, enabled = !isDragging)
            .padding(vertical = 2.dp)
    } else {
        Modifier.fillMaxWidth()
    }
    Column(containerModifier) {
        for (each in info.sliders) {
            val active = draggingSlider == each.slider
            val rowAlpha by animateFloatAsState(
                targetValue = if (isDragging && !active) 0f else 1f,
                animationSpec = tween(durationMillis = if (isDragging) 140 else 180),
                label = "adjustSliderRowAlpha",
            )
            val pillShape = RoundedCornerShape(14.dp)
            Box(
                Modifier
                    .fillMaxWidth()
                    .graphicsLayer { alpha = rowAlpha }
                    .then(
                        if (active) {
                            Modifier
                                .clip(pillShape)
                                .background(HudBackground)
                                .border(1.dp, HudBorder, pillShape)
                        } else {
                            Modifier
                        },
                    )
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                SliderRow(
                    model = model,
                    info = each,
                    value = value,
                    enabled = enabled && (!isDragging || active),
                    onDragging = { editing ->
                        if (editing) {
                            onDragging(each.slider)
                        } else if (draggingSlider == each.slider) {
                            onDragging(null)
                        }
                    },
                )
            }
        }
    }
}

/**
 * Portrait bottom bar: flat tabs for each slider group plus Crop (with edited
 * dots), and Before pinned on the trailing edge. Tapping the active tab
 * collapses or re-opens the drawer.
 */
@Composable
internal fun AdjustCompactDock(
    model: AppModel,
    group: Group,
    drawerOpen: Boolean,
    enabled: Boolean,
    onPickGroup: (Group) -> Unit,
    onToggleCrop: () -> Unit,
) {
    val adjust = model.adjust
    val ready = enabled && adjust.status?.phase == AdjustPhase.Ready
    val panel = adjust.open?.panel
    val value = adjust.value
    val tool = model.viewer.adjustView?.tool ?: Tool.SLIDERS
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = HudBackground,
        border = BorderStroke(1.dp, HudBorder),
        modifier = Modifier
            .widthIn(max = 560.dp)
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (panel != null && value != null) {
                Row(
                    Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    for (info in panel.groups) {
                        val selected = tool == Tool.SLIDERS && group == info.group
                        val edited = info.sliders.any { !value.isDefault(it.slider) }
                        FilterChip(
                            selected = selected && drawerOpen,
                            onClick = {
                                if (tool != Tool.SLIDERS) model.viewer.on(ViewEvent.Tool(Tool.SLIDERS))
                                onPickGroup(info.group)
                            },
                            enabled = ready,
                            label = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(info.label, maxLines = 1)
                                    if (edited) {
                                        Box(Modifier.padding(start = 4.dp).size(5.dp).background(LocalContentColor.current, CircleShape))
                                    }
                                }
                            },
                        )
                    }
                    val reframe = value.reframe()
                    val cropEdited = reframe.crop != null || reframe.flip != Flip.NONE || reframe.turn != Turn.NONE
                    val cropSelected = tool == Tool.CROP
                    FilterChip(
                        selected = cropSelected && drawerOpen,
                        onClick = {
                            if (!cropSelected) {
                                adjust.eyedropping = false
                                adjust.aspect = cropAspectOpening(reframe)
                                model.viewer.on(ViewEvent.Tool(Tool.CROP))
                            }
                            onToggleCrop()
                        },
                        enabled = ready,
                        label = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(stringResource(R.string.adjust_tool_crop), maxLines = 1)
                                if (cropEdited) {
                                    Box(Modifier.padding(start = 4.dp).size(5.dp).background(LocalContentColor.current, CircleShape))
                                }
                            }
                        },
                    )
                }
            } else {
                Spacer(Modifier.weight(1f))
            }
            BeforeButton(model, enabled = ready)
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

/** Held: the render without its adjustments. TalkBack toggles it on tap. */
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
            .defaultMinSize(minHeight = 40.dp)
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
                if (enabled) {
                    onClick {
                        model.viewer.on(ViewEvent.HoldBefore(!held))
                        true
                    }
                }
            },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                label,
                Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                softWrap = false,
            )
        }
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
 * until let go, then commits; a double tap on the name resets it, and a
 * tap on the value types one. TalkBack reads the value, types it, and
 * steps it one step at a time, each step a change.
 */
@Composable
private fun SliderRow(
    model: AppModel,
    info: AdjustSliderInfo,
    value: AdjustValue,
    enabled: Boolean,
    onDragging: (Boolean) -> Unit = {},
) {
    val adjust = model.adjust
    val current = value.get(info.slider)
    val text = value.text(info.slider)
    // The thumb follows the finger while dragging, not the engine; else the value.
    val position = value.position(info.slider, current).toFloat()
    // Where the fill starts: the default's position, the left edge for most.
    val neutral = value.position(info.slider, info.defaultValue).toFloat()
    val track = remember(info.slider) { SliderState(position) }
    var dragging by remember(info.slider) { mutableStateOf(false) }
    SideEffect { if (!dragging) track.value = position }
    DisposableEffect(info.slider) {
        onDispose { if (dragging) onDragging(false) }
    }
    // Dropped with the render it was asked for.
    var typing by remember(info.slider, adjust.render) { mutableStateOf(false) }
    if (typing) {
        adjust.render?.let { render ->
            TypeValueDialog(
                info.label,
                text,
                onSet = {
                    // Once, and not after Cancel: both can come before the dialog goes.
                    if (typing) {
                        typing = false
                        adjust.type(it, info.slider, render)
                    }
                },
                onCancel = { typing = false },
            )
        }
    }
    val typeValue = stringResource(R.string.adjust_type_value)
    val reset = stringResource(R.string.adjust_reset)
    val steps = if (info.step > 0) ((info.max - info.min) / info.step).toInt() - 1 else 0
    Column(
        // Dimmed while moving it changes nothing.
        Modifier.alpha(if (value.isInert(info.slider)) 0.5f else 1f).clearAndSetSemantics {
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
                customActions = listOf(
                    CustomAccessibilityAction(typeValue) { typing = true; true },
                    CustomAccessibilityAction(reset) { adjust.reset(info.slider); true },
                )
            }
        },
    ) {
        Row(Modifier.zIndex(1f), verticalAlignment = Alignment.CenterVertically) {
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
                Modifier.clickable(enabled = enabled) { typing = true }.padding(start = 24.dp),
                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                color = if (value.isDefault(info.slider)) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            )
        }
        Slider(
            track,
            onValueChange = { p ->
                if (!dragging) {
                    dragging = true
                    onDragging(true)
                }
                track.value = p
                adjust.set(info.slider, value.valueAt(info.slider, p.toDouble()))
            },
            onValueChangeFinished = {
                dragging = false
                onDragging(false)
                adjust.commit()
            },
            enabled = enabled,
            // Touched 48 dp tall; the name above, drawn over it, keeps its own taps.
            modifier = Modifier.touchHeight(32.dp),
            track = { if (neutral > 0.001f) NeutralTrack(it, neutral, enabled) else SliderDefaults.Track(it, enabled = enabled) },
        )
    }
}

/** Types a slider's value: the one it has, all selected. Left as it was, it sets nothing. */
@Composable
private fun TypeValueDialog(label: String, shown: String, onSet: (String) -> Unit, onCancel: () -> Unit) {
    var typed by remember { mutableStateOf(TextFieldValue(shown, TextRange(0, shown.length))) }
    // As it opened: the value may move behind the dialog.
    val opened = remember { shown }
    val focus = remember { FocusRequester() }
    val set = { if (typed.text == opened) onCancel() else onSet(typed.text) }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(label) },
        text = {
            OutlinedTextField(
                value = typed,
                onValueChange = { typed = it },
                modifier = Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = label },
                singleLine = true,
                // Number keyboards may have no minus, or only one decimal separator.
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Text,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { set() }),
            )
        },
        confirmButton = { TextButton(onClick = set) { Text(stringResource(R.string.adjust_type_value_set)) } },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) } },
    )
    LaunchedEffect(Unit) { focus.requestFocus() }
}

/**
 * A track filled from `neutral` (a 0..1 position) to the thumb, with a
 * tick at neutral, so an untouched slider shows no fill and an edit shows
 * its direction and size. Drawn as Material's track is: rounded ends, a
 * gap either side of the thumb.
 */
@Composable
private fun NeutralTrack(state: SliderState, neutral: Float, enabled: Boolean) {
    val colors = SliderDefaults.colors()
    val active = if (enabled) colors.activeTrackColor else colors.disabledActiveTrackColor
    val inactive = if (enabled) colors.inactiveTrackColor else colors.disabledInactiveTrackColor
    val tick = if (enabled) colors.activeTickColor else colors.disabledActiveTickColor
    Canvas(Modifier.fillMaxWidth().height(TRACK_HEIGHT)) {
        val w = size.width
        val h = size.height
        val outer = CornerRadius(h / 2)
        val inner = CornerRadius(TRACK_INSIDE_CORNER.toPx())
        val gap = THUMB_GAP.toPx()
        val thumb = state.coercedValueAsFraction * w
        val zero = neutral * w
        fun segment(from: Float, to: Float, color: Color, left: CornerRadius, right: CornerRadius) {
            if (to - from <= 0f) return
            val path = Path().apply {
                addRoundRect(RoundRect(from, 0f, to, h, topLeftCornerRadius = left, topRightCornerRadius = right, bottomRightCornerRadius = right, bottomLeftCornerRadius = left))
            }
            drawPath(path, color)
        }
        segment(0f, thumb - gap, inactive, outer, inner)
        segment(thumb + gap, w, inactive, inner, outer)
        if (thumb > zero) segment(zero, thumb - gap, active, inner, inner) else segment(thumb + gap, zero, active, inner, inner)
        // The tick, where the fill starts, unless the thumb's gap covers it.
        val dot = TICK_SIZE.toPx() / 2
        if (abs(zero - thumb) > gap + dot) drawCircle(tick, dot, Offset(zero, h / 2))
    }
}

private val TRACK_HEIGHT = 16.dp
private val TRACK_INSIDE_CORNER = 2.dp
/** Material's gap of 6 dp beside the thumb, plus half its 4 dp width. */
private val THUMB_GAP = 8.dp
private val TICK_SIZE = 4.dp

/**
 * The histogram of the picture under its crop: luminance filled, the
 * channels over it, and a light in each corner, lit when its end clips. A
 * tap on either light turns the clipping overlay on or off.
 */
@Composable
internal fun AdjustHistogram(model: AppModel, histogram: AdjustHistogram, modifier: Modifier) {
    val label = stringResource(R.string.adjust_histogram)
    val clipping = stringResource(
        when {
            histogram.shadowsClipped && histogram.highlightsClipped -> R.string.adjust_clipped_both
            histogram.shadowsClipped -> R.string.adjust_clipped_shadows
            histogram.highlightsClipped -> R.string.adjust_clipped_highlights
            else -> R.string.adjust_clipped_none
        },
    )
    Box(modifier.background(Color.Black.copy(alpha = 0.3f), RoundedCornerShape(6.dp))) {
        Canvas(Modifier.matchParentSize().semantics { contentDescription = label; stateDescription = clipping }) {
            curves(histogram)
        }
        ClippingLight(
            model,
            Color.Cyan.takeIf { histogram.shadowsClipped },
            stringResource(R.string.adjust_shadow_clipping),
            Alignment.TopStart,
            Modifier.align(Alignment.TopStart),
        )
        ClippingLight(
            model,
            Color(0xFFFF9500).takeIf { histogram.highlightsClipped },
            stringResource(R.string.adjust_highlight_clipping),
            Alignment.TopEnd,
            Modifier.align(Alignment.TopEnd),
        )
    }
}

private fun DrawScope.curves(histogram: AdjustHistogram) {
    fun path(of: List<Float>): Path = Path().apply {
        moveTo(0f, size.height)
        val last = (of.size - 1).coerceAtLeast(1)
        of.forEachIndexed { i, tall ->
            lineTo(size.width * i / last, size.height * (1 - tall))
        }
        lineTo(size.width, size.height)
        close()
    }
    drawPath(path(histogram.luminance), Color.White.copy(alpha = 0.25f))
    for ((channel, color) in listOf(histogram.red to Color.Red, histogram.green to Color.Green, histogram.blue to Color.Blue)) {
        drawPath(path(channel), color.copy(alpha = 0.7f), style = Stroke(width = 1.dp.toPx()))
    }
}

/** One light, `lit` in its color or an outline, in a finger's room; ringed while the clipping overlay is on. */
@Composable
private fun ClippingLight(model: AppModel, lit: Color?, label: String, corner: Alignment, modifier: Modifier) {
    val shown = model.adjust.clippingShown
    val state = stringResource(if (lit == null) R.string.adjust_light_off else R.string.adjust_light_lit)
    val overlay = stringResource(if (shown) R.string.adjust_overlay_on else R.string.adjust_overlay_off)
    Box(
        modifier
            .size(48.dp)
            .toggleable(value = shown, role = Role.Switch) { model.adjust.toggleClipping() }
            .semantics { contentDescription = label; stateDescription = "$state, $overlay" },
        contentAlignment = corner,
    ) {
        val ring = RoundedCornerShape(4.dp)
        Box(
            Modifier
                .border(1.dp, if (shown) Color.White else Color.Transparent, ring)
                .padding(3.dp)
                .size(8.dp)
                .background(lit ?: Color.Transparent, RoundedCornerShape(2.dp))
                .border(1.dp, lit ?: Color.White.copy(alpha = 0.5f), RoundedCornerShape(2.dp)),
        )
    }
}
