package com.deptheos.app.ui.workspace

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.mandatorySystemGestures
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.PaintCanvasState
import com.deptheos.app.model.Panel
import com.deptheos.app.model.PickedInto
import com.deptheos.app.model.RenderMode
import com.deptheos.app.model.WorkTab
import com.deptheos.app.model.blockedText
import com.deptheos.app.model.canSelect
import com.deptheos.app.model.goBack
import com.deptheos.app.model.selectTab
import com.deptheos.app.model.sidebarTab
import com.deptheos.app.model.workTab
import com.deptheos.app.ui.DeletedNotice
import com.deptheos.app.ui.DeptheosDarkTheme
import com.deptheos.app.ui.FramePickers
import com.deptheos.app.ui.HudBackground
import com.deptheos.app.ui.HudBorder
import com.deptheos.app.ui.HudText
import com.deptheos.app.ui.SheetPresentations
import com.deptheos.app.ui.SourcesSheet
import com.deptheos.app.ui.SourcesSidebar
import com.deptheos.app.ui.StackNotice
import com.deptheos.app.ui.ViewerBackground
import com.deptheos.app.ui.adjust.AdjustHistogram
import com.deptheos.app.ui.adjust.AdjustNotices
import com.deptheos.app.ui.adjust.AdjustPanel
import com.deptheos.app.ui.adjust.AdjustPhoto
import com.deptheos.app.ui.adjust.BeforeButton
import com.deptheos.app.ui.kit.Kit
import com.deptheos.app.ui.kit.KitPill
import com.deptheos.app.ui.kit.KitTab
import com.deptheos.app.ui.kit.KitTabs
import com.deptheos.app.ui.kit.kitPanel
import com.deptheos.app.ui.kit.rememberReducedMotion
import com.deptheos.app.ui.rememberFramePickers
import com.deptheos.app.ui.retouch.RetouchNotices
import com.deptheos.app.ui.retouch.RetouchPanel
import com.deptheos.app.ui.retouch.RetouchPhoto
import com.deptheos.app.ui.viewer.ViewPanel
import com.deptheos.app.ui.viewer.Viewer
import kotlinx.coroutines.delay
import uniffi.deptheos_ffi.AdjustPhase
import uniffi.deptheos_ffi.Tool

/**
 * The workspace: one stack's photo full bleed on dark behind floating
 * chrome (ADR-163), as iOS's. The bar over the photo's top
 * (`WorkspaceBar`) and the tray at its foot: a panel for the tab chosen
 * over the tabs Stack, View, Retouch and Adjust (`AppModel.workTab`).
 * The panel folds to the tabs, and a tap on the photo hides everything
 * (`Panel`). On a phone held sideways the panel and tabs are a column
 * beside the full-height photo; in a window with room, the frames and
 * renders are a side bar, else a sheet. The shape is the window's, not
 * what the keyboard leaves, so typing a value never moves anything.
 */
@Composable
fun Workspace(model: AppModel) {
    BackHandler { model.goBack() }
    // Composed while the workspace is, so a picker's result lands whatever the panels did meanwhile.
    val pickers = rememberFramePickers(model, PickedInto.STACK_ON_SCREEN)
    val toast = remember { Toast() }
    val choices = rememberPanelChoices()
    var previewing by remember { mutableStateOf(false) }
    DeptheosDarkTheme {
        val shape = rememberShape()
        LaunchedEffect(shape.roomy) { model.windowChanged(shape.roomy) }
        val controls = model.panel.controls
        val side = model.sidebarTab
        Row(Modifier.fillMaxSize().background(ViewerBackground)) {
            if (controls && side != null) SourcesSidebar(model, side, pickers, Modifier.width(SIDEBAR).fillMaxHeight())
            PhotoArea(model, shape, pickers, choices, toast, previewing, { previewing = it }, Modifier.weight(1f).fillMaxHeight())
            if (shape.short && controls) SideColumn(model, shape, pickers, choices, toast) { previewing = it }
        }
        SystemBars(shown = controls)
        if (!shape.roomy) SourcesSheet(model, pickers)
        if (model.panel !is Panel.Sources) SheetPresentations(model)
    }
}

