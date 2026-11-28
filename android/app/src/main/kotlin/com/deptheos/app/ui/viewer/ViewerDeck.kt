package com.deptheos.app.ui.viewer

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.CompareSource
import com.deptheos.app.model.Running
import com.deptheos.app.model.StackingState
import com.deptheos.app.model.compareRenders
import com.deptheos.app.model.compareTarget
import com.deptheos.app.model.comparing
import com.deptheos.app.model.frameLabel
import com.deptheos.app.model.namedRender
import com.deptheos.app.model.numberLabel
import com.deptheos.app.model.railFrames
import com.deptheos.app.model.railSelection
import com.deptheos.app.model.showRender
import com.deptheos.app.model.shownRender
import com.deptheos.app.model.stackRenders
import uniffi.deptheos_ffi.CompareLayout
import uniffi.deptheos_ffi.Look
import uniffi.deptheos_ffi.RenderInfo
import uniffi.deptheos_ffi.ViewLight
import uniffi.deptheos_ffi.ViewState
import uniffi.deptheos_ffi.runningLegend

/**
 * The controls along the photo's foot, as iOS's `Views/ViewerDeck.swift`
 * (ADR-149, ADR-163): the home control (the render shown, a menu of the
 * stack's renders), the focus rail, the view button with Flip beside it
 * in Flicker, and `stackCorner` (Stack, or a run's progress). The view
 * button opens a strip above: Result, the compare layouts, Contribution,
 * Depth Map and Compare With. Every control sends the view an event; what
 * shows is the view's answer.
 *
 * One row where there is room, else two tiers (home and rail above the
 * view controls and Stack). While a stack runs, the rail is the live
 * map's key beside the progress.
 */
@Composable
fun ViewerDeck(model: AppModel, stackCorner: @Composable () -> Unit) {
    val stacking = (model.running as? Running.Stacking)?.stack
    if (stacking != null) return RunningDeck(model, stacking, stackCorner)
    val hasResult = model.photo.shown != null
    val hasRender = hasResult || model.namedRender != null
    var strip by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(hasResult) { if (!hasResult) strip = false }
    val frames = model.railFrames
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AnimatedVisibility(strip && hasResult) { ViewStrip(model) }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val rail: @Composable (Modifier) -> Unit = { modifier ->
                if (frames.isNotEmpty()) {
                    Rail(model, frames, hasResult, modifier)
                } else {
                    Spacer(modifier)
                }
            }
            if (maxWidth >= ONE_ROW) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (hasRender) Home(model, hasResult)
                    rail(Modifier.weight(1f))
                    if (hasRender) ViewControls(model, hasResult, strip) { strip = !strip }
                    stackCorner()
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (hasRender || frames.isNotEmpty()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (hasRender) Home(model, hasResult)
                            rail(Modifier.weight(1f))
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (hasRender) ViewControls(model, hasResult, strip) { strip = !strip }
                        Spacer(Modifier.weight(1f))
                        stackCorner()
                    }
                }
            }
        }
    }
}

/** At least this wide, the deck is one row. */
private val ONE_ROW = 600.dp

/** The live map's key beside the progress, or the progress above it; a frame alone shows no key. */
@Composable
private fun RunningDeck(model: AppModel, stacking: StackingState, stackCorner: @Composable () -> Unit) {
    val progress = (stacking.stage as? StackingState.Stage.Stacking)?.progress
    val key = progress?.takeIf { model.viewer.state !is ViewState.Frame || model.photo.shown == null }
    if (key == null) return stackCorner()
    val colors = runningLegend(key.total, key.taken, key.reversed)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= ONE_ROW) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                RunningRail(colors, key.taken.toInt(), Modifier.weight(1f))
                Box(Modifier.width(360.dp)) { stackCorner() }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                stackCorner()
                RunningRail(colors, key.taken.toInt(), Modifier.fillMaxWidth())
            }
        }
    }
}

/**
 * The rail through the render shown's frames, or the list's before a
 * first render. Scrubbing shows, compares or lights a frame as the view
 * says; over the map a tap on the lit one or a drag before the first
 * shows the map whole, and before the first otherwise the result alone.
 */
