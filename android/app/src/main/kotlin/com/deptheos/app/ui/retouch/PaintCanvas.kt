package com.deptheos.app.ui.retouch

import android.os.SystemClock
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.PaintCanvasState
import com.deptheos.app.model.PaintTouch
import com.deptheos.app.model.RetouchOpen
import com.deptheos.app.model.RetouchStage
import com.deptheos.app.ui.viewer.Edges
import com.deptheos.app.ui.viewer.PanePicture
import com.deptheos.app.ui.viewer.PictureTiles
import com.deptheos.app.ui.viewer.Placement
import com.deptheos.app.ui.viewer.ViewerZoom
import com.deptheos.app.ui.viewer.ZoomToFit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt
import uniffi.deptheos_ffi.PaintSample

/** What covers Retouch's canvas: nothing, or the source whole (the peek) or left of Split's divider. */
sealed interface CanvasCover {
    data object None : CanvasCover
    /** `split`: the divider's fraction of the width; `null` covers it all. */
    data class Source(val picture: PanePicture?, val split: Float?) : CanvasCover
}

/**
 * The render being retouched, as iOS's `Views/PaintCanvas.swift`: the
 * session's tiles (`PaintTiles`) over the photo's picture, which stands
 * in at the same fit until they come. One finger paints, a stylus with its
 * pressure; two fingers pan and zoom, never painting, and a two-finger tap
 * picks the sharpest frame there. A finger becomes a stroke once it moves
 * or a moment passes, so a second finger landing meanwhile makes a pinch.
 * With Sharpest Frame on, or before the tiles come, one finger moves the
 * view and a tap picks. The zoom is the viewer's (`AppModel.viewerZoom`),
 * shared with the source's pane and kept on leaving, measured against the
 * whole render where the viewer's is against a crop (`ViewerZoom.onCanvas`).
 *
 * A canvas that leaves mid-stroke (its activity made again) ends the
 * stroke, which the session keeps as one step of undo.
 */
