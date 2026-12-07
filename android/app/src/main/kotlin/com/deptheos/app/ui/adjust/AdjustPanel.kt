package com.deptheos.app.ui.adjust

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AdjustControl
import com.deptheos.app.model.AppModel
import com.deptheos.app.ui.kit.Kit
import com.deptheos.app.ui.kit.KitChip
import com.deptheos.app.ui.kit.KitHold
import com.deptheos.app.ui.kit.KitIconButton
import com.deptheos.app.ui.kit.ParamScale
import com.deptheos.app.ui.kit.ParamSlider
import com.deptheos.app.ui.kit.ParamStyle
import com.deptheos.app.ui.kit.kitScrollFade
import com.deptheos.app.ui.workspace.PanelChoices
import kotlinx.coroutines.delay
import uniffi.deptheos_ffi.AdjustGroupInfo
import uniffi.deptheos_ffi.AdjustHistogram
import uniffi.deptheos_ffi.AdjustPhase
import uniffi.deptheos_ffi.AdjustValue
import uniffi.deptheos_ffi.Flip
import uniffi.deptheos_ffi.Group
import uniffi.deptheos_ffi.Slider
import uniffi.deptheos_ffi.Tool
import uniffi.deptheos_ffi.Turn
import uniffi.deptheos_ffi.ViewEvent

/**
 * The Adjust panel (ADR-171): a chip for each group of sliders and Crop,
 * each dotted once edited, with a fade where more scroll; under them the
 * chosen group's sliders as chips over one ruler, or Crop's controls.
 * While the ruler is dragged the chips fade, so the photo shows. Opening
 * and a failed open (with Try Again) say so at its head.
 */
@Composable
internal fun AdjustPanel(model: AppModel, short: Boolean, choices: PanelChoices) {
    val adjust = model.adjust
    val phase = adjust.status?.phase
    val ready = phase == AdjustPhase.Ready
    val panel = adjust.open?.panel
    val value = adjust.value
    val tool = model.viewer.adjustView?.tool ?: Tool.Sliders
    val group = choices.adjustGroup
    var dragging by remember { mutableStateOf<Slider?>(null) }
    val groups = panel?.groups?.map { it.group }
    LaunchedEffect(groups) {
        if (groups != null && choices.adjustGroup !in groups) groups.firstOrNull()?.let { choices.adjustGroup = it }
    }
    val chipsAlpha by animateFloatAsState(if (dragging != null) 0.15f else 1f, tween(150), label = "adjustChipsAlpha")
    Column(verticalArrangement = Arrangement.spacedBy(if (short) 4.dp else Kit.gap)) {
        if (phase != null && !ready) PhaseLine(model, phase)
        if (panel != null && value != null) {
            val scroll = rememberScrollState()
            Row(
                Modifier.fillMaxWidth().graphicsLayer { alpha = chipsAlpha }.kitScrollFade(scroll.canScrollForward).horizontalScroll(scroll),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (info in panel.groups) {
                    KitChip(
                        title = info.label,
                        on = tool == Tool.Sliders && group == info.group,
                        edited = info.sliders.any { !value.isDefault(it.slider) },
                        enabled = ready,
                    ) {
                        if (tool != Tool.Sliders) model.viewer.on(ViewEvent.Tool(Tool.Sliders))
                        choices.adjustGroup = info.group
                    }
                }
                val reframe = value.reframe()
                KitChip(
                    title = stringResource(R.string.adjust_tool_crop),
                    on = tool is Tool.Crop,
                    edited = reframe.angle != 0.0 || reframe.crop != null || reframe.flip != Flip.NONE || reframe.turn != Turn.NONE,
                    enabled = ready,
                ) { if (tool !is Tool.Crop) adjust.openCrop() }
                Spacer(Modifier.size(Kit.fadeWidth))
            }
            if (tool is Tool.Crop) {
                AdjustCropDeck(model, enabled = ready, style = ParamStyle.Ruler)
            } else {
                val info = panel.groups.firstOrNull { it.group == group } ?: panel.groups.firstOrNull()
                if (info != null) GroupRuler(model, info, choices, value, ready, dragging, chipsAlpha) { dragging = it }
            }
        }
    }
}

