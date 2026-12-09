package com.deptheos.app.ui.workspace

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.PaintLayout
import com.deptheos.app.model.PaintView
import com.deptheos.app.model.Panel
import com.deptheos.app.model.Presented
import com.deptheos.app.model.RenderMode
import com.deptheos.app.model.RetouchStage
import com.deptheos.app.model.WorkTab
import com.deptheos.app.model.adjustTitle
import com.deptheos.app.model.askRevert
import com.deptheos.app.model.copyAdjustments
import com.deptheos.app.model.leaveForLibrary
import com.deptheos.app.model.named
import com.deptheos.app.model.namedRender
import com.deptheos.app.model.pasteAdjustments
import com.deptheos.app.model.retouchTitle
import com.deptheos.app.model.showRenderInfo
import com.deptheos.app.model.showing
import com.deptheos.app.model.shownRender
import com.deptheos.app.model.stackName
import com.deptheos.app.model.stackRenders
import com.deptheos.app.model.strokesText
import com.deptheos.app.model.togglePicked
import com.deptheos.app.model.viewerSubtitle
import com.deptheos.app.model.workTab
import com.deptheos.app.ui.HudText
import com.deptheos.app.ui.kit.Kit
import com.deptheos.app.ui.kit.KitIconButton
import com.deptheos.app.ui.progressLabel

/**
 * The workspace's bar over the photo: Back to the Library, the stack's
 * plain name over what is shown, Star while viewing, Undo and Redo while
 * retouching or adjusting, More with the tool's commands, and Export. No
 * dark gradient scrim sits behind it so zoomed photos stay unshaded;
 * buttons float in `HudBackground` pills and the title carries a crisp drop
 * shadow.
 */
