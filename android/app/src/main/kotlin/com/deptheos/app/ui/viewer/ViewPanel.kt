package com.deptheos.app.ui.viewer

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.CompareSource
import com.deptheos.app.model.RailFrame
import com.deptheos.app.model.Running
import com.deptheos.app.model.compareRenders
import com.deptheos.app.model.compareTarget
import com.deptheos.app.model.comparing
import com.deptheos.app.model.frameLabel
import com.deptheos.app.model.namedRender
import com.deptheos.app.model.numberLabel
import com.deptheos.app.model.railFrames
import com.deptheos.app.model.railSelection
import com.deptheos.app.model.renderLoading
import com.deptheos.app.model.showStackRender
import com.deptheos.app.model.shownRender
import com.deptheos.app.model.stackRenders
import com.deptheos.app.model.togglePicked
import com.deptheos.app.ui.HudText
import com.deptheos.app.ui.RenderMenu
import com.deptheos.app.ui.StarColor
import com.deptheos.app.ui.kit.Kit
import com.deptheos.app.ui.kit.KitChip
import com.deptheos.app.ui.kit.KitIconButton
import com.deptheos.app.ui.kit.KitPill
import com.deptheos.app.ui.kit.kitScrollFade
import uniffi.deptheos_ffi.CompareLayout
import uniffi.deptheos_ffi.Look
import uniffi.deptheos_ffi.RenderInfo
import uniffi.deptheos_ffi.ViewLight
import uniffi.deptheos_ffi.ViewState

/**
 * The View panel (ADR-149): the stack's renders as a strip, newest first,
 * with Flip in Flicker and the star of the render shown; the layouts as
 * chips (Result, the compare layouts, Contribution, Depth Map and Compare
 * With); and the focus rail. Every control sends the view an event; what
 * shows is the view's answer.
 */
@Composable
fun ViewPanel(model: AppModel, short: Boolean) {
    val hasResult = model.photo.shown != null
    val frames = model.railFrames
    Column(verticalArrangement = Arrangement.spacedBy(if (short) Kit.gap else Kit.pad)) {
        Row(horizontalArrangement = Arrangement.spacedBy(Kit.gap), verticalAlignment = Alignment.CenterVertically) {
            RenderStrip(model, Modifier.weight(1f))
            Marks(model)
        }
        LayoutChips(model, hasResult)
        if (frames.isNotEmpty()) Rail(model, frames, hasResult)
    }
}

/**
 * The stack's renders, newest first, each read while in view: a tap shows
 * one, a long press has its menu; ringed when shown, starred, and with
 * progress while on its way.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RenderStrip(model: AppModel, modifier: Modifier) {
    val renders = model.stackRenders.asReversed()
    val words = model.words ?: return
    val shown = model.shownRender
    LazyRow(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items(renders, key = { it.id }) { render ->
            var menu by remember { mutableStateOf(false) }
            val on = render.id == shown
            val spoken = words.renderSpoken(render.number, render.name, render.settings.algorithm, render.picked)
            Box {
                Column(
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .combinedClickable(
                            enabled = !model.held,
                            onClick = { model.showStackRender(render.id) },
                            onLongClick = { menu = true },
                        )
                        .semantics {
                            contentDescription = spoken
                            selected = on
                        }
                        .padding(2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    RenderThumb(model, render, on, loading = model.renderLoading == render.id)
                    Text(
                        model.numberLabel(render),
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal),
                        color = HudText.copy(alpha = if (on) 1f else 0.7f),
                        maxLines = 1,
                    )
                }
                RenderMenu(model, render, menu) { menu = false }
            }
        }
    }
}

@Composable
private fun RenderThumb(model: AppModel, render: RenderInfo, on: Boolean, loading: Boolean) {
    DisposableEffect(render.id) {
        model.history.thumbnailAppeared(render.id)
        onDispose { model.history.thumbnailDisappeared(render.id) }
    }
    val shape = RoundedCornerShape(6.dp)
    Box(
        Modifier
            .size(62.dp, 40.dp)
            .clip(shape)
            .background(Color.White.copy(alpha = 0.08f))
            .border(if (on) 2.5.dp else 0.dp, if (on) MaterialTheme.colorScheme.primary else Color.Transparent, shape),
    ) {
        model.history.thumbnails[render.id]?.let {
            Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
        if (render.picked) {
            Icon(painterResource(R.drawable.ic_star), null, Modifier.align(Alignment.TopEnd).padding(3.dp).size(12.dp), tint = StarColor)
        }
        if (loading) CircularProgressIndicator(Modifier.align(Alignment.Center).size(18.dp), strokeWidth = 2.dp)
    }
}

/** Flip in Flicker, and the star of the render shown. */
@Composable
private fun Marks(model: AppModel) {
    val layout = (model.viewer.state as? ViewState.Compare)?.compare?.layout?.takeIf { model.comparing }
    if (layout is CompareLayout.Flicker) {
        val flipState = stringResource(if (layout.source) R.string.viewer_flip_compared else R.string.viewer_flip_result)
        KitPill(
            stringResource(R.string.viewer_flip),
            onClick = { model.viewer.flip() },
            icon = R.drawable.ic_swap_horiz,
            modifier = Modifier.semantics { stateDescription = flipState },
        )
    }
    val render = model.namedRender ?: return
    KitIconButton(
        if (render.picked) R.drawable.ic_star else R.drawable.ic_star_border,
        stringResource(R.string.render_star),
        onClick = { model.togglePicked(render) },
        checked = render.picked,
        enabled = !model.held,
    )
}

/**
 * Result, the compare layouts, Contribution where the frame on screen
 * supplied part of the result, Depth Map where the result has one, and
 * Compare With where the stack has other renders.
 */