/** The window as the workspace lays it out: a phone held sideways (`short`), or room for a side bar. */
internal class Shape(val width: Dp, val height: Dp) {
    val short: Boolean get() = width > height && height < SHORT
    val roomy: Boolean get() = width >= ROOMY && !short
}

/** From the window's size, which the keyboard doesn't change. */
@Composable
private fun rememberShape(): Shape {
    val size = LocalWindowInfo.current.containerSize
    val density = LocalDensity.current
    return remember(size, density) { with(density) { Shape(size.width.toDp(), size.height.toDp()) } }
}

/** What the chrome stays clear of: the system bars and the cutout, never the keyboard. */
internal val ChromeInsets: WindowInsets
    @Composable get() = WindowInsets.systemBars.union(WindowInsets.displayCutout)

/**
 * The photo as the mode shows it, with what floats over it. `clear` is
 * what the bar and the tray cover, measured while they show, so hiding
 * them doesn't refit the photo; zoomed in, it drags clear of them.
 */
@Composable
private fun PhotoArea(
    model: AppModel,
    shape: Shape,
    pickers: FramePickers,
    choices: PanelChoices,
    toast: Toast,
    previewing: Boolean,
    onPreviewBrush: (Boolean) -> Unit,
    modifier: Modifier,
) {
    val controls = model.panel.controls
    var bar by remember { mutableIntStateOf(0) }
    var tray by remember { mutableIntStateOf(0) }
    var before by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val sides = ChromeInsets.only(WindowInsetsSides.Horizontal).asPaddingValues()
    val foot = ChromeInsets.only(WindowInsetsSides.Bottom).asPaddingValues().calculateBottomPadding()
    // The home swipe's strip, which stays with the bars hidden.
    val swipe = WindowInsets.mandatorySystemGestures.only(WindowInsetsSides.Bottom).asPaddingValues().calculateBottomPadding()
    val beside = model.sidebarTab != null
    val barHeight = with(density) { bar.toDp() }
    val trayHeight = if (shape.short) foot else with(density) { tray.toDp() }
    // Crop's handles stay clear of the screen's edges, where a swipe is the system's.
    val cropping = model.mode is RenderMode.Adjusting && model.viewer.adjustView?.tool is Tool.Crop
    val gestures = WindowInsets.systemGestures.only(WindowInsetsSides.Horizontal).asPaddingValues()
    fun side(chrome: Dp, gesture: Dp, atScreenEdge: Boolean): Dp = when {
        !cropping -> if (atScreenEdge) chrome else 0.dp
        atScreenEdge -> maxOf(chrome, gesture) + CROP_EDGE
        else -> CROP_EDGE
    }
    // Adjust's Before keeps clear of the photo: in a gutter beside it held sideways or in a wide window, where the photo
    // is held by its height, else in room above it.
    val adjusting = model.mode is RenderMode.Adjusting
    val gutter = if (adjusting && (shape.short || shape.roomy)) with(density) { before.width.toDp() } else 0.dp
    val headroom = if (adjusting && gutter == 0.dp) with(density) { before.height.toDp() } else 0.dp
    val clear = PaddingValues(
        start = side(sides.calculateStartPadding(direction), gestures.calculateStartPadding(direction), !beside),
        top = barHeight + headroom,
        end = side(sides.calculateEndPadding(direction), gestures.calculateEndPadding(direction), !shape.short) + gutter,
        bottom = trayHeight + if (cropping && shape.short) CROP_EDGE else 0.dp,
    )
    Box(modifier) {
        when (val mode = model.mode) {
            RenderMode.Viewing -> Box(
                Modifier
                    .fillMaxSize()
                    .clickable(remember { MutableInteractionSource() }, indication = null) { model.toggleControls() },
            ) {
                Viewer(model, clear, labels = controls)
            }
            is RenderMode.Retouching -> RetouchPhoto(model, mode.open, clear, previewing)
            is RenderMode.Adjusting -> AdjustPhoto(model, Modifier.fillMaxSize(), clear) { model.toggleControls() }
        }
        if (model.mode is RenderMode.Adjusting) AdjustOverlays(model, controls, gutter, Modifier.padding(top = barHeight)) { before = it }
        if (controls) {
            WorkspaceBar(model, shape, toast, Modifier.align(Alignment.TopStart).fillMaxWidth().onSizeChanged { bar = it.height })
        }
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = (if (controls) trayHeight else maxOf(foot, swipe)) + 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ToastPill(toast)
            if (controls && model.panel == Panel.Folded) OpeningPill(model)
            when (val mode = model.mode) {
                RenderMode.Viewing -> if (controls && model.running.stack == null) StackNotice(model)
                is RenderMode.Retouching -> RetouchNotices(model, mode.open)
                is RenderMode.Adjusting -> Unit
            }
            if (model.panel !is Panel.Sources) DeletedNotice(model)
            if (!controls) KitPill(stringResource(R.string.workspace_show_controls), onClick = { model.showControls() }, icon = R.drawable.ic_visibility)
        }
        if (controls && !shape.short) {
            Tray(
                model,
                shape,
                pickers,
                choices,
                toast,
                onPreviewBrush,
                Modifier.align(Alignment.BottomCenter).onSizeChanged { tray = it.height },
            )
        }
    }
}

