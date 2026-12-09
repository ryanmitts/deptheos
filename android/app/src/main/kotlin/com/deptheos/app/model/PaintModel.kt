package com.deptheos.app.model

import androidx.annotation.MainThread
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.deptheos.app.engine.ask
import com.deptheos.app.ui.viewer.PanePicture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.delay
import uniffi.deptheos_ffi.Brush
import uniffi.deptheos_ffi.BrushRanges
import uniffi.deptheos_ffi.DisplayImage
import uniffi.deptheos_ffi.ExportFormat
import uniffi.deptheos_ffi.ExportPreferences
import uniffi.deptheos_ffi.FolderMove
import uniffi.deptheos_ffi.PaintCanvas
import uniffi.deptheos_ffi.PaintLevel
import uniffi.deptheos_ffi.PaintObserver
import uniffi.deptheos_ffi.PaintSample
import uniffi.deptheos_ffi.PaintSession
import uniffi.deptheos_ffi.PaintStatus
import uniffi.deptheos_ffi.PaintTile
import uniffi.deptheos_ffi.PaintedDisplay
import uniffi.deptheos_ffi.Picture
import uniffi.deptheos_ffi.PictureOf
import uniffi.deptheos_ffi.Pictured
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.SourceKind
import uniffi.deptheos_ffi.StackResult
import uniffi.deptheos_ffi.brushRanges

// Retouch, as iOS's `Model/PaintModel.swift` (ADR-148, ADR-163): brushing
// a stacked frame, another render or the original (the eraser) onto a
// render. The engine's paint session decides every paint rule; this holds
// the brush, what is on screen and what a touch does, sends the session
// its events and reads its status after each call and report.

/** How Retouch lays out the canvas: alone, split with the source on the left, the source beside, or above. */
enum class PaintLayout { CANVAS, SPLIT, SIDE_BY_SIDE, TOP_AND_BOTTOM }

/** What Retouch shows: a layout, the source in the canvas's place, or the depth map over the canvas. */
sealed interface PaintView {
    val layout: PaintLayout

    data class Layout(override val layout: PaintLayout) : PaintView
    data class Peeking(override val layout: PaintLayout) : PaintView
    data class DepthMap(override val layout: PaintLayout) : PaintView

    val logName: String
        get() = when (this) {
            is Layout -> "$layout"
            is Peeking -> "peeking(back: $layout)"
            is DepthMap -> "depthMap(back: $layout)"
        }
}

/** What a touch on the canvas does: paint, or pick the frame sharpest there, once. */
enum class PaintTouch { PAINTS, PICKS_FRAME }

/**
 * Retouch's canvas, as the session reports it: opening, the photo's
 * picture standing in at the same fit, no strokes; ready, with the
 * levels of the session's tiles (one instance per open, so a canvas
 * made for one never shows another's); or failed, with the engine's
 * reason, Retry and Done.
 */
sealed interface PaintCanvasState {
    data class Opening(override val standIn: PanePicture?) : PaintCanvasState
    class Ready(val levels: List<PaintLevel>) : PaintCanvasState {
        override val standIn: PanePicture? get() = null
    }
    data class Failed(val reason: String, override val standIn: PanePicture?) : PaintCanvasState

    /** What shows until the tiles come. */
    val standIn: PanePicture?

    val logName: String
        get() = when (this) {
            is Opening -> "opening"
            is Ready -> "ready"
            is Failed -> "failed"
        }
}

/** The source the worker delivered last, lined up with the render: what the panes and the peek show. */
class PaintSource(val kind: SourceKind, val picture: PanePicture)

/**
 * Painting, or leaving with the paint's display asked for (`ask`, by
 * number), which the photo then shows; `wait` leaves without it if it
 * doesn't come.
 */
sealed interface RetouchStage {
    data object Painting : RetouchStage
    data class Leaving(val ask: Int, val wait: Job) : RetouchStage {
        override fun toString() = "Leaving($ask)"
    }
}

