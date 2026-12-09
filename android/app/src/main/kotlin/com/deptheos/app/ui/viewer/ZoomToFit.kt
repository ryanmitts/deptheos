package com.deptheos.app.ui.viewer

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import kotlin.math.max
import kotlin.math.min

/** Edges in pixels; `kept` ones are fitted between however little room they leave (a modal sheet's). */
data class Edges(
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 0f,
    val bottom: Float = 0f,
    val kept: Boolean = false,
) {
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
 * centered, while the pane stays full bleed. Once zoomed in (`!fitted`),
 * scale is measured against the full pane (`viewFit`) rather than the
 * clear area, so opening, closing or resizing a sheet or sidebar never
 * rescales or shifts a zoomed photo. Zoomed in, it can be dragged as far
 * as `panMargins` past the controls, ramped in over the first half of fit.
 * It zooms in to 800% (eight screen pixels per image pixel) or 16 times
 * fit, whichever is further, and out to a quarter of fit.
 */
class ZoomToFit(
    private val view: Size,
    private val image: Size,
    fitInsets: Edges,
    private val panMargins: Edges,
) {
    /** `fitInsets`, or none when the clear rect would leave the photo under 52% of the pane's width or 35% of its height and they aren't kept. */
    private val insets: Edges = run {
        val w = view.width - fitInsets.left - fitInsets.right
        val h = view.height - fitInsets.top - fitInsets.bottom
        val small = w < view.width * 0.52f || h < view.height * 0.35f
        if (view.width <= 0f || view.height <= 0f || w <= 0f || h <= 0f || (small && !fitInsets.kept)) {
            Edges.Zero
        } else {
            fitInsets
        }
    }
    private val clearWidth = view.width - insets.left - insets.right
    private val clearHeight = view.height - insets.top - insets.bottom

    /** Screen pixels per image pixel fitting the full pane, independent of `fitInsets`. */
    val viewFit: Float =
        if (image.width <= 0f || image.height <= 0f || view.width <= 0f || view.height <= 0f) {
            1f
        } else {
            min(view.width / image.width, view.height / image.height)
        }

    /** Screen pixels per image pixel fitting the clear area; 1 until both have a size. */
    val fit: Float =
        if (image.width <= 0f || image.height <= 0f || clearWidth <= 0f || clearHeight <= 0f) {
            1f
        } else {
            min(clearWidth / image.width, clearHeight / image.height)
        }

    /** `fit` expressed as a multiple of `viewFit`, for animating smoothly to fit. */
    val fitRelative: Float = if (viewFit > 0f) fit / viewFit else 1f

    /** Minimum zoom relative to `viewFit` (a quarter of clear fit). */
    val minRelative: Float = fitRelative * MIN_RELATIVE

    /** 800% or 16 times full-pane fit, whichever is further, as a share of `viewFit`. */
    val maxRelative: Float = max(8f, viewFit * 16f) / viewFit

    val hasSize: Boolean get() = view.width > 0f && image.width > 0f

    fun clampRelative(relative: Float) = relative.coerceIn(minRelative, maxRelative)

    /** Fitted inside the clear area between the controls, centered. */
    fun placeFitted(): Placement {
        val width = image.width * fit
        val height = image.height * fit
        val left = insets.left + max((clearWidth - width) / 2f, 0f)
        val top = insets.top + max((clearHeight - height) / 2f, 0f)
        return Placement(fit, left, top)
    }

    /** The image center fraction when fitted inside the clear area. */
    val fitCenter: Offset
        get() = if (hasSize) centerOf(placeFitted()) else Offset(0.5f, 0.5f)

    /** Where `zoom` puts the picture, kept inside what a drag may reach. */
    fun place(relative: Float, center: Offset, fitted: Boolean = false): Placement {
        if (fitted) return placeFitted()
        val scale = viewFit * clampRelative(relative)
        val offset = clampFree(offsetOf(center, scale), scale)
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
        val relative = clampRelative(placement.scale * zoom / viewFit)
        val scale = viewFit * relative
        val under = placement.toImage(from)
        val offset = clampFree(Offset(under.x * scale - to.x, under.y * scale - to.y), scale)
        return relative to centerOf(Placement(scale, -offset.x, -offset.y))
    }

    /** `placement` moved by `by` pixels, kept in reach. */
    fun moved(placement: Placement, by: Offset): Placement {
        val offset = clampFree(Offset(-placement.left - by.x, -placement.top - by.y), placement.scale)
        return Placement(placement.scale, -offset.x, -offset.y)
    }

    /**
     * Double tap while fitted: 100% centered on `at` (in the pane), or
     * twice fit when 100% is hardly past fit. Returned as `(relative, center)`
     * against `viewFit`.
     */
    fun zoomedIn(placement: Placement, at: Offset): Pair<Float, Offset> {
        var target = 1f
        if (target < fit * 1.25f) target = fit * 2f
        val relative = clampRelative(target / viewFit)
        val point = placement.toImage(at)
        val center = Offset(point.x / image.width, point.y / image.height)
        return relative to centerOf(place(relative, center, fitted = false))
    }

    /** The pane's top-left in the scaled picture's pixels, with `center` in the middle. */
    private fun offsetOf(center: Offset, scale: Float) =
        Offset(center.x * image.width * scale - view.width / 2, center.y * image.height * scale - view.height / 2)

    /**
     * Pan bounds for a zoomed photo: centered against the full pane when a
     * side is narrower than the pane, and `panMargins` past the edges ramped
     * in as scale rises above fit so opening a sheet expands reach without
     * shifting the photo.
     */
    private fun clampFree(offset: Offset, scale: Float): Offset {
        val width = image.width * scale
        val height = image.height * scale
        val share = ((scale - fit) / (fit * 0.5f)).coerceIn(0f, 1f)
        val extraX = max((view.width - width) / 2, 0f)
        val extraY = max((view.height - height) / 2, 0f)
        val left = max(extraX, panMargins.left * share)
        val right = max(extraX, panMargins.right * share)
        val top = max(extraY, panMargins.top * share)
        val bottom = max(extraY, panMargins.bottom * share)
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
