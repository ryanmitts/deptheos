package com.deptheos.app.ui.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.Sidebar
import com.deptheos.app.model.SourcesTab
import com.deptheos.app.model.StackingState
import com.deptheos.app.model.aboutBase
import com.deptheos.app.model.canStack
import com.deptheos.app.model.cancelStack
import com.deptheos.app.model.editedBaseLine
import com.deptheos.app.model.selectTab
import com.deptheos.app.model.showing
import com.deptheos.app.model.stack
import com.deptheos.app.model.stackHint
import com.deptheos.app.model.stackRenders
import com.deptheos.app.ui.AddMenu
import com.deptheos.app.ui.BatchProgressRow
import com.deptheos.app.ui.EditedDot
import com.deptheos.app.ui.FramePickers
import com.deptheos.app.ui.HudText
import com.deptheos.app.ui.MethodTabs
import com.deptheos.app.ui.PrimarySetting
import com.deptheos.app.ui.StackSettingsMore
import com.deptheos.app.ui.kit.Kit
import com.deptheos.app.ui.kit.KitPill
import com.deptheos.app.ui.progressLabel
import com.deptheos.app.ui.rememberLocate
import com.deptheos.app.ui.stackedFrames
import com.deptheos.app.ui.viewer.RunningRail
import uniffi.deptheos_ffi.ViewState
import uniffi.deptheos_ffi.runningLegend

/**
 * The Stack panel: header with title, clickable "62 of 66 frames ›" link
 * and Close; the method and its main slider; Add Frames when empty or More
 * Settings and Stack / Stack Again once frames exist; and an edited line
 * when the working version differs from its base. While a stack runs, its
 * progress and the live map's key with Cancel.
 */
@Composable
internal fun StackPanel(
    model: AppModel,
    pickers: FramePickers,
    short: Boolean,
    choices: PanelChoices,
    expanded: Boolean = choices.stackMore,
    onToggleMore: () -> Unit = { choices.stackMore = !choices.stackMore },
    onClose: () -> Unit = { model.selectTab(null) },
) {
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
            else -> StackSetup(model, pickers, expanded, onToggleMore, onClose)
        }
    }
}

@Composable
private fun StackSetup(
    model: AppModel,
    pickers: FramePickers,
    expanded: Boolean,
    onToggleMore: () -> Unit,
    onClose: () -> Unit,
) {
    StackHeader(model, onClose)
    MethodTabs(model)
    PrimarySetting(model)
    Footer(model, pickers, expanded, onToggleMore)
    if (expanded) StackSettingsMore(model, rememberLocate(model))
}

/** Title, single clickable "62 of 66 frames ›" link, and Close. */
@Composable
private fun StackHeader(model: AppModel, onClose: () -> Unit) {
    val sidebar = model.sidebar
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Kit.gap),
    ) {
        Text(
            stringResource(R.string.stack),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = HudText,
        )
        Row(
            Modifier
                .clip(RoundedCornerShape(10.dp))
                .clickable(role = Role.Button) {
                    when (sidebar) {
                        Sidebar.None -> model.openSources(SourcesTab.FRAMES)
                        is Sidebar.Shown -> model.setSidebar(Sidebar.Hidden)
                        Sidebar.Hidden -> model.setSidebar(Sidebar.Shown(SourcesTab.FRAMES))
                    }
                }
                .padding(horizontal = 8.dp, vertical = 6.dp)
                .testTag("all-frames"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                stackedFrames(model),
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                color = HudText.copy(alpha = 0.85f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(
                painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = HudText.copy(alpha = 0.65f),
            )
        }
        Spacer(Modifier.weight(1f))
        IconButton(onClick = onClose) {
            Icon(painterResource(R.drawable.ic_close), stringResource(R.string.workspace_close), tint = HudText)
        }
    }
}

/** Add Frames (only when 0 frames) or More Settings, edited indicator, and Stack / Stack Again. */
@Composable
private fun Footer(model: AppModel, pickers: FramePickers, more: Boolean, toggleMore: () -> Unit) {
    val rows = model.rows
    val included = rows.count { it.included }
    val editedLine = model.editedBaseLine
    val isEdited = editedLine != null || (model.showing?.aboutBase == true && model.showing?.edited == true)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (isEdited) {
            Row(
                Modifier.heightIn(min = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                EditedDot(spoken = false)
                val label = editedLine?.takeIf { it.isNotEmpty() } ?: stringResource(R.string.edited)
                Text(
                    label,
                    style = MaterialTheme.typography.bodySmall,
                    color = HudText.copy(alpha = 0.78f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        model.stackHint?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = HudText.copy(alpha = 0.7f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Kit.gap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (rows.isEmpty()) {
                AddMenu(model, pickers, pill = true)
            } else {
                KitPill(
                    stringResource(R.string.stack_more_settings),
                    onClick = toggleMore,
                    icon = R.drawable.ic_tune,
                    trailingIcon = if (more) R.drawable.ic_expand_less else R.drawable.ic_expand_more,
                )
            }
            Spacer(Modifier.weight(1f))
            KitPill(
                stringResource(if (model.stackRenders.isEmpty()) R.string.stack else R.string.stack_again),
                onClick = { model.stack() },
                prominent = true,
                enabled = included > 0 && model.canStack,
                modifier = Modifier.testTag("stack"),
            )
        }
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