/**
 * Retouch on one render: `RenderMode.Retouching`'s data, changed only by
 * `PaintModel` (through `AppModel.whileRetouching`). What the brush
 * paints from, undo and redo are the session's (`status`).
 *
 * Lifecycle: its fields' states, each change logged under "state":
 *
 *     canvas: opening ──the session's tiles──▶ ready
 *             opening ──the status says it failed──▶ failed ──Retry──▶ opening
 *     view:   layout ──another layout──▶ layout
 *             layout, depthMap ──the eye, a hold on it──▶ peeking(back: it) ──again, let go──▶ layout
 *             layout, peeking ──Depth Map──▶ depthMap(back: it) ──again, close──▶ layout
 *     touch:  paints ──Sharpest Frame──▶ picksFrame ──a tap on the photo, Sharpest Frame again──▶ paints
 *     stage:  painting ──Done, Back, with changes──▶ leaving(ask) ──the paint's display, or a wait──▶ (viewing)
 *             painting ──Done, Back, no changes, or the photo replaced──▶ (viewing)
 */
data class RetouchOpen(
    val renderId: String,
    /** The photo's; the photo owns it. */
    val result: StackResult,
    /** In stacking order: what the brush paints from. */
    val frames: List<String>,
    /** The render keeps where its detail came from, so Sharpest Frame can pick. */
    val hasFrameMap: Boolean,
    val canvas: PaintCanvasState,
    val status: PaintStatus?,
    val source: PaintSource?,
    val view: PaintView,
    val touch: PaintTouch,
    /** How often the paint changed since it opened: with any, Done shows the paint and draws the thumbnail again. */
    val edits: Int,
    val stage: RetouchStage,
)

/** The brush: size is its radius in image pixels. Kept across opens. */
@Stable
class BrushSettings(val ranges: BrushRanges) {
    var radius by mutableFloatStateOf(ranges.radius.defaultValue)
    var hardness by mutableFloatStateOf(ranges.hardness.defaultValue)
    var opacity by mutableFloatStateOf(ranges.opacity.defaultValue)
    var flow by mutableFloatStateOf(ranges.flow.defaultValue)
    var toleranceOn by mutableStateOf(false)
    var tolerance by mutableFloatStateOf(ranges.tolerance.defaultValue)
    var matchTone by mutableStateOf(false)

    val brush: Brush
        get() = Brush(radius, hardness, opacity, flow, if (toleranceOn) tolerance else null, matchTone)
}

/** What a canvas drawing the open render's tiles is told. */
interface PaintCanvasSink {
    /** Tiles that changed, or that a fetch lacked and the session has now. */
    fun tilesChanged(tiles: List<PaintTile>)

    /** Full-size tiles it wants at once: none while it shows a smaller level. */
    val fullTilesWanted: Int

    /** Memory is short: what it keeps but doesn't draw goes. */
    fun shed()
}

/**
 * Retouch and each render's paint outside it. One paint session per
 * process, started with the first need of it; its reports are read here
 * in order, on the main thread, and one for a render no longer open is
 * dropped.
 */
@MainThread
class PaintModel(private val app: AppModel) {
    val brush: BrushSettings by lazy { BrushSettings(brushRanges()) }

    /** Split's divider, as a fraction of the photo's width. */
    var divider by mutableFloatStateOf(0.5f)
        private set

    /** Said over the photo for a few seconds (a pick the render can't make), or until tapped. */
    var notice: String? by mutableStateOf(null)
        private set
    private var noticeJob: Job? = null

    private var session: PaintSession? = null
    private val reports = Channel<Report>(Channel.UNLIMITED)
    private val canvases = mutableListOf<PaintCanvasSink>()
    private val depthMap = PaneLoad<MapAsk, MapShown>("paint depth map", app.scope)
    private val litMap = PaneLoad<LitAsk, LitShown>("paint lit map", app.scope)
    private var litToken = 0UL
    /** The layout when Retouch was last left: the next open starts in it. */
    private var lastLayout = PaintLayout.CANVAS
    /** Numbers each leaving's ask. */
    private var leaves = 0
    /** The photo whose paint was last asked for, so a photo is asked once. */
    private var presentAsked: Photo? = null