@Composable
fun PaintCanvas(
    model: AppModel,
    open: RetouchOpen,
    cover: CanvasCover,
    modifier: Modifier = Modifier,
    fitInsets: PaddingValues,
    panMargins: PaddingValues = fitInsets,
    previewingBrush: Boolean = false,
) {
    val paint = model.paint
    val zoom = model.viewerZoom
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
    val ready = open.canvas as? PaintCanvasState.Ready
    // Keep the photo's picture as stand-in (including straightened renders) so opening never flashes black.
    val floorPicture = open.canvas.standIn ?: model.photo.shown?.picture
    val imageSize = ready?.levels?.first()?.let { Size(it.width.toFloat(), it.height.toFloat()) }
        ?: floorPicture?.let { Size(it.size.width.toFloat(), it.size.height.toFloat()) }
        ?: Size.Zero
    var view by remember { mutableStateOf(Size.Zero) }
    val fitter = remember(view, imageSize, fitEdges, panEdges) { ZoomToFit(view, imageSize, fitEdges, panEdges) }
    // Measured against the whole render, converted from a crop's pane.
    SideEffect { if (fitter.hasSize) zoom.onCanvas(imageSize) { ZoomToFit(view, it, fitEdges, panEdges) } }
    val scope = rememberCoroutineScope()

    val tiles = remember(ready) { ready?.let { PaintTiles(paint, it.levels, scope) } }
    DisposableEffect(tiles) {
        tiles?.let(paint::attach)
        onDispose {
            tiles?.let {
                it.leave()
                paint.detach(it)
            }
        }
    }
    LaunchedEffect(tiles, fitter) {
        if (tiles == null || !fitter.hasSize) return@LaunchedEffect
        snapshotFlow { zoom.place(fitter) }.collect { tiles.update(it, view) }
    }

    // The source over the canvas, tiled for the same part of the render.
    val source = (cover as? CanvasCover.Source)?.picture
    val sourceTiles = remember(source) { source?.let { PictureTiles(it, scope) } }
    DisposableEffect(source) {
        source?.drawn()
        onDispose { source?.undrawn() }
    }
    DisposableEffect(sourceTiles) { onDispose { sourceTiles?.leave() } }
    LaunchedEffect(sourceTiles, fitter) {
        if (sourceTiles == null || source == null || !fitter.hasSize) return@LaunchedEffect
        snapshotFlow { zoom.place(fitter) }.collect { sourceTiles.update(sourced(it, imageSize, source), view) }
    }

    // Where the last sample was, in image pixels: the brush's ring.
    var ring by remember { mutableStateOf<Offset?>(null) }

    val paintsNow by rememberUpdatedState(ready != null && open.stage == RetouchStage.Painting && open.touch == PaintTouch.PAINTS)
    val picksNow by rememberUpdatedState(open.touch == PaintTouch.PICKS_FRAME)
    val canPickNow by rememberUpdatedState(open.hasFrameMap)
    val fitterNow by rememberUpdatedState(fitter)
    val openNow by rememberUpdatedState(open)
    val imageSizeNow by rememberUpdatedState(imageSize)
    val fitEdgesNow by rememberUpdatedState(fitEdges)
    val panEdgesNow by rememberUpdatedState(panEdges)

    Box(
        modifier
            .testTag("paint-canvas")
            .clipToBounds()
            .onSizeChanged { measured ->
                val next = measured.toSize()
                view = next
                // Settle crop-to-canvas zoom before the first draw so frame 1 never jumps.
                if (next.width > 0f && imageSizeNow.width > 0f) {
                    zoom.onCanvas(imageSizeNow) { ZoomToFit(next, it, fitEdgesNow, panEdgesNow) }
                }
            }
            .pointerInput(zoom) {
                val slop = viewConfiguration.touchSlop
                fun imagePoint(at: Offset): Offset = zoom.place(fitterNow).toImage(at)
                fun sampleOf(at: Offset, change: PointerInputChange): PaintSample {
                    val point = imagePoint(at)
                    return PaintSample(point.x, point.y, pressureOf(change))
                }
                fun samplesOf(change: PointerInputChange): List<PaintSample> =
                    change.historical.map { sampleOf(it.position, change) } + sampleOf(change.position, change)

                /** One stroke of `id`, begun with `held`, to its lift (at once if `lifted`); ended however the gesture ends. */
                suspend fun AwaitPointerEventScope.stroke(id: PointerId, held: List<PaintSample>, lifted: Boolean = false) {
                    if (!paint.beginStroke(held.first())) return touchLog.debug { "stroke refused" }
                    touchLog.debug { "stroke begun" }
                    try {
                        paint.addSamples(held.drop(1))
                        ring = held.last().let { Offset(it.x, it.y) }
                        while (!lifted) {
                            val event = awaitPointerEvent()
                            // Fingers landing meanwhile are ignored: the stroke goes on.
                            event.changes.forEach { it.consume() }
                            // A pointer gone without a lift (a canceled touch) ends it, or every later touch waits on it.
                            val change = event.changes.firstOrNull { it.id == id }
                            if (change == null) {
                                touchLog.debug { "stroke: its pointer went without a lift" }
                                break
                            }
                            if (!change.pressed) break
                            val samples = samplesOf(change)
                            paint.addSamples(samples)
                            ring = samples.last().let { Offset(it.x, it.y) }
                        }
                    } finally {
                        paint.endStroke()
                        ring = null
                    }
                }

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    zoom.stop()
                    touchLog.debug {
                        val f = fitterNow
                        "down: ${if (paintsNow) "paints" else "moves the view"} (canvas ${openNow.canvas.logName}, " +
                            "${openNow.stage}, ${openNow.touch}, ${if (f.hasSize) "sized" else "no size"}, view $view, ${down.type})"
                    }
                    if (paintsNow && down.type == PointerType.Stylus) {
                        down.consume()
                        return@awaitEachGesture stroke(down.id, listOf(sampleOf(down.position, down)))
                    }
                    if (paintsNow) {
                        // A stroke once it moves or a moment passes; a second finger first makes it a pinch.
                        val held = mutableListOf(sampleOf(down.position, down))
                        var committed = false
                        while (!committed) {
                            val left = FINGER_WAIT_MS - (SystemClock.uptimeMillis() - down.uptimeMillis)
                            val event = withTimeoutOrNull(max(left, 0L)) { awaitPointerEvent() }
                            if (event == null) {
                                committed = true
                                break
                            }
                            if (event.changes.count { it.pressed } >= 2) break
                            val change = event.changes.firstOrNull { it.id == down.id }
                            if (change == null) {
                                touchLog.debug { "touch: its pointer went without a lift" }
                                return@awaitEachGesture
                            }
                            held += samplesOf(change)
                            if (!change.pressed) {
                                // A tap: one dab, its lift already seen.
                                change.consume()
                                return@awaitEachGesture stroke(down.id, held, lifted = true)
                            }
                            change.consume()
                            if ((change.position - down.position).getDistance() > slop) committed = true
                        }
                        if (committed) return@awaitEachGesture stroke(down.id, held)
                    }
                    moveView(zoom, slop, { fitterNow }) { at, fingers ->
                        touchLog.debug { "tap, $fingers finger(s)" }
                        // Sharpest Frame's tap, or two fingers tapped together where the render can tell.
                        if ((fingers == 1 && picksNow) || (fingers == 2 && canPickNow)) {
                            val point = imagePoint(at)
                            paint.pickFrame(point.x, point.y)
                        }
                    }
                }
            }
            .drawBehind {
                // Read so a tile landing redraws.
                tiles?.version?.intValue
                sourceTiles?.version?.intValue
                // The first frame draws before `view` is measured: fitted to the size drawn, not left black.
                val fit = if (fitter.hasSize) fitter else ZoomToFit(size, imageSize, fitEdges, panEdges)
                if (!fit.hasSize) return@drawBehind
                val placement = zoom.place(fit)
                drawIntoCanvas { canvas ->
                    val native = canvas.nativeCanvas
                    if (tiles != null) {
                        tiles.draw(native, placement, size, floorPicture?.takeIf { it.angle == 0.0 }?.base)
                    } else if (floorPicture != null) {
                        drawFloor(native, placement, imageSize, floorPicture)
                    }
                }
                val covered = cover as? CanvasCover.Source
                if (covered != null && sourceTiles != null && source != null) {
                    val right = covered.split?.let { size.width * it } ?: size.width
                    clipRect(right = right) {
                        drawIntoCanvas { sourceTiles.draw(it.nativeCanvas, sourced(placement, imageSize, source), size) }
                    }
                }
                val center = ring ?: if (previewingBrush) {
                    // The clear part's middle, as the image point under it.
                    val mid = Offset(
                        (fitEdges.left + size.width - fitEdges.right) / 2,
                        (fitEdges.top + size.height - fitEdges.bottom) / 2,
                    )
                    placement.toImage(mid)
                } else {
                    null
                }
                if (center != null) {
                    val at = Offset(placement.left + center.x * placement.scale, placement.top + center.y * placement.scale)
                    val radius = paint.brush.radius * placement.scale
                    // Light over dark, so it shows on any picture.
                    drawCircle(Color.Black.copy(alpha = 0.8f), radius, at, style = Stroke(3.dp.toPx()))
                    drawCircle(Color.White.copy(alpha = 0.8f), radius, at, style = Stroke(1.dp.toPx()))
                }
            },
    )
}

