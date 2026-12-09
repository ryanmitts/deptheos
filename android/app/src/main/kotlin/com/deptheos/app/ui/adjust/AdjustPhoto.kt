package com.deptheos.app.ui.adjust

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toRect
import com.deptheos.app.engine.AppLog
import com.deptheos.app.model.AdjustModel
import com.deptheos.app.model.AdjustOverlay
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.adjustTitle
import com.deptheos.app.model.layout
import com.deptheos.app.ui.ViewerBackground
import com.deptheos.app.ui.viewer.PictureDrag
import com.deptheos.app.ui.viewer.Placement
import com.deptheos.app.ui.viewer.TiledPicture
import kotlin.math.roundToInt
import uniffi.deptheos_ffi.CropArea
import uniffi.deptheos_ffi.CropFrame
import uniffi.deptheos_ffi.CropHandle
import uniffi.deptheos_ffi.CropLine
import uniffi.deptheos_ffi.PicturePoint
import uniffi.deptheos_ffi.Reframe
import uniffi.deptheos_ffi.Tool
import uniffi.deptheos_ffi.cropGuideLines

private val stateLog = AppLog("state")

/**
 * The picture shown in Adjust: Before while held, else the result under
 * its crop with a drag's preview or the clipping marks over it; in the
 * crop tool the whole canvas with the crop drawn on it, its handles
 * dragged, and the picture turned by a drag outside it (ADR-171). Each
 * picture lies where the angle it was drawn at puts it, on the canvas laid
 * out, which stays while a drag lasts. Every crop rule is the engine's
 * (`CropFrame`); this only draws its answer. `insets` is what the bar
 * and the tray cover; a tap the picture doesn't take is `onTap`'s.
 */
@Composable
internal fun AdjustPhoto(model: AppModel, modifier: Modifier, insets: PaddingValues, onTap: () -> Unit) {
    val adjust = model.adjust
    val view = model.viewer.adjustView
    val holding = view?.before == true
    val picture = (if (holding) adjust.before else null) ?: model.photo.shown?.picture ?: return
    val overlay = if (holding) null else adjust.overlay(previewing = view?.preview == true)
    val toolNow = remember { mutableStateOf<CropTool?>(null) }
    val reach = with(LocalDensity.current) { HANDLE_REACH.toPx() }
    val slop = LocalViewConfiguration.current.touchSlop
    // None from when the tool closes, before that is drawn.
    val drag = remember(adjust) {
        CropDrag(adjust, reach, slop) { toolNow.value?.takeIf { model.viewer.adjustView?.tool is Tool.Crop } }
    }
    val layout = model.layout(picture, drag.canvas)
    val framed = layout?.takeIf { !holding && view?.tool is Tool.Crop }?.framing
    // One frame while the render and reframe stay, closed once replaced or gone.
    val frame = remember(framed) { framed?.let { CropFrame(it.width, it.height, it.reframe) } }
    DisposableEffect(frame) { onDispose { frame?.close() } }
    val corners = remember(frame) { frame?.pictureCorners().orEmpty() }
    val crop = if (frame != null && layout?.canvas != null) {
        CropTool(frame, layout.framing.reframe, frame.area(), corners, layout.part.topLeft, layout.framing.offsetOn(layout.canvas))
    } else {
        null
    }
    SideEffect { toolNow.value = crop }
    // The tool closed, or gone: a drag ends where it is.
    DisposableEffect(drag, crop != null) { onDispose { drag.ended() } }
    val lines = model.preferences.crop.guide
    val area = crop?.placed
    val edges = crop?.placedCorners.orEmpty()
    val guide = remember(lines, area) { area?.let { cropGuideLines(lines, it) }.orEmpty() }
    val marks = remember { CropMarks() }
    val density = LocalDensity.current.density
    val title = model.adjustTitle
    var placed by remember { mutableStateOf<Placement?>(null) }
    // Where the overlay's canvas lies on the picture's.
    val covered = overlay?.let {
        val offset = layout?.framing?.offset(it.angle, picture.angle) ?: Offset.Zero
        it to it.covers.toRect().translate(offset)
    }
    // Dimmed past the canvas laid out, where a picture can be.
    val whole = Rect(0f, 0f, picture.size.width.toFloat(), picture.size.height.toFloat())
    val dimmed = listOfNotNull(layout?.part, covered?.second).fold(whole) { a, b ->
        Rect(minOf(a.left, b.left), minOf(a.top, b.top), maxOf(a.right, b.right), maxOf(a.bottom, b.bottom))
    }
    Box(modifier) {
        TiledPicture(
            picture,
            model.viewerZoom,
            Modifier.fillMaxSize().semantics { contentDescription = title },
            fitInsets = insets,
            fitsNewPicture = false,
            onTap = onTap,
            onImageTap = if (adjust.eyedropping && !holding && layout != null) {
                { at -> adjust.eyedrop(at, picture, layout.framing, overlay) }
            } else {
                null
            },
            layout = layout,
            drawOver = { canvas, placement ->
                covered?.let { (overlay, covers) -> drawOverlay(canvas, overlay, covers, placement) }
                area?.let { marks.draw(canvas, it, edges, guide, placement, dimmed, density) }
            },
            drag = drag.takeIf { crop != null },
            onView = { placement, size ->
                placed = placement
                val window = layout?.takeIf { it.canvas == null }?.part
                adjust.viewChanged(placement, size.width, size.height, window, picture.size, picture.angle)
            },
        )
        val at = placed
        if (area != null && at != null) CropEdgeHandles(area, at)
    }
}

