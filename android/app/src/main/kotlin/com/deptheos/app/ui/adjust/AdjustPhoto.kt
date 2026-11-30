package com.deptheos.app.ui.adjust

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.deptheos.app.model.AdjustModel
import com.deptheos.app.model.AdjustOverlay
import com.deptheos.app.model.AppModel
import com.deptheos.app.model.adjustTitle
import com.deptheos.app.model.cropWindow
import com.deptheos.app.ui.viewer.PanePicture
import com.deptheos.app.ui.viewer.PictureDrag
import com.deptheos.app.ui.viewer.Placement
import com.deptheos.app.ui.viewer.TiledPicture
import kotlin.math.roundToInt
import uniffi.deptheos_ffi.CropArea
import uniffi.deptheos_ffi.CropFrame
import uniffi.deptheos_ffi.CropHandle
import uniffi.deptheos_ffi.CropLine
import uniffi.deptheos_ffi.Reframe
import uniffi.deptheos_ffi.StackResult
import uniffi.deptheos_ffi.Tool
import uniffi.deptheos_ffi.cropGuideLines

/**
 * The picture shown in Adjust: Before while held, else the result under
 * its crop with a drag's preview or the clipping marks over it; in the crop tool the whole
 * picture with the crop drawn on it, its handles dragged (ADR-171). Every
 * crop rule is the engine's (`CropFrame`); this only draws its answer.
 */
@Composable
internal fun AdjustPhoto(model: AppModel, modifier: Modifier) {
    val adjust = model.adjust
    val view = model.viewer.adjustView
    val holding = view?.before == true
    val picture = (if (holding) adjust.before else null) ?: model.photo.shown?.picture ?: return
    val overlay = if (holding) null else adjust.overlay(previewing = view?.preview == true)
    val framed = if (!holding && view?.tool == Tool.CROP) cropFramed(model, picture) else null
    // One frame while the result and reframe stay, closed once replaced or gone.
    val frame = remember(framed) { framed?.let { (result, reframe) -> CropFrame(result.width(), result.height(), reframe) } }
    DisposableEffect(frame) { onDispose { frame?.close() } }
    val crop = frame?.let { CropTool(it, it.area()) }
    val lines = model.preferences.crop.guide
    val guide = remember(lines, crop?.area) { crop?.let { cropGuideLines(lines, it.area) }.orEmpty() }
    val cropNow by rememberUpdatedState(crop)
    val reach = with(LocalDensity.current) { HANDLE_REACH.toPx() }
    val drag = remember(adjust) { CropDrag(adjust, reach) { cropNow } }
    val window = model.cropWindow(picture)
    val marks = remember { CropMarks() }
    val density = LocalDensity.current.density
    val title = model.adjustTitle
    var placed by remember { mutableStateOf<Placement?>(null) }
    Box(modifier) {
        TiledPicture(
            picture,
            model.viewerZoom,
            Modifier.fillMaxSize().semantics { contentDescription = title },
            fitsNewPicture = false,
            onImageTap = if (adjust.eyedropping && !holding) ({ at -> adjust.eyedrop(at.x, at.y, picture.size) }) else null,
            window = window,
            drawOver = { canvas, placement ->
                overlay?.let { drawOverlay(canvas, it, placement) }
                crop?.let { marks.draw(canvas, it.area, guide, placement, picture, density) }
            },
            drag = drag.takeIf { crop != null },
            onView = { placement, size ->
                placed = placement
                adjust.viewChanged(placement, size.width, size.height, window, picture.size)
            },
        )
        val at = placed
        if (crop != null && at != null) CropEdgeHandles(crop.area, at)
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

/** What the crop tool on `picture` is worked out from, if the picture is the uncropped one for it. */
private fun cropFramed(model: AppModel, picture: PanePicture): Pair<StackResult, Reframe>? {
    val open = model.adjust.open ?: return null
    val reframe = open.status?.value?.reframe() ?: return null
    val shown = AdjustModel.framing(open.result, reframe).use { it.size() }
    if (shown.x.toInt() != picture.size.width || shown.y.toInt() != picture.size.height) return null
    return open.result to reframe
}

/** The crop's frame (the picture under the reframe's turn and flip) and the crop over it, in its shown pixels. */
internal class CropTool(val frame: CropFrame, val area: CropArea)

/** A press on a crop handle, or inside it, drags it; anywhere else the photo pans. Each move sets the reframe, the release commits it. */
private class CropDrag(
    private val adjust: AdjustModel,
    /** A handle's reach, in screen pixels. */
    private val reach: Float,
    private val tool: () -> CropTool?,
) : PictureDrag {
    private var held: Pair<CropHandle, CropArea>? = null

    override fun begins(at: Offset, scale: Float): Boolean {
        val tool = tool() ?: return false
        val handle = tool.frame.handleAt(tool.area, at.x.toDouble(), at.y.toDouble(), (reach / scale).toDouble()) ?: return false
        held = handle to tool.area
        return true
    }

    override fun moved(by: Offset) {
        val (handle, from) = held ?: return
        val tool = tool() ?: return
        val area = tool.frame.drag(from, handle, by.x.toDouble(), by.y.toDouble(), adjust.aspect)
        adjust.setReframe(tool.frame.reframed(area))
    }

    override fun ended() {
        held ?: return
        held = null
        adjust.commit()
    }
}

/** The preview or the clipping marks over the picture, at the shown pixels it covers. */
private fun drawOverlay(canvas: Canvas, overlay: AdjustOverlay, placement: Placement) {
    val c = overlay.covers
    val dst = RectF(
        placement.left + c.left * placement.scale,
        placement.top + c.top * placement.scale,
        placement.left + c.right * placement.scale,
        placement.top + c.bottom * placement.scale,
    )
    canvas.drawBitmap(overlay.bitmap, null, dst, overlayPaint)
}

private val overlayPaint = Paint(Paint.FILTER_BITMAP_FLAG)

/** The crop drawn on the picture, as iOS's `CropMarkView`: dimmed outside, its edge, its guide's lines, an L at each corner and a bar at each side. */
private class CropMarks {
    private val dim = Paint().apply { color = android.graphics.Color.argb(140, 0, 0, 0) }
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
        guide: List<CropLine>,
        placement: Placement,
        picture: PanePicture,
        density: Float,
    ) {
        val s = placement.scale
        val x = { v: Double -> placement.left + v.toFloat() * s }
        val y = { v: Double -> placement.top + v.toFloat() * s }
        val whole = RectF(x(0.0), y(0.0), x(picture.size.width.toDouble()), y(picture.size.height.toDouble()))
        val rect = RectF(x(area.left), y(area.top), x(area.right), y(area.bottom))
        path.reset()
        path.fillType = Path.FillType.EVEN_ODD
        path.addRect(whole, Path.Direction.CW)
        path.addRect(rect, Path.Direction.CW)
        canvas.drawPath(path, dim)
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
