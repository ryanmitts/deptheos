package com.deptheos.app.model

import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.deptheos.app.R
import com.deptheos.app.engine.AppLog
import com.deptheos.app.engine.ask
import com.deptheos.app.ui.viewer.PanePicture
import kotlinx.coroutines.CancellationException
import uniffi.deptheos_ffi.AdjustView
import uniffi.deptheos_ffi.CompareWith
import uniffi.deptheos_ffi.ContributionToggle
import uniffi.deptheos_ffi.EngineException
import uniffi.deptheos_ffi.Facts
import uniffi.deptheos_ffi.FramePick
import uniffi.deptheos_ffi.Look
import uniffi.deptheos_ffi.MapBack
import uniffi.deptheos_ffi.Overlay
import uniffi.deptheos_ffi.Pane
import uniffi.deptheos_ffi.PictureOf
import uniffi.deptheos_ffi.Request
import uniffi.deptheos_ffi.StackResult
import uniffi.deptheos_ffi.ViewAction
import uniffi.deptheos_ffi.ViewCompare
import uniffi.deptheos_ffi.ViewControl
import uniffi.deptheos_ffi.ViewEvent
import uniffi.deptheos_ffi.ViewLight
import uniffi.deptheos_ffi.ViewState

private val viewLog = AppLog("view")

/** The frame selected, in the stack it was selected in. */
data class Selection(val stack: String, val path: String)

/**
 * The viewer's view, driven by the engine's reducer (ADR-149), as iOS's
 * `Model/AppModel+View.swift`: every change of what is shown is an event
 * into `control`, whose answer is kept as `state` and whose actions are
 * done here. Nothing here decides a view. Beside it are the selection
 * (the app's, which the view's `Show` changes) and the loads each view
 * needs, which read the view and never change it.
 *
 * Lifecycle: `state` is the engine's `View`: the result, a frame alone
 * (its overlay), a comparison (layout, sides, target) or the depth map
 * (what it goes back to, its light). Changed only by `on`, through
 * `setState`; its transitions are the reducer's table tests
 * (`crates/deptheos_app/src/view.rs`).
 */
@MainThread
class ViewerModel(private val app: AppModel) {
    private val control = ViewControl()

    var state: ViewState by mutableStateOf(ViewState.Frame(Overlay.NONE))
        private set
    /** Contribution's toggle over the frame on screen; none with no frame on screen. */
    var contribution: ContributionToggle? by mutableStateOf(null)
        private set
    /** In Adjust, what it shows: its tool, a drag's preview, Before held; none outside it. */
    var adjustView: AdjustView? by mutableStateOf(null)
        private set
    /** What the result's pane draws: reframed, uncropped with the crop marked, or stored (ADR-171). */
    var pane: Pane by mutableStateOf(Pane.RESULT)
        private set
    private var selection: Selection? by mutableStateOf(null)
    /** What is read of the result shown, once as it lands. */
    var facts: ResultFacts? by mutableStateOf(null)
        private set
    /** Split's divider, as a share of the width across. */
    var split by mutableFloatStateOf(0.5f)

    /** The frame alone, as the engine decodes it. */
    val frame = PaneLoad<FrameAsk, FrameShown>("frame", app.scope)
    /** What a comparison or a frame's Contribution lines up with the result. */
    val aligned = PaneLoad<AlignedAsk, Aligned>("compare", app.scope)
    /** A straightened result unstraightened, while compared. */
    val level = PaneLoad<LevelAsk, LevelShown>("level result", app.scope)
    val map = PaneLoad<MapAsk, MapShown>("depth map", app.scope)
    val lit = PaneLoad<LitAsk, LitShown>("lit map", app.scope)

    /** The stack last on screen, so another is fitted afresh. */
    private var shownStack: String? = null

    // ------------------------------------------------------------ the selection

    /** The frame selected, in the stack on screen; else its first included frame, else its first. */
    val selected: String?
        get() {
            val rows = app.rows
            selection?.takeIf { it.stack == app.working.stack }?.path?.let { return it }
            return rows.firstOrNull { it.included }?.file ?: rows.firstOrNull()?.file
        }