    val open: RetouchOpen? get() = (app.mode as? RenderMode.Retouching)?.open

    val status: PaintStatus? get() = open?.status
    val selection: SourceKind? get() = status?.selection
    val erasing: Boolean get() = selection is SourceKind.Original
    val sourceFrame: String? get() = (selection as? SourceKind.Frame)?.path
    val sourceRender: String? get() = (selection as? SourceKind.Render)?.render
    val undoCount: Int get() = status?.undo?.toInt() ?: 0
    val redoCount: Int get() = status?.redo?.toInt() ?: 0
    val painted: Boolean get() = status?.painted ?: false
    /** Why nothing painted can be saved, in the engine's words, for a notice that stays. */
    val unsaveable: String? get() = status?.unsaveable
    val peeking: Boolean get() = open?.view is PaintView.Peeking
    val showingDepthMap: Boolean get() = open?.view is PaintView.DepthMap
    /** The depth map picture shown while `showingDepthMap`, lit for the source frame when loaded. */
    val depthMapPicture: PanePicture?
        get() = litMap.latest.shown?.takeIf { it.frame == sourceFrame }?.picture ?: depthMap.latest.shown?.picture
    /** The frame currently lit on Retouch's depth map, or null when whole. */
    val depthMapLitFile: String?
        get() = litMap.latest.shown?.takeIf { it.frame == sourceFrame }?.frame

    // ------------------------------------------------------------ the session

    /** The session, started once the engine is. */
    private fun session(): PaintSession? {
        session?.let { return it }
        val engine = app.engine ?: return null
        val made = engine.paintSession(Observer(reports), app.displaySide)
        session = made
        app.launch {
            for (report in reports) {
                // One report that fails is logged; the next is still read.
                try {
                    take(report)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    paintLog.error { "a report failed: $e" }
                }
            }
        }
        paintLog.debug { "paint session started" }
        return made
    }

    private suspend fun take(report: Report) {
        when (report) {
            is Report.Opened -> opened(report.render, report.levels)
            is Report.Tiles -> if (report.render == open?.renderId) canvases.toList().forEach { it.tilesChanged(report.tiles) }
            Report.State -> refresh()
            is Report.Presented -> presented(report.render, report.painted)
            is Report.Source -> sourceShown(report.render, report.kind, report.image, report.picture)
            is Report.Failed -> app.error = ErrorMessage(null, report.message)
            is Report.Notice -> if (report.render == open?.renderId) say(report.message)
        }
    }

    /** A canvas made now catches up through the open's `Ready`. */
    fun attach(canvas: PaintCanvasSink) {
        canvases += canvas
    }

    fun detach(canvas: PaintCanvasSink) {
        canvases -= canvas
        fullTilesWantedChanged()
    }

    /** Memory is short: each canvas lets go of what it keeps but doesn't draw. */
    fun shed() = canvases.toList().forEach { it.shed() }

    /** The session keeps as many full-size tiles as the canvases want, none while each shows a smaller level. */
    fun fullTilesWantedChanged() {
        session?.keepFullTiles((canvases.maxOfOrNull { it.fullTilesWanted } ?: 0).toUInt())
    }

    /**
     * What a canvas fetches the open render's tiles from (`PaintSession.tiles`),
     * read on the main thread; a full-size one not kept follows through
     * `tilesChanged`.
     */
    val tileSession: PaintSession? get() = session

    // ------------------------------------------------------------ opening and leaving

