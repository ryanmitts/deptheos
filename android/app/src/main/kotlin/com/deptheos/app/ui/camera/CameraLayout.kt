package com.deptheos.app.ui.camera

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min

/**
 * Where the viewfinder and controls go, from the window's and the
 * picture's shapes, as iOS's camera lays them out (ADR-162). The picture
 * is fitted whole first and the controls take the room left; every
 * layout has the same controls in the same order.
 *
 * Lifecycle: overlaid, below or beside, derived each time by `of` from
 * the window's size, never stored; `CameraScreen` logs each change.
 *
 *     overlaid: the viewfinder across the window, the bars over it;
 *               centered where the picture then ends above the shutter
 *               (a phone upright), else pinned to the top (a short phone)
 *     below:    the viewfinder at the top, the controls under it (a tablet upright)
 *     beside:   the viewfinder leading, every control in the trailing
 *               column (a phone on its side, a tablet); `tight` on a short window
 *
 * Of `below` and `beside`, the bigger picture wins.
 */
sealed interface CameraLayout {
    /** `pinned`: the picture's height at the top; `null` centers it on the window. */
    data class Overlaid(val pinned: Dp?) : CameraLayout
    /** The picture's height. */
    data class Below(val picture: Dp) : CameraLayout
    /** The column's width, inside its padding. */
    data class Beside(val column: Dp, val tight: Boolean) : CameraLayout

    val name: String
        get() = when (this) {
            is Overlaid -> if (pinned == null) "overlaid" else "overlaid, pinned"
            is Below -> "below"
            is Beside -> if (tight) "beside, tight" else "beside"
        }

    companion object {
        /** `padding`'s default, kept from the window's edges. */
        val EDGE = 16.dp
        /** The shutter's outer ring's diameter. */
        val SHUTTER = 78.dp
        /** The least width beside the picture: the step slider stays usable. */
        val COLUMN = 320.dp
        /** On a short window: the mode switch beside the shutter. */
        val TIGHT_COLUMN = 280.dp
        /** Under this height the window is short: the column is `tight`. */
        val TIGHT_HEIGHT = 480.dp
        /** Kept under the picture for the bracket's controls, hint, mode row and shutter, so it is one size in both modes. */
        val CONTROLS = 320.dp

        /**
         * `picture` is width over height as shown; `window` the space
         * inside the system bars, `full` with them. `phoneUpright`: a
         * narrow window taller than wide.
         */
        fun of(window: DpSize, full: DpSize, picture: Float, phoneUpright: Boolean): CameraLayout {
            if (window.width <= 0.dp || window.height <= 0.dp) return Overlaid(null)
            // Centered on the whole window, the picture ends above the shutter: the controls cover only its lower edge.
            val centered = fitted(picture, full)
            val inset = (full.height - window.height) / 2
            val shutterTop = inset + window.height - EDGE - SHUTTER
            if ((full.height + centered.height) / 2 <= shutterTop) return Overlaid(null)
            if (phoneUpright) return Overlaid(min(window.height, window.width / picture))
            val tight = window.height < TIGHT_HEIGHT
            val beside = fitted(picture, DpSize(window.width - (if (tight) TIGHT_COLUMN else COLUMN) - EDGE * 2, window.height))
            val below = fitted(picture, DpSize(window.width, window.height - CONTROLS))
            return if (area(beside) >= area(below)) {
                Beside(window.width - EDGE * 2 - beside.width, tight)
            } else {
                Below(below.height)
            }
        }

        /** Of `aspect` (width over height). */
        fun fitted(aspect: Float, room: DpSize): DpSize {
            if (room.width <= 0.dp || room.height <= 0.dp || aspect <= 0f) return DpSize(0.dp, 0.dp)
            val width = min(room.width, room.height * aspect)
            return DpSize(width, width / aspect)
        }

        private fun area(size: DpSize): Float = size.width.value * size.height.value
    }
}
