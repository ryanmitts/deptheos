package com.deptheos.app.ui.viewer

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import com.deptheos.app.engine.AppLog
import androidx.compose.ui.util.lerp
import java.lang.ref.WeakReference
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The viewer's zoom, as iOS's `ViewerZoom` and `ZoomSync`: a share of fit
 * (`relative`, 1 at fit) and the picture's point at the pane's middle as
 * fractions of its size. Panes given the same one show the same part of
 * their pictures, whatever their sizes. Held by the model, so it outlasts
 * a configuration change; main thread only.
 *
 * A cropped render's pane measures it against the crop (ADR-171),
 * Retouch's canvas against the whole render: each converts it from the
 * other's as it takes it (`onCanvas`, `inPane`), so both show the same
 * part at the same scale.
 */
@Stable
class ViewerZoom {
    var relative by mutableFloatStateOf(1f)
        private set
    var center by mutableStateOf(Offset(0.5f, 0.5f))
        private set

    /** The picture last fitted for, by identity (`showing`), not kept from going. */
    private var shown = WeakReference<Any>(null)
    /** A double tap's, a fit's or a fling's. */
    private var motion: Job? = null
    /** What `relative` and `center` are measured against. Not state: telling it redraws nothing. */
    private var terms: ZoomTerms = ZoomTerms.Pane(null)

    /** Give or take rounding. */
    val isFitted: Boolean get() = abs(relative - 1f) <= 0.002f

    /** Fit at once. */
    fun fit() {
        stop()
        set(1f, Offset(0.5f, 0.5f))
        // Fit is fit in whatever shows it.
        terms = ZoomTerms.Pane(null)
    }

    /** Fit, in an animation run in `scope`. */
    fun fitAnimated(scope: CoroutineScope) = animate(scope, 1f, Offset(0.5f, 0.5f))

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
        this.relative = relative
        this.center = center
    }

    /** The animation running, for a gesture taking over. */
    fun stop() {
        motion?.cancel()
        motion = null
    }

    /** To `relative` and `center`: the zoom eased in its logarithm, so it reads as even. */
    fun animate(scope: CoroutineScope, relative: Float, center: Offset) {
        stop()
        val (fromRelative, fromCenter) = this.relative to this.center
        motion = scope.launch {
            val progress = Animatable(0f)
            progress.animateTo(1f, tween(ANIMATION_MS)) {
                val t = value
                set(
                    exp(lerp(ln(fromRelative), ln(relative), t)),
                    Offset(lerp(fromCenter.x, center.x, t), lerp(fromCenter.y, center.y, t)),
                )
            }
        }
    }

    /**
     * Retouch's canvas, fitting the whole render of size `image`, takes the
     * zoom; one a crop's pane measured is converted. `fitter` makes the
     * canvas's fitter for a picture of a size.
     */
    fun onCanvas(image: Size, fitter: (Size) -> ZoomToFit) {
        val was = terms
        terms = ZoomTerms.Canvas
        val window = (was as? ZoomTerms.Pane)?.window ?: return
        val crop = Rect(window.left * image.width, window.top * image.height, window.right * image.width, window.bottom * image.height)
        convert(fitter(crop.size), crop, fitter(image), Rect(Offset.Zero, image))
    }

    /**
     * A pane showing `window` of a picture of size `picture` (`null`, the
     * whole) takes the zoom; one Retouch's canvas measured is converted
     * into a crop's window, and kept as it is for the whole. `fitter` makes the pane's fitter for a picture
     * of a size.
     */
    fun inPane(window: IntRect?, picture: IntSize, fitter: (Size) -> ZoomToFit) {
        // The whole picture, as the canvas measures it: a crop's pane may still convert.
        if (window == null) {
            if (terms != ZoomTerms.Canvas) terms = ZoomTerms.Pane(null)
            return
        }
        if (picture.width <= 0 || picture.height <= 0) return
        val was = terms
        val (w, h) = picture.width.toFloat() to picture.height.toFloat()
        terms = ZoomTerms.Pane(Rect(window.left / w, window.top / h, window.right / w, window.bottom / h))
        if (was != ZoomTerms.Canvas) return
        val whole = Rect(Offset.Zero, Size(picture.width.toFloat(), picture.height.toFloat()))
        val crop = Rect(window.left.toFloat(), window.top.toFloat(), window.right.toFloat(), window.bottom.toFloat())
        convert(fitter(whole.size), whole, fitter(crop.size), crop)
    }

    /** The part `from` shows of `fromRect` (in the picture's pixels), at the same scale, measured by `to` over `toRect`. */
    private fun convert(from: ZoomToFit, fromRect: Rect, to: ZoomToFit, toRect: Rect) {
        if (!from.hasSize || !to.hasSize || toRect.width <= 0f || toRect.height <= 0f) return
        stop()
        val placement = from.place(relative, center)
        val middle = from.centerOf(placement)
        val x = fromRect.left + middle.x * fromRect.width - toRect.left
        val y = fromRect.top + middle.y * fromRect.height - toRect.top
        set(placement.scale / to.fit, Offset(x / toRect.width, y / toRect.height))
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

/** What a zoom is measured against: a pane's crop (fractions of its picture; `null`, the whole), or Retouch's canvas. */
private sealed interface ZoomTerms {
    data class Pane(val window: Rect?) : ZoomTerms
    data object Canvas : ZoomTerms

    val logName: String
        get() = when (this) {
            is Pane -> if (window == null) "the whole picture" else "a crop"
            Canvas -> "Retouch's canvas"
        }
}

private val zoomLog = AppLog("state")