    /**
     * Retouch the photo shown, from the frame the viewer has selected if
     * it is one of the render's, in the last layout, on the photo's
     * picture until the tiles come. The view under it becomes the result
     * alone, at the zoom it had.
     */
    fun start() {
        if (!app.canRetouch) return
        val photo = app.photo.shown ?: return
        val session = session() ?: return
        val frames = photo.result.frames()
        val first = app.viewer.selected?.takeIf { it in frames }
        try {
            session.open(photo.result, photo.render, first)
        } catch (e: Exception) {
            app.report(e)
            return
        }
        app.closeSources()
        val opened = RetouchOpen(
            renderId = photo.render,
            result = photo.result,
            frames = frames,
            hasFrameMap = photo.result.hasContribution(),
            canvas = PaintCanvasState.Opening(photo.picture),
            status = session.status()?.takeIf { it.renderId == photo.render },
            source = null,
            view = PaintView.Layout(lastLayout),
            touch = PaintTouch.PAINTS,
            edits = 0,
            stage = RetouchStage.Painting,
        )
        app.setMode(RenderMode.Retouching(opened))
        stateLog.debug { "paint: open, canvas opening, ${opened.view.logName}" }
        app.viewer.showResultAlone()
    }

    /** Retry on the canvas's card: the session opens it again. */
    fun retry() {
        if (open?.canvas !is PaintCanvasState.Failed) return
        stateLog.debug { "paint: retrying the open" }
        session?.retry()
        refresh()
    }

    /**
     * Done, or Back: with changes, the paint's display is asked for and
     * Retouch stays on screen until it comes, so the photo never shows
     * the render without its last strokes; without, Retouch leaves at once.
     */
    fun done() {
        val open = open ?: return
        if (open.stage is RetouchStage.Leaving) return
        val session = session
        if (open.edits == 0 || open.canvas !is PaintCanvasState.Ready || session == null) return leave(open, answered = false)
        try {
            session.present(open.result, open.renderId)
        } catch (e: Exception) {
            paintLog.error { "the paint's display wasn't asked for: ${e.message}" }
            return leave(open, answered = false)
        }
        val ask = ++leaves
        val wait = app.launch {
            delay(LEAVE_WAIT_MS)
            val now = this@PaintModel.open ?: return@launch
            if ((now.stage as? RetouchStage.Leaving)?.ask != ask) return@launch
            paintLog.warning { "the paint's display didn't come: Retouch left without it" }
            leave(now, answered = false)
        }
        setStage(RetouchStage.Leaving(ask, wait))
    }

    /**
     * Back to viewing: the session closes the render (saving its paint),
     * and the photo shows `painted` if it came; else its paint is asked
     * for again if it changed or the photo hasn't it yet (an ask Retouch
     * overtook). A render changed draws its Library thumbnail again.
     */
    private fun leave(open: RetouchOpen, answered: Boolean, painted: PanePicture? = null) {
        close(open)
        val shown = app.photo.shown
        when {
            answered -> presentedForPhoto(open.renderId, painted)
            open.edits > 0 || shown?.painted == false -> askPaint(shown, again = true)
        }
        if (open.edits > 0) rewriteThumbnail(open.renderId)
    }

    /** The session lets the render go and the mode is viewing again, the result alone. */
    private fun close(open: RetouchOpen) {
        (this.open?.stage as? RetouchStage.Leaving)?.wait?.cancel()
        lastLayout = open.view.layout
        depthMap.clear()
        litMap.clear()
        session?.finish()
        app.setMode(RenderMode.Viewing)
        // The render's stored pixels changed: Adjust's copies of it are stale.
        if (open.edits > 0) app.adjust.storedChanged()
        open.source?.picture?.release()
        stateLog.debug { "paint: closed" }
        app.viewer.showResultAlone()
    }

    private fun rewriteThumbnail(id: String) {
        app.launch {
            val written = app.write { engine -> engine.rewriteThumbnail(id) } ?: return@launch
            if (written) app.history.thumbnailRewritten(id) else paintLog.debug { "thumbnail rewrite overtaken" }
        }
    }

    // ------------------------------------------------------------ the photo's paint

    /**
     * The photo changed (`AppModel.setPhoto`): Retouch on another render
     * closes, and a photo newly shown has its paint asked for, which
     * replaces its picture as it comes.
     */
    internal fun photoChanged(now: Photo?) {
        val open = open
        if (open != null && now?.render != open.renderId) {
            paintLog.debug { "the photo changed under Retouch: left" }
            close(open)
            if (open.edits > 0) rewriteThumbnail(open.renderId)
        } else if (open != null && now != null && now.result !== open.result && open.stage == RetouchStage.Painting) {
            reopen(open, now)
        }
        askPaint(now, again = false)
    }