/**
 * Over Adjust's photo, under the bar: Before at the top-trailing corner,
 * in `gutter` beside the photo or the room above it that its size
 * (`onBefore`) reserves, with the histogram under it; Before's label
 * while held, and the session's notices.
 */
@Composable
private fun AdjustOverlays(model: AppModel, controls: Boolean, gutter: Dp, modifier: Modifier, onBefore: (IntSize) -> Unit) {
    val adjust = model.adjust
    val view = model.viewer.adjustView
    val holding = view?.before == true
    val end = ChromeInsets.only(WindowInsetsSides.End).asPaddingValues().calculateEndPadding(LocalLayoutDirection.current)
    // Before's size with the room around it.
    val gap = with(LocalDensity.current) { (BEFORE_MARGIN * 2).roundToPx() }
    Box(modifier.fillMaxSize()) {
        if (controls) {
            Column(
                Modifier.align(Alignment.TopEnd).padding(top = BEFORE_MARGIN, end = BEFORE_MARGIN + end),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BeforeButton(model, enabled = adjust.status?.phase == AdjustPhase.Ready, Modifier.onSizeChanged { onBefore(IntSize(it.width + gap, it.height + gap)) })
                if (adjust.histogramShown && view?.tool !is Tool.Crop && !holding) {
                    adjust.open?.histogram?.let { AdjustHistogram(model, it, Modifier.size(132.dp, 48.dp)) }
                }
            }
        }
        if (holding) {
            Surface(
                shape = CircleShape,
                color = HudBackground,
                contentColor = HudText,
                border = androidx.compose.foundation.BorderStroke(1.dp, HudBorder),
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 12.dp, end = gutter),
            ) {
                Text(stringResource(R.string.adjust_before), Modifier.padding(horizontal = 10.dp, vertical = 5.dp), style = MaterialTheme.typography.labelMedium)
            }
        }
        AdjustNotices(model, Modifier.align(Alignment.TopCenter).padding(top = 56.dp, start = 12.dp, end = 12.dp + gutter))
    }
}

/**
 * The tray at the photo's foot, no wider than 560 dp: the panel with its
 * grabber, which a tap or a swipe down folds, over the tabs.
 */
