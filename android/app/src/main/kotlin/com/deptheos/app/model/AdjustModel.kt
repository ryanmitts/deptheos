package com.deptheos.app.model

import android.graphics.Bitmap
import android.os.PowerManager
import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.toRect
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.deptheos.app.engine.PreviewBitmaps
import com.deptheos.app.engine.ask
import com.deptheos.app.ui.viewer.PanePicture
import com.deptheos.app.ui.viewer.Placement
import com.deptheos.app.ui.viewer.RenderFraming
import java.util.ArrayDeque
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import uniffi.deptheos_ffi.AdjustAngleInfo
import uniffi.deptheos_ffi.AdjustHistogram
import uniffi.deptheos_ffi.AdjustObserver
import uniffi.deptheos_ffi.AdjustPanel
import uniffi.deptheos_ffi.AdjustPhase
import uniffi.deptheos_ffi.AdjustPreview
import uniffi.deptheos_ffi.AdjustSession
import uniffi.deptheos_ffi.AdjustSliderInfo
import uniffi.deptheos_ffi.AdjustStatus
import uniffi.deptheos_ffi.AdjustValue
import uniffi.deptheos_ffi.CropAspect
import uniffi.deptheos_ffi.CropFrame
import uniffi.deptheos_ffi.DisplayImage
import uniffi.deptheos_ffi.Engine
import uniffi.deptheos_ffi.EngineException
import uniffi.deptheos_ffi.Flip
import uniffi.deptheos_ffi.MemoryShed
import uniffi.deptheos_ffi.Pane
import uniffi.deptheos_ffi.PaneFraming
import uniffi.deptheos_ffi.Picture
import uniffi.deptheos_ffi.PicturePoint
import uniffi.deptheos_ffi.PictureRegion
import uniffi.deptheos_ffi.Pictured
import uniffi.deptheos_ffi.Reframe
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.Slider
import uniffi.deptheos_ffi.StackResult
import uniffi.deptheos_ffi.Tool
import uniffi.deptheos_ffi.Turn
import uniffi.deptheos_ffi.ViewEvent
import uniffi.deptheos_ffi.adjustAngleAt
import uniffi.deptheos_ffi.adjustAngleParse
import uniffi.deptheos_ffi.adjustAnglePosition
import uniffi.deptheos_ffi.cropAspectOpening

/**
 * A picture over the settled one, and the pixels it covers (turned and
 * flipped, uncropped) of the canvas it was drawn on, at `angle`, whatever
 * the value's is now.
 */
data class AdjustOverlay(val shows: Shows, val bitmap: Bitmap, val covers: IntRect, val angle: Double) {
    enum class Shows {
        /** A drag's preview, or the view on screen as it settles. */
        PREVIEW,

        /** The clipping overlay's marks, clear but where the picture clips. */
        MARKS,
    }
}

/**
 * What one row of sliders changes: a slider, or the crop tool's angle,
 * which no Copy, Paste or Reset All takes.
 */
sealed interface AdjustControl {
    val label: String
    val min: Double
    val max: Double
    val step: Double

    fun get(value: AdjustValue): Double
    fun text(value: AdjustValue): String
    /** `number`'s place on the track, 0 to 1. */
    fun position(value: AdjustValue, number: Double): Double
    fun valueAt(value: AdjustValue, position: Double): Double
    fun parse(value: AdjustValue, text: String): Double?
    val neutral: Double
    fun isDefault(value: AdjustValue): Boolean
    fun isInert(value: AdjustValue): Boolean

    data class OfSlider(val info: AdjustSliderInfo) : AdjustControl {
        override val label get() = info.label
        override val min get() = info.min
        override val max get() = info.max
        override val step get() = info.step
        override val neutral get() = info.defaultValue
        override fun get(value: AdjustValue) = value.get(info.slider)
        override fun text(value: AdjustValue) = value.text(info.slider)
        override fun position(value: AdjustValue, number: Double) = value.position(info.slider, number)
        override fun valueAt(value: AdjustValue, position: Double) = value.valueAt(info.slider, position)
        override fun parse(value: AdjustValue, text: String) = value.parse(info.slider, text)
        override fun isDefault(value: AdjustValue) = value.isDefault(info.slider)
        override fun isInert(value: AdjustValue) = value.isInert(info.slider)
    }

