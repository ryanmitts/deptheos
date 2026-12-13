package com.deptheos.app.ui.adjust

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.selectTab
import com.deptheos.app.ui.HudText
import com.deptheos.app.ui.kit.Kit
import com.deptheos.app.ui.kit.KitChip
import com.deptheos.app.ui.kit.KitHold
import com.deptheos.app.ui.kit.KitIconButton
import com.deptheos.app.ui.kit.ParamScale
import com.deptheos.app.ui.kit.ParamSlider
import com.deptheos.app.ui.kit.ParamStyle
import com.deptheos.app.ui.kit.kitScrollFade
import com.deptheos.app.ui.workspace.PanelChoices
import com.deptheos.app.ui.workspace.Toast
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uniffi.deptheos_ffi.AdjustControl
import uniffi.deptheos_ffi.AdjustControlInfo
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
 * The Adjust inspector (ADR-171): header with Undo/Redo and Close, section
 * jump pills (`WB · Tone · Presence · Detail · Vignette · Crop`) dotted
 * once edited, and a scrollable list of grouped colored horizontal track
 * sliders — or Crop's deck with its Straighten ruler. Used inside the
 * portrait non-modal sheet and the landscape/wide trailing column.
 */
@Composable
internal fun AdjustPanel(
    model: AppModel,
    choices: PanelChoices,
    modifier: Modifier = Modifier,
    onClose: () -> Unit = { model.selectTab(null) },
) {
    val adjust = model.adjust
    val phase = adjust.status?.phase
    val ready = phase == AdjustPhase.Ready
    val panel = adjust.open?.panel
    val value = adjust.value
    val tool = model.viewer.adjustView?.tool ?: Tool.Sliders
    val groups = panel?.groups.orEmpty()
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    LaunchedEffect(groups.map { it.group }) {
        val ids = groups.map { it.group }
        if (ids.isNotEmpty() && choices.adjustGroup !in ids) {
            choices.adjustGroup = ids.first()
        }
    }

    val visibleGroup by remember(groups) {
        derivedStateOf {
            groups.getOrNull(listState.firstVisibleItemIndex)?.group ?: choices.adjustGroup
        }
    }

    Column(modifier.fillMaxWidth()) {
        AdjustHeader(onClose)
        if (phase != null && !ready) {
            Box(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                PhaseLine(model, phase)
            }
        }
        if (panel != null && value != null) {
            val pillsScroll = rememberScrollState()
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .kitScrollFade(pillsScroll.canScrollForward)
                    .horizontalScroll(pillsScroll),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                groups.forEachIndexed { index, info ->
                    KitChip(
                        title = info.label,
                        on = tool != Tool.Crop && visibleGroup == info.group,
                        edited = info.sliders.any { !value.isDefault(it.control) },
                        enabled = ready,
                    ) {
                        if (tool is Tool.Crop) model.viewer.on(ViewEvent.Tool(Tool.Sliders))
                        choices.adjustGroup = info.group
                        scope.launch { listState.animateScrollToItem(index) }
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
            HorizontalDivider(Modifier.padding(top = 4.dp), color = Color.White.copy(alpha = 0.08f))
            if (tool is Tool.Crop) {
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    AdjustCropDeck(model, enabled = ready)
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    itemsIndexed(groups, key = { _, info -> info.group.name }) { _, info ->
                        SliderGroupSection(model, info, value, ready)
                    }
                }
            }
        }
    }
}

/** Header bar for Adjust: title and Close. */
@Composable
private fun AdjustHeader(onClose: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            stringResource(R.string.adjust_button),
            Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = HudText,
        )
        IconButton(onClick = onClose) {
            Icon(painterResource(R.drawable.ic_close), stringResource(R.string.workspace_close), tint = HudText)
        }
    }
}