/** The handles on the crop's left and right sides, kept from the system's back gesture where they meet the screen's edge. */
@Composable
private fun CropEdgeHandles(area: CropArea, at: Placement) {
    val reach = with(LocalDensity.current) { HANDLE_REACH.roundToPx() }
    for (x in listOf(area.left, area.right)) {
        for (y in listOf(area.top, (area.top + area.bottom) / 2, area.bottom)) {
            Box(
                Modifier
                    .offset { IntOffset((at.left + x.toFloat() * at.scale).roundToInt() - reach, (at.top + y.toFloat() * at.scale).roundToInt() - reach) }
                    .size(HANDLE_REACH * 2)
                    .systemGestureExclusion(),
            )
        }
    }
}

/**
 * The crop's frame under `reframe` and the crop over it, in the pixels of
 * the value's canvas. That canvas lies at `offset` on the one laid out,
 * which lies at `laid` on the picture.
 */
private class CropTool(
    val frame: CropFrame,
    val reframe: Reframe,
    val area: CropArea,
    /** The picture's corners on the value's canvas, from `CropFrame.pictureCorners`. */
    val corners: List<PicturePoint>,
    val laid: Offset,
    val offset: Offset,
) {
    /** The crop in the picture's pixels. */
    val placed: CropArea
        get() {
            val (x, y) = (laid + offset).let { it.x.toDouble() to it.y.toDouble() }
            return CropArea(area.left + x, area.top + y, area.right + x, area.bottom + y)
        }

    /** The picture's corners in the picture's pixels. */
    val placedCorners: List<PicturePoint>
        get() {
            val (x, y) = (laid + offset).let { it.x.toDouble() to it.y.toDouble() }
            return corners.map { PicturePoint(it.x + x, it.y + y) }
        }

    /** `point` of the canvas laid out, from the center of the crop drawn now. */
    fun aroundCrop(point: Offset) = PicturePoint(
        (point.x - offset.x) - (area.left + area.right) / 2,
        (point.y - offset.y) - (area.top + area.bottom) / 2,
    )
}

