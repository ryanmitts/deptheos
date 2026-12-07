package com.deptheos.app.ui.viewer

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import kotlin.math.max
import kotlin.math.min

/** Edges in pixels. */
data class Edges(val left: Float = 0f, val top: Float = 0f, val right: Float = 0f, val bottom: Float = 0f) {
    companion object {
        val Zero = Edges()
    }
}

/**
 * Where a picture sits in a pane: `scale` screen pixels per full-size
 * pixel, its top-left at `left`, `top` in the pane's pixels.
 */
data class Placement(val scale: Float, val left: Float, val top: Float) {
    /** The pane's point `at`, in full-size pixels. */
    fun toImage(at: Offset) = Offset((at.x - left) / scale, (at.y - top) / scale)
}

/**
 * Zoom to fit for one pane, as iOS's `Views/ZoomToFit.swift` (ADR-164): at
 * fit the picture fills the clear area between the controls (`fitInsets`),
 * centered, while the pane stays full bleed. Zoomed in, it can be dragged
 * as far as `panMargins` past the controls, ramped in over the first half
 * of fit. It zooms in to 800% (eight screen pixels per image pixel) or 16
 * times fit, whichever is further, and out to a quarter of fit.
 *
 * Zoom is held as a share of fit (`relative`, 1 at fit) and the picture's
 * point at the pane's middle, as fractions of its size (`ViewerZoom`), so
 * panes of other sizes share it.
 */
class ZoomToFit(
    private val view: Size,
    private val image: Size,
    fitInsets: Edges,
    private val panMargins: Edges,
) {
    /** `fitInsets`, or none when the clear rect would leave the photo under 52% of the pane's width or 35% of its height. */
    private val insets: Edges = run {
        val w = view.width - fitInsets.left - fitInsets.right
        val h = view.height - fitInsets.top - fitInsets.bottom
        if (view.width <= 0f || view.height <= 0f || w < view.width * 0.52f || h < view.height * 0.35f) {
            Edges.Zero
        } else {
            fitInsets
        }
    }
    private val clearWidth = view.width - insets.left - insets.right
    private val clearHeight = view.height - insets.top - insets.bottom

    /** Screen pixels per image pixel at fit; 1 until both have a size. */
    val fit: Float =
        if (image.width <= 0f || image.height <= 0f || clearWidth <= 0f || clearHeight <= 0f) {
            1f
        } else {
            min(clearWidth / image.width, clearHeight / image.height)
        }

    /** 800% or 16 times fit, whichever is further, as a share of fit. */
    val maxRelative: Float = max(8f, fit * 16f) / fit

    val hasSize: Boolean get() = view.width > 0f && image.width > 0f

    fun clampRelative(relative: Float) = relative.coerceIn(MIN_RELATIVE, maxRelative)

    /** Where `zoom` puts the picture, kept inside what a drag may reach. */
    fun place(relative: Float, center: Offset): Placement {
        val scale = fit * clampRelative(relative)
        val offset = clamp(offsetOf(center, scale), scale)
        return Placement(scale, -offset.x, -offset.y)
    }

    /** The image point at the pane's middle, as fractions, for `placement`. */
    fun centerOf(placement: Placement): Offset {
        val middle = placement.toImage(Offset(view.width / 2, view.height / 2))
        return Offset(middle.x / image.width, middle.y / image.height)
    }

    /**
     * The zoom after a pinch or drag from `placement`: scaled by `zoom`
     * about `from` (the fingers' middle before), moved to `to`.
     */
    fun transformed(placement: Placement, from: Offset, to: Offset, zoom: Float): Pair<Float, Offset> {
        val relative = clampRelative(placement.scale * zoom / fit)
        val scale = fit * relative
        val under = placement.toImage(from)
        val offset = clamp(Offset(under.x * scale - to.x, under.y * scale - to.y), scale)
        return relative to centerOf(Placement(scale, -offset.x, -offset.y))
    }

    /** `placement` moved by `by` pixels, kept in reach. */
    fun moved(placement: Placement, by: Offset): Placement {
        val offset = clamp(Offset(-placement.left - by.x, -placement.top - by.y), placement.scale)
        return Placement(placement.scale, -offset.x, -offset.y)
    }

    /**
     * Double tap: fit to 100% centered on `at` (in the pane), any other
     * zoom back to fit. A picture whose 100% is hardly past fit goes to
     * twice fit instead.
     */
    fun toggled(placement: Placement, at: Offset, isFitted: Boolean): Pair<Float, Offset> {
        if (!isFitted) return 1f to centerOf(place(1f, Offset(0.5f, 0.5f)))
        var target = 1f
        if (target < fit * 1.25f) target = fit * 2f
        val relative = clampRelative(target / fit)
        val point = placement.toImage(at)
        val center = Offset(point.x / image.width, point.y / image.height)
        return relative to centerOf(place(relative, center))
    }

    /** The pane's top-left in the scaled picture's pixels, with `center` in the middle. */
    private fun offsetOf(center: Offset, scale: Float) =
        Offset(center.x * image.width * scale - view.width / 2, center.y * image.height * scale - view.height / 2)

    /**
     * Inside the picture and its insets, as a drag would be: centered in the
     * clear rect where the picture is smaller, and `panMargins` past it ramped
     * in as it zooms past fit.
     */
    private fun clamp(offset: Offset, scale: Float): Offset {
        val width = image.width * scale
        val height = image.height * scale
        val share = ((scale - fit) / (fit * 0.5f)).coerceIn(0f, 1f)
        val extraX = max((clearWidth - width) / 2, 0f)
        val extraY = max((clearHeight - height) / 2, 0f)
        val left = insets.left + extraX + max(panMargins.left - insets.left, 0f) * share
        val right = insets.right + extraX + max(panMargins.right - insets.right, 0f) * share
        val top = insets.top + extraY + max(panMargins.top - insets.top, 0f) * share
        val bottom = insets.bottom + extraY + max(panMargins.bottom - insets.bottom, 0f) * share
        return Offset(
            offset.x.coerceIn(-left, max(width - view.width + right, -left)),
            offset.y.coerceIn(-top, max(height - view.height + bottom, -top)),
        )
    }

    companion object {
        /** A pinch goes down to a quarter of fit. */
        const val MIN_RELATIVE = 0.25f
    }
}