/** One group's heading (with White Balance's eyedropper) over its colored track sliders. */
@Composable
private fun SliderGroupSection(
    model: AppModel,
    info: AdjustGroupInfo,
    value: AdjustValue,
    enabled: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                info.label,
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = HudText.copy(alpha = 0.68f),
            )
            if (info.group == Group.WHITE_BALANCE) {
                EyedropperButton(model, enabled)
            }
        }
        for (sliderInfo in info.sliders) {
            AdjustTrackSlider(model, sliderInfo, value, enabled)
        }
    }
}

/** One Adjust slider rendered as a horizontal colored track slider. */
@Composable
private fun AdjustTrackSlider(
    model: AppModel,
    info: AdjustControlInfo,
    value: AdjustValue,
    enabled: Boolean,
) {
    val adjust = model.adjust
    val render = adjust.render
    val control = info.control
    val gradient = remember(control) { (control as? AdjustControl.Slider)?.let { sliderTrackGradient(it.slider) } }
    ParamSlider(
        label = info.label,
        value = value.get(control),
        text = value.text(control),
        scale = ControlScale(info, value),
        onChange = { adjust.set(control, it) },
        style = ParamStyle.Track,
        neutral = info.defaultValue,
        isDefault = value.isDefault(control),
        edited = !value.isDefault(control),
        inert = value.isInert(control),
        enabled = enabled,
        trackGradient = gradient,
        onEditing = { editing -> if (!editing) adjust.commit() },
        onReset = { adjust.reset(control) },
        onType = render?.let { asked -> { text -> adjust.type(text, control, asked) } },
        typeKey = render,
    )
}

/**
 * Muted opponent-color stops for White Balance (`Temperature` and `Tint`),
 * centered at 0.50 so the surround stays balanced while the detent tick marks
 * the as-shot neutral. All other sliders stay plain neutral tracks.
 */
private fun sliderTrackGradient(slider: Slider): List<Pair<Float, Color>>? {
    val neutral = Color(0xFF868686).copy(alpha = 0.68f)
    return when (slider) {
        Slider.TEMPERATURE -> listOf(
            0f to Color(0xFF588DC7).copy(alpha = 0.68f),
            0.5f to neutral,
            1f to Color(0xFFC9984C).copy(alpha = 0.68f),
        )
        Slider.TINT -> listOf(
            0f to Color(0xFF5D9E67).copy(alpha = 0.68f),
            0.5f to neutral,
            1f to Color(0xFFAD6BA7).copy(alpha = 0.68f),
        )
        else -> null
    }
}

/** Held: the render without its adjustments. TalkBack toggles it on tap. */
@Composable
internal fun BeforeButton(model: AppModel, enabled: Boolean, modifier: Modifier = Modifier) {
    KitHold(
        label = stringResource(R.string.adjust_before),
        on = model.viewer.adjustView?.before == true,
        onChange = { model.viewer.on(ViewEvent.HoldBefore(it)) },
        modifier = modifier,
        floating = true,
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

/** `info`'s track in the engine's positions (the kelvin track's bend is its). */
private class ControlScale(private val info: AdjustControlInfo, private val value: AdjustValue) : ParamScale {
    override val min get() = info.min
    override val max get() = info.max
    override val step get() = info.step
    override fun position(number: Double) = value.position(info.control, number)
    override fun number(position: Double) = value.valueAt(info.control, position)
}

/**
 * The crop tool's straighten angle on a `ParamSlider`'s ruler: its value
 * as the engine words it, committed when let go, reset on double tap, and
 * typed on value tap.
 */
@Composable
internal fun ControlSlider(
    model: AppModel,
    info: AdjustControlInfo,
    value: AdjustValue,
    enabled: Boolean,
    onDragging: (Boolean) -> Unit = {},
) {
    val adjust = model.adjust
    val render = adjust.render
    val control = info.control
    ParamSlider(
        label = info.label,
        value = value.get(control),
        text = value.text(control),
        scale = ControlScale(info, value),
        onChange = { adjust.set(control, it) },
        style = ParamStyle.Ruler,
        neutral = info.defaultValue,
        isDefault = value.isDefault(control),
        inert = value.isInert(control),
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