/**
 * One finger on a crop handle, or inside the crop, drags it, and outside
 * the crop turns the picture under it; two pan and zoom the photo. Each
 * move sets the reframe, and the end commits it.
 *
 * Lifecycle: idle, crop, pressed (outside the crop, not moved yet) or
 * turn, changed only by `transition`. Each but idle holds the angle of the
 * canvas laid out, kept until it ends, and those that change the value
 * hold the reframe they started from, which a canceled touch puts back.
 *
 *     idle ──pressed on a handle or in the crop──▶ crop
 *     idle ──pressed outside it──▶ pressed ──moved past the slop──▶ turn
 *     crop, pressed, turn ──let go, canceled, a second finger, or the tool closed──▶ idle
 */
private class CropDrag(
    private val adjust: AdjustModel,
    /** A handle's reach, in screen pixels. */
    private val reach: Float,
    /** How far a press outside the crop moves before it turns the picture, in screen pixels. */
    private val slop: Float,
    private val tool: () -> CropTool?,
) : PictureDrag {
    private sealed interface Drag {
        data object Idle : Drag

        data class Crop(val canvas: Double, val start: Reframe, val handle: CropHandle, val from: CropArea) : Drag {
            override fun toString() = "crop"
        }

        /** `at` on the canvas laid out, the slop in its pixels. */
        data class Pressed(val canvas: Double, val at: Offset, val slop: Float) : Drag {
            override fun toString() = "pressed"
        }

        /** `from` the crop's center, where the turn began. */
        data class Turn(val canvas: Double, val start: Reframe, val at: Offset, val from: PicturePoint) : Drag {
            override fun toString() = "turn"
        }
    }

    private var drag: Drag by mutableStateOf(Drag.Idle)

    /** The angle of the canvas laid out while a drag lasts. */
    val canvas: Double?
        get() = when (val now = drag) {
            Drag.Idle -> null
            is Drag.Crop -> now.canvas
            is Drag.Pressed -> now.canvas
            is Drag.Turn -> now.canvas
        }

    private fun transition(to: Drag) {
        stateLog.debug { "crop drag: $drag → $to" }
        drag = to
    }

    override fun begins(at: Offset, scale: Float): Boolean {
        val tool = tool() ?: return false
        val canvas = adjust.laidOutAngle ?: return false
        val on = at - tool.laid
        val (x, y) = (on - tool.offset).let { it.x.toDouble() to it.y.toDouble() }
        val handle = tool.frame.handleAt(tool.area, x, y, (reach / scale).toDouble())
        transition(
            if (handle != null) Drag.Crop(canvas, tool.reframe, handle, tool.area) else Drag.Pressed(canvas, on, slop / scale),
        )
        return true
    }

    override fun moved(by: Offset): Boolean {
        val tool = tool() ?: return false
        when (val now = drag) {
            Drag.Idle -> return false
            is Drag.Crop -> {
                val area = tool.frame.drag(now.from, now.handle, by.x.toDouble(), by.y.toDouble(), adjust.aspect)
                adjust.setReframe(tool.frame.reframed(area))
            }
            is Drag.Pressed -> {
                if (by.getDistance() <= now.slop) return false
                // From here, so the slop turns nothing.
                transition(Drag.Turn(now.canvas, tool.reframe, now.at, tool.aroundCrop(now.at + by)))
            }
            is Drag.Turn -> adjust.turn(now.start, now.from, tool.aroundCrop(now.at + by))
        }
        return true
    }

    override fun canceled() {
        if (tool() == null) return
        when (val now = drag) {
            Drag.Idle, is Drag.Pressed -> Unit
            is Drag.Crop -> adjust.setReframe(now.start)
            is Drag.Turn -> adjust.setReframe(now.start)
        }
    }

    override fun ended() {
        when (drag) {
            Drag.Idle -> return
            is Drag.Pressed -> transition(Drag.Idle)
            is Drag.Crop, is Drag.Turn -> {
                transition(Drag.Idle)
                adjust.commit()
            }
        }
    }
}

/** The preview or the clipping marks over the picture, at its pixels `c`. */
private fun drawOverlay(canvas: Canvas, overlay: AdjustOverlay, c: Rect, placement: Placement) {
    val dst = RectF(
        placement.left + c.left * placement.scale,
        placement.top + c.top * placement.scale,
        placement.left + c.right * placement.scale,
        placement.top + c.bottom * placement.scale,
    )
    canvas.drawBitmap(overlay.bitmap, null, dst, overlayPaint)
}

