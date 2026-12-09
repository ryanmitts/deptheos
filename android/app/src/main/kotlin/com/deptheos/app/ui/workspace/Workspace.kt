package com.deptheos.app.ui.workspace

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.PredictiveBackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalFloatingToolbar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.Panel
import com.deptheos.app.model.PickedInto
import com.deptheos.app.model.Presented
import com.deptheos.app.model.RenderMode
import com.deptheos.app.model.Sidebar
import com.deptheos.app.model.SourcesTab
import com.deptheos.app.model.WorkTab
import com.deptheos.app.model.blockedText
import com.deptheos.app.model.canSelect
import com.deptheos.app.model.goBack
import com.deptheos.app.model.renderInfoRender
import com.deptheos.app.model.selectTab
import com.deptheos.app.model.showSources
import com.deptheos.app.model.sidebarTab
import com.deptheos.app.model.stackRenders
import com.deptheos.app.model.workTab
import com.deptheos.app.ui.DeletedNotice
import com.deptheos.app.ui.DeptheosDarkTheme
import com.deptheos.app.ui.FramePickers
import com.deptheos.app.ui.FramesPage
import com.deptheos.app.ui.HudBackground
import com.deptheos.app.ui.HudBorder
import com.deptheos.app.ui.HudText
import com.deptheos.app.ui.SheetPresentations
import com.deptheos.app.ui.SourcesSheetContent
import com.deptheos.app.ui.SourcesSidebar
import com.deptheos.app.ui.StackNotice
import com.deptheos.app.ui.ViewerBackground
import com.deptheos.app.ui.adjust.AdjustHistogram
import com.deptheos.app.ui.adjust.AdjustNotices
import com.deptheos.app.ui.adjust.AdjustPanel
import com.deptheos.app.ui.adjust.AdjustPhoto
import com.deptheos.app.ui.adjust.BeforeButton
import com.deptheos.app.ui.kit.Kit
import com.deptheos.app.ui.kit.KitIconButton
import com.deptheos.app.ui.kit.KitPill
import com.deptheos.app.ui.kit.rememberReducedMotion
import com.deptheos.app.ui.rememberFramePickers
import com.deptheos.app.ui.retouch.RetouchNotices
import com.deptheos.app.ui.retouch.RetouchPanel
import com.deptheos.app.ui.retouch.RetouchPhoto
import com.deptheos.app.ui.viewer.LocalKeepFitInsets
import com.deptheos.app.ui.viewer.ViewOptionsButton
import com.deptheos.app.ui.viewer.Viewer
import com.deptheos.app.ui.viewer.ViewerFocusPill
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.delay
import uniffi.deptheos_ffi.AdjustPhase
import uniffi.deptheos_ffi.Tool

/**
 * The workspace: one stack's photo full bleed on dark behind floating
 * chrome (ADR-163). In the Viewing Stage, the bottom dock has Sources on
 * the left, a Material 3 Expressive floating toolbar (`Stack · Retouch ·
 * Adjust`) in the center, and View/Compare on the right, with a centered
 * Focus Rail capsule above it. Opening a tool hides the outer dock and
 * opens an honest non-modal resizable sheet (portrait) or trailing
 * inspector column (landscape and wide tablets); Retouch opens a compact
 * floating brush bar. Wide tablets overlay a leading 300 dp Sources
 * sidebar with fit insets rather than resizing the photo pane.
 */