    data class OfAngle(val info: AdjustAngleInfo) : AdjustControl {
        override val label get() = info.label
        override val min get() = info.min
        override val max get() = info.max
        override val step get() = info.step
        override val neutral get() = 0.0
        override fun get(value: AdjustValue) = value.angle()
        override fun text(value: AdjustValue) = value.angleText(value.angle())
        override fun position(value: AdjustValue, number: Double) = adjustAnglePosition(number)
        override fun valueAt(value: AdjustValue, position: Double) = adjustAngleAt(position)
        override fun parse(value: AdjustValue, text: String) = adjustAngleParse(text)
        override fun isDefault(value: AdjustValue) = value.angle() == 0.0
        override fun isInert(value: AdjustValue) = false
    }
}

/** Before, asked under a turn and flip. */
data class BeforeAsked(override val ticket: Ticket, val turn: Turn, val flip: Flip) : LoadRequest

/** Before drawn: the render as stored with its paint, turned and flipped. */
data class BeforeMade(override val request: Ticket, val picture: PanePicture, val turn: Turn, val flip: Flip) : LoadMade {
    override val loadName get() = "before"
}

/**
 * Adjust on one render: `RenderMode.Adjusting`'s data, entered by
 * `AdjustModel.open` and left by `close`; inside it only `AdjustModel`
 * changes anything, through `AppModel.whileAdjusting` (ADR-153, ADR-171).
 *
 * Lifecycle: the case's own data. The session's status (opening, ready,
 * away or failed) and pictures are the engine's, read as it tells;
 * Before is a `Latest`:
 *
 *     before: none ──Before first held──▶ loading ──drawn──▶ loaded
 *             loading or loaded ──a turn or flip──▶ loading
 *             any ──away or a critical shed──▶ none
 *     overlay: none or marks ──a tick, or the view on screen──▶ preview ──settled──▶ marks, or none
 *              none ◀──the clipping overlay off or on──▶ marks
 *              any ──the engine drops what is marked, away or a critical shed──▶ none
 *     the tool on the photo (sliders, eyedropper, crop): the engine's view's
 *     notice: none ──the session's notice──▶ shown ──its time up──▶ none
 */
data class AdjustOpen(
    /** Which open this is, so a late report for an earlier one is dropped. */
    val number: Int,
    val render: String,
    val result: StackResult,
    /** The reframe the viewer's pictures came under as Adjust opened. */
    val opened: Reframe,
    val status: AdjustStatus? = null,
    val panel: AdjustPanel? = null,
    val overlay: AdjustOverlay? = null,
    val histogram: AdjustHistogram? = null,
    val before: Latest<BeforeAsked, BeforeMade> = Latest.None,
    /** Said briefly over the photo (the eyedropper's refusal). */
    val notice: String? = null,
)

/**
 * Adjust: the sliders and the reframe on a render, as on iOS
 * (`ios/DeptheosMobile/Model/AdjustModel.swift`). The engine's session
 * (`AdjustSession`, ADR-153) holds the value, its undo, the drawing and
 * the writes; this shows what it says and sends it each change. No adjust
 * rule is here. Main thread only.
 */
@MainThread
class AdjustModel(private val app: AppModel) {
    private var session: AdjustSession? = null
    private val reports = AdjustReports()
    private val previews = PreviewBitmaps()
    private val beforeLoad = LatestLoad("adjust before", app.scope)
    /** The viewer's last view, told again as the value turns. */
    private var viewArgs: (() -> Unit)? = null
    /** The last view told, so a pan that moves nothing tells nothing. */
    private var toldView: Triple<Float, PictureRegion, Double>? = null
    /** Numbers each open. */
    private var opens = 0
    /** Renders whose thumbnail rewrite hasn't landed: asked again once back in front. */
    private val unrewritten = mutableSetOf<String>()