private val overlayPaint = Paint(Paint.FILTER_BITMAP_FLAG)

/**
 * The crop drawn on the picture, as iOS's `CropMarkView`: dimmed outside,
 * the canvas past the turned picture as the backdrop over that, its edge,
 * its guide's lines, an L at each corner and a bar at each side.
 */
private class CropMarks {
    private val dim = Paint().apply { color = android.graphics.Color.argb(140, 0, 0, 0) }
    private val empty = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ViewerBackground.toArgb() }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = android.graphics.Color.argb(230, 255, 255, 255)
    }
    private val lines = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = android.graphics.Color.argb(89, 255, 255, 255)
    }
    private val handles = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = android.graphics.Color.WHITE
    }
    private val path = Path()

    fun draw(
        canvas: Canvas,
        area: CropArea,
        /** The picture's corners, at an angle a tilted quadrilateral. */
        corners: List<PicturePoint>,
        guide: List<CropLine>,
        placement: Placement,
        /** What is dimmed around the crop. */
        dimmed: Rect,
        density: Float,
    ) {
        val s = placement.scale
        val x = { v: Double -> placement.left + v.toFloat() * s }
        val y = { v: Double -> placement.top + v.toFloat() * s }
        val whole = RectF(
            x(dimmed.left.toDouble()),
            y(dimmed.top.toDouble()),
            x(dimmed.right.toDouble()),
            y(dimmed.bottom.toDouble()),
        )
        val rect = RectF(x(area.left), y(area.top), x(area.right), y(area.bottom))
        path.reset()
        path.fillType = Path.FillType.EVEN_ODD
        path.addRect(whole, Path.Direction.CW)
        path.addRect(rect, Path.Direction.CW)
        canvas.drawPath(path, dim)
        if (corners.isNotEmpty()) {
            path.reset()
            path.fillType = Path.FillType.EVEN_ODD
            path.addRect(whole, Path.Direction.CW)
            path.moveTo(x(corners[0].x), y(corners[0].y))
            for (p in corners.drop(1)) path.lineTo(x(p.x), y(p.y))
            path.close()
            canvas.drawPath(path, empty)
        }
        lines.strokeWidth = density
        for (line in guide) canvas.drawLine(x(line.x0), y(line.y0), x(line.x1), y(line.y1), lines)
        border.strokeWidth = density
        canvas.drawRect(rect, border)
        // 18 dp, at most a third of a side.
        val l = minOf(18 * density, rect.width() / 3, rect.height() / 3)
        path.reset()
        path.fillType = Path.FillType.WINDING
        for ((cx, cy, dx, dy) in listOf(
            floatArrayOf(rect.left, rect.top, 1f, 1f),
            floatArrayOf(rect.right, rect.top, -1f, 1f),
            floatArrayOf(rect.right, rect.bottom, -1f, -1f),
            floatArrayOf(rect.left, rect.bottom, 1f, -1f),
        )) {
            path.moveTo(cx + dx * l, cy)
            path.lineTo(cx, cy)
            path.lineTo(cx, cy + dy * l)
        }
        path.moveTo(rect.centerX() - l / 2, rect.top)
        path.lineTo(rect.centerX() + l / 2, rect.top)
        path.moveTo(rect.centerX() - l / 2, rect.bottom)
        path.lineTo(rect.centerX() + l / 2, rect.bottom)
        path.moveTo(rect.left, rect.centerY() - l / 2)
        path.lineTo(rect.left, rect.centerY() + l / 2)
        path.moveTo(rect.right, rect.centerY() - l / 2)
        path.lineTo(rect.right, rect.centerY() + l / 2)
        handles.strokeWidth = 3 * density
        canvas.drawPath(path, handles)
    }
}

/** How far from a handle a press still holds it. */
private val HANDLE_REACH = 28.dp