@Composable
private fun Tray(
    model: AppModel,
    shape: Shape,
    pickers: FramePickers,
    choices: PanelChoices,
    toast: Toast,
    onPreviewBrush: (Boolean) -> Unit,
    modifier: Modifier,
) {
    val reduced = rememberReducedMotion()
    Column(
        modifier
            .fillMaxWidth()
            .windowInsetsPadding(ChromeInsets.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
            .padding(horizontal = Kit.gap)
            .padding(bottom = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Kit.gap),
    ) {
        AnimatedVisibility(
            model.panel != Panel.Folded,
            enter = if (reduced) EnterTransition.None else expandVertically(expandFrom = Alignment.Bottom) + fadeIn(),
            exit = if (reduced) ExitTransition.None else shrinkVertically(shrinkTowards = Alignment.Bottom) + fadeOut(),
        ) {
            Box(Modifier.widthIn(max = Kit.panelMaxWidth).fillMaxWidth().kitPanel()) {
                Column {
                    Grabber(model)
                    Box(
                        Modifier
                            .heightIn(max = shape.height * PANEL_SHARE)
                            .verticalScroll(rememberScrollState())
                            .padding(start = Kit.pad, end = Kit.pad, bottom = Kit.pad),
                    ) {
                        ToolPanel(model, pickers, choices, short = false, onPreviewBrush)
                    }
                }
            }
        }
        WorkTabs(model, toast, collapsible = true, Modifier.widthIn(max = Kit.panelMaxWidth).fillMaxWidth())
    }
}

/** A phone held sideways: the panel scrolling above the tabs, in a column beside the photo. */
@Composable
private fun SideColumn(model: AppModel, shape: Shape, pickers: FramePickers, choices: PanelChoices, toast: Toast, onPreviewBrush: (Boolean) -> Unit) {
    val width = (shape.width * 0.4f).coerceIn(280.dp, 330.dp)
    Column(
        Modifier
            .width(width)
            .fillMaxHeight()
            .windowInsetsPadding(ChromeInsets.only(WindowInsetsSides.End + WindowInsetsSides.Vertical))
            .padding(top = 6.dp, bottom = 6.dp, end = Kit.gap),
        verticalArrangement = Arrangement.spacedBy(Kit.gap),
    ) {
        Box(Modifier.weight(1f).fillMaxWidth().kitPanel()) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(Kit.pad)) {
                ToolPanel(model, pickers, choices, short = true, onPreviewBrush)
            }
        }
        WorkTabs(model, toast, collapsible = false, Modifier.fillMaxWidth())
    }
}

/** The chosen tab's panel, what it shows held in `choices`. */
@Composable
private fun ToolPanel(model: AppModel, pickers: FramePickers, choices: PanelChoices, short: Boolean, onPreviewBrush: (Boolean) -> Unit) {
    val mode = model.mode
    when (model.workTab) {
        WorkTab.STACK -> StackPanel(model, pickers, short, choices)
        WorkTab.VIEW -> ViewPanel(model, short)
        WorkTab.RETOUCH -> (mode as? RenderMode.Retouching)?.let {
            RetouchPanel(model, it.open, short, choices.retouchSetting, { to -> choices.retouchSetting = to }, onPreviewBrush)
        }
        WorkTab.ADJUST -> AdjustPanel(model, short, choices)
    }
}

/** The panel's grabber: a tap or a swipe down folds it. */
@Composable
private fun Grabber(model: AppModel) {
    val label = stringResource(R.string.workspace_fold_panel)
    val threshold = with(LocalDensity.current) { 24.dp.toPx() }
    var dragged by remember { mutableFloatStateOf(0f) }
    Box(
        Modifier
            .fillMaxWidth()
            .height(28.dp)
            .pointerInput(Unit) {
                detectVerticalDragGestures(
                    onDragStart = { dragged = 0f },
                    onDragEnd = { if (dragged > threshold) model.toggleTray() },
                ) { change, dy ->
                    change.consume()
                    dragged += dy
                }
            }
            .clickable(onClickLabel = label, role = Role.Button) { model.toggleTray() },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(34.dp, 4.dp).background(Color.White.copy(alpha = 0.28f), CircleShape))
    }
}

