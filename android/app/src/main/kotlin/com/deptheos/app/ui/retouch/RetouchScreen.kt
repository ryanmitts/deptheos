package com.deptheos.app.ui.retouch

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.deptheos.app.R
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.PaintCanvasState
import com.deptheos.app.model.PaintLayout
import com.deptheos.app.model.PaintTouch
import com.deptheos.app.model.PaintView
import com.deptheos.app.model.RetouchOpen
import com.deptheos.app.model.RetouchStage
import com.deptheos.app.model.canRetouch
import com.deptheos.app.model.paintSourceTitle
import com.deptheos.app.model.retouchTitle
import com.deptheos.app.model.strokesText
import com.deptheos.app.ui.DeptheosDarkTheme
import com.deptheos.app.ui.HudBackground
import com.deptheos.app.ui.ViewerBackground
import com.deptheos.app.ui.viewer.PhotoLabel
import com.deptheos.app.ui.viewer.TiledPicture
import kotlinx.coroutines.delay

/**
 * Retouch over Stacking, as iOS's `RetouchSessionView` (ADR-163): the
 * canvas full bleed on dark with the source beside it as `PaintView`
 * says (`RetouchPanes`), the bar with Undo, Redo, More (Export… among it) and Done,
 * and under the photo the deck (`RetouchDeck`). Paint is saved as each
 * stroke ends, so there is nothing to cancel: Done and Back leave with
 * it, and Reset Retouching… takes the render back to as stacked.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RetouchScreen(model: AppModel, open: RetouchOpen) {
    val paint = model.paint
    BackHandler { paint.done() }
    var confirmReset by rememberSaveable { mutableStateOf(false) }
    DeptheosDarkTheme {
        Box(Modifier.fillMaxSize().background(ViewerBackground)) {
            // What the bars cover: the canvas fits between them, and zoomed in drags clear of them.
            var topBar by remember { mutableIntStateOf(0) }
            var bottomBar by remember { mutableIntStateOf(0) }
            var previewing by remember { mutableStateOf(false) }
            val sides = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal).asPaddingValues()
            val direction = LocalLayoutDirection.current
            val clear = with(LocalDensity.current) {
                PaddingValues(
                    start = sides.calculateStartPadding(direction),
                    top = topBar.toDp(),
                    end = sides.calculateEndPadding(direction),
                    bottom = bottomBar.toDp(),
                )
            }
            RetouchPanes(model, open, clear, previewing)
            TopAppBar(
                title = {
                    Column {
                        Text(model.retouchTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            model.strokesText,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                actions = {
                    val painting = open.stage == RetouchStage.Painting
                    IconButton(onClick = { paint.undo() }, enabled = painting && paint.undoCount > 0) {
                        Icon(painterResource(R.drawable.ic_undo), stringResource(R.string.retouch_undo))
                    }
                    IconButton(onClick = { paint.redo() }, enabled = painting && paint.redoCount > 0) {
                        Icon(painterResource(R.drawable.ic_redo), stringResource(R.string.retouch_redo))
                    }
                    MoreMenu(model, enabled = painting) { confirmReset = true }
                    if (painting) {
                        Button(onClick = { paint.done() }, Modifier.padding(start = 4.dp, end = 8.dp)) {
                            Text(stringResource(R.string.retouch_done))
                        }
                    } else {
                        // The paint's display on its way: the photo shows it once in.
                        CircularProgressIndicator(Modifier.padding(horizontal = 24.dp).size(24.dp), strokeWidth = 2.dp)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Black.copy(alpha = 0.4f)),
                modifier = Modifier.onSizeChanged { topBar = it.height },
            )
            TopLabel(model, open, clear)
            Column(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Notices(model, open)
                Surface(Modifier.fillMaxWidth().onSizeChanged { bottomBar = it.height }, color = HudBackground) {
                    Box(Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp)) {
                        RetouchDeck(model, open, onPreviewBrush = { previewing = it })
                    }
                }
            }
            (open.canvas as? PaintCanvasState.Failed)?.let { failed ->
                OpenFailedCard(failed.reason, retry = { paint.retry() }, done = { paint.done() }, Modifier.align(Alignment.Center))
            }
        }
        if (confirmReset) {
            AlertDialog(
                onDismissRequest = { confirmReset = false },
                title = { Text(stringResource(R.string.retouch_reset_title)) },
                text = { Text(stringResource(R.string.retouch_reset_text)) },
                confirmButton = {
                    TextButton(onClick = {
                        confirmReset = false
                        paint.reset()
                    }) { Text(stringResource(R.string.retouch_reset_confirm), color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = { TextButton(onClick = { confirmReset = false }) { Text(stringResource(R.string.cancel)) } },
            )
        }
    }
}

/** Stacking's bar: Retouch the result shown. */
@Composable
fun RetouchButton(model: AppModel) {
    IconButton(onClick = { model.paint.start() }, enabled = model.canRetouch, modifier = Modifier.testTag("retouch")) {
        Icon(painterResource(R.drawable.ic_brush), stringResource(R.string.retouch))
    }
}

