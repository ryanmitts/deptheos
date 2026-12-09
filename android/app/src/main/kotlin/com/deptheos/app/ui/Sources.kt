package com.deptheos.app.ui

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.Panel
import com.deptheos.app.model.Sidebar
import com.deptheos.app.model.SourcesTab
import com.deptheos.app.model.editedBaseLine
import com.deptheos.app.model.hasPairs
import com.deptheos.app.model.orderWarning
import com.deptheos.app.model.renderInfoRender
import com.deptheos.app.model.shownFrame
import com.deptheos.app.model.stackRenders
import com.deptheos.app.ui.kit.rememberReducedMotion
import kotlin.coroutines.cancellation.CancellationException
import uniffi.deptheos_ffi.RenderInfo

/**
 * Unified Renders-over-Frames list inside the portrait non-modal sheet:
 * a compact header with Sources, Add, More and Close over one scrollable
 * list of renders followed by frames, or Render Info / Add Frames when pushed.
 */
@Composable
fun SourcesSheetContent(
    model: AppModel,
    page: Panel.Sources,
    pickers: FramePickers,
    onPick: () -> Unit,
    onClose: () -> Unit,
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
                Inner.NONE -> Column(Modifier.fillMaxSize()) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(R.string.sources_title),
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        )
                        AddMenu(model, pickers)
                        FramesMoreMenu(model)
                        IconButton(onClick = onClose, enabled = !model.adding.showsPage) {
                            Icon(painterResource(R.drawable.ic_close), stringResource(R.string.workspace_close))
                        }
                    }
                    UnifiedSourcesList(model, pickers, initialFocus = page.tab, onPick = onPick, modifier = Modifier.weight(1f))
                }
                Inner.RENDER_INFO, Inner.ADDING -> Column(Modifier.fillMaxSize()) {
                    InnerPage(model, shows)
                }
            }
        }
    }
}

/**
 * The landscape trailing Sources column: a bar with Back, Sources, Add and
 * More over the unified renders-and-frames list. Render Info and Add Frames
 * push over it.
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
                    PageBar(model, pickers, insets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal), Modifier.solid())
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .solid()
                            .windowInsetsPadding(insets.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)),
                    ) {
                        UnifiedSourcesList(model, pickers, initialFocus = page.tab, modifier = Modifier.fillMaxSize())
                    }
                }
                Inner.RENDER_INFO, Inner.ADDING -> Column(Modifier.fillMaxSize().solid().windowInsetsPadding(insets)) {
                    InnerPage(model, shows)
                }
            }
        }
    }
}

/**
 * Wide-tablet leading Sources sidebar (300 dp), overlaid over the leading
 * edge of the workspace with fit insets so toggling it never resizes the
 * photo pane.
 */
@Composable
fun SourcesSidebar(model: AppModel, tab: SourcesTab, pickers: FramePickers, modifier: Modifier) {
    val insets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    val inner = innerPage(model)
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
        Column(
            modifier
                .background(HudBackground)
                .border(1.dp, HudBorder)
                .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }
                .windowInsetsPadding(insets.only(WindowInsetsSides.Start + WindowInsetsSides.Vertical))
                .padding(top = 8.dp),
        ) {
            when (inner) {
                Inner.RENDER_INFO, Inner.ADDING -> InnerPage(model, inner)
                Inner.NONE -> {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(R.string.sources_title),
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        )
                        AddMenu(model, pickers)
                        FramesMoreMenu(model)
                        IconButton(onClick = { model.setSidebar(Sidebar.Hidden) }) {
                            Icon(painterResource(R.drawable.ic_close), stringResource(R.string.workspace_close))
                        }
                    }
                    UnifiedSourcesList(model, pickers, initialFocus = tab, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

/**
 * Renders over Frames in one unified scrollable list, matching iOS.
 * Opening with `initialFocus == SourcesTab.FRAMES` scrolls smoothly to the
 * frames section (or the currently shown frame).
 */
@Composable
private fun UnifiedSourcesList(
    model: AppModel,
    pickers: FramePickers,
    initialFocus: SourcesTab,
    modifier: Modifier = Modifier,
    onPick: () -> Unit = {},
) {
    val words = model.words
    val renders = model.stackRenders.asReversed()
    val edits = model.editedBaseLine
    val rows = model.rows
    val locate = rememberLocate(model)
    val list = rememberLazyListState()
    val added = model.frames.addedToExisting != null || model.frames.splitting.offer != null
    val missing = model.frames.missing
    val missingShown = missing.isNotEmpty() && model.frames.offlinePlace == null
    val warning = model.orderWarning
    val pairs = model.hasPairs

    LaunchedEffect(initialFocus) {
        if (initialFocus == SourcesTab.FRAMES) {
            val renderItems = if (renders.isNotEmpty()) 1 + renders.size + 1 else 0
            val banners = listOf(added, missingShown, warning != null, pairs).count { it }
            val at = rows.indexOfFirst { it.file == model.shownFrame }.coerceAtLeast(0)
            val target = if (at > 0) renderItems + 1 + banners + (at - 2).coerceAtLeast(0) else renderItems
            if (target > 0) list.scrollToItem(target)
        }
    }

    Box(modifier.fillMaxWidth()) {
        LazyColumn(
            Modifier.fillMaxSize(),
            state = list,
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            if (renders.isNotEmpty() && words != null) {
                item(key = "renders-header") {
                    SectionBar(
                        title = stringResource(R.string.sheet_renders),
                        detail = pluralStringResource(R.plurals.renders_count, renders.size, renders.size),
                    )
                }
                items(renders, key = { "render-${it.id}" }) { render ->
                    RenderRow(
                        model = model,
                        words = words,
                        render = render,
                        edits = edits.takeIf { render.id == model.working.base },
                        onPick = onPick,
                    )
                }
                item(key = "sources-divider") {
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                }
            }
            item(key = "frames-header") {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .heightIn(min = 36.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        stringResource(R.string.sheet_frames),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    if (rows.isNotEmpty()) {
                        Text(
                            pluralStringResource(R.plurals.frames_head_included, rows.size, rows.count { it.included }, rows.size),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                        StorageBadge(model)
                    }
                }
            }
            if (rows.isEmpty() && !model.adding.inList) {
                item(key = "empty-frames") { EmptyFrames(model, pickers) }
            } else {
                if (added) item(key = "added") { AddedBanner(model) }
                if (missingShown) item(key = "missing") { MissingBanner(model, missing.size, locate) }
                if (warning != null) item(key = "order") { OrderBanner(model, warning) }
                if (pairs) item(key = "pairs") { PairsSwitch(model) }
                itemsIndexed(rows, key = { _, row -> "frame-${row.file}" }) { index, row ->
                    FrameRow(model, index + 1, row, onPick = onPick)
                }
                if (model.adding.inList) item(key = "reading") { ReadingRow() }
            }
        }
        DeletedNotice(model, Modifier.align(Alignment.TopCenter), edge = Alignment.Top)
    }
}

@Composable
private fun SectionBar(title: String, detail: String) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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

/** Back, Sources title, and Add and More. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PageBar(model: AppModel, pickers: FramePickers, insets: WindowInsets, modifier: Modifier) {
    TopAppBar(
        title = { Text(stringResource(R.string.sources_title)) },
        navigationIcon = {
            IconButton(onClick = { model.closeSources() }) {
                Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.sources_back))
            }
        },
        actions = {
            AddMenu(model, pickers)
            FramesMoreMenu(model)
        },
        windowInsets = insets,
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = modifier,
    )
}

/** How far the page follows the system Back's swipe, as a share of its width. */
private const val BACK_FOLLOWS = 0.3f
