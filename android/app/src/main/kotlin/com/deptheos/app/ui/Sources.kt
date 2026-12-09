package com.deptheos.app.ui

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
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
import com.deptheos.app.ui.kit.rememberReducedMotion
import kotlin.coroutines.cancellation.CancellationException
import uniffi.deptheos_ffi.RenderInfo

/**
 * Sources inside the portrait Material 3 ModalBottomSheet: a compact header
 * with the Frames | Renders segmented switch and Add/More over the list,
 * or Render Info / Add Frames when pushed.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SourcesSheetContent(
    model: AppModel,
    page: Panel.Sources,
    pickers: FramePickers,
    modifier: Modifier = Modifier,
) {
    val inner = innerPage(model)
    val reduced = rememberReducedMotion()
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
        AnimatedContent(
            inner,
            modifier,
            transitionSpec = {
                when {
                    reduced -> EnterTransition.None togetherWith ExitTransition.None
                    targetState == Inner.NONE -> slideInHorizontally { -it / 3 } togetherWith slideOutHorizontally { it }
                    else -> slideInHorizontally { it } togetherWith slideOutHorizontally { -it / 3 }
                }
            },
            label = "sources sheet",
        ) { shows ->
            when (shows) {
                Inner.NONE -> Column(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val tabs = listOf(SourcesTab.FRAMES to R.string.sheet_frames, SourcesTab.RENDERS to R.string.sheet_renders)
                        SingleChoiceSegmentedButtonRow(Modifier.weight(1f)) {
                            tabs.forEachIndexed { index, (tab, label) ->
                                SegmentedButton(
                                    selected = page.tab == tab,
                                    onClick = { model.setPanel(page.copy(tab = tab)) },
                                    shape = SegmentedButtonDefaults.itemShape(index, tabs.size),
                                    icon = {},
                                ) {
                                    Text(stringResource(label), maxLines = 1)
                                }
                            }
                        }
                        if (page.tab == SourcesTab.FRAMES) {
                            AddMenu(model, pickers)
                            FramesMoreMenu(model)
                        }
                    }
                    when (page.tab) {
                        SourcesTab.FRAMES -> FramesList(model, pickers, commands = false)
                        SourcesTab.RENDERS -> RendersList(model)
                    }
                }
                Inner.RENDER_INFO, Inner.ADDING -> Column(Modifier.fillMaxWidth()) {
                    InnerPage(model, shows)
                }
            }
        }
    }
}

/**
 * The Frames page (landscape trailing column): a bar with Back, the
 * Frames | Renders switch and the frames' Add and More, over the list it
 * picks. Render Info and the Add Frames page push over it.
 */
@Composable
fun FramesPage(
    model: AppModel,
    page: Panel.Sources,
    pickers: FramePickers,
    insets: WindowInsets,
    modifier: Modifier = Modifier,
) {
    val inner = innerPage(model)
    var back by remember { mutableFloatStateOf(0f) }
    PredictiveBackHandler(enabled = inner == Inner.NONE) { progress ->
        try {
            progress.collect { back = it.progress }
            model.closeSources()
        } catch (e: CancellationException) {
            back = 0f
            throw e
        }
    }
    val reduced = rememberReducedMotion()
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
        AnimatedContent(
            inner,
            modifier.graphicsLayer { translationX = back * size.width * BACK_FOLLOWS },
            transitionSpec = {
                when {
                    reduced -> EnterTransition.None togetherWith ExitTransition.None
                    targetState == Inner.NONE -> slideInHorizontally { -it / 3 } togetherWith slideOutHorizontally { it }
                    else -> slideInHorizontally { it } togetherWith slideOutHorizontally { -it / 3 }
                }
            },
            label = "frames page",
        ) { shows ->
            when (shows) {
                Inner.NONE -> Column(Modifier.fillMaxSize()) {
                    PageBar(model, page, pickers, insets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal), Modifier.solid())
                    Column(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .solid()
                            .windowInsetsPadding(insets.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)),
                    ) {
                        when (page.tab) {
                            SourcesTab.FRAMES -> FramesList(model, pickers, commands = false)
                            SourcesTab.RENDERS -> RendersList(model)
                        }
                    }
                }
                Inner.RENDER_INFO, Inner.ADDING -> Column(Modifier.fillMaxSize().solid().windowInsetsPadding(insets)) {
                    InnerPage(model, shows)
                }
            }
        }
    }
}

/** Render Info and the Add Frames page, whose heads have their own way back. */
private enum class Inner { NONE, RENDER_INFO, ADDING }

private fun innerPage(model: AppModel): Inner = when {
    model.adding.showsPage -> Inner.ADDING
    model.renderInfoRender != null -> Inner.RENDER_INFO
    else -> Inner.NONE
}

/** `shows`, the render kept while Render Info slides away. */
@Composable
private fun InnerPage(model: AppModel, shows: Inner) {
    val info = model.renderInfoRender
    // Not state: only read here, while sliding away.
    val last = remember { arrayOfNulls<RenderInfo>(1) }
    if (info != null) last[0] = info
    when (shows) {
        Inner.ADDING -> AddFramesPage(model)
        Inner.RENDER_INFO -> (info ?: last[0])?.let { RenderInfoPage(model, it) }
        Inner.NONE -> Unit
    }
}

/** The page's background, which takes every touch so none reaches the photo under it. */
@Composable
private fun Modifier.solid(): Modifier =
    background(MaterialTheme.colorScheme.surface).pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }

/** Back, the Frames | Renders switch, and on the frames Add and More. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PageBar(model: AppModel, page: Panel.Sources, pickers: FramePickers, insets: WindowInsets, modifier: Modifier) {
    TopAppBar(
        title = {
            val tabs = listOf(SourcesTab.FRAMES to R.string.sheet_frames, SourcesTab.RENDERS to R.string.sheet_renders)
            SingleChoiceSegmentedButtonRow {
                tabs.forEachIndexed { index, (tab, label) ->
                    SegmentedButton(
                        selected = page.tab == tab,
                        onClick = { model.setPanel(page.copy(tab = tab)) },
                        shape = SegmentedButtonDefaults.itemShape(index, tabs.size),
                        icon = {},
                    ) {
                        Text(stringResource(label), maxLines = 1)
                    }
                }
            }
        },
        navigationIcon = {
            IconButton(onClick = { model.closeSources() }) {
                Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.sources_back))
            }
        },
        actions = {
            if (page.tab == SourcesTab.FRAMES) {
                AddMenu(model, pickers)
                FramesMoreMenu(model)
            }
        },
        windowInsets = insets,
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = modifier,
    )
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
        val info = model.renderInfoRender
        when {
            tab == SourcesTab.RENDERS && info != null -> RenderInfoPage(model, info)
            tab == SourcesTab.FRAMES && model.adding.showsPage -> AddFramesPage(model)
            else -> {
                KitTabs(
                    listOf(
                        KitTab(SourcesTab.FRAMES, stringResource(R.string.sheet_frames)),
                        KitTab(SourcesTab.RENDERS, stringResource(R.string.sheet_renders)),
                    ),
                    selection = tab,
                    onSelect = { model.setSidebar(Sidebar.Shown(it)) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Kit.pad).padding(bottom = Kit.gap),
                )
                when (tab) {
                    SourcesTab.FRAMES -> FramesList(model, pickers)
                    SourcesTab.RENDERS -> RendersList(model)
                }
            }
        }
    }
}

/** How far the page follows the system Back's swipe, as a share of its width. */
private const val BACK_FOLLOWS = 0.3f