    /** What a comparison with a frame compares: the selection while it is in the list, else the first included frame, else the first. */
    val compareFrame: String?
        get() {
            val rows = app.rows
            val chosen = selection?.takeIf { it.stack == app.working.stack }?.path
            if (chosen != null && rows.any { it.file == chosen }) return chosen
            return rows.firstOrNull { it.included }?.file ?: rows.firstOrNull()?.file
        }

    private fun setSelected(path: String) {
        val to = Selection(app.working.stack, path)
        if (to != selection) stateLog.debug { "selection: ${app.frameNumber(path) ?: "a frame not listed"}" }
        selection = to
    }

    /** The frames' folders opened at launch, after the first loads: what failed is asked again. */
    internal fun foldersOpened() {
        if (frame.latest is Latest.Failed) frame.clear()
        if (aligned.latest is Latest.Failed) aligned.clear()
        refresh()
    }

    /** The list changed under the selection: a frame selected among `from` gives way to `to`, or with none to the first included frame. */
    internal fun reselect(from: Collection<String>, to: String?) {
        if (selection?.takeIf { it.stack == app.working.stack }?.path !in from) return
        selection = to?.let { Selection(app.working.stack, it) }
        stateLog.debug { "selection: ${to?.let { app.frameNumber(it) } ?: "the first included frame"}" }
        refresh()
    }

    // ------------------------------------------------------------ events

    /**
     * The one way the view changes (ADR-149): the engine's view takes
     * `event`, its answer becomes `state`, and what it says to do is done;
     * then what the view shows is loaded (`refresh`).
     */
    fun on(event: ViewEvent) {
        val answer = control.on(event)
        for (action in answer.actions) if (action is ViewAction.Show) setSelected(action.path)
        setState(answer.now, answer.contribution)
        adjustView = answer.adjust
        if (answer.adjust?.before == true) app.adjust.beforeHeld()
        pane = answer.pane
        for (action in answer.actions) {
            when (action) {
                is ViewAction.Light -> light(action.frame, action.token)
                ViewAction.Unlight -> lit.clear()
                is ViewAction.Show, ViewAction.Reload -> Unit
            }
        }
        refresh()
    }

    private fun setState(to: ViewState, contribution: ContributionToggle?) {
        if (to != state) stateLog.debug { "view: ${state.logName} → ${to.logName}" }
        state = to
        this.contribution = contribution
    }

    /** `file`, with whether it supplied part of the result. */
    fun pick(file: String) = FramePick(file, facts?.supplied(file) == true)

    private val resultFacts: Facts?
        get() = facts?.let { Facts(map = it.hasFrameMap, lights = it.hasFrameMap) }

    /** The result shown changed, or none is: back from a frame or the map to it; a comparison stays. */
    private fun shown() {
        on(ViewEvent.Shown(resultFacts, keep = false, supplied = facts?.supplied(compareFrame) == true))
    }

    /** A frame picked in the list: lit over a map that lights frames, compared with while comparing, else shown alone. */
    fun select(file: String) {
        setSelected(file)
        on(ViewEvent.ShowFrame(pick(file), putOut = false))
    }

    /** The rail scrubbed to `file`, as a pick in the list. */
    fun scrub(file: String) = on(ViewEvent.ShowFrame(pick(file), putOut = false))

    /** Result, the home control, the rail before its first frame: the result alone. */
    fun showResultAlone() = on(ViewEvent.Look(Look.RESULT))

    /** A layout picked; Flicker picked again flips. */
    fun look(look: Look) {
        if (compareFrame == null && state !is ViewState.Compare) return
        on(ViewEvent.Look(look))
    }

    /** Flicker's Flip. */
    fun flip() {
        val compare = (state as? ViewState.Compare)?.compare ?: return
        if (compare.layout is uniffi.deptheos_ffi.CompareLayout.Flicker) on(ViewEvent.Look(Look.FLICKER))
    }

    fun compareWithFrame(file: String) = on(ViewEvent.CompareFrame(pick(file)))

    fun compareWithRender(id: String) = on(ViewEvent.CompareRender(id))

    /** The render compared with became the one shown: compared with `before` instead, the sides swapped. */
    fun traded(shown: String, before: String) = on(ViewEvent.Traded(shown, before))

    fun toggleContribution() {
        if (contribution?.canChange == true) on(ViewEvent.ToggleContribution)
    }