    /** The reframe Adjust last showed, kept past its close, for the viewer to tell whether its pictures still match. */
    var lastReframe: Reframe? = null
        private set

    /** What Copy Adjustments holds, for Paste. */
    var copied: AdjustValue? by mutableStateOf(null)
        internal set
    /** The strip's histogram over the photo's corner. */
    var histogramShown by mutableStateOf(false)

    /** The open's (`AdjustOpen`); set only while open. */
    var notice: String?
        get() = open?.notice
        set(to) {
            if (open == null || open?.notice == to) return
            stateLog.debug { "adjust: notice ${if (to == null) "gone" else "shown"}" }
            whileOpen { it.copy(notice = to) }
        }
    /** Adjust's tool on the photo, the engine's view's. */
    private val tool: Tool get() = app.viewer.adjustView?.tool ?: Tool.Sliders

    /** A tap on the photo picks the white balance; turned on only from the sliders. */
    var eyedropping: Boolean
        get() = tool == Tool.Eyedropper
        set(to) {
            when {
                to && tool == Tool.Sliders -> app.viewer.on(ViewEvent.Tool(Tool.Eyedropper))
                !to && tool == Tool.Eyedropper -> app.viewer.on(ViewEvent.Tool(Tool.Sliders))
            }
        }

    /** The crop's shape while dragging it; picking one keeps the reframe Crop opened on. */
    var aspect: CropAspect
        get() = (tool as? Tool.Crop)?.aspect ?: CropAspect.Original
        set(to) = app.viewer.on(ViewEvent.Aspect(to))

    val open: AdjustOpen? get() = (app.mode as? RenderMode.Adjusting)?.open
    val render: String? get() = open?.render
    val status: AdjustStatus? get() = open?.status
    val value: AdjustValue? get() = open?.status?.value
    val before: PanePicture? get() = open?.before?.shown?.picture

    /** The clipping overlay is on. */
    val clippingShown: Boolean get() = status?.clippingShown == true

    /** What is drawn over the settled picture: a preview while the view shows one, else the clipping overlay's marks. */
    fun overlay(previewing: Boolean): AdjustOverlay? =
        open?.overlay?.takeIf { (it.shows == AdjustOverlay.Shows.PREVIEW) == previewing }

    /** `change` to what is open, letting go of the overlay and Before it no longer holds. */
    private fun whileOpen(change: (AdjustOpen) -> AdjustOpen) {
        val was = open ?: return
        app.whileAdjusting(change)
        val now = open ?: return
        letGo(was, now)
    }

    private fun letGo(was: AdjustOpen, now: AdjustOpen?) {
        val bitmap = was.overlay?.bitmap
        if (bitmap != null && bitmap !== now?.overlay?.bitmap) previews.retire(bitmap)
        for (left in was.before.held) {
            if (now?.before?.held.orEmpty().none { it === left }) left.picture.release()
        }
    }

    // ------------------------------------------------------------ the session

