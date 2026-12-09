package com.deptheos.app.ui.viewer

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.util.lerp
import com.deptheos.app.engine.AppLog
import java.lang.ref.WeakReference
import kotlin.math.exp
import kotlin.math.ln
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The viewer's zoom pose.
 *
 * Lifecycle: `Fitted` (filling the clear region between floating controls)
 * or `Free` (zoomed or panned freely, with `relative` measured against the
 * full pane so sheet and sidebar changes never shift or rescale it).
 * Changed only by `ViewerZoom`'s methods.
 *
 *     fitted ──pinch, double tap──▶ free
 *     free ──double tap, Zoom to Fit, new stack or picture──▶ fitted
 */
sealed interface ZoomPose {
    data object Fitted : ZoomPose
    data class Free(val relative: Float, val center: Offset) : ZoomPose
}

/**
 * The viewer's zoom, as iOS's `ViewerZoom` and `ZoomSync`: either fitted
 * into the clear area between controls, or zoomed freely by a share of
 * full-pane fit (`relative`) and the picture's point at the pane's middle
 * as fractions of its size. Panes given the same one show the same part of
 * their pictures, whatever their sizes. Held by the model, so it outlasts
 * a configuration change; main thread only.
 *
 * A cropped render's pane measures it against the crop (ADR-171),
 * Retouch's canvas against the whole render: each converts it from the
 * other's as it takes it (`onCanvas`, `inPane`), so both show the same
 * part at the same scale. Between panes whose canvases differ in angle
 * (ADR-136), the same point stays in the middle.
 */
@Stable
class ViewerZoom {
    var pose: ZoomPose by mutableStateOf(ZoomPose.Fitted)
        private set

    val isFitted: Boolean get() = pose is ZoomPose.Fitted

    val relative: Float
        get() = when (val p = pose) {
            ZoomPose.Fitted -> 1f
            is ZoomPose.Free -> p.relative
        }

    val center: Offset
        get() = when (val p = pose) {
            ZoomPose.Fitted -> Offset(0.5f, 0.5f)
            is ZoomPose.Free -> p.center
        }

    /** The picture last fitted for, by identity (`showing`), not kept from going. */
    private var shown = WeakReference<Any>(null)
    /** A double tap's, a fit's or a fling's. */
    private var motion: Job? = null
    /** What `pose` is measured against. Not state: telling it redraws nothing. */
    private var terms: ZoomTerms = ZoomTerms.Pane(null, null)
    /** Latest clear-fit target `(fitRelative, fitCenter)` for animated Zoom to Fit from the bar. */
    private var lastFitTarget: Pair<Float, Offset> = 1f to Offset(0.5f, 0.5f)

    /** Where this zoom places the picture using `fitter`. */
    fun place(fitter: ZoomToFit): Placement = when (val p = pose) {
        ZoomPose.Fitted -> fitter.placeFitted()
        is ZoomPose.Free -> fitter.place(p.relative, p.center, fitted = false)
    }

    /** Fit at once. */
    fun fit() {
        stop()
        pose = ZoomPose.Fitted
        // Fit is fit in whatever shows it.
        terms = ZoomTerms.Pane(null, null)
    }

    /** Fit, in an animation run in `scope` toward the latest pane's clear fit. */
    fun fitAnimated(scope: CoroutineScope) {
        if (isFitted) return
        val (targetRelative, targetCenter) = lastFitTarget
        animateTo(scope, targetRelative, targetCenter, endFitted = true)
    }

    /** Fit, in an animation run in `scope` toward `fitter`'s clear fit. */
    fun fitAnimated(scope: CoroutineScope, fitter: ZoomToFit) {
        if (isFitted) return
        animateTo(scope, fitter.fitRelative, fitter.fitCenter, endFitted = true)
    }

    /** Fitted for `picture` unless it is the one shown already. */
    fun showing(picture: Any) {
        if (picture === shown.get()) return
        shown = WeakReference(picture)
        fit()
    }

    /** `old` made again as `new` (the same render with its paint): shown at the same zoom, not fitted. */
    fun replaced(old: Any, new: Any) {
        if (shown.get() === old) shown = WeakReference(new)
    }

    /** What a gesture or a motion made it. */
    fun set(relative: Float, center: Offset) {
        pose = ZoomPose.Free(relative, center)
    }

    /** The animation running, for a gesture taking over. */
    fun stop() {
        motion?.cancel()
        motion = null
    }

    /** To `relative` and `center`: the zoom eased in its logarithm, so it reads as even. */
    fun animate(scope: CoroutineScope, relative: Float, center: Offset) {
        animateTo(scope, relative, center, endFitted = false)
    }

