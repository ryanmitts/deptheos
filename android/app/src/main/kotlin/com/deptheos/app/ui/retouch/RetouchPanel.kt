package com.deptheos.app.ui.retouch

import androidx.annotation.StringRes
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.PaintCanvasState
import com.deptheos.app.model.PaintTouch
import com.deptheos.app.model.RetouchOpen
import com.deptheos.app.model.RetouchStage
import com.deptheos.app.model.numberLabel
import com.deptheos.app.model.paintRenders
import com.deptheos.app.model.paintSourceLabel
import com.deptheos.app.model.railFrames
import com.deptheos.app.ui.HudText
import com.deptheos.app.ui.kit.Kit
import com.deptheos.app.ui.kit.KitChip
import com.deptheos.app.ui.kit.KitHold
import com.deptheos.app.ui.kit.KitIconButton
import com.deptheos.app.ui.kit.KitPill
import com.deptheos.app.ui.kit.KitTab
import com.deptheos.app.ui.kit.KitTabs
import com.deptheos.app.ui.kit.ParamScale
import com.deptheos.app.ui.kit.ParamSlider
import com.deptheos.app.ui.kit.kitScrollFade
import com.deptheos.app.ui.viewer.FocusRail
import java.text.NumberFormat
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import uniffi.deptheos_ffi.BrushRange
import uniffi.deptheos_ffi.SourceKind

/** What the chips under the tools pick: the source, or one of the brush's settings. */
private enum class RetouchSetting { SOURCE, SIZE, HARDNESS, OPACITY, FLOW, COLOR_MATCH }

/**
 * The Retouch panel, as iOS's (ADR-163): Brush or Eraser, the eye that
 * shows the source and Sharpest Frame; a chip for the source and each of
 * the brush's settings with its value; and under them the one chosen:
 * Paint From and the rail through the render's frames, which shows the
 * source while scrubbed, or the setting's slider. Opening and a failed
 * open (with Retry) say so at its head. Every control sends the paint
 * session an event through `PaintModel`; what shows is its answer.
 */
@Composable
fun RetouchPanel(model: AppModel, open: RetouchOpen, short: Boolean, onPreviewBrush: (Boolean) -> Unit) {
    val paint = model.paint
    var setting by rememberSaveable { mutableStateOf(RetouchSetting.SOURCE) }
    LaunchedEffect(setting) { if (setting != RetouchSetting.SIZE && setting != RetouchSetting.HARDNESS) onPreviewBrush(false) }
    val painting = open.stage == RetouchStage.Painting
    Column(verticalArrangement = Arrangement.spacedBy(if (short) Kit.gap else Kit.pad)) {
        OpenLine(model, open)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Kit.gap)) {
            KitTabs(
                listOf(
                    KitTab(false, stringResource(R.string.retouch_brush_tool), R.drawable.ic_brush, enabled = painting),
                    KitTab(true, stringResource(R.string.retouch_eraser), R.drawable.ic_eraser, enabled = painting),
                ),
                selection = paint.erasing,
                onSelect = { erase -> if (erase) paint.useEraser() else paint.useBrush() },
                equal = false,
            )
            Spacer(Modifier.weight(1f))
            Eye(model)
            KitIconButton(
                R.drawable.ic_colorize,
                stringResource(R.string.retouch_sharpest_frame),
                onClick = { paint.toggleFramePicker() },
                checked = open.touch == PaintTouch.PICKS_FRAME,
                enabled = open.hasFrameMap && painting,
            )
        }
        Chips(model, setting) { setting = it }
        when (setting) {
            RetouchSetting.SOURCE -> SourceRow(model, open)
            else -> BrushSetting(model, setting, onPreviewBrush)
        }
    }
}

/** Opening for Retouch, or why it couldn't open with Retry. */
@Composable
private fun OpenLine(model: AppModel, open: RetouchOpen) {
    val style = MaterialTheme.typography.bodySmall
    val color = HudText.copy(alpha = 0.75f)
    when (val canvas = open.canvas) {
        is PaintCanvasState.Opening -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Text(stringResource(R.string.retouch_opening), style = style, color = color)
        }
        // The engine's sentences.
        is PaintCanvasState.Failed -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Kit.gap)) {
            Text(canvas.reason, Modifier.weight(1f), style = style, color = color)
            KitPill(stringResource(R.string.retouch_retry), onClick = { model.paint.retry() })
        }
        is PaintCanvasState.Ready -> Unit
    }
}

