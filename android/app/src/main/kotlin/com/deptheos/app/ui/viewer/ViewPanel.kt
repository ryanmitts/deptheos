package com.deptheos.app.ui.viewer

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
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
import com.deptheos.app.model.numberLabel
import com.deptheos.app.model.railFrames
import com.deptheos.app.model.railSelection
import com.deptheos.app.ui.kit.Kit
import com.deptheos.app.ui.kit.KitChip
import com.deptheos.app.ui.kit.KitIconButton
import com.deptheos.app.ui.kit.KitPill
import com.deptheos.app.ui.kit.kitScrollFade
import com.deptheos.app.ui.kit.rememberReducedMotion
import uniffi.deptheos_ffi.CompareLayout
import uniffi.deptheos_ffi.Look
import uniffi.deptheos_ffi.ViewLight
import uniffi.deptheos_ffi.ViewState

/**
 * The Viewing Stage's lightweight bottom strip (no card container):
 * a slim Focus Rail beside a Compare toggle. Tapping Compare (or having a
 * compare layout, depth map or contribution active) reveals one scrollable
 * row of layout chips right above the rail.
 */
@Composable
fun ViewerStrip(model: AppModel, modifier: Modifier = Modifier) {
    val hasResult = model.photo.shown != null
    val frames = model.railFrames
    val state = model.viewer.state
    val contributionOn = model.viewer.contribution?.on == true
    val compareActive = model.comparing || state is ViewState.Map || contributionOn
    var compareOpen by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(hasResult) { if (!hasResult) compareOpen = false }
    val showsLayouts = hasResult && (compareOpen || compareActive)
    val reduced = rememberReducedMotion()
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Kit.gap)) {
        AnimatedVisibility(
            showsLayouts,
            enter = if (reduced) EnterTransition.None else expandVertically(expandFrom = Alignment.Bottom) + fadeIn(),
            exit = if (reduced) ExitTransition.None else shrinkVertically(shrinkTowards = Alignment.Bottom) + fadeOut(),
        ) {
            LayoutChips(model, hasResult) { compareOpen = false }
        }
        if (frames.isNotEmpty() || hasResult) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Kit.gap),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (frames.isNotEmpty()) {
                    Rail(model, frames, hasResult, Modifier.weight(1f))
                } else {
                    Spacer(Modifier.weight(1f))
                }
                if (hasResult) {
                    KitIconButton(
                        R.drawable.ic_view_split,
                        stringResource(R.string.workspace_compare),
                        onClick = {
                            if (compareActive && !compareOpen) {
                                model.viewer.showResultAlone()
                            } else {
                                compareOpen = !compareOpen
                            }
                        },
                        checked = showsLayouts,
                        modifier = Modifier.testTag("viewer-compare"),
                    )
                }
            }
        }
    }
}

/**
 * Result, the compare layouts (with Flip in Flicker), Contribution, Depth
 * Map, and Compare With where the stack has other renders.
 */
@Composable
private fun LayoutChips(model: AppModel, hasResult: Boolean, onResult: () -> Unit) {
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
            onResult()
        }
        for ((look, kind) in LAYOUTS) {
            Chip(kind.label, kind.icon, on = layout != null && layout.label == kind.label, enabled = canCompare) { viewer.look(look) }
            if (look == Look.FLICKER && layout is CompareLayout.Flicker) {
                val flipState = stringResource(if (layout.source) R.string.viewer_flip_compared else R.string.viewer_flip_result)
                KitPill(
                    stringResource(R.string.viewer_flip),
                    onClick = { viewer.flip() },
                    icon = R.drawable.ic_swap_horiz,
                    modifier = Modifier.semantics { stateDescription = flipState },
                )
            }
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

@Composable
private fun Rail(model: AppModel, frames: List<RailFrame>, hasResult: Boolean, modifier: Modifier) {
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
        modifier = modifier,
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
