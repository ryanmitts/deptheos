package com.deptheos.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.Panel
import com.deptheos.app.model.SourcesTab
import com.deptheos.app.model.showRender
import com.deptheos.app.model.shownRender
import java.io.File

/**
 * Stacking's sheet: one `ModalBottomSheet` whose content follows
 * `AppModel.panel`, so nothing is ever over another sheet (ADR-163). Its
 * partly expanded state is the panel's low height, expanded its tall;
 * dragging between them, or down to close, changes the panel.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StackingSheet(model: AppModel) {
    val panel = model.panel
    val height = panel.height ?: return
    // Until the sheet has come up at the panel's height, its own animation isn't a drag.
    val settled = remember { booleanArrayOf(false) }
    val sheet = rememberModalBottomSheetState(
        confirmValueChange = { value ->
            // A drag between the heights; Hidden is the dismissal's.
            if (settled[0]) when (value) {
                SheetValue.Expanded -> model.setPanel(model.panel.at(Panel.Height.TALL))
                SheetValue.PartiallyExpanded -> model.setPanel(model.panel.at(Panel.Height.LOW))
                SheetValue.Hidden -> Unit
            }
            true
        },
    )
    LaunchedEffect(height) {
        when (height) {
            Panel.Height.LOW -> if (sheet.currentValue == SheetValue.Expanded) sheet.partialExpand()
            Panel.Height.TALL -> if (sheet.currentValue != SheetValue.Expanded) sheet.expand()
        }
        settled[0] = true
    }
    ModalBottomSheet(onDismissRequest = { model.setPanel(Panel.Closed) }, sheetState = sheet) {
        ErrorAlert(model)
        // Its full height, so the low height is the sheet partly expanded.
        Column(Modifier.fillMaxWidth().fillMaxHeight()) {
            when (panel) {
                is Panel.Sources -> SourcesSheet(model, panel)
                is Panel.Settings -> SettingsSheet(model)
                Panel.Closed, Panel.PhotoOnly -> Unit
            }
        }
    }
}

/** The stack's frames or renders, as the switch at their head picks. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SourcesSheet(model: AppModel, panel: Panel.Sources) {
    val tabs = listOf(SourcesTab.FRAMES to R.string.sheet_frames, SourcesTab.RENDERS to R.string.sheet_renders)
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        tabs.forEachIndexed { index, (tab, label) ->
            SegmentedButton(
                selected = panel.tab == tab,
                onClick = { model.setPanel(panel.copy(tab = tab)) },
                shape = SegmentedButtonDefaults.itemShape(index, tabs.size),
            ) {
                Text(stringResource(label))
            }
        }
    }
    when (panel.tab) {
        SourcesTab.FRAMES -> FramesList(model)
        SourcesTab.RENDERS -> RendersList(model)
    }
}

/** The working version's frames, in stacking order. */
@Composable
private fun FramesList(model: AppModel) {
    val rows = model.rows
    if (rows.isEmpty()) return EmptySheet(stringResource(R.string.no_frames))
    LazyColumn(Modifier.padding(top = 8.dp)) {
        items(rows, key = { it.file }) { row ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                Text(
                    File(row.file).name,
                    Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = if (row.included) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!row.included) {
                    Text(
                        stringResource(R.string.sheet_excluded),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** The stack's renders, newest first; a tap shows one, the sheet dropping low. */
@Composable
private fun RendersList(model: AppModel) {
    val words = model.words ?: return
    val renders = model.history.renders.filter { it.stack == model.working.stack }.asReversed()
    if (renders.isEmpty()) return EmptySheet(stringResource(R.string.sheet_no_renders))
    val shown = model.shownRender
    LazyColumn(Modifier.padding(top = 8.dp)) {
        items(renders, key = { it.id }) { render ->
            Text(
                // The engine's title: "#4 ★ · Pyramid".
                words.renderMenuTitle(render.number, render.name, render.picked, render.settings.algorithm),
                Modifier
                    .fillMaxWidth()
                    .clickable {
                        model.revealViewer()
                        model.launch { model.showRender(render.id) }
                    }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                color = if (render.id == shown) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

/** Stack Settings: the method the next Stack uses, and Stack in its bar. */
@Composable
private fun SettingsSheet(model: AppModel) {
    val words = model.words ?: return
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.sheet_stack_settings), style = MaterialTheme.typography.titleLarge)
        StackButton(model)
    }
    // The engine's name for the method.
    Text(
        words.algorithmSummary(model.settings.algorithm),
        Modifier.padding(16.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun EmptySheet(text: String) {
    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