/** Source and the brush's settings, each with its value. */
@Composable
private fun Chips(model: AppModel, setting: RetouchSetting, choose: (RetouchSetting) -> Unit) {
    val paint = model.paint
    val brush = paint.brush
    val percent = remember { NumberFormat.getPercentInstance() }
    val hardnessFormat = remember { NumberFormat.getNumberInstance().apply { minimumFractionDigits = 2; maximumFractionDigits = 2 } }
    val scroll = rememberScrollState()
    Row(
        Modifier.fillMaxWidth().kitScrollFade(scroll.canScrollForward).horizontalScroll(scroll),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        KitChip(stringResource(R.string.retouch_tab_source), value = model.paintSourceLabel(paint.selection), on = setting == RetouchSetting.SOURCE) {
            choose(RetouchSetting.SOURCE)
        }
        SettingChip(R.string.retouch_size, stringResource(R.string.retouch_size_value, brush.radius.roundToInt()), setting == RetouchSetting.SIZE) {
            choose(RetouchSetting.SIZE)
        }
        SettingChip(R.string.retouch_hardness, hardnessFormat.format(brush.hardness.toDouble()), setting == RetouchSetting.HARDNESS) {
            choose(RetouchSetting.HARDNESS)
        }
        SettingChip(R.string.retouch_opacity, percent.format(brush.opacity.toDouble()), setting == RetouchSetting.OPACITY) {
            choose(RetouchSetting.OPACITY)
        }
        SettingChip(R.string.retouch_flow, percent.format(brush.flow.toDouble()), setting == RetouchSetting.FLOW) {
            choose(RetouchSetting.FLOW)
        }
        SettingChip(
            R.string.retouch_color_match,
            if (brush.toleranceOn) percent.format(brush.tolerance.toDouble()) else stringResource(R.string.retouch_off),
            setting == RetouchSetting.COLOR_MATCH,
        ) { choose(RetouchSetting.COLOR_MATCH) }
        Spacer(Modifier.size(Kit.fadeWidth))
    }
}

/**
 * The eye, open at rest and filled while the source shows: a tap shows
 * the source in the canvas's place or the canvas again; held, it shows
 * the source only while held.
 */
@Composable
private fun Eye(model: AppModel) {
    val paint = model.paint
    KitHold(
        label = stringResource(R.string.retouch_show_source),
        on = paint.peeking,
        onChange = { if (it != paint.peeking) paint.setPeeking(it) },
        icon = R.drawable.ic_visibility_outline,
        onIcon = R.drawable.ic_visibility,
        tapToggles = true,
    )
}

