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
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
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
 */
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
    val fitEdges = edges(fitInsets)
    val panEdges = edges(panMargins)
    var view by remember { mutableStateOf(Size.Zero) }
    val imageSize = Size(picture.size.width.toFloat(), picture.size.height.toFloat())
    val fitter = remember(view, imageSize, fitEdges, panEdges) { ZoomToFit(view, imageSize, fitEdges, panEdges) }
    val currentFitter by rememberUpdatedState(fitter)
    val scope = rememberCoroutineScope()
    val decay = rememberSplineBasedDecay<Offset>()

    if (fitsNewPicture) SideEffect { zoom.showing(picture) }

    // Drawn from here until the pane leaves it: its holder's release waits for that.
    DisposableEffect(picture) {
        picture.drawn()
        onDispose { picture.undrawn() }
    }
    val tiles = remember(picture) { PictureTiles(picture, scope) }
    DisposableEffect(tiles) { onDispose { tiles.leave() } }
    LaunchedEffect(tiles, fitter) {
        if (!fitter.hasSize) return@LaunchedEffect
        snapshotFlow { fitter.place(zoom.relative, zoom.center) }.collect { tiles.update(it, view) }
    }

    val onTapNow by rememberUpdatedState(onTap)
    val onImageTapNow by rememberUpdatedState(onImageTap)
    val sizeNow by rememberUpdatedState(picture.size)
    Box(
        modifier
            .clipToBounds()
            .onSizeChanged { view = it.toSize() }
            .pointerInput(zoom) {
                detectTapGestures(
                    onDoubleTap = { at ->
                        val f = currentFitter
                        if (f.hasSize) {
                            val (relative, center) = f.toggled(f.place(zoom.relative, zoom.center), at, zoom.isFitted)
                            zoom.animate(scope, relative, center)
                        }
                    },
                    onTap = { at ->
                        val f = currentFitter
                        val handled = onImageTapNow?.let { tap ->
                            if (!f.hasSize) return@let false
                            val point = f.place(zoom.relative, zoom.center).toImage(at)
                            tap(Offset(point.x / sizeNow.width, point.y / sizeNow.height))
                        } ?: false
                        if (!handled) onTapNow?.invoke()
                    },
                )
            }
            .pointerInput(zoom) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    zoom.stop()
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
                                val placement = f.place(zoom.relative, zoom.center)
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
                if (!fitter.hasSize) return@drawBehind
                val placement = fitter.place(zoom.relative, zoom.center)
                drawIntoCanvas { tiles.draw(it.nativeCanvas, placement, size) }
            },
    )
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
        val placement = f.place(zoom.relative, zoom.center)
        val moved = f.moved(placement, delta)
        if (moved == placement) cancelAnimation() else zoom.set(zoom.relative, f.centerOf(moved))
    }
}

/** Pixels a second: slower is a drag let go, not a fling. */
private const val MIN_FLING = 50f