@Composable
private fun LayoutChips(model: AppModel, hasResult: Boolean) {
    val viewer = model.viewer
    val state = viewer.state
    val layout = (state as? ViewState.Compare)?.compare?.layout?.takeIf { model.comparing }
    val canCompare = hasResult && viewer.compareFrame != null
    val contribution = viewer.contribution?.takeIf { it.canChange && model.running is Running.Idle }
    val hasMap = viewer.facts?.hasFrameMap == true
    val scroll = rememberScrollState()
    Row(
        Modifier.fillMaxWidth().kitScrollFade(scroll.canScrollForward).horizontalScroll(scroll),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Chip(R.string.viewer_result, R.drawable.ic_view_result, on = state is ViewState.Result, enabled = hasResult) {
            if (state !is ViewState.Result) viewer.showResultAlone()
        }
        for ((look, kind) in LAYOUTS) {
            Chip(kind.label, kind.icon, on = layout != null && layout.label == kind.label, enabled = canCompare) { viewer.look(look) }
        }
        Chip(R.string.viewer_contribution, R.drawable.ic_contribution, on = contribution?.on == true, enabled = contribution != null) {
            viewer.toggleContribution()
        }
        Chip(R.string.viewer_depth_map, R.drawable.ic_depth_map, on = state is ViewState.Map, enabled = hasResult && hasMap) {
            viewer.toggleDepthMap()
        }
        if (model.compareRenders.isNotEmpty() && canCompare) CompareWith(model)
        Spacer(Modifier.width(Kit.fadeWidth))
    }
}

@Composable
private fun Chip(@StringRes label: Int, @DrawableRes icon: Int, on: Boolean, enabled: Boolean, onClick: () -> Unit) {
    KitChip(stringResource(label), icon = icon, on = on, enabled = enabled, role = Role.RadioButton, onClick = onClick)
}

/** Which frame or render the result is compared with: the frame on the rail, then the stack's other renders. */
@Composable
private fun CompareWith(model: AppModel) {
    val viewer = model.viewer
    var open by rememberSaveable { mutableStateOf(false) }
    val target = if (model.comparing) model.compareTarget else null
    Box {
        KitChip(
            stringResource(R.string.viewer_compare_with),
            icon = R.drawable.ic_expand_more,
            on = target is CompareSource.Render,
            role = Role.Button,
        ) { open = true }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            viewer.compareFrame?.let { frame ->
                DropdownMenuItem(
                    text = { Text(model.frameLabel(frame), maxLines = 1) },
                    onClick = {
                        open = false
                        viewer.compareWithFrame(frame)
                    },
                    leadingIcon = { Check(target is CompareSource.Frame) },
                )
            }
            Text(
                stringResource(R.string.viewer_renders_section),
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val words = model.words
            for (render in model.compareRenders) {
                DropdownMenuItem(
                    text = {
                        Text(
                            words?.renderMenuTitle(render.number, render.name, render.picked, render.settings.algorithm)
                                ?: model.numberLabel(render),
                            maxLines = 2,
                        )
                    },
                    onClick = {
                        open = false
                        viewer.compareWithRender(render.id)
                    },
                    leadingIcon = { Check((target as? CompareSource.Render)?.id == render.id) },
                )
            }
        }
    }
}

@Composable
private fun Check(on: Boolean) {
    if (on) Icon(painterResource(R.drawable.ic_check), null) else Spacer(Modifier.size(24.dp))
}

/**
 * The rail through the render shown's frames, or the list's before a
 * first render. Scrubbing shows a frame alone, compares or lights it, as
 * the view says; over the map a tap on the lit one or a drag before the
 * first shows the map whole, and before the first otherwise the result
 * alone.
 */
@Composable
private fun Rail(model: AppModel, frames: List<RailFrame>, hasResult: Boolean) {
    val viewer = model.viewer
    val state = viewer.state
    val lit = (state as? ViewState.Map)?.light?.let { it !is ViewLight.Whole } == true
    val label = stringResource(
        when {
            state is ViewState.Map -> R.string.viewer_depth_map
            state is ViewState.Compare && model.comparing -> R.string.viewer_compare_with
            else -> R.string.rail_label
        },
    )
    FocusRail(
        frames,
        selection = model.railSelection(frames),
        onSelect = { index ->
            when {
                index != null && index in frames.indices -> viewer.scrub(frames[index].path)
                lit -> viewer.unlight()
                else -> viewer.showResultAlone()
            }
        },
        modifier = Modifier.fillMaxWidth(),
        homeBeforeFirst = hasResult && !model.comparing,
        reselectClears = lit,
        label = label,
    )
}

private class LayoutKind(@StringRes val label: Int, @DrawableRes val icon: Int)

private val LAYOUTS = listOf(
    Look.SPLIT to LayoutKind(R.string.viewer_split, R.drawable.ic_view_split),
    Look.SIDE_BY_SIDE to LayoutKind(R.string.viewer_side_by_side, R.drawable.ic_view_side_by_side),
    Look.TOP_AND_BOTTOM to LayoutKind(R.string.viewer_top_and_bottom, R.drawable.ic_view_top_bottom),
    Look.FLICKER to LayoutKind(R.string.viewer_flicker, R.drawable.ic_view_flicker),
)

private val CompareLayout.label: Int
    get() = when (this) {
        CompareLayout.Split -> R.string.viewer_split
        CompareLayout.SideBySide -> R.string.viewer_side_by_side
        CompareLayout.TopAndBottom -> R.string.viewer_top_and_bottom
        is CompareLayout.Flicker -> R.string.viewer_flicker
    }