    /** Double tap on `at` using `fitter`: fit → 100%, or zoomed → fit. */
    fun toggleDoubleTap(scope: CoroutineScope, fitter: ZoomToFit, at: Offset) {
        if (!isFitted) {
            fitAnimated(scope, fitter)
            return
        }
        val start = fitter.placeFitted()
        val (targetRelative, targetCenter) = fitter.zoomedIn(start, at)
        animateFrom(scope, fitter.fitRelative, fitter.fitCenter, targetRelative, targetCenter, endFitted = false)
    }

    private fun animateTo(scope: CoroutineScope, targetRelative: Float, targetCenter: Offset, endFitted: Boolean) {
        val current = pose
        val (fromRelative, fromCenter) = when (current) {
            ZoomPose.Fitted -> lastFitTarget
            is ZoomPose.Free -> current.relative to current.center
        }
        animateFrom(scope, fromRelative, fromCenter, targetRelative, targetCenter, endFitted)
    }

    private fun animateFrom(
        scope: CoroutineScope,
        fromRelative: Float,
        fromCenter: Offset,
        targetRelative: Float,
        targetCenter: Offset,
        endFitted: Boolean,
    ) {
        stop()
        val safeFrom = fromRelative.coerceAtLeast(0.01f)
        val safeTarget = targetRelative.coerceAtLeast(0.01f)
        motion = scope.launch {
            val progress = Animatable(0f)
            progress.animateTo(1f, tween(ANIMATION_MS)) {
                val t = value
                pose = ZoomPose.Free(
                    exp(lerp(ln(safeFrom), ln(safeTarget), t)),
                    Offset(lerp(fromCenter.x, targetCenter.x, t), lerp(fromCenter.y, targetCenter.y, t)),
                )
            }
            if (endFitted) pose = ZoomPose.Fitted
        }
    }

    /**
     * Retouch's canvas, fitting the whole render of size `image`, takes the
     * zoom; one a crop's pane measured is converted. `fitter` makes the
     * canvas's fitter for a picture of a size.
     */
    fun onCanvas(image: Size, fitter: (Size) -> ZoomToFit) {
        val current = fitter(image)
        if (current.hasSize) lastFitTarget = current.fitRelative to current.fitCenter
        val was = terms
        terms = ZoomTerms.Canvas
        if (isFitted) return
        val pane = was as? ZoomTerms.Pane ?: return
        val from = pane.span
        if (from?.layout != null && from.angle != 0.0) return move(from, from.layout.level(), true, fitter)
        val window = pane.window ?: return
        val crop = Rect(window.left * image.width, window.top * image.height, window.right * image.width, window.bottom * image.height)
        convert(fitter(crop.size), crop, current, Rect(Offset.Zero, image))
    }

    /**
     * A pane showing a picture of size `picture`, drawn at `angle`, where
     * `layout` says (`null`, the whole) takes the zoom; one Retouch's
     * canvas measured is converted into a crop's window, and kept as it is
     * for the whole. `fitter` makes the pane's fitter for a picture of a
     * size.
     */
    fun inPane(layout: PaneLayout?, angle: Double, picture: IntSize, fitter: (Size) -> ZoomToFit) {
        if (picture.width <= 0 || picture.height <= 0) return
        val size = Size(picture.width.toFloat(), picture.height.toFloat())
        val part = layout?.part ?: Rect(Offset.Zero, size)
        val current = fitter(part.size)
        if (current.hasSize) lastFitTarget = current.fitRelative to current.fitCenter
        val span = when (val canvas = layout?.canvas) {
            null -> ZoomSpan(angle, size, part, layout)
            else -> ZoomSpan(canvas, part.size, Rect(Offset.Zero, part.size), layout)
        }
        val was = terms
        val window = span.window
        if (was is ZoomTerms.Pane) {
            terms = ZoomTerms.Pane(window, span)
            val from = was.span
            if (from != null && from.turnsInto(span) && !isFitted) {
                move(from, span, from.layout != null && layout != null, fitter)
            }
            return
        }
        if (isFitted) {
            terms = ZoomTerms.Pane(window, span)
            return
        }
        if (layout != null && span.angle != 0.0) {
            terms = ZoomTerms.Pane(null, span)
            return move(layout.level(), span, true, fitter)
        }
        // The whole picture, as the canvas measures it: a crop's pane may still convert.
        if (window == null) return
        terms = ZoomTerms.Pane(window, span)
        convert(fitter(size), Rect(Offset.Zero, size), current, part)
    }

