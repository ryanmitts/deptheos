package com.deptheos.app.ui.viewer

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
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
import com.deptheos.app.ui.HudBackground
import com.deptheos.app.ui.HudBorder
import com.deptheos.app.ui.kit.Kit
import com.deptheos.app.ui.kit.KitIconButton
import com.deptheos.app.ui.kit.KitPill
import uniffi.deptheos_ffi.CompareLayout
import uniffi.deptheos_ffi.Look
import uniffi.deptheos_ffi.ViewLight
import uniffi.deptheos_ffi.ViewState

/**
 * The Viewing Stage's centered floating Focus Rail capsule pill, sitting
 * lightly above the dock. Hidden when the stack has one frame or fewer;
 * when Flicker is active, a compact Flip pill sits right beside it.
 */
@Composable
fun ViewerFocusPill(model: AppModel, modifier: Modifier = Modifier) {
    val hasResult = model.photo.shown != null
    val frames = model.railFrames
    val showRail = frames.size > 1
    val showingFrameOverResult = model.viewer.state is ViewState.Frame && hasResult &&
        model.running is Running.Idle && !model.comparing
    val flicker = ((model.viewer.state as? ViewState.Compare)?.compare?.layout as? CompareLayout.Flicker)
        ?.takeIf { model.comparing }
    if (!showRail && flicker == null && !showingFrameOverResult) return
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(Kit.gap, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showingFrameOverResult) {
            KitPill(
                stringResource(R.string.viewer_result),
                onClick = { model.viewer.showResultAlone() },
                icon = R.drawable.ic_layers,
                prominent = true,
            )
        }
        if (showRail) {
            Box(
                Modifier
                    .weight(1f, fill = false)
                    .widthIn(max = 360.dp)
                    .clip(CircleShape)
                    .background(HudBackground)
                    .border(1.dp, HudBorder, CircleShape)
                    .padding(horizontal = 4.dp),
            ) {
                Rail(model, frames, hasResult, showingFrameOverResult)
            }
        }
        if (flicker != null) {
            val flipState = stringResource(if (flicker.source) R.string.viewer_flip_compared else R.string.viewer_flip_result)
            KitPill(
                stringResource(R.string.viewer_flip),
                onClick = { model.viewer.flip() },
                icon = R.drawable.ic_swap_horiz,
                floating = true,
                modifier = Modifier.semantics { stateDescription = flipState },
            )
        }
    }
}

/**
 * Right detached circular button in the Viewing Stage: displays the active
 * view/compare lens glyph and opens a Material 3 DropdownMenu for Result,
 * Split, Side by Side, Top and Bottom, Flicker, Contribution, Depth Map,
 * and Compare With items.
 */
@Composable
fun ViewOptionsButton(model: AppModel, modifier: Modifier = Modifier) {
    val viewer = model.viewer
    val hasResult = model.photo.shown != null
    val state = viewer.state
    val layout = (state as? ViewState.Compare)?.compare?.layout?.takeIf { model.comparing }
    val contribution = viewer.contribution?.takeIf { it.canChange && model.running is Running.Idle }
    val contributionOn = viewer.contribution?.on == true
    val hasMap = viewer.facts?.hasFrameMap == true
    val canCompare = hasResult && viewer.compareFrame != null
    val active = model.comparing || state is ViewState.Map || contributionOn
    var open by remember { mutableStateOf(false) }

    val activeIcon = when {
        state is ViewState.Map -> R.drawable.ic_depth_map
        layout is CompareLayout.Split -> R.drawable.ic_view_split
        layout is CompareLayout.SideBySide -> R.drawable.ic_view_side_by_side
        layout is CompareLayout.TopAndBottom -> R.drawable.ic_view_top_bottom
        layout is CompareLayout.Flicker -> R.drawable.ic_view_flicker
        contributionOn -> R.drawable.ic_contribution
        else -> R.drawable.ic_view_options
    }

    Box(modifier) {
        KitIconButton(
            icon = activeIcon,
            label = stringResource(R.string.workspace_view_options),
            onClick = { open = true },
            checked = active,
            floating = true,
            enabled = hasResult,
            modifier = Modifier.testTag("viewer-compare"),
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            MenuChoice(
                label = R.string.viewer_result,
                icon = R.drawable.ic_view_result,
                checked = state is ViewState.Result,
                enabled = hasResult,
            ) {
                open = false
                if (state !is ViewState.Result) viewer.showResultAlone()
            }
            for ((look, kind) in LAYOUTS) {
                MenuChoice(
                    label = kind.label,
                    icon = kind.icon,
                    checked = layout != null && layout.label == kind.label,
                    enabled = canCompare,
                ) {
                    open = false
                    viewer.look(look)
                }
            }
            HorizontalDivider()
            MenuChoice(
                label = R.string.viewer_contribution,
                icon = R.drawable.ic_contribution,
                checked = contribution?.on == true,
                enabled = contribution != null,
            ) {
                open = false
                viewer.toggleContribution()
            }
            MenuChoice(
                label = R.string.viewer_depth_map,
                icon = R.drawable.ic_depth_map,
                checked = state is ViewState.Map,
                enabled = hasResult && hasMap,
            ) {
                open = false
                viewer.toggleDepthMap()
            }
            if (model.compareRenders.isNotEmpty() && canCompare) {
                val target = if (model.comparing) model.compareTarget else null
                HorizontalDivider()
                Text(
                    stringResource(R.string.viewer_compare_with),
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                viewer.compareFrame?.let { frame ->
                    DropdownMenuItem(
                        text = { Text(model.frameLabel(frame), maxLines = 1) },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_photo_library), null) },
                        trailingIcon = { Check(target is CompareSource.Frame) },
                        onClick = {
                            open = false
                            viewer.compareWithFrame(frame)
                        },
                    )
                }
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
                        leadingIcon = { Icon(painterResource(R.drawable.ic_layers), null) },
                        trailingIcon = { Check((target as? CompareSource.Render)?.id == render.id) },
                        onClick = {
                            open = false
                            viewer.compareWithRender(render.id)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun MenuChoice(
    @StringRes label: Int,
    @DrawableRes icon: Int,
    checked: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    DropdownMenuItem(
        text = { Text(stringResource(label)) },
        leadingIcon = { Icon(painterResource(icon), null) },
        trailingIcon = { Check(checked) },
        enabled = enabled,
        onClick = onClick,
    )
}

@Composable
private fun Check(on: Boolean) {
    if (on) Icon(painterResource(R.drawable.ic_check), null) else Spacer(Modifier.size(24.dp))
}

@Composable
private fun Rail(model: AppModel, frames: List<RailFrame>, hasResult: Boolean, showingFrameOverResult: Boolean) {
    val viewer = model.viewer
    val state = viewer.state
    val lit = (state as? ViewState.Map)?.light?.let { it !is ViewLight.Whole } == true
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
        homeBeforeFirst = hasResult && !model.comparing,
        reselectClears = lit || showingFrameOverResult,
        label = null,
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
