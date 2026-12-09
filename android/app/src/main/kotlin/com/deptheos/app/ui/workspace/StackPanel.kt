package com.deptheos.app.ui.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.Sidebar
import com.deptheos.app.model.SourcesTab
import com.deptheos.app.model.StackingState
import com.deptheos.app.model.canStack
import com.deptheos.app.model.cancelStack
import com.deptheos.app.model.stack
import com.deptheos.app.model.stackHint
import com.deptheos.app.model.stackRenders
import com.deptheos.app.ui.AddMenu
import com.deptheos.app.ui.BatchProgressRow
import com.deptheos.app.ui.FramePickers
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
import uniffi.deptheos_ffi.ViewState
import uniffi.deptheos_ffi.runningLegend

/**
 * The Stack panel: the method and its main slider, Add, the clickable
 * "62 of 66 frames ›" link (opening Sources at Frames or toggling the
 * wide-window side bar), More Settings, and Stack / Stack Again. While a
 * stack runs, its progress and the live map's key with Cancel.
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
    MethodTabs(model)
    PrimarySetting(model)
    if (more) StackSettingsMore(model, rememberLocate(model))
    Footer(model, pickers, more) { choices.stackMore = !more }
}

/** Add, clickable "62 of 66 frames ›", More Settings, and Stack. */
@Composable
private fun Footer(model: AppModel, pickers: FramePickers, more: Boolean, toggleMore: () -> Unit) {
    val included = model.rows.count { it.included }
    val sidebar = model.sidebar
    Row(horizontalArrangement = Arrangement.spacedBy(Kit.gap), verticalAlignment = Alignment.CenterVertically) {
        AddMenu(model, pickers, pill = true)
        Column(
            Modifier
                .weight(1f)
                .heightIn(min = Kit.control)
                .clip(RoundedCornerShape(10.dp))
                .clickable(role = Role.Button) {
                    when (sidebar) {
                        Sidebar.None -> model.openSources(SourcesTab.FRAMES)
                        is Sidebar.Shown -> model.setSidebar(Sidebar.Hidden)
                        Sidebar.Hidden -> model.setSidebar(Sidebar.Shown(SourcesTab.FRAMES))
                    }
                }
                .padding(horizontal = 4.dp, vertical = 4.dp)
                .testTag("all-frames"),
            verticalArrangement = Arrangement.Center,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    stackedFrames(model),
                    style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                    color = HudText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Icon(
                    painterResource(R.drawable.ic_chevron_right),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = HudText.copy(alpha = 0.65f),
                )
            }
            model.stackHint?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = HudText.copy(alpha = 0.7f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        KitIconButton(R.drawable.ic_tune, stringResource(R.string.stack_more_settings), onClick = toggleMore, checked = more)
        KitPill(
            stringResource(if (model.stackRenders.isEmpty()) R.string.stack else R.string.stack_again),
            onClick = { model.stack() },
            prominent = true,
            enabled = included > 0 && model.canStack,
            modifier = Modifier.testTag("stack"),
        )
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