    /**
     * The middle of `from` in the middle of `to`, on canvases of two
     * angles: where they lie over each other in panes that straighten, else
     * the same point of the photo. At the same scale if `keepsScale`, else
     * the same share of fit.
     */
    private fun move(from: ZoomSpan, to: ZoomSpan, keepsScale: Boolean, fitter: (Size) -> ZoomToFit) {
        val framing = (to.layout ?: from.layout)?.framing ?: return
        val (fitFrom, fitTo) = fitter(from.rect.size) to fitter(to.rect.size)
        if (!fitFrom.hasSize || !fitTo.hasSize) return
        val free = pose as? ZoomPose.Free ?: return
        stop()
        val placement = fitFrom.place(free.relative, free.center, fitted = false)
        val middle = fitFrom.centerOf(placement)
        val at = Offset(from.rect.left + middle.x * from.rect.width, from.rect.top + middle.y * from.rect.height)
        val on = if (from.layout != null && to.layout != null) {
            at + framing.offset(from.angle, to.angle)
        } else {
            // A frame or the map can be drawn smaller than the render.
            val (a, b) = framing.size(from.angle) to framing.size(to.angle)
            val p = Offset(at.x / from.canvas.width * a.width, at.y / from.canvas.height * a.height)
            val same = framing.samePoint(from.angle, to.angle, p)
            Offset(same.x / b.width * to.canvas.width, same.y / b.height * to.canvas.height)
        }
        set(
            if (keepsScale) placement.scale / fitTo.viewFit else free.relative,
            Offset((on.x - to.rect.left) / to.rect.width, (on.y - to.rect.top) / to.rect.height),
        )
        zoomLog.debug { "zoom: measured on another angle's canvas" }
    }

    /** The part `from` shows of `fromRect` (in the picture's pixels), at the same scale, measured by `to` over `toRect`. */
    private fun convert(from: ZoomToFit, fromRect: Rect, to: ZoomToFit, toRect: Rect) {
        if (!from.hasSize || !to.hasSize || toRect.width <= 0f || toRect.height <= 0f) return
        val free = pose as? ZoomPose.Free ?: return
        stop()
        val placement = from.place(free.relative, free.center, fitted = false)
        val middle = from.centerOf(placement)
        val x = fromRect.left + middle.x * fromRect.width - toRect.left
        val y = fromRect.top + middle.y * fromRect.height - toRect.top
        set(placement.scale / to.viewFit, Offset(x / toRect.width, y / toRect.height))
        zoomLog.debug { "zoom: measured as ${terms.logName}" }
    }

    /** `body`, as the one motion running, stopped by the next. */
    fun run(scope: CoroutineScope, body: suspend () -> Unit) {
        stop()
        motion = scope.launch { body() }
    }

    private companion object {
        const val ANIMATION_MS = 300
    }
}

/** `rect` of a `canvas` at `angle`, shown where `layout` says (`null`, unstraightened). */
private data class ZoomSpan(val angle: Double, val canvas: Size, val rect: Rect, val layout: PaneLayout?) {
    /** An unstraightened crop, as fractions of its canvas; `null` for the whole, or straightened. */
    val window: Rect?
        get() {
            if (angle != 0.0 || rect == Rect(Offset.Zero, canvas)) return null
            val (w, h) = canvas.width to canvas.height
            return Rect(rect.left / w, rect.top / h, rect.right / w, rect.bottom / h)
        }

    /**
     * `to` shows another canvas of this render, either one straightened.
     * The result's pane is its crop, whatever angle its picture is of.
     */
    fun turnsInto(to: ZoomSpan): Boolean {
        val (a, b) = (layout ?: return to.layout != null && to.angle != 0.0) to
            (to.layout ?: return angle != 0.0)
        if (angle == 0.0 && to.angle == 0.0) return false
        val bothCrops = a.canvas == null && b.canvas == null
        return !bothCrops && (a.canvas == null || b.canvas == null || angle != to.angle)
    }
}

/** The render's whole canvas unstraightened, as Retouch's canvas fits it. */
private fun PaneLayout.level(): ZoomSpan {
    val size = framing.size(0.0).let { Size(it.width.toFloat(), it.height.toFloat()) }
    return ZoomSpan(0.0, size, Rect(Offset.Zero, size), null)
}

/** What a zoom is measured against: a pane's crop (fractions of its picture; `null`, the whole) and what it shows, or Retouch's canvas. */
private sealed interface ZoomTerms {
    data class Pane(val window: Rect?, val span: ZoomSpan?) : ZoomTerms
    data object Canvas : ZoomTerms

    val logName: String
        get() = when (this) {
            is Pane -> if (window == null) "the whole picture" else "a crop"
            Canvas -> "Retouch's canvas"
        }
}

private val zoomLog = AppLog("state")