@Composable
private fun Rail(model: AppModel, frames: List<com.deptheos.app.model.RailFrame>, hasResult: Boolean, modifier: Modifier) {
    val viewer = model.viewer
    val lit = (viewer.state as? ViewState.Map)?.light?.let { it !is ViewLight.Whole } == true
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
        modifier = modifier,
        homeBeforeFirst = hasResult && !model.comparing,
        reselectClears = lit,
    )
}

/**
 * The render shown, "#4 ★": with other renders a menu of them, newest
 * first, the one shown checked; with none, a tap shows the result alone.
 * Off while an opening render is on its way.
 */
@Composable
private fun Home(model: AppModel, hasResult: Boolean) {
    val render = model.namedRender
    val renders = model.stackRenders
    var open by rememberSaveable { mutableStateOf(false) }
    val many = renders.size > 1
    Box {
        FilledTonalButton(
            onClick = { if (many) open = true else model.viewer.showResultAlone() },
            enabled = hasResult,
            modifier = Modifier.semantics {
                contentDescription = if (many) model.string(R.string.viewer_renders_section) else model.string(R.string.viewer_show_result_alone)
            },
        ) {
            Icon(painterResource(R.drawable.ic_layers), null, Modifier.size(16.dp))
            Text(
                render?.let(model::numberLabel) ?: stringResource(R.string.viewer_result),
                Modifier.padding(start = 4.dp),
                maxLines = 1,
            )
            if (render?.picked == true) {
                Icon(painterResource(R.drawable.ic_star), null, Modifier.padding(start = 2.dp).size(14.dp), tint = STAR)
            }
            if (many) Icon(painterResource(R.drawable.ic_expand_more), null, Modifier.size(18.dp))
        }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            MenuHeader(R.string.viewer_renders_section)
            val shownNow = model.shownRender.takeIf { model.viewer.state is ViewState.Result || model.comparing }
            for (each in renders.asReversed()) {
                RenderItem(model, each, checked = each.id == shownNow, enabled = !model.held) {
                    open = false
                    model.launch { model.showRender(each.id) }
                }
            }
        }
    }
}

/** The view button, lit with the symbol of what is on, and Flip beside it in Flicker. */
@Composable
private fun ViewControls(model: AppModel, hasResult: Boolean, stripOpen: Boolean, toggleStrip: () -> Unit) {
    val state = model.viewer.state
    val layout = (state as? ViewState.Compare)?.compare?.layout?.takeIf { model.comparing }
    val (icon, label) = when {
        layout != null -> layout.icon to layout.label
        state is ViewState.Map -> R.drawable.ic_depth_map to R.string.viewer_depth_map
        model.viewer.contribution?.on == true && model.viewer.contribution?.canChange == true ->
            R.drawable.ic_contribution to R.string.viewer_contribution
        else -> R.drawable.ic_view_split to R.string.viewer_result
    }
    val viewLabel = stringResource(R.string.viewer_view)
    val shownLabel = stringResource(label)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        FilledTonalIconToggleButton(
            checked = stripOpen || label != R.string.viewer_result,
            onCheckedChange = { toggleStrip() },
            enabled = hasResult,
            modifier = Modifier.semantics {
                contentDescription = viewLabel
                stateDescription = shownLabel
            },
        ) {
            Icon(painterResource(icon), null)
        }
        if (layout is CompareLayout.Flicker) {
            val flipState = stringResource(if (layout.source) R.string.viewer_flip_compared else R.string.viewer_flip_result)
            val flipLabel = stringResource(R.string.viewer_flip)
            FilledTonalIconToggleButton(
                checked = layout.source,
                onCheckedChange = { model.viewer.flip() },
                modifier = Modifier.semantics {
                    contentDescription = flipLabel
                    stateDescription = flipState
                },
            ) {
                Icon(painterResource(R.drawable.ic_swap_horiz), null)
            }
        }
    }
}

