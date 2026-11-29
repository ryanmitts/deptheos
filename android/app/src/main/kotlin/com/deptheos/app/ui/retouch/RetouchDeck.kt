package com.deptheos.app.ui.retouch

import android.os.SystemClock
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.PaintLayout
import com.deptheos.app.model.PaintTouch
import com.deptheos.app.model.RetouchOpen
import com.deptheos.app.model.RetouchStage
import com.deptheos.app.model.numberLabel
import com.deptheos.app.model.paintRenders
import com.deptheos.app.model.paintSourceLabel
import com.deptheos.app.model.railFrames
import com.deptheos.app.ui.TouchTarget
import com.deptheos.app.ui.viewer.FocusRail
import java.text.NumberFormat
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import uniffi.deptheos_ffi.SourceKind

/** The deck's tabs: what to paint from, the brush, and the layout. */
private enum class RetouchTab { SOURCE, BRUSH, VIEW }

/** Which brush setting the Brush tab's slider sets. */
private enum class BrushSetting { SIZE, HARDNESS, OPACITY, FLOW, COLOR_MATCH }

/**
 * Retouch's deck under the photo, as iOS's `Views/RetouchDeck.swift`
 * (ADR-163): a row for the tab chosen above the tabs, the eye and
 * Sharpest Frame. Source is Paint From joined to the focus rail, which
 * scrubs the frame painted from; Brush is the brush or the eraser with
 * each setting's chip and the slider of the one chosen; View the
 * layouts. Every control sends the paint session an event through
 * `PaintModel`; what shows is its answer.
 */
@Composable
fun RetouchDeck(model: AppModel, open: RetouchOpen, onPreviewBrush: (Boolean) -> Unit) {
    var tab by rememberSaveable { mutableStateOf(RetouchTab.SOURCE) }
    LaunchedEffect(tab) { if (tab != RetouchTab.BRUSH) onPreviewBrush(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (tab) {
            RetouchTab.SOURCE -> SourceRow(model, open)
            RetouchTab.BRUSH -> BrushCard(model, onPreviewBrush)
            RetouchTab.VIEW -> ViewStrip(model, open)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Tabs(model, tab) { tab = it }
            Spacer(Modifier.weight(1f))
            Eye(model)
            FilledTonalIconToggleButton(
                checked = open.touch == PaintTouch.PICKS_FRAME,
                onCheckedChange = { model.paint.toggleFramePicker() },
                enabled = open.hasFrameMap && open.stage == RetouchStage.Painting,
            ) {
                Icon(painterResource(R.drawable.ic_colorize), stringResource(R.string.retouch_sharpest_frame))
            }
        }
    }
}

/** Source, Brush (Eraser while erasing) and View, one chosen. */
@Composable
private fun Tabs(model: AppModel, tab: RetouchTab, choose: (RetouchTab) -> Unit) {
    val erasing = model.paint.erasing
    val tabs = listOf(
        Triple(RetouchTab.SOURCE, R.string.retouch_tab_source, R.drawable.ic_photo_library),
        Triple(
            RetouchTab.BRUSH,
            if (erasing) R.string.retouch_eraser else R.string.retouch_tab_brush,
            if (erasing) R.drawable.ic_eraser else R.drawable.ic_brush,
        ),
        Triple(RetouchTab.VIEW, R.string.retouch_tab_view, R.drawable.ic_view_split),
    )
    SingleChoiceSegmentedButtonRow {
        tabs.forEachIndexed { index, (each, label, icon) ->
            SegmentedButton(
                selected = tab == each,
                onClick = { choose(each) },
                shape = SegmentedButtonDefaults.itemShape(index, tabs.size),
                icon = { Icon(painterResource(icon), null, Modifier.size(18.dp)) },
                label = { Text(stringResource(label), maxLines = 1) },
            )
        }
    }
}

/**
 * The eye: a tap shows the source in the canvas's place or the canvas
 * again; held, it shows the source only while held.
 */
@Composable
private fun Eye(model: AppModel) {
    val paint = model.paint
    val peeking = paint.peeking
    val label = stringResource(R.string.retouch_show_source)
    TouchTarget(
        Modifier
            .semantics {
                role = Role.Button
                contentDescription = label
                selected = peeking
                onClick { paint.togglePeek(); true }
            }
            .pointerInput(paint) {
                detectTapGestures(onPress = {
                    val was = paint.peeking
                    val since = SystemClock.uptimeMillis()
                    paint.setPeeking(true)
                    // Let go however the press ends; one cut off, a restart of the gesture too, is no tap.
                    var tapped = false
                    try {
                        tryAwaitRelease()
                        tapped = SystemClock.uptimeMillis() - since < HOLD_MS
                    } finally {
                        paint.setPeeking(if (tapped) !was else was)
                    }
                })
            },
    ) {
        Surface(
            shape = CircleShape,
            color = if (peeking) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer,
            contentColor = if (peeking) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.size(40.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(painterResource(if (peeking) R.drawable.ic_visibility else R.drawable.ic_visibility_off), null, Modifier.size(20.dp))
            }
        }
    }
}

/** Paint From, joined to the rail through the render's frames. */
@Composable
private fun SourceRow(model: AppModel, open: RetouchOpen) {
    val paint = model.paint
    val frames = model.railFrames
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PaintFrom(model, open)
        if (frames.isNotEmpty()) {
            val selection = paint.sourceFrame?.let { file -> frames.indexOfFirst { it.path == file }.takeIf { it >= 0 } }
            FocusRail(
                frames,
                selection = selection,
                onSelect = { index -> if (index != null && index in frames.indices) paint.scrub(frames[index].path) },
                modifier = Modifier.weight(1f),
            )
        } else {
            Spacer(Modifier.weight(1f))
        }
    }
}

