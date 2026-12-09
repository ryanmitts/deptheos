package com.deptheos.app.ui.viewer

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.DecayAnimationSpec
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import kotlin.math.abs

/**
 * A picture at any zoom (ADR-164), as iOS's `TiledZoomView`: the base at
 * fit at once, and zoomed past it the level for the zoom in tiles for the
 * part in view (`PictureTiles`). Pinch zooms about the fingers, a drag
 * pans and flings, a double tap goes from fit to 100% at the point tapped
 * and back (`ZoomToFit`); a single tap is `onImageTap`'s, given the point as
 * fractions of the picture, unless it returns false, then `onTap`'s.
 *
 * The zoom is `zoom`'s, which outlives the pane and which a second pane
 * given the same one follows. A new `picture` is fitted unless
 * `fitsNewPicture` is false (a pane following another's zoom). `fitInsets`
 * is what the controls cover, the picture fitting between; `panMargins`
 * how far past the edge a zoomed picture can be dragged to clear them.
 *
 * With a `layout` only its part of the picture shows, fitted and zoomed
 * as a picture of its own (ADR-171); the crop tool's draws past it too.
 * `drawOver` draws on the picture at its placement, under the crop; a
 * press that `drag` takes moves it rather than the picture; `onView` hears
 * each placement.
 */
/** True under a modal sheet: the picture fits above it however small that leaves it. */
val LocalKeepFitInsets = staticCompositionLocalOf { false }

