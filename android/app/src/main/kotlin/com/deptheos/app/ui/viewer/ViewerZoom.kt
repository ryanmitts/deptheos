package com.deptheos.app.ui.viewer

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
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

    /** Give or take rounding. */
    val isFitted: Boolean get() = abs(relative - 1f) <= 0.002f

    /** Fit at once. */
    fun fit() {
        stop()
        set(1f, Offset(0.5f, 0.5f))
    }

    /** Fit, in an animation run in `scope`. */
    fun fitAnimated(scope: CoroutineScope) = animate(scope, 1f, Offset(0.5f, 0.5f))

    /** Fitted for `picture` unless it is the one shown already. */
    fun showing(picture: Any) {
        if (picture === shown.get()) return
        shown = WeakReference(picture)
        fit()
    }

    /** `old`, if it is the picture fitted for, is now `new`: the same picture drawn again, its zoom kept. */
    fun replaced(old: Any, new: Any) {
        if (old === shown.get()) shown = WeakReference(new)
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

    /** `body`, as the one motion running, stopped by the next. */
    fun run(scope: CoroutineScope, body: suspend () -> Unit) {
        stop()
        motion = scope.launch { body() }
    }

    private companion object {
        const val ANIMATION_MS = 300
    }
}
