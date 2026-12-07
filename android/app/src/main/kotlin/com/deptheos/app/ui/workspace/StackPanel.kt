package com.deptheos.app.ui.workspace

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.Panel
import com.deptheos.app.model.Sidebar
import com.deptheos.app.model.SourcesTab
import com.deptheos.app.model.StackingState
import com.deptheos.app.model.canStack
import com.deptheos.app.model.cancelStack
import com.deptheos.app.model.showFrame
import com.deptheos.app.model.shownFrame
import com.deptheos.app.model.stack
import com.deptheos.app.model.stackHint
import com.deptheos.app.model.stackRenders
import com.deptheos.app.ui.AddMenu
import com.deptheos.app.ui.BatchProgressRow
import com.deptheos.app.ui.FrameMenu
import com.deptheos.app.ui.FramePickers
import com.deptheos.app.ui.FrameThumbnail
import com.deptheos.app.ui.HudText
import com.deptheos.app.ui.MethodTabs
import com.deptheos.app.ui.PrimarySetting
import com.deptheos.app.ui.StackSettingsMore
import com.deptheos.app.ui.kit.Kit
import com.deptheos.app.ui.kit.KitIconButton
import com.deptheos.app.ui.kit.KitPill
import com.deptheos.app.ui.progressLabel
import com.deptheos.app.ui.rememberLocate
import com.deptheos.app.ui.stackedFrames
import com.deptheos.app.ui.viewer.RunningRail
import java.io.File
import uniffi.deptheos_ffi.ListRow
import uniffi.deptheos_ffi.ViewState
import uniffi.deptheos_ffi.runningLegend

/**
 * The Stack panel: the method and its main slider, the frames as a strip
 * with Add, and the frame count with More Settings (the rest of the
 * settings, shown above it), All Frames and Stack. While a stack runs, its progress and
 * the live map's key with Cancel, which the saving stage takes away; a
 * batch's progress over its stack's.
 */
@Composable
internal fun StackPanel(model: AppModel, pickers: FramePickers, short: Boolean, choices: PanelChoices) {
    val batch = model.running.batch
    val stacking = model.running.stack
    Column(verticalArrangement = Arrangement.spacedBy(if (short) Kit.gap else Kit.pad)) {
        when {
            batch != null -> {
                BatchProgressRow(model, batch, stacking)
                stacking?.let { LiveKey(model, it) }
            }
            stacking != null -> {
                StackProgress(model, stacking)
                LiveKey(model, stacking)
            }
            else -> StackSetup(model, pickers, choices)
        }
    }
}

@Composable
private fun StackSetup(model: AppModel, pickers: FramePickers, choices: PanelChoices) {
    val more = choices.stackMore
    val beside = model.sidebar is Sidebar.Shown
    MethodTabs(model)
    PrimarySetting(model)
    if (!beside) {
        Row(horizontalArrangement = Arrangement.spacedBy(Kit.gap), verticalAlignment = Alignment.CenterVertically) {
            AddMenu(model, pickers, pill = true)
            FramesStrip(model, Modifier.weight(1f))
        }
    }
    if (more) StackSettingsMore(model, rememberLocate(model))
    Footer(model, more) { choices.stackMore = !more }
}

/** "62 of 66 frames" with why Stack is off, More Settings, All Frames, and Stack. */
@Composable
private fun Footer(model: AppModel, more: Boolean, toggleMore: () -> Unit) {
    val included = model.rows.count { it.included }
    val sidebar = model.sidebar
    Row(horizontalArrangement = Arrangement.spacedBy(Kit.gap), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                stackedFrames(model),
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                color = HudText,
                maxLines = 1,
            )
            // The engine's words.
            model.stackHint?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = HudText.copy(alpha = 0.7f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        KitIconButton(R.drawable.ic_tune, stringResource(R.string.stack_more_settings), onClick = toggleMore, checked = more)
        KitIconButton(
            R.drawable.ic_photo_library,
            stringResource(R.string.workspace_all_frames),
            onClick = {
                when (sidebar) {
                    Sidebar.None -> model.setPanel(Panel.Sources(SourcesTab.FRAMES, Panel.Height.LOW))
                    is Sidebar.Shown -> model.setSidebar(Sidebar.Hidden)
                    Sidebar.Hidden -> model.setSidebar(Sidebar.Shown(SourcesTab.FRAMES))
                }
            },
            checked = if (sidebar == Sidebar.None) null else sidebar is Sidebar.Shown,
        )
        KitPill(
            stringResource(if (model.stackRenders.isEmpty()) R.string.stack else R.string.stack_again),
            onClick = { model.stack() },
            prominent = true,
            enabled = included > 0 && model.canStack,
            modifier = Modifier.testTag("stack"),
        )
    }
}