private val touchLog = com.deptheos.app.engine.AppLog("paint")

private val floorPaint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
private val floorRect = android.graphics.RectF()

/** The photo's picture stretched over the render at `placement`. */
private fun drawFloor(canvas: android.graphics.Canvas, placement: Placement, image: Size, picture: PanePicture) {
    floorRect.set(
        placement.left, placement.top, placement.left + image.width * placement.scale, placement.top + image.height * placement.scale,
    )
    canvas.drawBitmap(picture.base, null, floorRect, floorPaint)
}

/** `placement` of the render, for `source` drawn over the same part of it whatever its own size. */
private fun sourced(placement: Placement, render: Size, source: PanePicture): Placement {
    val width = source.size.width.toFloat()
    if (width <= 0f || render.width <= 0f) return placement
    return Placement(placement.scale * render.width / width, placement.left, placement.top)
}

/** A stylus's pressure, light and medium counting more than linear, as in drawing apps; a finger paints fully. */
private fun pressureOf(change: PointerInputChange): Float {
    if (change.type != PointerType.Stylus) return 1f
    return max(sqrt(change.pressure.coerceIn(0f, 1f)), LEAST_PRESSURE)
}

/**
 * Pan and pinch the view to the last lift, as `TiledPicture` does; a
 * touch that never moved is a tap, told with where it was and how many
 * fingers it had.
 */
private suspend fun AwaitPointerEventScope.moveView(
    zoom: ViewerZoom,
    slop: Float,
    fitter: () -> ZoomToFit,
    onTap: (Offset, Int) -> Unit,
) {
    var moving = false
    var slopZoom = 1f
    var slopPan = Offset.Zero
    var fingers = 1
    var at = currentEvent.changes.firstOrNull()?.position ?: Offset.Zero
    val began = SystemClock.uptimeMillis()
    while (true) {
        val event = awaitPointerEvent()
        val pressed = event.changes.count { it.pressed }
        fingers = max(fingers, pressed)
        val change = event.calculateZoom()
        val pan = event.calculatePan()
        if (!moving) {
            slopZoom *= change
            slopPan += pan
            val span = event.calculateCentroidSize(useCurrent = false)
            moving = abs(1 - slopZoom) * span > slop || slopPan.getDistance() > slop
        }
        val centroid = event.calculateCentroid(useCurrent = true)
        if (centroid.isSpecified) at = centroid
        if (moving && centroid.isSpecified) {
            val f = fitter()
            if (f.hasSize && (change != 1f || pan != Offset.Zero)) {
                val placement = zoom.place(f)
                val (relative, center) = f.transformed(placement, centroid - pan, centroid, change)
                zoom.set(relative, center)
            }
            event.changes.forEach { if (it.positionChanged()) it.consume() }
        }
        if (event.changes.none { it.pressed }) break
    }
    if (!moving && SystemClock.uptimeMillis() - began < TAP_MS) onTap(at, fingers)
}

/** Long enough for a second finger to make a pinch; after, one landing is ignored. */
private const val FINGER_WAIT_MS = 250L
/** Longer is a hold, not a tap. */
private const val TAP_MS = 400L
/** So a feather-light touch still shows. */
private const val LEAST_PRESSURE = 0.05f