    /**
     * The render retouched loaded again (its frames moved, `AppModel.relinked`,
     * or Adjust's reframe written, `AppModel.adjustClosed`), while painting:
     * the session opens the new result, its undo kept, from the same frame
     * where it is now, on the photo's picture until the tiles come.
     */
    private fun reopen(open: RetouchOpen, photo: Photo) {
        val session = session ?: return
        val frames = photo.result.frames()
        val from = sourceFrame?.let { frame ->
            if (frame in frames) frame else app.engine?.pathsNow(listOf(frame))?.firstOrNull()?.takeIf { it in frames }
        }
        // Closed first, as on leaving: the paint is saved, and the worker keeps its undo.
        session.finish()
        try {
            session.open(photo.result, photo.render, from)
        } catch (e: Exception) {
            app.report(e)
            close(open)
            return
        }
        app.whileRetouching {
            it.copy(
                result = photo.result,
                frames = frames,
                hasFrameMap = photo.result.hasContribution(),
                canvas = PaintCanvasState.Opening(photo.picture),
                status = session.status()?.takeIf { status -> status.renderId == photo.render },
                source = null,
            )
        }
        open.source?.picture?.release()
        stateLog.debug { "paint: reopened, canvas opening" }
    }

    /** Folders were relinked: every render's paint follows `moved`. */
    fun relink(moved: List<FolderMove>) {
        session?.relink(moved)
    }

    /** `photo`'s paint asked for, once a photo unless `again`; not while retouching. */
    private fun askPaint(photo: Photo?, again: Boolean) {
        if (photo == null || app.mode !is RenderMode.Viewing) return
        if (!again && (photo === presentAsked || photo.painted)) return
        val session = session() ?: return
        presentAsked = photo
        try {
            session.present(photo.result, photo.render)
        } catch (e: Exception) {
            paintLog.error { "a render's paint wasn't asked for: ${e.message}" }
        }
    }

    /**
     * The session's answer to a present: while leaving Retouch on that
     * render, the leaving's; while viewing it, the photo's; else dropped.
     * A later present of the same render answers for one it overtook.
     */
    private suspend fun presented(render: String, painted: PaintedDisplay?) {
        val pane = painted?.let { PanePicture.of(Pictured(it.picture, it.image)) }
        val open = open
        when {
            open != null && open.renderId == render && open.stage is RetouchStage.Leaving -> leave(open, answered = true, pane)
            app.mode is RenderMode.Viewing -> presentedForPhoto(render, pane)
            else -> pane?.release()
        }
    }

    /** The photo, if it shows `render`, with `painted`; with none, as stacked (its plain picture made again if it had paint). */
    private fun presentedForPhoto(render: String, painted: PanePicture?) {
        val shown = app.photo.shown
        if (shown == null || shown.render != render || app.mode !is RenderMode.Viewing) {
            painted?.release()
            return
        }
        when {
            painted != null -> replacePhoto(shown, shown.copy(picture = painted, painted = true))
            shown.painted -> app.launch {
                val plain = app.picture(shown.result) ?: return@launch
                if (app.photo.shown === shown && app.mode is RenderMode.Viewing) {
                    replacePhoto(shown, shown.copy(picture = plain, painted = false))
                } else {
                    plain.release()
                }
            }
        }
    }

    /** The same render, its picture made again: at the same zoom, where the photo held `old`. */
    private fun replacePhoto(old: Photo, new: Photo) {
        val latest = app.photo
        val to: Latest<PhotoAsk, Photo> = when (latest) {
            is Latest.Loaded -> Latest.Loaded(new)
            is Latest.Loading -> Latest.Loading(latest.asked, new)
            Latest.None, is Latest.Failed -> return new.picture.release()
        }
        paintLog.debug { "the photo's picture: ${if (new.painted) "painted" else "as stacked"}" }
        presentAsked = new
        app.viewerZoom.replaced(old.picture, new.picture)
        app.setPhoto(to)
    }