/**
 * The frames in stacking order, read while in view: a tap shows one alone,
 * a long press has its commands; an excluded one dims under a slashed eye.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FramesStrip(model: AppModel, modifier: Modifier) {
    val rows = model.rows
    if (rows.isEmpty()) {
        Text(stringResource(R.string.no_frames), modifier, style = MaterialTheme.typography.bodyMedium, color = HudText.copy(alpha = 0.7f))
        return
    }
    val shown = model.shownFrame
    val list = rememberLazyListState()
    LaunchedEffect(shown) {
        val at = rows.indexOfFirst { it.file == shown }
        if (at < 0) return@LaunchedEffect
        val seen = list.layoutInfo.visibleItemsInfo
        if (seen.none { it.index == at } || seen.first().index == at || seen.last().index == at) list.animateScrollToItem((at - 2).coerceAtLeast(0))
    }
    LazyRow(
        modifier.height(STRIP).clip(RoundedCornerShape(6.dp)),
        state = list,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        itemsIndexed(rows, key = { _, row -> row.file }) { index, row -> StripFrame(model, index + 1, row, row.file == shown) }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StripFrame(model: AppModel, number: Int, row: ListRow, on: Boolean) {
    var menu by remember { mutableStateOf(false) }
    val label = stringResource(R.string.frame_label, number, File(row.file).name)
    val excluded = stringResource(R.string.sheet_excluded)
    val shape = RoundedCornerShape(6.dp)
    Box(
        Modifier
            .size(STRIP)
            .combinedClickable(onClick = { model.showFrame(row.file) }, onLongClick = { if (!model.held) menu = true })
            .semantics {
                contentDescription = label
                selected = on
                if (!row.included) stateDescription = excluded
            },
        contentAlignment = Alignment.Center,
    ) {
        FrameThumbnail(model, row.file, Modifier.alpha(if (row.included) 1f else 0.25f), side = STRIP)
        if (!row.included) Icon(painterResource(R.drawable.ic_visibility_off), null, Modifier.size(16.dp), tint = Color.White)
        if (on) Box(Modifier.size(STRIP).border(2.5.dp, MaterialTheme.colorScheme.primary, shape))
        FrameMenu(model, row, menu) { menu = false }
    }
}

/** "Aligning and stacking 12 of 66", its bar, and Cancel; none while it saves. */
@Composable
private fun StackProgress(model: AppModel, stacking: StackingState) {
    Row(horizontalArrangement = Arrangement.spacedBy(Kit.pad), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                progressLabel(stacking),
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                color = HudText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            LinearProgressIndicator(progress = { stacking.fraction.toFloat() }, modifier = Modifier.fillMaxWidth())
        }
        KitPill(stringResource(R.string.cancel), onClick = { model.cancelStack() }, enabled = !stacking.isSaving)
    }
}

/** The live map's key, read-only; none while a frame shows alone over a result. */
@Composable
private fun LiveKey(model: AppModel, stacking: StackingState) {
    val progress = (stacking.stage as? StackingState.Stage.Stacking)?.progress ?: return
    if (model.viewer.state is ViewState.Frame && model.photo.shown != null) return
    val colors = runningLegend(progress.total, progress.taken, progress.reversed)
    RunningRail(colors, progress.taken.toInt(), Modifier.fillMaxWidth())
}

/** A frame in the strip: a touch target's side. */
private val STRIP = 48.dp