    /** The session, its updates read on the main thread in order; the app's going away and the device's heat told. */
    fun start(engine: Engine) {
        if (session != null) return
        session = engine.adjustSession(reports, app.displaySide)
        app.launch {
            while (true) {
                reports.signal.receive()
                while (true) {
                    val report = reports.next() ?: break
                    // One report that fails is logged; the next is still read.
                    try {
                        take(report)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        stateLog.error { "adjust: a report failed: $e" }
                    }
                }
            }
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStop(owner: LifecycleOwner) = away()
                override fun onStart(owner: LifecycleOwner) = back()
            },
        )
        val power = app.context.getSystemService(PowerManager::class.java)
        if (power != null) {
            power.addThermalStatusListener(app.context.mainExecutor) { thermalChanged(it) }
            thermalChanged(power.currentThermalStatus)
        }
    }

    private suspend fun take(report: AdjustReport) {
        when (report) {
            AdjustReport.State -> refresh()
            is AdjustReport.Preview -> {
                val overlay = read(report.preview, AdjustOverlay.Shows.PREVIEW) ?: return
                whileOpen { it.copy(overlay = overlay, histogram = report.histogram) }
                app.viewer.on(ViewEvent.Previewed)
            }
            is AdjustReport.Marked -> {
                val marks = report.marks?.let { read(it, AdjustOverlay.Shows.MARKS) ?: return }
                // A preview over the settled picture stays.
                if (open?.overlay?.shows == AdjustOverlay.Shows.PREVIEW) {
                    marks?.let { previews.retire(it.bitmap) }
                    return
                }
                whileOpen { it.copy(overlay = marks) }
            }
            AdjustReport.DropMarked -> dropOverlay()
            is AdjustReport.Settled -> {
                val asked = open?.number
                val marks = report.marks?.let { read(it, AdjustOverlay.Shows.MARKS) }
                if (open?.render != report.render || open?.number != asked) {
                    marks?.let { previews.retire(it.bitmap) }
                    return report.picture.destroy()
                }
                val pane = PanePicture.of(Pictured(report.picture, report.image))
                whileOpen { it.copy(histogram = report.histogram, overlay = marks) }
                if (pane != null) app.adjustSettled(report.render, pane)
                app.viewer.on(ViewEvent.Settled)
            }
            is AdjustReport.Counted -> if (open?.render == report.render) whileOpen { it.copy(histogram = report.histogram) }
            is AdjustReport.Closed -> app.adjustClosed(report.render, report.redraw)
            is AdjustReport.Rewritten -> {
                unrewritten.remove(report.render)
                app.history.thumbnailRewritten(report.render)
            }
            is AdjustReport.Notice -> notice = report.message
        }
    }

    /** `preview` as a bitmap, let go of; `null` if it can't be read, or once Adjust left or went away meanwhile. */
    private suspend fun read(preview: AdjustPreview, shows: AdjustOverlay.Shows): AdjustOverlay? {
        val asked = open?.number
        if (asked == null) {
            preview.destroy()
            return null
        }
        val c = preview.covers()
        val covers = IntRect(c.x.toInt(), c.y.toInt(), (c.x + c.width).toInt(), (c.y + c.height).toInt())
        val angle = preview.angle()
        val bitmap = try {
            previews.copy(preview, clear = shows == AdjustOverlay.Shows.MARKS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            stateLog.error { "adjust: a preview couldn't be read: ${e.message}" }
            null
        } ?: return null
        // Still the open it was read for, and still in front.
        if (open?.number != asked || session?.status()?.phase is AdjustPhase.Away) {
            previews.retire(bitmap)
            return null
        }
        return AdjustOverlay(shows, bitmap, covers, angle)
    }

    /** The session's status, a Before that is held drawn again on a turn or flip. */
    private fun refresh() {
        val session = session ?: return
        val open = open ?: return
        val status = session.status()
        if (status != null && status.renderId != open.render) return
        val failedBefore = open.status?.phase is AdjustPhase.Failed
        whileOpen { it.copy(status = status, panel = it.panel ?: session.panel()) }
        if (status != null) lastReframe = status.value.reframe()
        (status?.phase as? AdjustPhase.Failed)?.let {
            stateLog.debug { "adjust: failed: ${it.message}" }
            if (!failedBefore) app.openTray()
        }
        // The view as last told, now in the stored pixels of this value's turn.
        viewArgs?.invoke()
        askBefore()
    }

    // ------------------------------------------------------------ open and close

    /** Adjust render `render` of `result`. Another mode must be closed first. */
    fun open(result: StackResult, render: String) {
        val session = session
        if (session == null || app.mode != RenderMode.Viewing) {
            stateLog.debug { "adjust: not opened: ${if (session == null) "no session" else "another mode"}" }
            return
        }
        try {
            session.open(result, render)
        } catch (e: EngineException) {
            stateLog.info { "adjust: open refused: ${e.message}" }
            app.report(e)
            return
        }
        toldView = null
        viewArgs = null
        lastReframe = null
        previews.reopen()
        app.setMode(RenderMode.Adjusting(AdjustOpen(++opens, render, result, result.reframe())))
        refresh()
    }

    /** Leave Adjust, a change in progress committed: the mode goes at once, `adjustClosed` once its write is in. */
    fun close() {
        val open = open ?: return
        // Changed: its thumbnail is drawn again, asked again if refused.
        if ((open.status?.undo ?: 0u) > 0u) unrewritten += open.render
        session?.leave()
        app.setMode(RenderMode.Viewing)
        letGo(open, null)
        previews.close()
    }

    // ------------------------------------------------------------ changes

    fun set(slider: Slider, value: Double) = session?.setSlider(slider, value)

    fun set(control: AdjustControl, number: Double) {
        when (control) {
            is AdjustControl.OfSlider -> set(control.info.slider, number)
            // From the crop as the change began, the engine's.
            is AdjustControl.OfAngle -> session?.straighten(number)
        }
    }

    /**
     * `text` typed as `control`'s value on `render`, as one change. Nothing
     * changes if it isn't a number or another render is open.
     */
    fun type(text: String, control: AdjustControl, render: String) {
        if (this.render != render) return
        val typed = value?.let { control.parse(it, text) } ?: return
        set(control, typed)
        commit()
    }

    /** The crop tool, its aspect Free over a crop already made, so its first drag keeps its shape. */
    fun openCrop() {
        val reframe = value?.reframe() ?: return
        app.viewer.on(ViewEvent.Tool(Tool.Crop(cropAspectOpening(reframe), reframe)))
    }

    /** Back out of the crop tool: the reframe it opened on put back, as one change with any drag going on. */
    fun cancelCrop() {
        (tool as? Tool.Crop)?.let { setReframe(it.opened) }
        commit()
        app.viewer.on(ViewEvent.Tool(Tool.Sliders))
    }

    fun setReframe(reframe: Reframe) = session?.setReframe(reframe)

    /** The angle of the settled picture's canvas, which the crop tool lays out. */
    val laidOutAngle: Double? get() = app.photo.shown?.picture?.angle

    /** The picture turned from `start` as a drag goes `from` one point `to` another, both from the crop's center. */
    fun turn(start: Reframe, from: PicturePoint, to: PicturePoint) {
        val result = open?.result ?: return
        val turned = CropFrame(result.width(), result.height(), start).use { it.rotated(from, to) }
        if (turned != null) setReframe(turned)
    }

    /** The change ends: written and undoable if the value moved. */
    fun commit() = session?.commit()
    fun undo() = stepped { session?.undo() }
    fun redo() = stepped { session?.redo() }

    /** An undo or redo that moves the reframe sets the crop tool's aspect as if Crop opened on it. */
    private fun stepped(step: () -> Unit) {
        val was = value?.reframe()
        step()
        val now = session?.status()?.value?.reframe() ?: return
        if (tool is Tool.Crop && now != was) aspect = cropAspectOpening(now)
    }
    fun reset(control: AdjustControl) {
        when (control) {
            is AdjustControl.OfSlider -> session?.reset(control.info.slider)
            is AdjustControl.OfAngle -> {
                set(control, control.neutral)
                commit()
            }
        }
    }
    fun resetAll() = session?.resetAll()
    fun paste(copied: AdjustValue) = session?.paste(copied)
    fun retry() = session?.retry()

    /** The clipping overlay on or off. */
    fun toggleClipping() = session?.toggleClipping()

    /**
     * White balance from the stored pixel seen at `at` (fractions of
     * `picture`, laid out by `framing`): the preview's where one covers
     * it, which can be of another angle.
     */
    fun eyedrop(at: Offset, picture: PanePicture, framing: RenderFraming, overlay: AdjustOverlay?): Boolean {
        var p = Offset(at.x * picture.size.width, at.y * picture.size.height)
        var angle = picture.angle
        if (overlay?.shows == AdjustOverlay.Shows.PREVIEW) {
            val over = p - framing.offset(overlay.angle, picture.angle)
            if (overlay.covers.toRect().contains(over)) {
                p = over
                angle = overlay.angle
            }
        }
        val pixel = framing.use { it.storedPixelOn(angle, PicturePoint(p.x.toDouble(), p.y.toDouble())) } ?: return false
        session?.eyedrop(pixel.x.toDouble() + 0.5, pixel.y.toDouble() + 0.5)
        eyedropping = false
        return true
    }

    /**
     * The viewer's picture, of `size` and drawn at `angle`, at `placement`
     * (whole, uncropped, in a pane of `width` × `height`), within `window`
     * if cropped: told on its canvas, for the next preview.
     */
    fun viewChanged(placement: Placement, width: Float, height: Float, window: Rect?, size: IntSize, angle: Double) {
        viewArgs = { viewChanged(placement, width, height, window, size, angle) }
        val session = session ?: return
        val open = open ?: return
        val reframe = open.status?.value?.reframe() ?: return
        var x0 = maxOf(-placement.left / placement.scale, 0f)
        var y0 = maxOf(-placement.top / placement.scale, 0f)
        var x1 = minOf((width - placement.left) / placement.scale, size.width.toFloat())
        var y1 = minOf((height - placement.top) / placement.scale, size.height.toFloat())
        if (window != null) {
            x0 = maxOf(x0, window.left)
            y0 = maxOf(y0, window.top)
            x1 = minOf(x1, window.right)
            y1 = minOf(y1, window.bottom)
        }
        if (x1 <= x0 || y1 <= y0) return
        val region = PaneFraming(open.result.width(), open.result.height(), reframe, Pane.CROP).use {
            it.visibleOn(angle, PicturePoint(x0.toDouble(), y0.toDouble()), PicturePoint(x1.toDouble(), y1.toDouble()))
        } ?: return
        val zoom = placement.scale
        val last = toldView
        if (last != null && last.second == region && last.third == angle && abs(last.first - zoom) < 0.001f) return
        toldView = Triple(zoom, region, angle)
        session.view(zoom, region, angle)
    }

    /** Before is held up (`ViewerModel.on`): drawn if it isn't. */
    fun beforeHeld() = askBefore()

    /** Before drawn once it is first held, then on each turn or flip; let go of (`dropBefore`), not until held again. */
    private fun askBefore() {
        val open = open ?: return
        val reframe = open.status?.value?.reframe() ?: return
        if (open.before == Latest.None && app.viewer.adjustView?.before != true) return
        val current = open.before.asked ?: open.before.shown?.let { BeforeAsked(it.request, it.turn, it.flip) }
        if (current != null && current.turn == reframe.turn && current.flip == reframe.flip) return
        val session = session ?: return
        val asked = BeforeAsked(beforeLoad.ticket(), reframe.turn, reframe.flip)
        val (result, id) = open.result to open.render
        whileOpen { it.copy(before = it.before.asking(asked) { false }) }
        stateLog.debug { "adjust: Before asked ${asked.ticket.number}" }
        beforeLoad.load(
            asked,
            latest = { this.open?.takeIf { it.render == id }?.before ?: Latest.None },
            set = { state -> whileOpen { it.copy(before = state) } },
            release = { it.picture.release() },
        ) {
            val whole = Reframe(0.0, null, asked.flip, asked.turn)
            val pictured = Request().ask { session.before(it, result, id, whole, app.displaySide) }
            PanePicture.of(pictured)?.let { BeforeMade(asked.ticket, it, asked.turn, asked.flip) }
        }
    }

    // ------------------------------------------------------------ away and back

    /** To the background: a drag ends and keeps its write; the GPU copies and what is over the photo go until `back`, Before until held. */
    fun away() {
        session?.away()
        dropOverlay()
        dropBefore()
    }

    /** Before's full-size picture freed; the next hold draws it again. */
    private fun dropBefore() {
        val open = open ?: return
        if (open.before == Latest.None) return
        stateLog.debug { "adjust: Before ${open.before.logName} -> none" }
        whileOpen { it.copy(before = Latest.None) }
    }

    /** The overlay let go of; the settled picture shows under it. */
    private fun dropOverlay() {
        if (open?.overlay == null) return
        stateLog.debug { "adjust: overlay shown -> none" }
        whileOpen { it.copy(overlay = null) }
        app.viewer.on(ViewEvent.Settled)
    }

    /** In front again: the copies are made again, and thumbnails the background refused are drawn again. */
    fun back() {
        session?.back()
        for (id in unrewritten.toList()) {
            app.launch {
                // A Library write, never canceled (ADR-143).
                val written = app.write { it.rewriteThumbnail(id) } ?: false
                if (!written) return@launch
                unrewritten.remove(id)
                app.history.thumbnailRewritten(id)
            }
        }
    }

    /** Memory is short (ADR-153): moderate frees the preview's copies, critical goes away until `back` and drops Before. */
    fun shed(level: MemoryShed) {
        session?.shed(level)
        if (level == MemoryShed.CRITICAL) {
            dropOverlay()
            dropBefore()
        }
    }

    /** The render's stored pixels changed (its paint): drawn again. */
    fun storedChanged() {
        session?.storedChanged()
    }

    /** Severe or worse: a drag's ticks at fit draw smaller. */
    private fun thermalChanged(status: Int) {
        session?.setHot(status >= PowerManager.THERMAL_STATUS_SEVERE)
    }
}