    // ------------------------------------------------------------ the session's reports

    private fun opened(render: String, levels: List<PaintLevel>) {
        if (render != open?.renderId || levels.isEmpty()) return
        setCanvas(PaintCanvasState.Ready(levels))
    }

    /**
     * Read the session's status again after a call or report: reports
     * only say it changed, so a late one never restores an older status.
     * A failed open shows on the canvas with Retry and Done.
     */
    private fun refresh() {
        val open = open ?: return
        val new = session?.status() ?: return
        if (new.renderId != open.renderId || new == open.status) return
        val old = open.status
        val edited = old != null && (old.undo != new.undo || old.redo != new.redo || old.painted != new.painted)
        val canvas = when (val said = new.canvas) {
            is PaintCanvas.Failed -> PaintCanvasState.Failed(said.message, open.canvas.standIn)
            PaintCanvas.Opening -> if (open.canvas is PaintCanvasState.Failed) PaintCanvasState.Opening(open.canvas.standIn) else open.canvas
            PaintCanvas.Ready -> open.canvas
        }
        if (canvas.logName != open.canvas.logName) stateLog.debug { "paint: canvas ${open.canvas.logName} → ${canvas.logName}" }
        app.whileRetouching { it.copy(status = new, canvas = canvas, edits = it.edits + if (edited) 1 else 0) }
        if (canvas is PaintCanvasState.Failed && open.canvas !is PaintCanvasState.Failed) app.openTray()
        refreshDepthMap()
    }

    /** Shown in the panes only while `render` is open. */
    private suspend fun sourceShown(render: String, kind: SourceKind, image: DisplayImage, picture: Picture) {
        if (render != open?.renderId) return picture.destroy()
        val pane = PanePicture.of(Pictured(picture, image)) ?: return
        val open = open
        if (open == null || open.renderId != render) return pane.release()
        app.whileRetouching { it.copy(source = PaintSource(kind, pane)) }
        open.source?.picture?.release()
    }

    private fun say(text: String) {
        notice = text
        noticeJob?.cancel()
        noticeJob = app.launch {
            delay(NOTICE_MS)
            if (notice == text) notice = null
        }
    }

    fun dismissNotice() {
        notice = null
    }

    // ------------------------------------------------------------ the state's changes

    private fun setCanvas(to: PaintCanvasState) {
        app.whileRetouching { open ->
            stateLog.debug { "paint: canvas ${open.canvas.logName} → ${to.logName}" }
            open.copy(canvas = to)
        }
    }

    private fun setView(to: PaintView) {
        app.whileRetouching { open ->
            if (open.view.logName != to.logName) stateLog.debug { "paint: view ${open.view.logName} → ${to.logName}" }
            open.copy(view = to)
        }
    }

    private fun setTouch(to: PaintTouch) {
        if (open?.touch == to) return
        app.whileRetouching { open ->
            stateLog.debug { "paint: touch ${open.touch} → $to" }
            open.copy(touch = to)
        }
    }

    private fun setStage(to: RetouchStage) {
        app.whileRetouching { open ->
            stateLog.debug { "paint: stage ${open.stage} → $to" }
            open.copy(stage = to)
        }
    }

    // ------------------------------------------------------------ what the brush paints from

    /** Painted from on screen at once, its pixels fetched at the session's pace (a scrub of the rail). */
    fun scrub(frame: String) {
        if (open?.frames?.contains(frame) != true) return
        session?.scrubTo(frame)
        refresh()
    }

    /** Paint from another of the stack's renders; one that can't be read is said, and the selection goes back. */
    fun pickRender(id: String) {
        if (open == null) return
        try {
            session?.pickRender(id)
        } catch (e: Exception) {
            app.report(e)
        }
        refresh()
    }

    /** Paint the original back (Original in Paint From, and the Eraser). */
    fun useEraser() {
        if (open == null || erasing) return
        session?.pickOriginal()
        refresh()
    }