/** Zoom to Fit, Export… and Reset Retouching…. */
@Composable
private fun MoreMenu(model: AppModel, enabled: Boolean, askReset: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Box {
        IconButton(onClick = { open = true }, Modifier.testTag("retouch-more")) {
            Icon(painterResource(R.drawable.ic_more), stringResource(R.string.retouch_more))
        }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.retouch_zoom_to_fit)) },
                onClick = {
                    open = false
                    model.viewerZoom.fitAnimated(scope)
                },
                leadingIcon = { Icon(painterResource(R.drawable.ic_fit_screen), null) },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.export_button)) },
                onClick = {
                    open = false
                    model.exports.exportShown()
                },
                enabled = model.exports.canExport,
                leadingIcon = { Icon(painterResource(R.drawable.ic_upload), null) },
                modifier = Modifier.testTag("export"),
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.retouch_reset)) },
                onClick = {
                    open = false
                    askReset()
                },
                enabled = enabled && model.paint.painted,
                leadingIcon = { Icon(painterResource(R.drawable.ic_restore), null) },
            )
        }
    }
}

/**
 * The canvas laid out as `PaintView` says: alone, Split with the source
 * on the left of the divider, the source beside it or above, or the
 * source in its place while peeking. One layout for every case, so the
 * canvas keeps its tiles through each; the source's pane is read-only,
 * and both zoom and pan together through the viewer's zoom.
 */