/** Paint From, and the rail through the render's frames: scrubbed, it shows the source in the canvas's place. */
@Composable
private fun SourceRow(model: AppModel, open: RetouchOpen) {
    val paint = model.paint
    val frames = model.railFrames
    Column(verticalArrangement = Arrangement.spacedBy(Kit.gap)) {
        PaintFrom(model, open)
        if (frames.isNotEmpty()) {
            val selection = paint.sourceFrame?.let { file -> frames.indexOfFirst { it.path == file }.takeIf { it >= 0 } }
            // The eye as it was before the finger landed, put back as it lifts.
            var before by remember { mutableStateOf(false) }
            FocusRail(
                frames,
                selection = selection,
                onSelect = { index -> if (index != null && index in frames.indices) paint.scrub(frames[index].path) },
                modifier = Modifier.fillMaxWidth(),
                label = stringResource(R.string.retouch_paint_from),
                onTouch = { touching ->
                    if (touching) {
                        before = paint.peeking
                        if (!before) paint.setPeeking(true)
                    } else if (!before && paint.peeking) {
                        paint.setPeeking(false)
                    }
                },
            )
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
        KitPill(
            text,
            onClick = { menu = true },
            icon = icon,
            trailingIcon = R.drawable.ic_expand_more,
            enabled = open.stage == RetouchStage.Painting,
            modifier = Modifier.semantics {
                contentDescription = label
                stateDescription = spoken
            },
        )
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
 * The slider of the brush's setting chosen. Dragging Size or Hardness
 * shows the brush's ring in the photo's middle.
 */
@Composable
private fun BrushSetting(model: AppModel, setting: RetouchSetting, onPreviewBrush: (Boolean) -> Unit) {
    val brush = model.paint.brush
    val ranges = brush.ranges
    val percent = remember { NumberFormat.getPercentInstance() }
    val hardnessFormat = remember { NumberFormat.getNumberInstance().apply { minimumFractionDigits = 2; maximumFractionDigits = 2 } }
    val sizeText = stringResource(R.string.retouch_size_value, brush.radius.roundToInt())
    when (setting) {
        // On a log scale: a drag changes it by the same ratio at any size.
        RetouchSetting.SIZE -> BrushSlider(
            stringResource(R.string.retouch_size), brush.radius, sizeText, ranges.radius, scale = LogScale(ranges.radius),
            percent = false, onPreview = onPreviewBrush,
        ) { brush.radius = it }
        RetouchSetting.HARDNESS -> BrushSlider(
            stringResource(R.string.retouch_hardness), brush.hardness, hardnessFormat.format(brush.hardness.toDouble()), ranges.hardness,
            ends = stringResource(R.string.retouch_soft) to stringResource(R.string.retouch_hard),
            percent = false, onPreview = onPreviewBrush,
        ) { brush.hardness = it }
        RetouchSetting.OPACITY ->
            BrushSlider(stringResource(R.string.retouch_opacity), brush.opacity, percent.format(brush.opacity.toDouble()), ranges.opacity) {
                brush.opacity = it
            }
        RetouchSetting.FLOW -> BrushSlider(stringResource(R.string.retouch_flow), brush.flow, percent.format(brush.flow.toDouble()), ranges.flow) {
            brush.flow = it
        }
        RetouchSetting.COLOR_MATCH -> Row(verticalAlignment = Alignment.CenterVertically) {
            val switchLabel = stringResource(R.string.retouch_only_where_colors_match)
            Switch(
                checked = brush.toleranceOn,
                onCheckedChange = { brush.toleranceOn = it },
                modifier = Modifier.semantics { contentDescription = switchLabel },
            )
            BrushSlider(
                stringResource(R.string.retouch_color_match), brush.tolerance, percent.format(brush.tolerance.toDouble()), ranges.tolerance,
                enabled = brush.toleranceOn, modifier = Modifier.weight(1f).padding(start = 10.dp),
            ) { brush.tolerance = it }
        }
        RetouchSetting.SOURCE -> Unit
    }
}

@Composable
private fun SettingChip(@StringRes name: Int, value: String, selected: Boolean, onClick: () -> Unit) {
    KitChip(stringResource(name), value = value, on = selected, onClick = onClick)
}

/** The brush's size along a track by its log: a drag changes it by the same ratio at any size. */
private class LogScale(range: BrushRange) : ParamScale {
    override val min = range.min.toDouble()
    override val max = range.max.toDouble()
    override val step = 1.0
    private val low = log2(min)
    private val high = log2(max)
    override fun position(number: Double) = if (high > low) ((log2(number.coerceIn(min, max)) - low) / (high - low)) else 0.0
    override fun number(position: Double) = 2.0.pow(low + position.coerceIn(0.0, 1.0) * (high - low)).coerceIn(min, max)
}

/**
 * One brush setting on a native track: reset to its start by a double
 * tap, typed in its own units (a percent for `percent`). With
 * `onPreview`, the brush's ring shows while it is dragged.
 */
@Composable
private fun BrushSlider(
    label: String,
    value: Float,
    text: String,
    range: BrushRange,
    modifier: Modifier = Modifier,
    scale: ParamScale = ParamScale.linear(range.min.toDouble(), range.max.toDouble(), if (isFraction(range)) 0.01 else 0.0),
    percent: Boolean = true,
    enabled: Boolean = true,
    ends: Pair<String, String>? = null,
    onPreview: (Boolean) -> Unit = {},
    set: (Float) -> Unit,
) {
    fun put(to: Double) = set(to.toFloat().coerceIn(range.min, range.max))
    ParamSlider(
        label = label,
        value = value.toDouble(),
        text = text,
        scale = scale,
        onChange = ::put,
        modifier = modifier,
        isDefault = value == range.defaultValue,
        enabled = enabled,
        ends = ends,
        onEditing = onPreview,
        onReset = { set(range.defaultValue) },
        onType = { typed -> typedNumber(typed)?.let { put(if (percent) it / 100 else it) } },
    )
}

/** A fraction's range, shown as a percent. */
private fun isFraction(range: BrushRange) = range.max <= 1f

/** "50 %", "12 px", "0,5": the number in it, or null. */
private fun typedNumber(text: String): Double? =
    text.trim().trimEnd('%', ' ', ' ').removeSuffix("px").trim().replace(',', '.').toDoubleOrNull()