@Composable
internal fun WorkspaceBar(model: AppModel, toast: Toast, modifier: Modifier) {
    var askReset by remember { mutableStateOf(false) }
    Row(
        modifier
            .windowInsetsPadding(ChromeInsets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(horizontal = Kit.pad, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Kit.gap),
    ) {
        KitIconButton(
            R.drawable.ic_arrow_back,
            stringResource(R.string.back_to_library),
            onClick = { model.leaveForLibrary() },
            floating = true,
        )
        Title(model, Modifier.weight(1f))
        if (model.mode is RenderMode.Retouching || model.mode is RenderMode.Adjusting) {
            UndoRedo(model, toast)
        }
        if (model.mode == RenderMode.Viewing) {
            model.namedRender?.let { render ->
                KitIconButton(
                    if (render.picked) R.drawable.ic_star else R.drawable.ic_star_border,
                    stringResource(R.string.render_star),
                    onClick = { model.togglePicked(render) },
                    checked = render.picked,
                    floating = true,
                    enabled = !model.held,
                    modifier = Modifier.testTag("star"),
                )
            }
        }
        MoreMenu(model) { askReset = true }
        KitIconButton(
            R.drawable.ic_upload,
            stringResource(R.string.export_button),
            onClick = { model.exports.exportShown() },
            floating = true,
            enabled = model.exports.canExport,
            modifier = Modifier.testTag("export"),
        )
    }
    if (askReset) {
        AlertDialog(
            onDismissRequest = { askReset = false },
            title = { Text(stringResource(R.string.retouch_reset_title)) },
            text = { Text(stringResource(R.string.retouch_reset_text)) },
            confirmButton = {
                TextButton(onClick = {
                    askReset = false
                    model.paint.reset()
                }) { Text(stringResource(R.string.retouch_reset_confirm), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { askReset = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

private val titleShadow = Shadow(color = Color.Black.copy(alpha = 0.72f), offset = Offset(0f, 1.5f), blurRadius = 6f)

/** Plain stack name over what is shown; Rename Stack… and Render Info live in More. */
@Composable
private fun Title(model: AppModel, modifier: Modifier) {
    Column(modifier.padding(horizontal = 4.dp, vertical = 2.dp)) {
        Text(
            model.named(model.stackName),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold, shadow = titleShadow),
            color = HudText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val lines = subtitles(model)
        if (lines.isNotEmpty()) {
            Fitting(
                lines,
                MaterialTheme.typography.bodySmall.copy(shadow = titleShadow),
                HudText.copy(alpha = 0.85f),
            )
        }
    }
}

/**
 * A run's stage; Retouch's render and strokes, or the render alone where
 * that doesn't fit; Adjust's render; else what the viewer shows. Longest
 * first.
 */
@Composable
private fun subtitles(model: AppModel): List<String> {
    model.running.stack?.let { return listOf(progressLabel(it)) }
    return when (model.mode) {
        is RenderMode.Retouching -> listOf(stringResource(R.string.workspace_subtitle, model.retouchTitle, model.strokesText), model.retouchTitle)
        is RenderMode.Adjusting -> listOf(model.adjustTitle)
        RenderMode.Viewing -> listOfNotNull(model.viewerSubtitle)
    }
}

/** The first of `lines` that fits on one line, else the last cut short. */
@Composable
private fun Fitting(lines: List<String>, style: TextStyle, color: Color) {
    val measurer = rememberTextMeasurer()
    BoxWithConstraints {
        val room = constraints.maxWidth
        val line = lines.firstOrNull { measurer.measure(it, style, maxLines = 1, softWrap = false).size.width <= room } ?: lines.last()
        Text(line, style = style, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Undo and Redo of the tool open. */
@Composable
internal fun UndoRedo(model: AppModel, toast: Toast) {
    when (model.workTab) {
        WorkTab.RETOUCH -> {
            val paint = model.paint
            val painting = paint.open?.stage == RetouchStage.Painting
            val undid = stringResource(R.string.workspace_undid_stroke)
            val redid = stringResource(R.string.workspace_redid_stroke)
            Row(horizontalArrangement = Arrangement.spacedBy(Kit.gap)) {
                KitIconButton(R.drawable.ic_undo, stringResource(R.string.retouch_undo), onClick = {
                    paint.undo()
                    toast.say(undid)
                }, floating = true, enabled = painting && paint.undoCount > 0)
                KitIconButton(R.drawable.ic_redo, stringResource(R.string.retouch_redo), onClick = {
                    paint.redo()
                    toast.say(redid)
                }, floating = true, enabled = painting && paint.redoCount > 0)
            }
        }
        WorkTab.ADJUST -> {
            val adjust = model.adjust
            val status = adjust.status
            val undid = stringResource(R.string.workspace_undid_adjustment)
            val redid = stringResource(R.string.workspace_redid_adjustment)
            Row(horizontalArrangement = Arrangement.spacedBy(Kit.gap)) {
                KitIconButton(R.drawable.ic_undo, stringResource(R.string.adjust_undo), onClick = {
                    adjust.undo()
                    toast.say(undid)
                }, floating = true, enabled = (status?.undo ?: 0u) > 0u)
                KitIconButton(R.drawable.ic_redo, stringResource(R.string.adjust_redo), onClick = {
                    adjust.redo()
                    toast.say(redid)
                }, floating = true, enabled = (status?.redo ?: 0u) > 0u)
            }
        }
        null, WorkTab.STACK -> Unit
    }
}

/**
 * The tab's other commands: Zoom to Fit; in viewing/Stack Revert to #n,
 * Copy/Paste Adjustments, Render Info and Rename Stack…; in Retouch the
 * layouts, Depth Map toggle and Reset Retouching…; in Adjust Copy/Paste,
 * Show Histogram and Reset All; and Hide Controls.
 */
@Composable
private fun MoreMenu(model: AppModel, askReset: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val close = { open = false }
    Box {
        KitIconButton(
            R.drawable.ic_more,
            stringResource(R.string.workspace_more),
            onClick = { open = true },
            floating = true,
            modifier = Modifier.testTag("more"),
        )
        DropdownMenu(open, onDismissRequest = close) {
            MenuItem(R.string.retouch_zoom_to_fit, R.drawable.ic_fit_screen) {
                close()
                model.viewerZoom.fitAnimated(scope)
            }
            when (model.workTab) {
                null, WorkTab.STACK -> {
                    val shown = model.shownRender
                    val render = model.namedRender
                    val renamable = model.stackRenders.isNotEmpty()
                    if (shown != null && render != null) {
                        val revert = model.showing(shown)?.revert
                        if (revert != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.revert_to_number, render.number.toInt())) },
                                leadingIcon = { Icon(painterResource(R.drawable.ic_restore), null) },
                                enabled = !model.busy && model.mode is RenderMode.Viewing,
                                onClick = {
                                    close()
                                    model.askRevert(revert)
                                },
                            )
                        }
                        HorizontalDivider()
                        MenuItem(R.string.adjust_copy, R.drawable.ic_layers, enabled = !model.busy) {
                            close()
                            model.copyAdjustments()
                        }
                        MenuItem(
                            R.string.adjust_paste,
                            R.drawable.ic_edit,
                            enabled = model.adjust.copied != null && !model.busy && model.mode is RenderMode.Viewing,
                        ) {
                            close()
                            model.pasteAdjustments()
                        }
                        HorizontalDivider()
                        MenuItem(R.string.render_info, R.drawable.ic_info, enabled = !model.held) {
                            close()
                            model.showRenderInfo(shown)
                        }
                    }
                    MenuItem(R.string.tile_rename_stack, R.drawable.ic_edit, enabled = renamable) {
                        close()
                        model.present(Presented.RenameStack(model.working.stack, model.named(model.stackName)))
                    }
                }
                WorkTab.RETOUCH -> RetouchItems(model, close, askReset)
                WorkTab.ADJUST -> AdjustItems(model, close)
            }
            HorizontalDivider()
            MenuItem(R.string.workspace_hide_controls, R.drawable.ic_visibility_off) {
                close()
                model.setPanel(Panel.PhotoOnly)
            }
        }
    }
}

/** Painted, Split, Side by Side and Top and Bottom, Depth Map toggle, and Reset Retouching…. */
@Composable
private fun RetouchItems(model: AppModel, close: () -> Unit, askReset: () -> Unit) {
    val open = model.paint.open ?: return
    val painting = open.stage == RetouchStage.Painting
    val showingMap = open.view is PaintView.DepthMap
    HorizontalDivider()
    val layouts = listOf(
        PaintLayout.CANVAS to R.string.retouch_painted,
        PaintLayout.SPLIT to R.string.viewer_split,
        PaintLayout.SIDE_BY_SIDE to R.string.viewer_side_by_side,
        PaintLayout.TOP_AND_BOTTOM to R.string.viewer_top_and_bottom,
    )
    for ((layout, label) in layouts) {
        DropdownMenuItem(
            text = { Text(stringResource(label)) },
            leadingIcon = { Check(!showingMap && open.view.layout == layout) },
            onClick = {
                close()
                model.paint.setLayout(layout)
            },
        )
    }
    DropdownMenuItem(
        text = { Text(stringResource(R.string.viewer_depth_map)) },
        leadingIcon = { Icon(painterResource(R.drawable.ic_depth_map), null) },
        trailingIcon = { Check(showingMap) },
        enabled = open.hasFrameMap,
        onClick = {
            close()
            model.paint.toggleDepthMap()
        },
    )
    HorizontalDivider()
    MenuItem(R.string.retouch_reset, R.drawable.ic_restore, enabled = painting && model.paint.painted) {
        close()
        askReset()
    }
}

/** Copy and Paste Adjustments, Show Histogram, Reset All. */
@Composable
private fun AdjustItems(model: AppModel, close: () -> Unit) {
    val adjust = model.adjust
    HorizontalDivider()
    MenuItem(R.string.adjust_copy, R.drawable.ic_layers) {
        close()
        model.copyAdjustments()
    }
    MenuItem(R.string.adjust_paste, R.drawable.ic_edit, enabled = adjust.copied != null) {
        close()
        model.pasteAdjustments()
    }
    DropdownMenuItem(
        text = { Text(stringResource(R.string.adjust_show_histogram)) },
        trailingIcon = { Checkbox(checked = adjust.histogramShown, onCheckedChange = null) },
        onClick = {
            close()
            adjust.histogramShown = !adjust.histogramShown
        },
    )
    HorizontalDivider()
    MenuItem(R.string.adjust_reset_all, R.drawable.ic_restore, enabled = adjust.value?.isNeutral() == false) {
        close()
        adjust.resetAll()
    }
}

@Composable
private fun MenuItem(@StringRes label: Int, @DrawableRes icon: Int, enabled: Boolean = true, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(stringResource(label)) },
        leadingIcon = { Icon(painterResource(icon), null) },
        enabled = enabled,
        onClick = onClick,
    )
}

@Composable
private fun Check(on: Boolean) {
    if (on) Icon(painterResource(R.drawable.ic_check), null) else Spacer(Modifier.size(24.dp))
}