    /** Back to what was painted from before the eraser, or the first frame. */
    fun useBrush() {
        if (open == null || !erasing) return
        session?.useBrush()
        refresh()
    }

    /** Frames, in Paint From: the frame painted from last, or the first. */
    fun useFrames() {
        if (open == null || sourceFrame != null) return
        session?.useFrames()
        refresh()
    }

    /** The frame sharpest at `x`, `y` (image pixels), then paint again; a render that can't tell says so. */
    fun pickFrame(x: Float, y: Float) {
        if (open == null) return
        setTouch(PaintTouch.PAINTS)
        session?.pickAt(x, y)
        refresh()
    }

    /** Sharpest Frame: the next tap picks, or painting again. */
    fun toggleFramePicker() {
        val open = open ?: return
        when {
            open.touch == PaintTouch.PICKS_FRAME -> setTouch(PaintTouch.PAINTS)
            open.hasFrameMap -> setTouch(PaintTouch.PICKS_FRAME)
        }
    }

    // ------------------------------------------------------------ what is on screen

    fun setLayout(layout: PaintLayout) {
        depthMap.clear()
        litMap.clear()
        setView(PaintView.Layout(layout))
    }

    fun moveDivider(to: Float) {
        divider = to.coerceIn(0.02f, 0.98f)
    }

    fun setPeeking(on: Boolean) {
        val view = open?.view ?: return
        when {
            on && (view is PaintView.Layout || view is PaintView.DepthMap) -> {
                depthMap.clear()
                litMap.clear()
                setView(PaintView.Peeking(view.layout))
            }
            !on && view is PaintView.Peeking -> setView(PaintView.Layout(view.layout))
        }
    }

    /** Depth Map over Retouch's canvas, lit for the frame painted from; again closes it back to the layout. */
    fun toggleDepthMap() {
        val open = open ?: return
        if (!open.hasFrameMap) return
        when (val view = open.view) {
            is PaintView.DepthMap -> {
                depthMap.clear()
                litMap.clear()
                setView(PaintView.Layout(view.layout))
            }
            is PaintView.Layout, is PaintView.Peeking -> {
                setView(PaintView.DepthMap(view.layout))
                refreshDepthMap()
            }
        }
    }

    private fun refreshDepthMap() {
        val open = open
        if (open == null || open.view !is PaintView.DepthMap || !open.hasFrameMap) {
            depthMap.clear()
            litMap.clear()
            return
        }
        val result = open.result
        val side = app.displaySide
        val mapCurrent = depthMap.latest.let { now ->
            (now is Latest.Loaded && now.value.result === result) ||
                (now is Latest.Loading && now.asked.result === result) ||
                (now is Latest.Failed && now.request.result === result)
        }
        if (!mapCurrent) {
            val asked = MapAsk(depthMap.loads.ticket(), result)
            depthMap.set(Latest.Loading(asked, null))
            depthMap.loads.load(asked, latest = { depthMap.latest }, set = depthMap::set, release = { it.picture.release() }) {
                val pictured = Request().ask { result.picture(it, PictureOf.Map, side) } ?: return@load null
                PanePicture.of(pictured)?.let { MapShown(asked.ticket, result, it) }
            }
        }
        val file = sourceFrame?.takeIf { it in open.frames }
        if (file == null) {
            litMap.clear()
            return
        }
        val litCurrent = litMap.latest.let { now ->
            (now is Latest.Loaded && now.value.result === result && now.value.frame == file) ||
                (now is Latest.Loading && now.asked.result === result && now.asked.frame == file)
        }
        if (!litCurrent) {
            val token = ++litToken
            val asked = LitAsk(litMap.loads.ticket(), file, token, result)
            litMap.set(litMap.latest.asking(asked) { it.result === result })
            litMap.loads.load(
                asked,
                latest = { litMap.latest },
                set = litMap::set,
                holds = { made, _, ask -> made.result === ask.result },
                release = { it.picture.release() },
            ) {
                val pictured = Request().ask { result.picture(it, PictureOf.LitMap(file), side) } ?: return@load null
                PanePicture.of(pictured)?.let { LitShown(asked.ticket, file, token, result, it) }
            }
        }
    }