@Composable
fun TiledPicture(
    picture: PanePicture,
    zoom: ViewerZoom,
    modifier: Modifier = Modifier,
    fitInsets: PaddingValues = PaddingValues(0.dp),
    panMargins: PaddingValues = fitInsets,
    fitsNewPicture: Boolean = true,
    onTap: (() -> Unit)? = null,
    onImageTap: ((Offset) -> Boolean)? = null,
    layout: PaneLayout? = null,
    drawOver: ((android.graphics.Canvas, Placement) -> Unit)? = null,
    drag: PictureDrag? = null,
    onView: ((Placement, Size) -> Unit)? = null,
) {
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val edges = { p: PaddingValues ->
        with(density) {
            Edges(
                p.calculateLeftPadding(direction).toPx(),
                p.calculateTopPadding().toPx(),
                p.calculateRightPadding(direction).toPx(),
                p.calculateBottomPadding().toPx(),
            )
        }
    }
    val fitEdges = edges(fitInsets).copy(kept = LocalKeepFitInsets.current)
    val panEdges = edges(panMargins)
    var view by remember { mutableStateOf(Size.Zero) }
    val all = Rect(0f, 0f, picture.size.width.toFloat(), picture.size.height.toFloat())
    val shown = layout?.part ?: all
    val clips = layout != null && layout.canvas == null && shown != all
    val imageSize = shown.size
    // The whole picture's placement, from the window's.
    val whole = { p: Placement -> Placement(p.scale, p.left - shown.left * p.scale, p.top - shown.top * p.scale) }
    val fitter = remember(view, imageSize, fitEdges, panEdges) { ZoomToFit(view, imageSize, fitEdges, panEdges) }
    val currentFitter by rememberUpdatedState(fitter)
    val scope = rememberCoroutineScope()
    val decay = rememberSplineBasedDecay<Offset>()

    if (fitsNewPicture) SideEffect { zoom.showing(picture) }
    // Measured against the window shown, converted from Retouch's canvas.
    SideEffect {
        if (fitter.hasSize) zoom.inPane(layout, picture.angle, picture.size) { ZoomToFit(view, it, fitEdges, panEdges) }
    }

    // Drawn from here until the pane leaves it: its holder's release waits for that.
    DisposableEffect(picture) {
        picture.drawn()
        onDispose { picture.undrawn() }
    }
    val tiles = remember(picture) { PictureTiles(picture, scope) }
    DisposableEffect(tiles) { onDispose { tiles.leave() } }
    val onViewNow by rememberUpdatedState(onView)
    LaunchedEffect(tiles, fitter, shown) {
        if (!fitter.hasSize) return@LaunchedEffect
        snapshotFlow { whole(zoom.place(fitter)) }.collect {
            tiles.update(it, view)
            onViewNow?.invoke(it, view)
        }
    }

    val onTapNow by rememberUpdatedState(onTap)
    val dragNow by rememberUpdatedState(drag)
    val wholeNow by rememberUpdatedState(whole)
    val onImageTapNow by rememberUpdatedState(onImageTap)
    val sizeNow by rememberUpdatedState(picture.size)
    val layoutNow by rememberUpdatedState(layout)
    val angleNow by rememberUpdatedState(picture.angle)
    val fitEdgesNow by rememberUpdatedState(fitEdges)
    val panEdgesNow by rememberUpdatedState(panEdges)
    Box(
        modifier
            .clipToBounds()
            .onSizeChanged { measured ->
                val next = measured.toSize()
                view = next
                if (next.width > 0f && sizeNow.width > 0) {
                    zoom.inPane(layoutNow, angleNow, sizeNow) { ZoomToFit(next, it, fitEdgesNow, panEdgesNow) }
                }
            }
            .pointerInput(zoom) {
                detectTapGestures(
                    onDoubleTap = { at ->
                        val f = currentFitter
                        if (f.hasSize) zoom.toggleDoubleTap(scope, f, at)
                    },
                    onTap = { at ->
                        val f = currentFitter
                        val handled = onImageTapNow?.let { tap ->
                            if (!f.hasSize) return@let false
                            val point = wholeNow(zoom.place(f)).toImage(at)
                            tap(Offset(point.x / sizeNow.width, point.y / sizeNow.height))
                        } ?: false
                        if (!handled) onTapNow?.invoke()
                    },
                )
            }
            .pointerInput(zoom) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    zoom.stop()
                    // A press the drag takes moves what it holds, until let go or a second finger comes.
                    val f0 = currentFitter
                    val taken = f0.hasSize && dragNow?.let { d ->
                        val placement = wholeNow(zoom.place(f0))
                        d.begins(placement.toImage(down.position), placement.scale)
                    } == true
                    if (taken) {
                        val d = dragNow!!
                        val scale = zoom.place(f0).scale
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id }
                                if (event.changes.count { it.pressed } > 1 || change == null) break
                                // Compose ends a canceled touch with a lift already consumed.
                                if (!change.pressed && change.isConsumed) {
                                    d.canceled()
                                    return@awaitEachGesture
                                }
                                val by = (change.position - down.position) / scale
                                if (change.positionChanged() && d.moved(by)) change.consume()
                                if (!change.pressed) return@awaitEachGesture
                            }
                        } finally {
                            // However it ends, the pane leaving too.
                            d.ended()
                        }
                    }
                    var moving = false
                    var slopZoom = 1f
                    var slopPan = Offset.Zero
                    val tracker = VelocityTracker()
                    var pointers = 1
                    do {
                        val event = awaitPointerEvent()
                        val change = event.calculateZoom()
                        val pan = event.calculatePan()
                        if (!moving) {
                            slopZoom *= change
                            slopPan += pan
                            val span = event.calculateCentroidSize(useCurrent = false)
                            val slop = viewConfiguration.touchSlop
                            moving = abs(1 - slopZoom) * span > slop || slopPan.getDistance() > slop
                        }
                        val centroid = event.calculateCentroid(useCurrent = true)
                        if (moving && centroid.isSpecified) {
                            val f = currentFitter
                            if (f.hasSize && (change != 1f || pan != Offset.Zero)) {
                                val placement = zoom.place(f)
                                val (relative, center) = f.transformed(placement, centroid - pan, centroid, change)
                                zoom.set(relative, center)
                            }
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                        val pressed = event.changes.count { it.pressed }
                        if (pressed > 0) {
                            if (pressed != pointers) {
                                tracker.resetTracking()
                                pointers = pressed
                            }
                            if (centroid.isSpecified) tracker.addPosition(event.changes[0].uptimeMillis, centroid)
                        }
                    } while (event.changes.any { it.pressed })
                    if (moving && pointers == 1) {
                        val velocity = tracker.calculateVelocity()
                        val start = Offset(velocity.x, velocity.y)
                        if (start.getDistance() > MIN_FLING) zoom.run(scope) { fling(zoom, start, decay) { currentFitter } }
                    }
                }
            }
            .drawBehind {
                // Read so a tile landing redraws.
                tiles.version.intValue
                // The first frame draws before `view` is measured: fitted to the size drawn, not left black.
                val fit = if (fitter.hasSize) fitter else ZoomToFit(size, imageSize, fitEdges, panEdges)
                if (!fit.hasSize) return@drawBehind
                val placement = zoom.place(fit)
                val placed = whole(placement)
                val draw = {
                    drawIntoCanvas {
                        tiles.draw(it.nativeCanvas, placed, size)
                        drawOver?.invoke(it.nativeCanvas, placed)
                    }
                }
                if (!clips) {
                    draw()
                } else {
                    val (w, h) = shown.width * placement.scale to shown.height * placement.scale
                    clipRect(placement.left, placement.top, placement.left + w, placement.top + h) { draw() }
                }
            },
    )
}

/**
 * A press on a picture that something on it takes (a crop handle) rather
 * than the pan: `begins` is given the press in the picture's pixels and
 * the screen pixels per picture pixel, and takes it or not; `moved` the
 * drag since the press, in the picture's pixels, and says whether it moved
 * anything; `canceled` when the system takes the touch; `ended` last,
 * however it ends: let go, canceled, a second finger's pinch, or the pane
 * gone.
 */
interface PictureDrag {
    fun begins(at: Offset, scale: Float): Boolean
    fun moved(by: Offset): Boolean
    fun canceled()
    fun ended()
}

/** A drag let go at `velocity`, slowing as a list does, until it stops or meets an edge. */
private suspend fun fling(
    zoom: ViewerZoom,
    velocity: Offset,
    decay: DecayAnimationSpec<Offset>,
    fitter: () -> ZoomToFit,
) {
    var last = Offset.Zero
    AnimationState(Offset.VectorConverter, Offset.Zero, velocity).animateDecay(decay) {
        val delta = value - last
        last = value
        val f = fitter()
        val placement = zoom.place(f)
        val moved = f.moved(placement, delta)
        if (moved == placement) cancelAnimation() else zoom.set(moved.scale / f.viewFit, f.centerOf(moved))
    }
}

/** Pixels a second: slower is a drag let go, not a fling. */
private const val MIN_FLING = 50f