/** What the session said, in order. */
private sealed interface AdjustReport {
    /** Only that it changed: the model reads the status then. */
    data object State : AdjustReport
    class Preview(val preview: AdjustPreview, val histogram: AdjustHistogram) : AdjustReport
    class Settled(
        val render: String,
        val image: DisplayImage,
        val picture: Picture,
        val histogram: AdjustHistogram,
        val marks: AdjustPreview?,
    ) : AdjustReport
    class Marked(val marks: AdjustPreview?) : AdjustReport
    data object DropMarked : AdjustReport
    class Counted(val render: String, val histogram: AdjustHistogram) : AdjustReport
    class Closed(val render: String, val redraw: Boolean) : AdjustReport
    class Rewritten(val render: String) : AdjustReport
    class Notice(val message: String) : AdjustReport
}

/**
 * The session's updates, on the engine's threads, queued in order for the
 * main thread. A preview queued behind another still waiting, or marks
 * behind marks, replace it, which is let go of, so a slow screen doesn't
 * hold buffers back.
 */
private class AdjustReports : AdjustObserver {
    private val queue = ArrayDeque<AdjustReport>()
    /** Something is queued. */
    val signal = Channel<Unit>(Channel.CONFLATED)

    fun next(): AdjustReport? = synchronized(queue) { queue.pollFirst() }