    /** On, lit for the frame on screen when it has Contribution on; or off, a frame lit landing with Contribution on. */
    fun toggleDepthMap() {
        if (facts?.hasFrameMap != true || app.running !is Running.Idle) return
        on(ViewEvent.ToggleMap(overlaidFrame?.let(::pick)))
    }

    /** The lit tick tapped again, the rail dragged before its first frame, the label's Show Whole Map. */
    fun unlight() = on(ViewEvent.Unlight)

    /**
     * A tap on the depth map at `x`, `y` (fractions of the picture): lights
     * the frame the result took that point from, or on the lit one the map
     * whole. `false` when it can't, so the tap acts as on any photo.
     */
    fun tapMap(x: Float, y: Float): Boolean {
        val facts = facts ?: return false
        if (state !is ViewState.Map || !facts.hasFrameMap || app.running !is Running.Idle) return false
        if (x !in 0f..1f || y !in 0f..1f) return false
        val file = facts.result.frameAt(x, y) ?: return false
        on(ViewEvent.ShowFrame(pick(file), putOut = true))
        return true
    }

    /** The first included frame alone, plain, no result shown (a stack never stacked, a render that couldn't load). */
    fun showFirstFrame() {
        val rows = app.rows
        val first = rows.firstOrNull { it.included }?.file ?: rows.firstOrNull()?.file
        if (first != null) setSelected(first)
        on(ViewEvent.Shown(null, keep = false, supplied = false))
    }

    // ------------------------------------------------------------ what the app tells it

    /** The photo changed (`AppModel.setPhoto`): a result landed or went, else what is loaded may be. */
    internal fun photoChanged(was: Photo?, now: Photo?) {
        if (was?.result === now?.result) return refresh()
        facts = now?.result?.let(::ResultFacts)
        // The render compared with is now the one shown: compared with the one before, so neither picture moves.
        val target = ((state as? ViewState.Compare)?.compare?.target as? CompareWith.Render)?.id
        if (was != null && now != null && target == now.render && was.render != now.render) traded(now.render, was.render)
        shown()
    }

    /** A stack started or ended: back from a frame or the map to the result. */
    internal fun runningChanged() = shown()

    /** The frame on screen alone or compared with, whose overlay Contribution toggles. */
    val overlaidFrame: String?
        get() = when (val now = state) {
            is ViewState.Frame -> selected
            is ViewState.Compare -> if (now.compare.target is CompareWith.Frame) compareFrame else null
            ViewState.Result, is ViewState.Map -> null
        }

    // ------------------------------------------------------------ loads

    /**
     * Load what the view shows that isn't shown, loading or failed
     * already, and let go of what it no longer shows. Called after each
     * event and as the photo, the list or a run changes.
     */
    fun refresh() {
        val stack = app.working.stack
        if (shownStack != stack) {
            shownStack = stack
            app.viewerZoom.fit()
            // Another stack's pictures: none stands in while this one's load.
            listOf(frame, aligned, level, map, lit).forEach { it.clear() }
        }
        val result = app.photo.shown?.result
        val idle = app.running is Running.Idle
        // Retouch shows its own source: only its map is loaded here.
        val viewing = app.mode is RenderMode.Viewing
        val now = state
        // A render loading with nothing on screen yet: no frame in its place.
        val opening = app.photo is Latest.Loading && app.photo.shown == null
        if (now is ViewState.Frame && !opening && viewing) requestFrame(selected) else frame.clear()
        val source: CompareSource? = if (result == null || !idle || !viewing) null else when (now) {
            is ViewState.Compare -> when (val target = now.compare.target) {
                is CompareWith.Frame -> compareFrame?.let { CompareSource.Frame(it, target.overlay == Overlay.CONTRIBUTION) }
                is CompareWith.Render -> CompareSource.Render(target.id)
            }
            is ViewState.Frame -> if (now.overlay == Overlay.CONTRIBUTION) selected?.let { CompareSource.Frame(it, true) } else null
            ViewState.Result, is ViewState.Map -> null
        }
        if (source != null && result != null) requestAligned(source, result) else aligned.clear()
        val display = app.photo.shown?.picture?.takeIf { it.angle != 0.0 }
        if (now is ViewState.Compare && display != null && result != null && idle && viewing) {
            requestLevel(display, result)
        } else {
            level.clear()
        }
        if (now is ViewState.Map && result != null && idle) requestMap(result) else map.clear()
        // The light is asked by the view's actions; here, made again after a run or for a new result.
        val light = (now as? ViewState.Map)?.light as? ViewLight.Lit
        if (light == null || result == null || !idle) {
            lit.clear()
        } else {
            val asked = lit.latest.asked?.let { it.token == light.token && it.result === result }
            val shown = lit.latest.shown?.let { it.token == light.token && it.result === result }
            if (asked != true && (asked != null || shown != true)) light(light.frame, light.token)
        }
    }

