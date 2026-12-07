package com.deptheos.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.Panel
import com.deptheos.app.model.Sidebar
import com.deptheos.app.model.SourcesTab
import com.deptheos.app.model.renderInfoRender
import com.deptheos.app.ui.kit.Kit
import com.deptheos.app.ui.kit.KitTab
import com.deptheos.app.ui.kit.KitTabs

/**
 * The stack's frames and renders in a phone's workspace: one
 * `ModalBottomSheet` following `AppModel.panel`'s sources. Its partly
 * expanded state is the panel's low height, expanded its tall; dragging
 * between them, or down to close, changes the panel.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SourcesSheet(model: AppModel, pickers: FramePickers) {
    val panel = model.panel as? Panel.Sources ?: return
    // Until the sheet has come up at the panel's height, its own animation isn't a drag.
    val settled = remember { booleanArrayOf(false) }
    val sheet = rememberModalBottomSheetState(
        confirmValueChange = { value ->
            // A drag between the heights; Hidden is the dismissal's.
            val now = model.panel as? Panel.Sources
            if (settled[0] && now != null) {
                when (value) {
                    SheetValue.Expanded -> model.setPanel(now.copy(height = Panel.Height.TALL))
                    SheetValue.PartiallyExpanded -> model.setPanel(now.copy(height = Panel.Height.LOW))
                    SheetValue.Hidden -> Unit
                }
            }
            // The Add Frames page stays up until Cancel, Add or OK.
            value != SheetValue.Hidden || !model.adding.showsSheet
        },
    )
    LaunchedEffect(panel.height) {
        when (panel.height) {
            Panel.Height.LOW -> if (sheet.currentValue == SheetValue.Expanded) sheet.partialExpand()
            Panel.Height.TALL -> if (sheet.currentValue != SheetValue.Expanded) sheet.expand()
        }
        settled[0] = true
    }
    ModalBottomSheet(
        onDismissRequest = { if (!model.adding.showsSheet) model.closeSources() },
        sheetState = sheet,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = !model.adding.showsSheet),
    ) {
        ErrorAlert(model)
        SheetPresentations(model)
        // Its full height, so the low height is the sheet partly expanded.
        Column(Modifier.fillMaxWidth().fillMaxHeight()) {
            Sources(model, panel.tab, pickers) { model.setPanel(panel.copy(tab = it)) }
        }
    }
}

/** The same beside the photo, in a window with room for it, on `tab` (`Sidebar`). */
@Composable
fun SourcesSidebar(model: AppModel, tab: SourcesTab, pickers: FramePickers, modifier: Modifier) {
    val insets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    Column(
        modifier
            .background(HudBackground)
            .windowInsetsPadding(insets.only(WindowInsetsSides.Start + WindowInsetsSides.Vertical))
            .padding(top = 8.dp),
    ) {
        Sources(model, tab, pickers) { model.setSidebar(Sidebar.Shown(it)) }
    }
}

/**
 * Frames | Renders and the list it picks; in their place the Add Frames
 * page while adding asks, and Render Info while open.
 */
@Composable
private fun Sources(model: AppModel, tab: SourcesTab, pickers: FramePickers, choose: (SourcesTab) -> Unit) {
    val info = model.renderInfoRender
    if (tab == SourcesTab.RENDERS && info != null) return RenderInfoPage(model, info)
    if (tab == SourcesTab.FRAMES && model.adding.showsSheet) return AddFramesPage(model)
    KitTabs(
        listOf(
            KitTab(SourcesTab.FRAMES, stringResource(R.string.sheet_frames)),
            KitTab(SourcesTab.RENDERS, stringResource(R.string.sheet_renders)),
        ),
        selection = tab,
        onSelect = choose,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Kit.pad).padding(bottom = Kit.gap),
    )
    when (tab) {
        SourcesTab.FRAMES -> FramesList(model, pickers)
        SourcesTab.RENDERS -> RendersList(model)
    }
}