@Composable
private fun RetouchPanes(model: AppModel, open: RetouchOpen, clear: PaddingValues, previewing: Boolean) {
    val paint = model.paint
    val peeking = open.view is PaintView.Peeking
    val layout = if (peeking) PaintLayout.CANVAS else open.view.layout
    val source = open.source?.picture
    val cover = when {
        peeking -> CanvasCover.Source(source, null)
        layout == PaintLayout.SPLIT -> CanvasCover.Source(source, paint.divider)
        else -> CanvasCover.None
    }
    val direction = LocalLayoutDirection.current
    val start = clear.calculateStartPadding(direction)
    val end = clear.calculateEndPadding(direction)
    val top = clear.calculateTopPadding()
    val bottom = clear.calculateBottomPadding()
    val (sourceInsets, canvasInsets) = when (layout) {
        PaintLayout.SIDE_BY_SIDE ->
            PaddingValues(start = start, top = top, bottom = bottom) to PaddingValues(end = end, top = top, bottom = bottom)
        PaintLayout.TOP_AND_BOTTOM ->
            PaddingValues(start = start, end = end, top = top) to PaddingValues(start = start, end = end, bottom = bottom)
        PaintLayout.CANVAS, PaintLayout.SPLIT -> PaddingValues(0.dp) to clear
    }
    val paneShown = layout == PaintLayout.SIDE_BY_SIDE || layout == PaintLayout.TOP_AND_BOTTOM
    val sourceTitle = model.paintSourceTitle
    val painted = stringResource(R.string.retouch_painted)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        Layout(
            content = {
                Box(Modifier.clipToBounds()) {
                    if (paneShown) {
                        if (source != null) {
                            TiledPicture(source, model.viewerZoom, Modifier.fillMaxSize(), sourceInsets, fitsNewPicture = false)
                        } else {
                            CircularProgressIndicator(Modifier.align(Alignment.Center))
                        }
                        PaneLabel(sourceTitle, sourceInsets)
                    }
                }
                Box(Modifier.clipToBounds()) {
                    PaintCanvas(model, open, cover, Modifier.fillMaxSize(), canvasInsets, previewingBrush = previewing)
                    if (paneShown) PaneLabel(painted, canvasInsets)
                }
            },
        ) { measurables, constraints ->
            val (w, h) = constraints.maxWidth to constraints.maxHeight
            val gutter = 2.dp.roundToPx()
            val first = when (layout) {
                PaintLayout.SIDE_BY_SIDE -> (w - gutter) / 2
                PaintLayout.TOP_AND_BOTTOM -> (h - gutter) / 2
                PaintLayout.CANVAS, PaintLayout.SPLIT -> 0
            }
            val sourcePane = measurables[0].measure(
                when (layout) {
                    PaintLayout.SIDE_BY_SIDE -> Constraints.fixed(first, h)
                    PaintLayout.TOP_AND_BOTTOM -> Constraints.fixed(w, first)
                    PaintLayout.CANVAS, PaintLayout.SPLIT -> Constraints.fixed(0, 0)
                },
            )
            val canvas = measurables[1].measure(
                when (layout) {
                    PaintLayout.SIDE_BY_SIDE -> Constraints.fixed(w - first - gutter, h)
                    PaintLayout.TOP_AND_BOTTOM -> Constraints.fixed(w, h - first - gutter)
                    PaintLayout.CANVAS, PaintLayout.SPLIT -> Constraints.fixed(w, h)
                },
            )
            layout(w, h) {
                sourcePane.placeRelative(0, 0)
                when (layout) {
                    PaintLayout.SIDE_BY_SIDE -> canvas.placeRelative(first + gutter, 0)
                    PaintLayout.TOP_AND_BOTTOM -> canvas.placeRelative(0, first + gutter)
                    PaintLayout.CANVAS, PaintLayout.SPLIT -> canvas.placeRelative(0, 0)
                }
            }
        }
        if (layout == PaintLayout.SPLIT) {
            SplitDivider(
                x = maxWidth * paint.divider,
                top = top + 8.dp,
                bottom = bottom + 8.dp,
                fraction = paint.divider,
                onDrag = { dx -> paint.moveDivider(paint.divider + dx / constraints.maxWidth.toFloat()) },
                onSet = { paint.moveDivider(it) },
            )
            Row(
                Modifier.align(Alignment.BottomStart).fillMaxWidth()
                    .padding(start = start + 12.dp, end = end + 12.dp, bottom = bottom + 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                PhotoLabel(sourceTitle)
                Spacer(Modifier.width(24.dp))
                PhotoLabel(painted)
            }
        }
    }
}

/** A pane's label, in its lower corner above what covers it. */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.PaneLabel(text: String, insets: PaddingValues) {
    val direction = LocalLayoutDirection.current
    Box(
        Modifier.align(Alignment.BottomStart).padding(
            start = insets.calculateStartPadding(direction) + 12.dp,
            bottom = insets.calculateBottomPadding() + 8.dp,
        ),
    ) { PhotoLabel(text) }
}