/**
 * One tap each, above the deck: Result, the compare layouts, Contribution
 * where the frame on screen supplied part of the result, Depth Map where
 * the result has one, and Compare With where the stack has other renders.
 */
@Composable
private fun ViewStrip(model: AppModel) {
    val viewer = model.viewer
    val state = viewer.state
    val layout = (state as? ViewState.Compare)?.compare?.layout?.takeIf { model.comparing }
    val canCompare = viewer.compareFrame != null
    val contribution = viewer.contribution?.takeIf { it.canChange && model.running is Running.Idle }
    val hasMap = viewer.facts?.hasFrameMap == true
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Chip(R.string.viewer_result, R.drawable.ic_view_result, selected = state is ViewState.Result) {
            if (state !is ViewState.Result) viewer.showResultAlone()
        }
        for ((look, kind) in LAYOUTS) {
            Chip(kind.label, kind.icon, selected = layout != null && layout.label == kind.label, enabled = canCompare) {
                viewer.look(look)
            }
        }
        if (contribution != null || hasMap) StripDivider()
        if (contribution != null) {
            Chip(R.string.viewer_contribution, R.drawable.ic_contribution, selected = contribution.on) { viewer.toggleContribution() }
        }
        if (hasMap) {
            Chip(R.string.viewer_depth_map, R.drawable.ic_depth_map, selected = state is ViewState.Map) { viewer.toggleDepthMap() }
        }
        if (model.compareRenders.isNotEmpty() && canCompare) {
            StripDivider()
            CompareWith(model)
        }
    }
}

@Composable
private fun StripDivider() {
    VerticalDivider(Modifier.height(18.dp).padding(horizontal = 2.dp), color = Color.White.copy(alpha = 0.35f))
}

@Composable
private fun Chip(@StringRes label: Int, @DrawableRes icon: Int, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        enabled = enabled,
        label = { Text(stringResource(label), maxLines = 1) },
        leadingIcon = { Icon(painterResource(icon), null, Modifier.size(18.dp)) },
    )
}

/** Which frame or render the result is compared with: the frame on the rail, then the stack's other renders. */
@Composable
private fun CompareWith(model: AppModel) {
    val viewer = model.viewer
    var open by rememberSaveable { mutableStateOf(false) }
    val target = if (model.comparing) model.compareTarget else null
    Box {
        FilterChip(
            selected = target is CompareSource.Render,
            onClick = { open = true },
            label = { Text(stringResource(R.string.viewer_compare_with), maxLines = 1) },
            trailingIcon = { Icon(painterResource(R.drawable.ic_expand_more), null, Modifier.size(18.dp)) },
        )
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
            MenuHeader(R.string.viewer_renders_section)
            for (render in model.compareRenders) {
                RenderItem(model, render, checked = (target as? CompareSource.Render)?.id == render.id) {
                    open = false
                    viewer.compareWithRender(render.id)
                }
            }
        }
    }
}

/** "#4 ★ · sharper · Depth · R8 S5 B3", in the engine's words. */
@Composable
private fun RenderItem(model: AppModel, render: RenderInfo, checked: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val words = model.words ?: return
    DropdownMenuItem(
        text = { Text(words.renderMenuTitle(render.number, render.name, render.picked, render.settings.algorithm), maxLines = 2) },
        onClick = onClick,
        enabled = enabled,
        leadingIcon = { Check(checked) },
    )
}

@Composable
private fun MenuHeader(@StringRes label: Int) {
    Text(
        stringResource(label),
        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun Check(on: Boolean) {
    if (on) Icon(painterResource(R.drawable.ic_check), null) else Spacer(Modifier.size(24.dp))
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

private val CompareLayout.icon: Int
    get() = when (this) {
        CompareLayout.Split -> R.drawable.ic_view_split
        CompareLayout.SideBySide -> R.drawable.ic_view_side_by_side
        CompareLayout.TopAndBottom -> R.drawable.ic_view_top_bottom
        is CompareLayout.Flicker -> R.drawable.ic_view_flicker
    }

private val STAR = Color(0xFFFFD60A)