/**
 * One menu of what to paint from: Frames (the frame painted from last,
 * or the first), the stack's other renders, and Original, which is the
 * eraser. Its label is always the source.
 */
@Composable
private fun PaintFrom(model: AppModel, open: RetouchOpen) {
    val paint = model.paint
    val selection = paint.selection
    val renders = model.paintRenders
    var menu by remember { mutableStateOf(false) }
    val label = stringResource(R.string.retouch_paint_from)
    val (icon, text) = when (selection) {
        is SourceKind.Render -> R.drawable.ic_layers to model.paintSourceLabel(selection)
        SourceKind.Original -> R.drawable.ic_eraser to model.paintSourceLabel(selection)
        is SourceKind.Frame, null -> R.drawable.ic_photo_library to stringResource(R.string.retouch_frames)
    }
    val spoken = model.paintSourceLabel(selection)
    Box {
        FilledTonalButton(
            onClick = { menu = true },
            enabled = open.stage == RetouchStage.Painting,
            modifier = Modifier.semantics {
                contentDescription = label
                stateDescription = spoken
            },
        ) {
            Icon(painterResource(icon), null, Modifier.size(16.dp))
            Text(text, Modifier.padding(start = 4.dp), maxLines = 1)
            Icon(painterResource(R.drawable.ic_expand_more), null, Modifier.size(18.dp))
        }
        DropdownMenu(menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.retouch_frames)) },
                onClick = {
                    menu = false
                    paint.useFrames()
                },
                enabled = open.frames.isNotEmpty(),
                leadingIcon = { Check(selection is SourceKind.Frame) },
            )
            if (renders.isNotEmpty()) {
                HorizontalDivider()
                Text(
                    stringResource(R.string.viewer_renders_section),
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val words = model.words
                for (render in renders) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                words?.renderMenuTitle(render.number, render.name, render.picked, render.settings.algorithm)
                                    ?: model.numberLabel(render),
                                maxLines = 2,
                            )
                        },
                        onClick = {
                            menu = false
                            if (paint.sourceRender != render.id) paint.pickRender(render.id)
                        },
                        leadingIcon = { Check(paint.sourceRender == render.id) },
                    )
                }
            }
            HorizontalDivider()
            DropdownMenuItem(
                text = {
                    Column {
                        Text(stringResource(R.string.retouch_original))
                        Text(
                            stringResource(R.string.retouch_original_detail),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                onClick = {
                    menu = false
                    paint.useEraser()
                },
                leadingIcon = { Check(paint.erasing) },
            )
        }
    }
}