    // ------------------------------------------------------------ strokes

    /** Only on a ready canvas while painting: one begun on the stand-in would land unseen once the open does. */
    fun beginStroke(sample: PaintSample): Boolean {
        val open = open ?: return false
        if (open.canvas !is PaintCanvasState.Ready || open.stage != RetouchStage.Painting) return false
        session?.beginStroke(brush.brush, sample) ?: return false
        refresh()
        return true
    }

    fun addSamples(samples: List<PaintSample>) {
        if (samples.isNotEmpty()) session?.addSamples(samples)
    }

    fun endStroke() {
        session?.endStroke()
    }

    fun undo() {
        session?.undo()
    }

    fun redo() {
        session?.redo()
    }

    /** Every pixel back to the original, the history cleared: not undoable, so the screen asks first. */
    fun reset() {
        session?.reset()
    }

    // ------------------------------------------------------------ outside Retouch

    /** `result` written with its paint, as `StackResult.export` writes it, under `request`. */
    suspend fun export(
        request: Request,
        result: StackResult,
        renderId: String,
        directory: String,
        name: String,
        format: ExportFormat,
        preferences: ExportPreferences,
    ): String {
        val session = session() ?: return result.export(request, directory, name, format, preferences)
        return session.export(request, result, renderId, directory, name, format, preferences)
    }

    /** To the background (`AppModel.leftForeground`): unsaved paint written and its files closed (ADR-148). */
    internal suspend fun saveLeaving() {
        val session = session ?: return
        val saved = try {
            session.save(SAVE_TIMEOUT_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            paintLog.error { "the paint wasn't saved: ${e.message}" }
            false
        }
        if (!saved) paintLog.error { "leaving: the retouching isn't all saved" }
    }

    private companion object {
        /** How long going to the background waits for the paint to be saved. */
        const val SAVE_TIMEOUT_MS = 5_000u
        /** How long Done waits for the paint's display before leaving without it. */
        const val LEAVE_WAIT_MS = 10_000L
        const val NOTICE_MS = 4_000L
    }
}

private val paintLog = com.deptheos.app.engine.AppLog("paint")

/** The session's reports, in the order sent. */
private sealed interface Report {
    class Opened(val render: String, val levels: List<PaintLevel>) : Report
    class Tiles(val render: String, val tiles: List<PaintTile>) : Report
    /** Only that it changed: the model reads the status then. */
    data object State : Report
    class Presented(val render: String, val painted: PaintedDisplay?) : Report
    class Source(val render: String, val kind: SourceKind, val image: DisplayImage, val picture: Picture) : Report
    class Failed(val message: String) : Report
    class Notice(val render: String, val message: String) : Report
}

/**
 * The session's observer, called on the engine's threads: each report
 * into one channel read on the main thread (`PaintModel.take`).
 * Unbounded, not conflated, since none may be dropped: each tile report
 * names tiles no other does.
 */
private class Observer(private val reports: SendChannel<Report>) : PaintObserver {
    override fun opened(renderId: String, levels: List<PaintLevel>) {
        reports.trySend(Report.Opened(renderId, levels))
    }

    override fun tilesChanged(renderId: String, tiles: List<PaintTile>) {
        reports.trySend(Report.Tiles(renderId, tiles))
    }

    override fun stateChanged() {
        reports.trySend(Report.State)
    }

    override fun closed(renderId: String) = Unit

    override fun presented(renderId: String, painted: PaintedDisplay?) {
        if (reports.trySend(Report.Presented(renderId, painted)).isFailure) painted?.picture?.destroy()
    }

    override fun sourceShown(renderId: String, source: SourceKind, image: DisplayImage, picture: Picture) {
        if (reports.trySend(Report.Source(renderId, source, image, picture)).isFailure) picture.destroy()
    }

    override fun failed(renderId: String?, message: String) {
        reports.trySend(Report.Failed(message))
    }

    override fun notice(renderId: String, message: String) {
        reports.trySend(Report.Notice(renderId, message))
    }
}
