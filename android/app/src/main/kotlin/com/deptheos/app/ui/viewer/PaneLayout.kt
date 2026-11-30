package com.deptheos.app.ui.viewer

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntSize
import uniffi.deptheos_ffi.Pane
import uniffi.deptheos_ffi.PaneFraming
import uniffi.deptheos_ffi.PicturePoint
import uniffi.deptheos_ffi.Reframe

/**
 * How `pane` shows a render of `width` × `height` stored pixels under
 * `reframe`, its canvas kept where `pin` has it (`AdjustStatus.pin`). Every
 * answer is the engine's (ADR-149), its object let go of after each.
 */
data class RenderFraming(
    val width: UInt,
    val height: UInt,
    val reframe: Reframe,
    val pin: Reframe?,
    val pane: Pane,
) {
    fun <T> use(ask: (PaneFraming) -> T): T = PaneFraming(width, height, reframe, pane).use { framing ->
        if (pin == null) ask(framing) else framing.pinned(pin).use(ask)
    }

    /** The size of a picture drawn at `angle`. */
    fun size(angle: Double): IntSize = use { it.heldAt(angle) }.let { IntSize(it.x.toInt(), it.y.toInt()) }

    /** Where the canvas of a picture drawn at `angle` lies on that at `held`. */
    fun offset(angle: Double, held: Double): Offset =
        use { it.offsetOf(angle, held) }.let { Offset(it.x.toFloat(), it.y.toFloat()) }

    /** Where the canvas at the angle now lies on that at `held`. */
    fun offsetOn(held: Double): Offset = use { it.offsetOn(held) }.let { Offset(it.x.toFloat(), it.y.toFloat()) }

    /** Point `p` of the photo on the canvas at `from`, on the canvas at `to`. */
    fun samePoint(from: Double, to: Double, p: Offset): Offset =
        use { it.samePoint(from, to, PicturePoint(p.x.toDouble(), p.y.toDouble())) }
            .let { Offset(it.x.toFloat(), it.y.toFloat()) }
}

/**
 * Where a picture of any angle lies in the result's pane or the crop tool:
 * the engine says which part of it shows (`PaneFraming.partOf`, ADR-149).
 */
data class PaneLayout(
    val framing: RenderFraming,
    /** The crop tool's: the angle of the canvas laid out; `null` in the result's pane, which shows its part alone. */
    val canvas: Double?,
    /** In the picture's pixels, past its edges where its canvas is another angle's. */
    val part: Rect,
) {
    companion object {
        /** For a picture drawn at `angle`. */
        fun of(framing: RenderFraming, canvas: Double?, angle: Double): PaneLayout {
            val part = framing.use { it.partOf(angle, canvas ?: 0.0) }
            return PaneLayout(
                framing,
                canvas,
                Rect(part.left.toFloat(), part.top.toFloat(), part.right.toFloat(), part.bottom.toFloat()),
            )
        }
    }
}