@Composable
private fun Check(on: Boolean) {
    if (on) Icon(painterResource(R.drawable.ic_check), null) else Spacer(Modifier.size(24.dp))
}

/**
 * The brush or the eraser, a chip per setting with its value, and the
 * slider of the one chosen. Dragging Size or Hardness shows the brush's
 * ring in the photo's middle.
 */
@Composable
private fun BrushCard(model: AppModel, onPreviewBrush: (Boolean) -> Unit) {
    val paint = model.paint
    val brush = paint.brush
    val ranges = brush.ranges
    var setting by rememberSaveable { mutableStateOf(BrushSetting.SIZE) }
    val percent = remember { NumberFormat.getPercentInstance() }
    val hardnessFormat = remember { NumberFormat.getNumberInstance().apply { minimumFractionDigits = 2; maximumFractionDigits = 2 } }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SingleChoiceSegmentedButtonRow {
                SegmentedButton(
                    selected = !paint.erasing,
                    onClick = { paint.useBrush() },
                    shape = SegmentedButtonDefaults.itemShape(0, 2),
                    icon = { Icon(painterResource(R.drawable.ic_brush), null, Modifier.size(18.dp)) },
                    label = { Text(stringResource(R.string.retouch_brush_tool), maxLines = 1) },
                )
                SegmentedButton(
                    selected = paint.erasing,
                    onClick = { paint.useEraser() },
                    shape = SegmentedButtonDefaults.itemShape(1, 2),
                    icon = { Icon(painterResource(R.drawable.ic_eraser), null, Modifier.size(18.dp)) },
                    label = { Text(stringResource(R.string.retouch_eraser), maxLines = 1) },
                )
            }
            VerticalDivider(Modifier.height(18.dp).padding(horizontal = 2.dp), color = Color.White.copy(alpha = 0.35f))
            SettingChip(R.string.retouch_size, stringResource(R.string.retouch_size_value, brush.radius.roundToInt()), setting == BrushSetting.SIZE) {
                setting = BrushSetting.SIZE
            }
            SettingChip(R.string.retouch_hardness, hardnessFormat.format(brush.hardness.toDouble()), setting == BrushSetting.HARDNESS) {
                setting = BrushSetting.HARDNESS
            }
            SettingChip(R.string.retouch_opacity, percent.format(brush.opacity.toDouble()), setting == BrushSetting.OPACITY) {
                setting = BrushSetting.OPACITY
            }
            SettingChip(R.string.retouch_flow, percent.format(brush.flow.toDouble()), setting == BrushSetting.FLOW) {
                setting = BrushSetting.FLOW
            }
            SettingChip(
                R.string.retouch_color_match,
                if (brush.toleranceOn) percent.format(brush.tolerance.toDouble()) else stringResource(R.string.retouch_off),
                setting == BrushSetting.COLOR_MATCH,
            ) { setting = BrushSetting.COLOR_MATCH }
        }
        when (setting) {
            BrushSetting.SIZE -> {
                // On a log scale: a drag changes it by the same ratio at any size.
                val (low, high) = log2(ranges.radius.min) to log2(ranges.radius.max)
                PreviewingSlider(
                    value = log2(brush.radius).coerceIn(low, high),
                    onValueChange = { brush.radius = 2f.pow(it).coerceIn(ranges.radius.min, ranges.radius.max) },
                    range = low..high,
                    label = stringResource(R.string.retouch_size),
                    state = stringResource(R.string.retouch_size_value, brush.radius.roundToInt()),
                    onPreview = onPreviewBrush,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            BrushSetting.HARDNESS -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.retouch_soft), style = MaterialTheme.typography.labelSmall)
                PreviewingSlider(
                    value = brush.hardness,
                    onValueChange = { brush.hardness = it },
                    range = ranges.hardness.min..ranges.hardness.max,
                    label = stringResource(R.string.retouch_hardness),
                    state = hardnessFormat.format(brush.hardness.toDouble()),
                    onPreview = onPreviewBrush,
                    modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                )
                Text(stringResource(R.string.retouch_hard), style = MaterialTheme.typography.labelSmall)
            }
            BrushSetting.OPACITY -> LabeledSlider(
                brush.opacity, { brush.opacity = it }, ranges.opacity.min..ranges.opacity.max, stringResource(R.string.retouch_opacity), Modifier.fillMaxWidth(),
            )
            BrushSetting.FLOW -> LabeledSlider(
                brush.flow, { brush.flow = it }, ranges.flow.min..ranges.flow.max, stringResource(R.string.retouch_flow), Modifier.fillMaxWidth(),
            )
            BrushSetting.COLOR_MATCH -> Row(verticalAlignment = Alignment.CenterVertically) {
                val switchLabel = stringResource(R.string.retouch_only_where_colors_match)
                Switch(
                    checked = brush.toleranceOn,
                    onCheckedChange = { brush.toleranceOn = it },
                    modifier = Modifier.semantics { contentDescription = switchLabel },
                )
                LabeledSlider(
                    brush.tolerance,
                    { brush.tolerance = it },
                    ranges.tolerance.min..ranges.tolerance.max,
                    stringResource(R.string.retouch_color_match),
                    enabled = brush.toleranceOn,
                    modifier = Modifier.weight(1f).padding(start = 10.dp),
                )
            }
        }
    }
}