/** A group's sliders as chips, each with its value and a dot once edited, and the one picked on the ruler. */
@Composable
private fun GroupRuler(
    model: AppModel,
    info: AdjustGroupInfo,
    choices: PanelChoices,
    value: AdjustValue,
    enabled: Boolean,
    dragging: Slider?,
    chipsAlpha: Float,
    onDragging: (Slider?) -> Unit,
) {
    val picked = choices.adjustSliders[info.group]
    val shown = info.sliders.firstOrNull { it.slider == picked } ?: info.sliders.firstOrNull() ?: return
    Row(Modifier.graphicsLayer { alpha = chipsAlpha }, verticalAlignment = Alignment.CenterVertically) {
        val scroll = rememberScrollState()
        Row(
            Modifier.weight(1f).kitScrollFade(scroll.canScrollForward).horizontalScroll(scroll),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (each in info.sliders) {
                val control = AdjustControl.OfSlider(each)
                KitChip(
                    title = each.label,
                    value = control.text(value),
                    on = each.slider == shown.slider,
                    edited = !control.isDefault(value),
                    enabled = enabled,
                ) { choices.adjustSliders[info.group] = each.slider }
            }
            Spacer(Modifier.size(Kit.fadeWidth))
        }
        if (info.group == Group.WHITE_BALANCE) EyedropperButton(model, enabled)
    }
    ControlSlider(
        model,
        AdjustControl.OfSlider(shown),
        value,
        enabled,
        style = ParamStyle.Ruler,
        onDragging = { editing ->
            if (editing) {
                onDragging(shown.slider)
            } else if (dragging == shown.slider) {
                onDragging(null)
            }
        },
    )
}

/** Held: the render without its adjustments. TalkBack toggles it on tap. */
@Composable
internal fun BeforeButton(model: AppModel, enabled: Boolean, modifier: Modifier = Modifier) {
    KitHold(
        label = stringResource(R.string.adjust_before),
        on = model.viewer.adjustView?.before == true,
        onChange = { model.viewer.on(ViewEvent.HoldBefore(it)) },
        modifier = modifier,
        enabled = enabled,
    )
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
    KitIconButton(
        R.drawable.ic_eyedropper,
        stringResource(R.string.adjust_eyedropper),
        onClick = { adjust.eyedropping = !adjust.eyedropping },
        checked = adjust.eyedropping,
        enabled = enabled,
    )
}

/** The session's notice (the eyedropper's refusal) for a few seconds, else the eyedropper's hint while it is on. */
@Composable
internal fun AdjustNotices(model: AppModel, modifier: Modifier) {
    val adjust = model.adjust
    val notice = adjust.notice
    LaunchedEffect(notice) {
        if (notice == null) return@LaunchedEffect
        delay(NOTICE_MS)
        if (adjust.notice == notice) adjust.notice = null
    }
    val text = notice ?: if (adjust.eyedropping) stringResource(R.string.adjust_eyedropper_tap) else null
    if (text != null) Snackbar(modifier.semantics { liveRegion = LiveRegionMode.Polite }) { Text(text) }
}

private const val NOTICE_MS = 4000L

/** `control`'s track in the engine's positions (the kelvin track's bend is its). */
private class ControlScale(private val control: AdjustControl, private val value: AdjustValue) : ParamScale {
    override val min get() = control.min
    override val max get() = control.max
    override val step get() = control.step
    override fun position(number: Double) = control.position(value, number)
    override fun number(position: Double) = control.valueAt(value, position)
}

/**
 * One slider or the crop tool's angle on a `ParamSlider`: its value as
 * the engine words it, dimmed while moving it changes nothing. A drag
 * sets until let go or the row goes, then commits; a reset is the
 * engine's, and a typed value is one change on the render it was typed
 * for.
 */
@Composable
internal fun ControlSlider(
    model: AppModel,
    control: AdjustControl,
    value: AdjustValue,
    enabled: Boolean,
    style: ParamStyle = ParamStyle.Track,
    onDragging: (Boolean) -> Unit = {},
) {
    val adjust = model.adjust
    val render = adjust.render
    ParamSlider(
        label = control.label,
        value = control.get(value),
        text = control.text(value),
        scale = ControlScale(control, value),
        onChange = { adjust.set(control, it) },
        style = style,
        neutral = control.neutral,
        isDefault = control.isDefault(value),
        inert = control.isInert(value),
        enabled = enabled,
        onEditing = { editing ->
            onDragging(editing)
            if (!editing) adjust.commit()
        },
        onReset = { adjust.reset(control) },
        onType = render?.let { asked -> { text -> adjust.type(text, control, asked) } },
        typeKey = render,
    )
}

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