/**
 * Stack, View, Retouch and Adjust. In the tray the chosen one carries a
 * chevron, and a tap on it folds or opens the panel; one that can't be
 * chosen yet says why.
 */
@Composable
private fun WorkTabs(model: AppModel, toast: Toast, collapsible: Boolean, modifier: Modifier) {
    BoxWithConstraints(modifier) {
        val icons = maxWidth >= ICONS_FROM
        val tabs = listOf(
            Triple(WorkTab.STACK, R.string.stack, R.drawable.ic_layers),
            Triple(WorkTab.VIEW, R.string.viewer_view, R.drawable.ic_view_split),
            Triple(WorkTab.RETOUCH, R.string.retouch, R.drawable.ic_brush),
            Triple(WorkTab.ADJUST, R.string.adjust_button, R.drawable.ic_adjust),
        )
        KitTabs(
            tabs.map { (tab, title, icon) -> KitTab(tab, stringResource(title), icon.takeIf { icons }, enabled = model.canSelect(tab)) },
            selection = model.workTab,
            onSelect = { model.selectTab(it) },
            modifier = Modifier.fillMaxWidth(),
            collapsible = collapsible,
            collapsed = model.panel == Panel.Folded,
            onReselect = { if (collapsible) model.toggleTray() },
            onBlocked = { toast.say(model.blockedText(it)) },
        )
    }
}

/** A line over the photo for a moment, read out by TalkBack: Undo's and Redo's, and why a tab can't be chosen. */
@Stable
internal class Toast {
    var text by mutableStateOf<String?>(null)
        private set
    var serial by mutableIntStateOf(0)
        private set

    fun say(words: String) {
        text = words
        serial++
    }

    fun clear(at: Int) {
        if (serial == at) text = null
    }
}

@Composable
private fun ToastPill(toast: Toast) {
    val text = toast.text ?: return
    val at = toast.serial
    LaunchedEffect(at) {
        delay(TOAST_MS)
        toast.clear(at)
    }
    HudLine(text)
}

/** Retouch or Adjust opening, said over the tabs while the panel that says so is folded. */
@Composable
private fun OpeningPill(model: AppModel) {
    val opening = when (val mode = model.mode) {
        is RenderMode.Retouching -> if (mode.open.canvas is PaintCanvasState.Opening) R.string.retouch_opening else null
        is RenderMode.Adjusting -> when (mode.open.status?.phase) {
            null, AdjustPhase.Opening -> R.string.adjust_opening
            else -> null
        }
        RenderMode.Viewing -> null
    } ?: return
    HudLine(stringResource(opening))
}

/** A line in a pill over the photo, read out by TalkBack. */
@Composable
private fun HudLine(text: String) {
    Box(
        Modifier
            .padding(horizontal = 24.dp)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .background(HudBackground, CircleShape)
            .border(1.dp, HudBorder, CircleShape)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            color = HudText,
            textAlign = TextAlign.Center,
        )
    }
}

/** The status and navigation bars, hidden with the controls; a swipe from an edge shows them a while. */
@Composable
private fun SystemBars(shown: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, shown) {
        val window = view.context.activity()?.window
        val bars = window?.let { WindowCompat.getInsetsController(it, view) }
        if (bars != null) {
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (shown) bars.show(WindowInsetsCompat.Type.systemBars()) else bars.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose { bars?.show(WindowInsetsCompat.Type.systemBars()) }
    }
}

private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

/** Wider than tall and less than this tall: a phone held sideways. */
private val SHORT = 560.dp
/** At least this wide, and not short: room for the side bar. */
private val ROOMY = 840.dp
private val SIDEBAR = 300.dp
private val BEFORE_MARGIN = 12.dp
/** Crop's handles this far inside the photo's sides, past the edges' Back swipe. */
private val CROP_EDGE = 20.dp
/** At least this wide, the tabs show their icons. */
private val ICONS_FROM = 480.dp
/** The most of the window's height the tray's panel takes before it scrolls. */
private const val PANEL_SHARE = 0.45f
private const val TOAST_MS = 1_600L