@Composable
fun Workspace(model: AppModel) {
    var backProgress by remember { mutableFloatStateOf(0f) }
    PredictiveBackHandler { progress ->
        try {
            progress.collect { backProgress = it.progress }
            backProgress = 0f
            model.goBack()
        } catch (e: CancellationException) {
            backProgress = 0f
            throw e
        }
    }
    // Composed while the workspace is, so a picker's result lands whatever the panels did meanwhile.
    val pickers = rememberFramePickers(model, PickedInto.STACK_ON_SCREEN)
    val toast = remember { Toast() }
    val choices = rememberPanelChoices()
    var previewing by remember { mutableStateOf(false) }
    val reduced = rememberReducedMotion()
    DeptheosDarkTheme {
        val shape = rememberShape()
        LaunchedEffect(shape.roomy, shape.short) { model.windowChanged(shape.roomy, shape.short) }
        val controls = model.panel.controls
        Box(
            Modifier
                .fillMaxSize()
                .background(ViewerBackground)
                .graphicsLayer {
                    val scale = 1f - backProgress * 0.03f
                    scaleX = scale
                    scaleY = scale
                    translationX = backProgress * size.width * 0.06f
                },
        ) {
            PhotoArea(model, shape, pickers, choices, toast, previewing, { previewing = it }, Modifier.fillMaxSize())
            // Wide tablet leading sidebar overlaid over the photo so PhotoArea never resizes.
            val side = model.sidebarTab
            AnimatedVisibility(
                visible = controls && side != null,
                modifier = Modifier.align(Alignment.CenterStart),
                enter = if (reduced) EnterTransition.None else slideInHorizontally { -it } + fadeIn(),
                exit = if (reduced) ExitTransition.None else slideOutHorizontally { -it } + fadeOut(),
            ) {
                side?.let { SourcesSidebar(model, it, pickers, Modifier.width(SIDEBAR).fillMaxHeight()) }
            }
        }
        SystemBars(shown = controls)
        SheetPresentations(model)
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
 * The photo as the mode shows it, with what floats over it. `clear` fits
 * a fitted photo cleanly into the unobstructed region (Photomator rule),
 * while a zoomed photo stays decoupled from `clear` and never shifts or
 * rescales when tools, sheets or sidebars open or close.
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
    val reduced = rememberReducedMotion()
    var barPx by remember { mutableIntStateOf(0) }
    var dockPx by remember { mutableIntStateOf(0) }
    var pillPx by remember { mutableIntStateOf(0) }
    var retouchPx by remember { mutableIntStateOf(0) }
    var beforeSize by remember { mutableStateOf(IntSize.Zero) }
    var sourcesDetent by remember { mutableStateOf(SheetDetent.HALF) }
    var stackDetent by remember { mutableStateOf(SheetDetent.HALF) }
    var adjustDetent by remember { mutableStateOf(SheetDetent.HALF) }

    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val sides = ChromeInsets.only(WindowInsetsSides.Horizontal).asPaddingValues()
    val topInset = ChromeInsets.only(WindowInsetsSides.Top).asPaddingValues().calculateTopPadding()
    val foot = ChromeInsets.only(WindowInsetsSides.Bottom).asPaddingValues().calculateBottomPadding()
    // The home swipe's strip, which stays with the bars hidden.
    val swipe = WindowInsets.mandatorySystemGestures.only(WindowInsetsSides.Bottom).asPaddingValues().calculateBottomPadding()

    val page = model.panel as? Panel.Sources
    val tool = model.workTab
    val sidebarShown = controls && model.sidebarTab != null
    val portraitPhone = !shape.short && !shape.roomy
    val sideInspector = (shape.short || shape.roomy) && (tool == WorkTab.STACK || tool == WorkTab.ADJUST) && page == null
    val landscapeSources = shape.short && page != null
    val portraitSources = portraitPhone && page != null
    val portraitStack = portraitPhone && tool == WorkTab.STACK && page == null
    val portraitAdjust = portraitPhone && tool == WorkTab.ADJUST && page == null
    val retouchOpen = tool == WorkTab.RETOUCH && page == null
    val viewingStage = tool == null && page == null

    // Reset portrait sheet detents cleanly on open and sync Stack's More Settings.
    LaunchedEffect(page != null) { if (page != null) sourcesDetent = SheetDetent.HALF }
    LaunchedEffect(portraitStack) {
        if (portraitStack) stackDetent = if (choices.stackMore) SheetDetent.FULL else SheetDetent.HALF
    }
    LaunchedEffect(portraitAdjust) { if (portraitAdjust) adjustDetent = SheetDetent.HALF }
    val sourcesNeedsFull = model.adding.showsPage || model.renderInfoRender != null
    LaunchedEffect(sourcesNeedsFull) { if (sourcesNeedsFull && portraitSources) sourcesDetent = SheetDetent.FULL }

    val inspectorWidth = if (shape.roomy) WIDE_INSPECTOR else (shape.width * 0.4f).coerceIn(280.dp, 320.dp)
    val sourcesColumnWidth = (shape.width * 0.42f).coerceIn(320.dp, 400.dp)
    // A full sheet stops under the bar, which stays whole and usable above it.
    val barBottom = with(density) { barPx.toDp() }.takeIf { it > 0.dp } ?: (topInset + 16.dp)
    val sheetFullHeight = (shape.height - barBottom).coerceAtLeast(320.dp)
    val sourcesHalfHeight = (shape.height * 0.48f).coerceIn(280.dp, 460.dp)
    val stackCompactHeight = if (model.running.stack != null || model.running.batch != null) {
        196.dp + foot
    } else {
        312.dp + foot
    }
    val cropping = model.mode is RenderMode.Adjusting && model.viewer.adjustView?.tool is Tool.Crop
    // Cropping, the half sheet shows the whole deck down to Reset Crop.
    val adjustHalfHeight = if (cropping) (356.dp + foot).coerceAtMost(sheetFullHeight) else (shape.height * 0.42f).coerceIn(290.dp, 420.dp)

    val barHeight = if (landscapeSources) topInset else with(density) { barPx.toDp() }
    // The Export sheet, modal over the workspace: the photo fits above it upright.
    val exportTop = (model.presented as? Presented.Export)?.sheet?.top?.takeIf { !shape.short }
    val windowHeight = LocalWindowInfo.current.containerSize.height
    val targetBottomChrome: Dp = when {
        exportTop != null -> with(density) { (windowHeight - exportTop).coerceAtLeast(0f).toDp() }
        !controls -> foot
        portraitSources -> if (sourcesDetent == SheetDetent.HALF) sourcesHalfHeight else foot
        portraitStack -> if (stackDetent == SheetDetent.HALF) stackCompactHeight else foot
        portraitAdjust -> if (adjustDetent == SheetDetent.HALF) adjustHalfHeight else foot
        retouchOpen -> maxOf(with(density) { retouchPx.toDp() }, foot)
        viewingStage && !shape.short -> with(density) { dockPx.toDp() }
        // Sideways, the photo stops above the focus rail's pill.
        viewingStage -> maxOf(with(density) { pillPx.toDp() } + 8.dp, foot)
        else -> foot
    }
    val targetTrailingColumn: Dp = when {
        !controls -> 0.dp
        landscapeSources -> sourcesColumnWidth
        sideInspector -> inspectorWidth
        shape.short && viewingStage -> RAIL_WIDTH
        else -> 0.dp
    }
    val targetStartInset: Dp = if (sidebarShown) SIDEBAR else 0.dp

    val insetSpec = spring<Dp>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)
    val animatedBottom by if (reduced) remember(targetBottomChrome) { mutableStateOf(targetBottomChrome) } else {
        animateDpAsState(targetBottomChrome, insetSpec, label = "clearBottom")
    }
    val animatedTrailing by if (reduced) remember(targetTrailingColumn) { mutableStateOf(targetTrailingColumn) } else {
        animateDpAsState(targetTrailingColumn, insetSpec, label = "clearTrailing")
    }
    val animatedStart by if (reduced) remember(targetStartInset) { mutableStateOf(targetStartInset) } else {
        animateDpAsState(targetStartInset, insetSpec, label = "clearStart")
    }

    // Crop's handles stay clear of the screen's edges, where a swipe is the system's.
    val gestures = WindowInsets.systemGestures.only(WindowInsetsSides.Horizontal).asPaddingValues()
    fun side(chrome: Dp, gesture: Dp, atScreenEdge: Boolean): Dp = when {
        !cropping -> if (atScreenEdge) chrome else 0.dp
        atScreenEdge -> maxOf(chrome, gesture) + CROP_EDGE
        else -> CROP_EDGE
    }
    val adjusting = model.mode is RenderMode.Adjusting
    // Crop on a phone leaves Before out, as on iOS, for the photo's room.
    val hideBefore = (shape.short || portraitPhone) && cropping
    val beforeVisible = controls && adjusting && !hideBefore
    val gutter = if (beforeVisible && (shape.short || shape.roomy)) with(density) { beforeSize.width.toDp() } else 0.dp
    val headroom = if (beforeVisible && gutter == 0.dp) with(density) { beforeSize.height.toDp() } else 0.dp
    val clear = PaddingValues(
        start = side(sides.calculateStartPadding(direction), gestures.calculateStartPadding(direction), !sidebarShown) + animatedStart,
        top = barHeight + headroom,
        end = side(sides.calculateEndPadding(direction), gestures.calculateEndPadding(direction), targetTrailingColumn == 0.dp) + animatedTrailing + gutter,
        bottom = animatedBottom + if (cropping && shape.short) CROP_EDGE else 0.dp,
    )

    Box(modifier) {
        when (val mode = model.mode) {
            RenderMode.Viewing -> Box(
                Modifier
                    .fillMaxSize()
                    .clickable(remember { MutableInteractionSource() }, indication = null) { model.toggleControls() },
            ) {
                CompositionLocalProvider(LocalKeepFitInsets provides (exportTop != null)) {
                    Viewer(model, clear, labels = controls)
                }
            }
            is RenderMode.Retouching -> RetouchPhoto(model, mode.open, clear, previewing)
            is RenderMode.Adjusting -> AdjustPhoto(model, Modifier.fillMaxSize(), clear) { model.toggleControls() }
        }
        if (adjusting) {
            AdjustOverlays(
                model = model,
                controls = controls,
                hideBefore = hideBefore,
                trailingColumn = targetTrailingColumn,
                gutter = gutter,
                modifier = Modifier.padding(top = barHeight),
                onBefore = { beforeSize = it },
            )
        }
        if (controls && !landscapeSources) {
            WorkspaceBar(
                model = model,
                toast = toast,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .fillMaxWidth()
                    .padding(start = animatedStart, end = if (sideInspector) animatedTrailing else 0.dp)
                    .onSizeChanged { barPx = it.height },
            )
        }
        // Viewing Stage bottom chrome (portrait phone & wide tablet): hidden whenever any tool or Sources is open.
        if (controls && viewingStage && !shape.short) {
            ViewingStageBottomChrome(
                model = model,
                toast = toast,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(start = animatedStart)
                    .onSizeChanged { dockPx = it.height },
            )
        }

        // Viewing Stage chrome on a sideways phone: Focus Rail at bottom, vertical floating toolbar on trailing edge.
        if (controls && viewingStage && shape.short) {
            // Measured even when the pill shows nothing, so the photo's room follows it.
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .onSizeChanged { pillPx = it.height }
                    .windowInsetsPadding(ChromeInsets.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                    .padding(start = Kit.pad, end = RAIL_WIDTH + Kit.pad, bottom = 8.dp),
            ) {
                ViewerFocusPill(model)
            }
            LandscapeViewingToolbar(
                model = model,
                toast = toast,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(top = barHeight)
                    .windowInsetsPadding(ChromeInsets.only(WindowInsetsSides.End + WindowInsetsSides.Bottom))
                    .padding(end = Kit.gap),
            )
        }

        // Retouch compact floating brush bar (no grabber pill, no outer dock).
        if (controls && retouchOpen) {
            val open = (model.mode as? RenderMode.Retouching)?.open
            if (open != null) {
                RetouchPanel(
                    model = model,
                    open = open,
                    maxSettingsHeight = (shape.height * 0.42f).coerceIn(180.dp, 320.dp),
                    onPreviewBrush = onPreviewBrush,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .onSizeChanged { retouchPx = it.height }
                        .windowInsetsPadding(ChromeInsets.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                        .padding(horizontal = Kit.pad, vertical = 6.dp),
                )
            }
        }

        // Floating notices, toasts, and Show Controls pill above the active bottom chrome.
        val noticesBottom = when {
            !controls -> maxOf(foot, swipe)
            else -> targetBottomChrome
        } + 8.dp
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .padding(start = animatedStart, end = animatedTrailing, bottom = noticesBottom),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ToastPill(toast)
            when (val mode = model.mode) {
                RenderMode.Viewing -> if (controls && page == null && model.running.stack == null) StackNotice(model)
                is RenderMode.Retouching -> RetouchNotices(model, mode.open)
                is RenderMode.Adjusting -> Unit
            }
            if (page == null) DeletedNotice(model)
            if (!controls) {
                KitPill(
                    stringResource(R.string.workspace_show_controls),
                    onClick = { model.showControls() },
                    icon = R.drawable.ic_visibility,
                    floating = true,
                )
            }
        }

        // Portrait non-modal two-detent sheets (Sources, Stack, Adjust).
        AnimatedVisibility(
            visible = controls && portraitSources,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = if (reduced) EnterTransition.None else slideInVertically { it } + fadeIn(),
            exit = if (reduced) ExitTransition.None else slideOutVertically { it } + fadeOut(),
        ) {
            page?.let { p ->
                NonModalSheet(
                    detent = sourcesDetent,
                    onDetentChange = { sourcesDetent = it },
                    halfHeight = sourcesHalfHeight,
                    fullHeight = sheetFullHeight,
                    dismissible = !model.adding.showsPage,
                    onDismiss = { model.closeSources() },
                ) {
                    SourcesSheetContent(
                        model = model,
                        page = p,
                        pickers = pickers,
                        onPick = { if (sourcesDetent == SheetDetent.FULL) sourcesDetent = SheetDetent.HALF },
                        onClose = { model.closeSources() },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = controls && portraitStack,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = if (reduced) EnterTransition.None else slideInVertically { it } + fadeIn(),
            exit = if (reduced) ExitTransition.None else slideOutVertically { it } + fadeOut(),
        ) {
            val running = model.running.stack != null || model.running.batch != null
            NonModalSheet(
                detent = stackDetent,
                onDetentChange = { next ->
                    stackDetent = next
                    choices.stackMore = next == SheetDetent.FULL
                },
                halfHeight = stackCompactHeight,
                fullHeight = sheetFullHeight,
                dismissible = !running,
                onDismiss = { model.selectTab(null) },
                containerColor = HudBackground,
            ) {
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                ) {
                    StackPanel(
                        model = model,
                        pickers = pickers,
                        short = false,
                        choices = choices,
                        expanded = stackDetent == SheetDetent.FULL,
                        onToggleMore = {
                            val next = if (stackDetent == SheetDetent.FULL) SheetDetent.HALF else SheetDetent.FULL
                            stackDetent = next
                            choices.stackMore = next == SheetDetent.FULL
                        },
                        onClose = { model.selectTab(null) },
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = controls && portraitAdjust,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = if (reduced) EnterTransition.None else slideInVertically { it } + fadeIn(),
            exit = if (reduced) ExitTransition.None else slideOutVertically { it } + fadeOut(),
        ) {
            NonModalSheet(
                detent = adjustDetent,
                onDetentChange = { adjustDetent = it },
                halfHeight = adjustHalfHeight,
                fullHeight = sheetFullHeight,
                dismissible = true,
                onDismiss = { model.selectTab(null) },
                containerColor = HudBackground,
            ) {
                AdjustPanel(
                    model = model,
                    choices = choices,
                    modifier = Modifier.weight(1f),
                    onClose = { model.selectTab(null) },
                )
            }
        }

        // Landscape & wide-tablet trailing non-modal inspector column for Stack and Adjust.
        AnimatedVisibility(
            visible = controls && sideInspector,
            modifier = Modifier.align(Alignment.CenterEnd),
            enter = if (reduced) EnterTransition.None else slideInHorizontally { it } + fadeIn(),
            exit = if (reduced) ExitTransition.None else slideOutHorizontally { it } + fadeOut(),
        ) {
            TrailingInspectorColumn(
                model = model,
                tool = tool,
                width = inspectorWidth,
                short = shape.short,
                pickers = pickers,
                choices = choices,
            )
        }

        // Landscape phone trailing Sources column.
        if (landscapeSources && page != null) {
            FramesPage(
                model,
                page,
                pickers,
                insets = ChromeInsets.only(WindowInsetsSides.End + WindowInsetsSides.Vertical),
                modifier = Modifier.align(Alignment.CenterEnd).width(sourcesColumnWidth).fillMaxHeight(),
            )
        }
    }
}

/**
 * Viewing Stage bottom chrome for portrait phones and wide tablets:
 * centered Focus Rail capsule pill above a symmetrical bottom row
 * (`[Sources]  [Stack · Retouch · Adjust]  [View / Compare]`).
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ViewingStageBottomChrome(
    model: AppModel,
    toast: Toast,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .fillMaxWidth()
            .windowInsetsPadding(ChromeInsets.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
            .padding(horizontal = Kit.pad)
            .padding(bottom = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Kit.gap),
    ) {
        ViewerFocusPill(model, Modifier.widthIn(max = Kit.panelMaxWidth))
        Row(
            Modifier.widthIn(max = Kit.panelMaxWidth).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Kit.gap, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SourcesDockButton(model)
            BoxWithConstraints(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                ViewingStageToolBar(model, toast, maxWidth)
            }
            ViewOptionsButton(model)
        }
    }
}

internal enum class ToolBarLayout { HORIZONTAL, STACKED, ICONS_ONLY }

private data class ToolBarItem(
    val tab: WorkTab,
    val label: String,
    @DrawableRes val icon: Int,
)

/**
 * Picks the widest non-clipping layout for the 3-tool pill inside
 * `availablePx`: horizontal icon+label where all three fit, stacked
 * icon-over-label on compact phones or longer locales, else icons-only.
 */
internal fun pickToolBarLayout(
    availablePx: Float,
    horizontalNeededPx: Float,
    stackedNeededPx: Float,
): ToolBarLayout = when {
    horizontalNeededPx <= availablePx -> ToolBarLayout.HORIZONTAL
    stackedNeededPx <= availablePx -> ToolBarLayout.STACKED
    else -> ToolBarLayout.ICONS_ONLY
}

/**
 * Centered Material 3 Expressive floating toolbar (`Stack · Retouch ·
 * Adjust`) sized from the measured labels so the third action is never
 * clipped or scrolled out of sight.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ViewingStageToolBar(model: AppModel, toast: Toast, availableWidth: Dp) {
    val items = listOf(
        ToolBarItem(WorkTab.STACK, stringResource(R.string.stack), R.drawable.ic_layers),
        ToolBarItem(WorkTab.RETOUCH, stringResource(R.string.retouch), R.drawable.ic_brush),
        ToolBarItem(WorkTab.ADJUST, stringResource(R.string.adjust_button), R.drawable.ic_adjust),
    )
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val horizontalStyle = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    val stackedStyle = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.1.sp)
    val layout = with(density) {
        val gapPx = 2.dp.toPx() * (items.size - 1)
        val bufferPx = 4.dp.toPx()
        val horizontalItemChromePx = (16.dp + 4.dp + 16.dp).toPx()
        val horizontalNeededPx = items.sumOf {
            measurer.measure(it.label, horizontalStyle, maxLines = 1, softWrap = false).size.width
        } + horizontalItemChromePx * items.size + gapPx + 8.dp.toPx() + bufferPx
        val stackedMinItemPx = 56.dp.toPx()
        val stackedPadPx = 16.dp.toPx()
        val stackedNeededPx = items.fold(0f) { total, item ->
            val w = measurer.measure(item.label, stackedStyle, maxLines = 1, softWrap = false).size.width + stackedPadPx
            total + maxOf(stackedMinItemPx, w)
        } + gapPx + 12.dp.toPx() + bufferPx
        pickToolBarLayout(availableWidth.toPx(), horizontalNeededPx, stackedNeededPx)
    }
    val pillHeight = if (layout == ToolBarLayout.STACKED) 52.dp else Kit.control
    val pillPadding = if (layout == ToolBarLayout.STACKED) {
        PaddingValues(horizontal = 6.dp, vertical = 2.dp)
    } else {
        PaddingValues(horizontal = 4.dp, vertical = 0.dp)
    }
    HorizontalFloatingToolbar(
        expanded = true,
        colors = FloatingToolbarDefaults.standardFloatingToolbarColors(
            toolbarContainerColor = HudBackground,
            toolbarContentColor = HudText,
        ),
        shape = CircleShape,
        contentPadding = pillPadding,
        modifier = Modifier
            .height(pillHeight)
            .border(1.dp, HudBorder, CircleShape),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (item in items) {
                ToolbarAction(model, item, layout, horizontalStyle, stackedStyle, toast)
            }
        }
    }
}

/** One action button inside the Viewing Stage's Material 3 Expressive floating toolbar. */
@Composable
private fun ToolbarAction(
    model: AppModel,
    item: ToolBarItem,
    layout: ToolBarLayout,
    horizontalStyle: TextStyle,
    stackedStyle: TextStyle,
    toast: Toast,
) {
    val enabled = model.canSelect(item.tab)
    val base = Modifier
        .clip(CircleShape)
        .alpha(if (enabled) 1f else Kit.DISABLED)
        .clickable(role = Role.Button) {
            if (enabled) model.selectTab(item.tab) else toast.say(model.blockedText(item.tab))
        }
    when (layout) {
        ToolBarLayout.HORIZONTAL -> Row(
            base.height(Kit.control).padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(painterResource(item.icon), contentDescription = null, Modifier.size(16.dp), tint = HudText)
            Text(item.label, style = horizontalStyle, color = HudText, maxLines = 1, softWrap = false)
        }
        ToolBarLayout.STACKED -> Column(
            base.height(Kit.control).widthIn(min = 56.dp).padding(horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(1.dp, Alignment.CenterVertically),
        ) {
            Icon(painterResource(item.icon), contentDescription = null, Modifier.size(18.dp), tint = HudText)
            Text(item.label, style = stackedStyle, color = HudText, maxLines = 1, softWrap = false)
        }
        ToolBarLayout.ICONS_ONLY -> Box(
            base.size(Kit.control).semantics { contentDescription = item.label },
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(item.icon), contentDescription = null, Modifier.size(20.dp), tint = HudText)
        }
    }
}

/** Trailing vertical Material 3 Expressive toolbar for the Viewing Stage on a sideways phone. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LandscapeViewingToolbar(model: AppModel, toast: Toast, modifier: Modifier = Modifier) {
    Column(
        modifier,
        verticalArrangement = Arrangement.spacedBy(Kit.gap),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        SourcesDockButton(model)
        VerticalFloatingToolbar(
            expanded = true,
            colors = FloatingToolbarDefaults.standardFloatingToolbarColors(
                toolbarContainerColor = HudBackground,
                toolbarContentColor = HudText,
            ),
            shape = CircleShape,
            contentPadding = PaddingValues(horizontal = 2.dp, vertical = 6.dp),
            modifier = Modifier.border(1.dp, HudBorder, CircleShape),
        ) {
            VerticalToolbarIcon(model, WorkTab.STACK, R.string.stack, R.drawable.ic_layers, toast)
            VerticalToolbarIcon(model, WorkTab.RETOUCH, R.string.retouch, R.drawable.ic_brush, toast)
            VerticalToolbarIcon(model, WorkTab.ADJUST, R.string.adjust_button, R.drawable.ic_adjust, toast)
        }
        ViewOptionsButton(model)
    }
}

@Composable
private fun VerticalToolbarIcon(
    model: AppModel,
    tab: WorkTab,
    @StringRes title: Int,
    @DrawableRes icon: Int,
    toast: Toast,
) {
    val enabled = model.canSelect(tab)
    val label = stringResource(title)
    Box(
        Modifier
            .size(44.dp)
            .clip(CircleShape)
            .alpha(if (enabled) 1f else Kit.DISABLED)
            .clickable(role = Role.Button) {
                if (enabled) model.selectTab(tab) else toast.say(model.blockedText(tab))
            }
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(icon), contentDescription = null, Modifier.size(20.dp), tint = HudText)
    }
}

/** Trailing non-modal inspector column on landscape phones and wide tablets for Stack and Adjust. */
@Composable
private fun TrailingInspectorColumn(
    model: AppModel,
    tool: WorkTab?,
    width: Dp,
    short: Boolean,
    pickers: FramePickers,
    choices: PanelChoices,
) {
    Column(
        Modifier
            .width(width)
            .fillMaxHeight()
            .background(HudBackground)
            .border(1.dp, HudBorder)
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }
            .windowInsetsPadding(ChromeInsets.only(WindowInsetsSides.End + WindowInsetsSides.Vertical)),
    ) {
        when (tool) {
            WorkTab.STACK -> Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
            ) {
                StackPanel(model, pickers, short = short, choices = choices)
            }
            WorkTab.ADJUST -> AdjustPanel(
                model = model,
                choices = choices,
                modifier = Modifier.weight(1f).padding(top = 6.dp),
            )
            WorkTab.RETOUCH, null -> Unit
        }
    }
}

/**
 * Over Adjust's photo, under the bar: Before at the photo's top-trailing
 * corner (offset past `trailingColumn` so it never collides with a right
 * tool column, and hidden during Crop on a phone), with the histogram under
 * it; Before's label while held, and the session's notices.
 */
@Composable
private fun AdjustOverlays(
    model: AppModel,
    controls: Boolean,
    hideBefore: Boolean,
    trailingColumn: Dp,
    gutter: Dp,
    modifier: Modifier,
    onBefore: (IntSize) -> Unit,
) {
    val adjust = model.adjust
    val view = model.viewer.adjustView
    val holding = view?.before == true
    val endInset = if (trailingColumn == 0.dp) {
        ChromeInsets.only(WindowInsetsSides.End).asPaddingValues().calculateEndPadding(LocalLayoutDirection.current)
    } else {
        0.dp
    }
    // Before's size with the room around it.
    val gap = with(LocalDensity.current) { (BEFORE_MARGIN * 2).roundToPx() }
    Box(modifier.fillMaxSize()) {
        if (controls && !hideBefore) {
            Column(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = BEFORE_MARGIN, end = BEFORE_MARGIN + endInset + trailingColumn),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BeforeButton(
                    model,
                    enabled = adjust.status?.phase == AdjustPhase.Ready,
                    Modifier.onSizeChanged { onBefore(IntSize(it.width + gap, it.height + gap)) },
                )
                if (adjust.histogramShown && view?.tool !is Tool.Crop && !holding) {
                    adjust.open?.histogram?.let { AdjustHistogram(model, it, Modifier.size(132.dp, 48.dp)) }
                }
            }
        } else if (hideBefore) {
            LaunchedEffect(Unit) { onBefore(IntSize.Zero) }
        }
        if (holding) {
            Surface(
                shape = CircleShape,
                color = HudBackground,
                contentColor = HudText,
                border = androidx.compose.foundation.BorderStroke(1.dp, HudBorder),
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 12.dp, end = trailingColumn + gutter),
            ) {
                Text(stringResource(R.string.adjust_before), Modifier.padding(horizontal = 10.dp, vertical = 5.dp), style = MaterialTheme.typography.labelMedium)
            }
        }
        AdjustNotices(model, Modifier.align(Alignment.TopCenter).padding(top = 56.dp, start = 12.dp, end = 12.dp + trailingColumn + gutter))
    }
}

/** Detached circular icon button: opens Sources (sheet/column) or toggles the wide-tablet leading sidebar. */
@Composable
private fun SourcesDockButton(model: AppModel) {
    val renders = model.stackRenders.count()
    val frames = model.rows.size
    val counts = if (renders > 0) {
        stringResource(R.string.workspace_sources_counts, renders, frames)
    } else {
        stringResource(R.string.workspace_sources_frames_only, frames)
    }
    val open = model.panel is Panel.Sources || model.sidebar is Sidebar.Shown
    KitIconButton(
        R.drawable.ic_photo_library,
        stringResource(R.string.workspace_sources),
        onClick = {
            if (model.sidebar != Sidebar.None) {
                if (model.sidebar is Sidebar.Shown) {
                    model.setSidebar(Sidebar.Hidden)
                } else {
                    model.showSources(if (renders > 0) SourcesTab.RENDERS else SourcesTab.FRAMES)
                }
            } else {
                model.openSources(if (renders > 0) SourcesTab.RENDERS else SourcesTab.FRAMES)
            }
        },
        checked = open,
        floating = true,
        modifier = Modifier.semantics { stateDescription = counts }.testTag("stack-button"),
    )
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
private val WIDE_INSPECTOR = 320.dp
private val RAIL_WIDTH = Kit.control + Kit.gap * 2
private val BEFORE_MARGIN = 12.dp
/** Crop's handles this far inside the photo's sides, past the edges' Back swipe. */
private val CROP_EDGE = 20.dp
private const val TOAST_MS = 1_600L
