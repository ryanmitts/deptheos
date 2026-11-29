package com.deptheos.app.ui

import androidx.compose.foundation.clickable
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
import androidx.compose.material3.ModalBottomSheetProperties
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
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.Panel
import com.deptheos.app.model.PickedInto
import com.deptheos.app.model.SourcesTab
import com.deptheos.app.model.renderInfoRender

/**
 * Stacking's sheet: one `ModalBottomSheet` whose content follows
 * `AppModel.panel`, so nothing is ever over another sheet (ADR-163). Its
 * partly expanded state is the panel's low height, expanded its tall;
 * dragging between them, or down to close, changes the panel.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StackingSheet(model: AppModel) {
    // Composed while Stacking is, so a picker's result lands whatever the sheet did meanwhile.
    val pickers = rememberFramePickers(model, PickedInto.STACK_ON_SCREEN)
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
            // The Add Frames page stays up until Cancel, Add or OK.
            value != SheetValue.Hidden || !model.adding.showsSheet
        },
    )
    LaunchedEffect(height) {
        when (height) {
            Panel.Height.LOW -> if (sheet.currentValue == SheetValue.Expanded) sheet.partialExpand()
            Panel.Height.TALL -> if (sheet.currentValue != SheetValue.Expanded) sheet.expand()
        }
        settled[0] = true
    }
    ModalBottomSheet(
        onDismissRequest = { if (!model.adding.showsSheet) model.setPanel(Panel.Closed) },
        sheetState = sheet,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = !model.adding.showsSheet),
    ) {
        ErrorAlert(model)
        SheetPresentations(model)
        // Its full height, so the low height is the sheet partly expanded.
        Column(Modifier.fillMaxWidth().fillMaxHeight()) {
            when (panel) {
                is Panel.Sources -> if (model.adding.showsSheet) AddFramesPage(model) else SourcesSheet(model, panel, pickers)
                is Panel.Settings -> StackSettings(model)
                Panel.Closed, Panel.PhotoOnly -> Unit
            }
        }
    }
}

/** The stack's frames or renders, as the switch at their head picks. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SourcesSheet(model: AppModel, panel: Panel.Sources, pickers: FramePickers) {
    // Render Info goes into the sheet in place of the renders.
    val info = model.renderInfoRender
    if (panel.tab == SourcesTab.RENDERS && info != null) return RenderInfoPage(model, info)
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
        SourcesTab.FRAMES -> FramesList(model, pickers)
        SourcesTab.RENDERS -> RendersList(model)
    }
}

@Composable
private fun EmptySheet(text: String) {
    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