/** Split's divider: white with a dark edge, so it shows on a light photo too, its handle in the middle. */
@Composable
private fun SplitDivider(x: Dp, top: Dp, bottom: Dp, fraction: Float, onDrag: (Float) -> Unit, onSet: (Float) -> Unit) {
    val label = stringResource(R.string.viewer_divider)
    val percent = java.text.NumberFormat.getPercentInstance().format(fraction.toDouble())
    // The gesture outlives a rotation: it reads the drag of the width now.
    val dragNow by rememberUpdatedState(onDrag)
    Box(
        Modifier
            .offset(x = x - 22.dp)
            .padding(top = top, bottom = bottom)
            .width(44.dp)
            .fillMaxHeight()
            .pointerInputDrag { dragNow(it) }
            .semantics {
                contentDescription = label
                stateDescription = percent
                progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
                setProgress { onSet(it); true }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.width(4.dp).fillMaxHeight().background(Color.Black.copy(alpha = 0.45f)))
        Box(Modifier.width(2.dp).fillMaxHeight().background(Color.White))
        Box(
            Modifier.size(28.dp).background(Color.White, CircleShape).border(1.dp, Color.Black.copy(alpha = 0.45f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.ic_swap_horiz), null, Modifier.size(16.dp), tint = Color.Black)
        }
    }
}

private fun Modifier.pointerInputDrag(onDrag: (Float) -> Unit): Modifier =
    pointerInput(Unit) { detectHorizontalDragGestures { change, dx -> change.consume(); onDrag(dx) } }

/** At the top of the photo, under the bar: the open on its way, Sharpest Frame's hint, or the source shown. */
@Composable
private fun TopLabel(model: AppModel, open: RetouchOpen, clear: PaddingValues) {
    val text = when {
        open.canvas is PaintCanvasState.Opening -> stringResource(R.string.retouch_opening)
        open.touch == PaintTouch.PICKS_FRAME -> stringResource(R.string.retouch_pick_hint)
        open.view is PaintView.Peeking -> model.paintSourceTitle
        else -> return
    }
    val direction = LocalLayoutDirection.current
    Box(
        Modifier.padding(
            start = clear.calculateStartPadding(direction) + 16.dp,
            top = clear.calculateTopPadding() + 8.dp,
        ),
    ) { PhotoLabel(text) }
}

/**
 * Above the deck: that nothing painted can be saved, while the session
 * says so; the notice, which a tap hides; and, for a moment as a render
 * opens, how to see the source.
 */
@Composable
private fun Notices(model: AppModel, open: RetouchOpen) {
    val paint = model.paint
    var hint by remember(open.renderId) { mutableStateOf(true) }
    LaunchedEffect(open.renderId) {
        delay(HINT_MS)
        hint = false
    }
    Column(
        Modifier.padding(horizontal = 16.dp).widthIn(max = 420.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        paint.unsaveable?.let { why ->
            Surface(shape = RoundedCornerShape(16.dp), color = Color.Black.copy(alpha = 0.7f), contentColor = Color.White) {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(painterResource(R.drawable.ic_warning), null, Modifier.size(18.dp), tint = Color(0xFFFFD60A))
                    Text(why, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        val notice = paint.notice
        when {
            notice != null -> Surface(
                shape = RoundedCornerShape(16.dp),
                color = Color.Black.copy(alpha = 0.7f),
                contentColor = Color.White,
                modifier = Modifier.clickable { paint.dismissNotice() },
            ) {
                Text(
                    notice,
                    Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                )
            }
            hint && open.view is PaintView.Layout && open.touch == PaintTouch.PAINTS -> PhotoLabel(stringResource(R.string.retouch_hint))
        }
    }
}

/** Retouch's canvas couldn't open: why (the engine's sentences), Retry, and Done, which leaves Retouch. */
@Composable
private fun OpenFailedCard(reason: String, retry: () -> Unit, done: () -> Unit, modifier: Modifier) {
    Surface(
        modifier.padding(24.dp).widthIn(max = 360.dp),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(reason, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
            Row(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = done) { Text(stringResource(R.string.retouch_done)) }
                FilledTonalButton(onClick = retry) { Text(stringResource(R.string.retouch_retry)) }
            }
        }
    }
}

private const val HINT_MS = 4_000L