@Composable
private fun SettingChip(@StringRes name: Int, value: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = {
            Text(stringResource(name), maxLines = 1)
            Text(value, Modifier.padding(start = 4.dp), maxLines = 1, color = MaterialTheme.colorScheme.onSurfaceVariant)
        },
    )
}

/** A slider that tells `onPreview` while it is held or dragged. */
@Composable
private fun PreviewingSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    range: ClosedFloatingPointRange<Float>,
    label: String,
    /** The value as the chip shows it, for TalkBack. */
    state: String,
    onPreview: (Boolean) -> Unit,
    modifier: Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val dragged by interaction.collectIsDraggedAsState()
    val pressed by interaction.collectIsPressedAsState()
    LaunchedEffect(dragged || pressed) { onPreview(dragged || pressed) }
    Slider(
        value = value,
        onValueChange = onValueChange,
        valueRange = range,
        interactionSource = interaction,
        modifier = modifier.semantics {
            contentDescription = label
            stateDescription = state
        },
    )
}

@Composable
private fun LabeledSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    range: ClosedFloatingPointRange<Float>,
    label: String,
    modifier: Modifier,
    enabled: Boolean = true,
) {
    Slider(
        value = value,
        onValueChange = onValueChange,
        valueRange = range,
        enabled = enabled,
        modifier = modifier.semantics { contentDescription = label },
    )
}

/** Painted, Split, Side by Side and Top and Bottom, the one on screen lit. */
@Composable
private fun ViewStrip(model: AppModel, open: RetouchOpen) {
    val layouts = listOf(
        Triple(PaintLayout.CANVAS, R.string.retouch_painted, R.drawable.ic_view_result),
        Triple(PaintLayout.SPLIT, R.string.viewer_split, R.drawable.ic_view_split),
        Triple(PaintLayout.SIDE_BY_SIDE, R.string.viewer_side_by_side, R.drawable.ic_view_side_by_side),
        Triple(PaintLayout.TOP_AND_BOTTOM, R.string.viewer_top_and_bottom, R.drawable.ic_view_top_bottom),
    )
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for ((layout, label, icon) in layouts) {
            LayoutChip(label, icon, selected = open.view.layout == layout) { model.paint.setLayout(layout) }
        }
    }
}

@Composable
private fun LayoutChip(@StringRes label: Int, @DrawableRes icon: Int, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(stringResource(label), maxLines = 1) },
        leadingIcon = { Icon(painterResource(icon), null, Modifier.size(18.dp)) },
    )
}

/** Shorter is a tap, which toggles; longer shows the source only while held. */
private const val HOLD_MS = 300L