    private fun requestFrame(path: String?) {
        if (path == null) return frame.clear()
        when (val now = frame.latest) {
            is Latest.Loaded -> if (now.value.path == path) return
            is Latest.Loading -> {
                if (now.asked.path == path) return
                // Held already, as a drag came back to it: nothing to load.
                if (now.showing?.path == path) return frame.set(Latest.Loaded(now.showing))
            }
            is Latest.Failed -> if (now.request.path == path) return
            Latest.None -> Unit
        }
        val engine = app.engine ?: return
        val asked = FrameAsk(frame.loads.ticket(), path)
        frame.set(frame.latest.asking(asked))
        val decoder = app.settings.rawDecoder
        val side = app.displaySide
        frame.loads.load(
            asked,
            latest = { frame.latest },
            set = frame::set,
            answers = { made, ask -> made.path == ask.path },
            // Overtaken during a drag, a frame landing shows while the newest loads.
            holds = { _, _, _ -> state is ViewState.Frame },
            release = { it.picture.release() },
        ) {
            val pictured = Request().ask { engine.framePicture(it, path, decoder, side) }
            PanePicture.of(pictured)?.let { FrameShown(asked.ticket, path, it) }
        }
    }

    private fun requestAligned(source: CompareSource, result: StackResult) {
        fun shows(made: Aligned) =
            made.result === result && (made.source == source || (!made.aligned && made.source.framePath == source.framePath))
        when (val now = aligned.latest) {
            is Latest.Loaded -> if (shows(now.value)) return
            is Latest.Loading -> {
                if (now.asked.asks(source, result)) return
                if (now.showing?.let(::shows) == true) return aligned.set(Latest.Loaded(now.showing))
            }
            is Latest.Failed -> if (now.request.asks(source, result)) return
            Latest.None -> Unit
        }
        val engine = app.engine ?: return
        val asked = AlignedAsk(aligned.loads.ticket(), source, result)
        aligned.set(aligned.latest.asking(asked) { it.result === result && it.source.isKind(source) })
        val side = app.displaySide
        val decoder = app.settings.rawDecoder
        aligned.loads.load(
            asked,
            latest = { aligned.latest },
            set = aligned::set,
            answers = { made, ask -> ask.asks(made.source, made.result) },
            holds = { _, overtaken, ask -> ask.result === overtaken.result && ask.source.isKind(overtaken.source) },
            release = { it.picture.release() },
            landed = { if (it == null) compareFailed() },
        ) {
            val started = System.nanoTime()
            val pictured = try {
                Request().ask { request ->
                    when (source) {
                        is CompareSource.Frame ->
                            result.picture(request, PictureOf.ComparedFrame(source.path, source.contribution), side)
                        is CompareSource.Render -> {
                            val other = engine.loadRenderPixels(request, source.id)
                            try {
                                result.picture(request, PictureOf.ComparedRender(other), side)
                            } finally {
                                other.destroy()
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: EngineException.Canceled) {
                throw e
            } catch (e: Exception) {
                viewLog.error { "compare failed: ${e.message}" }
                null
            }
            var picture = pictured?.let { PanePicture.of(it) }
            val lined = picture != null
            // A frame that couldn't be lined up is shown as it is.
            if (picture == null && source is CompareSource.Frame) {
                picture = PanePicture.of(Request().ask { engine.framePicture(it, source.path, decoder, side) })
            }
            viewLog.debug {
                "compare load ${asked.ticket.number} (${if (source is CompareSource.Render) "render" else "frame"}" +
                    "${if (lined) "" else ", not aligned"}) took ${(System.nanoTime() - started) / 1_000_000} ms"
            }
            picture?.let { Aligned(asked.ticket, source, result, it, lined) }
        }
    }

    /** The result beside what it is compared with: its picture, or unstraightened once that is made. */
    val comparedResult: PanePicture?
        get() {
            val display = app.photo.shown?.picture ?: return null
            if (display.angle == 0.0) return display
            return level.latest.shown?.takeIf { it.display === display }?.picture
        }

    /** `result` unstraightened, made once for `display`; one that couldn't be isn't asked again. */
    private fun requestLevel(display: PanePicture, result: StackResult) {
        when (val now = level.latest) {
            is Latest.Loaded -> if (now.value.display === display) return
            is Latest.Loading -> if (now.asked.display === display) return
            is Latest.Failed -> if (now.request.display === display) return
            Latest.None -> Unit
        }
        val asked = LevelAsk(level.loads.ticket(), display)
        level.set(Latest.Loading(asked, null))
        val side = app.displaySide
        level.loads.load(asked, latest = { level.latest }, set = level::set, release = { it.picture.release() }) {
            val pictured = Request().ask { result.picture(it, PictureOf.ComparedResult, side) } ?: return@load null
            PanePicture.of(pictured)?.let { LevelShown(asked.ticket, display, it) }
        }
    }

    /** Said, and a render compared with gives way to the frame. */
    private fun compareFailed() {
        val now = (state as? ViewState.Compare)?.compare ?: return
        app.error = ErrorMessage(null, app.string(R.string.viewer_compare_failed))
        if (now.target is CompareWith.Render) compareFrame?.let(::compareWithFrame)
    }

    private fun requestMap(result: StackResult) {
        when (val now = map.latest) {
            is Latest.Loaded -> if (now.value.result === result) return
            is Latest.Loading -> if (now.asked.result === result) return
            is Latest.Failed -> if (now.request.result === result) return
            Latest.None -> Unit
        }
        val asked = MapAsk(map.loads.ticket(), result)
        map.set(Latest.Loading(asked, null))
        val side = app.displaySide
        map.loads.load(asked, latest = { map.latest }, set = map::set, release = { it.picture.release() }) {
            val pictured = Request().ask { result.picture(it, PictureOf.Map, side) } ?: return@load null
            PanePicture.of(pictured)?.let { MapShown(asked.ticket, result, it) }
        }
    }

    /** Light the map for `file`, as the view asked with `token`, the lit picture before held until it lands. */
    private fun light(file: String, token: ULong) {
        val result = app.photo.shown?.result ?: return
        val asked = LitAsk(lit.loads.ticket(), file, token, result)
        lit.set(lit.latest.asking(asked) { it.result === result })
        val side = app.displaySide
        lit.loads.load(
            asked,
            latest = { lit.latest },
            set = lit::set,
            holds = { made, _, ask -> made.result === ask.result },
            release = { it.picture.release() },
            // A picture that can't be made puts the light out.
            landed = { if (it == null) on(ViewEvent.LightFailed(token)) },
        ) {
            val pictured = Request().ask { result.picture(it, PictureOf.LitMap(file), side) } ?: return@load null
            PanePicture.of(pictured)?.let { LitShown(asked.ticket, file, token, result, it) }
        }
    }
}

/** For the log: the shape, without the frames and renders it names. */
val ViewState.logName: String
    get() = when (this) {
        ViewState.Result -> "result"
        is ViewState.Frame -> "frame (${overlay.name.lowercase()})"
        is ViewState.Compare -> compare.logName
        is ViewState.Map -> {
            val light = when (light) {
                ViewLight.Whole -> "whole"
                is ViewLight.Lit -> "lit"
                is ViewLight.Marked -> "a frame left out"
            }
            val back = when (val b = back) {
                MapBack.Result -> "result"
                is MapBack.Frame -> "frame"
                is MapBack.Compare -> b.compare.logName
            }
            "map ($light, back to $back)"
        }
    }

private val ViewCompare.logName: String
    get() {
        val with = if (target is CompareWith.Render) "a render" else "a frame"
        return "compare (${layout::class.simpleName}${if (swapped) ", swapped" else ""}, with $with)"
    }