    private fun send(report: AdjustReport) {
        synchronized(queue) {
            val last = queue.peekLast()
            if (report is AdjustReport.Preview && last is AdjustReport.Preview) {
                queue.pollLast()
                last.preview.destroy()
            } else if (report is AdjustReport.Marked && last is AdjustReport.Marked) {
                queue.pollLast()
                last.marks?.destroy()
            }
            queue.addLast(report)
        }
        signal.trySend(Unit)
    }

    override fun stateChanged() = send(AdjustReport.State)

    override fun previewed(preview: AdjustPreview, histogram: AdjustHistogram) = send(AdjustReport.Preview(preview, histogram))

    override fun onScreen(preview: AdjustPreview, histogram: AdjustHistogram) = send(AdjustReport.Preview(preview, histogram))

    override fun settled(
        renderId: String,
        image: DisplayImage,
        picture: Picture,
        histogram: AdjustHistogram,
        marks: AdjustPreview?,
    ) = send(AdjustReport.Settled(renderId, image, picture, histogram, marks))

    override fun marked(marks: AdjustPreview?) = send(AdjustReport.Marked(marks))

    override fun dropMarked() = send(AdjustReport.DropMarked)

    override fun counted(renderId: String, histogram: AdjustHistogram) = send(AdjustReport.Counted(renderId, histogram))

    override fun closed(renderId: String, redraw: Boolean) = send(AdjustReport.Closed(renderId, redraw))

    override fun rewritten(renderId: String) = send(AdjustReport.Rewritten(renderId))

    override fun notice(message: String) = send(AdjustReport.Notice(message))
}
