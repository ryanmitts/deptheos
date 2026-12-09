package com.deptheos.app.model

import com.deptheos.app.R
import com.deptheos.app.ui.viewer.PaneLayout
import com.deptheos.app.ui.viewer.PanePicture
import com.deptheos.app.ui.viewer.RenderFraming
import kotlinx.coroutines.CancellationException
import uniffi.deptheos_ffi.Pane
import uniffi.deptheos_ffi.Reframe
import uniffi.deptheos_ffi.ViewEvent

// Adjust on the render shown (ADR-153, ADR-171), as iOS's
// `Model/AppModel+Adjust.swift`: the engine's session draws, `adjust`
// shows what it says, and each settled picture becomes the photo's.

/** Adjust is open. */
val AppModel.adjusting: Boolean get() = mode is RenderMode.Adjusting

/** Adjust can open on the render shown, in the engine's rules (`AppModel.enabled`). */
val AppModel.canAdjust: Boolean get() = enabled.edit

/** Adjust the render shown: the view becomes Adjust's (the result alone). */
fun AppModel.startAdjusting() {
    val shown = photo.shown
    if (!canAdjust || shown == null) {
        stateLog.debug { "adjust: not opened: ${if (shown == null) "no result" else "busy"}" }
        return
    }
    closeSources()
    adjust.open(shown.result, shown.render)
    if (adjusting) viewer.on(ViewEvent.Adjust(true))
}

/** Back to the result, its adjustments written. */
fun AppModel.stopAdjusting() {
    if (!adjusting) return
    adjust.close()
    viewer.on(ViewEvent.Adjust(false))
}

/** The one way into `RenderMode.Adjusting`'s data: `change` applied to it. */
internal fun AppModel.whileAdjusting(change: (AdjustOpen) -> AdjustOpen) {
    val now = mode as? RenderMode.Adjusting ?: return
    setMode(RenderMode.Adjusting(change(now.open)))
}

/** The photo is changing to `to`: Adjust leaves a render no longer shown (another render, another stack, a delete). */
internal fun AppModel.adjustPhotoChanging(to: Latest<PhotoAsk, Photo>) {
    val render = adjust.render ?: return
    if (to.shown?.render != render) stopAdjusting()
}

/** "Adjusting #4". */
val AppModel.adjustTitle: String
    get() = history.renders.firstOrNull { it.id == adjust.render }?.number
        ?.let { string(R.string.adjust_title_number, it.toInt()) } ?: string(R.string.adjust_title)

/** Copy Adjustments: the render adjusted's, after its queued writes. */
fun AppModel.copyAdjustments() {
    val engine = engine ?: return
    val id = adjust.render ?: shownRender ?: return
    launch {
        try {
            adjust.copied = engine.renderAdjustments(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            report(e)
        }
    }
}

/** Paste Adjustments onto the render adjusted or shown, its crop and process version kept. */
fun AppModel.pasteAdjustments() {
    val copied = adjust.copied ?: return
    if (adjusting) {
        adjust.paste(copied)
        return
    }
    val id = shownRender ?: return
    val gen = generation
    launch {
        write { engine -> engine.pasteAdjustments(id, copied) } ?: return@launch
        history.thumbnailRewritten(id)
        if (generation == gen && mode == RenderMode.Viewing && shownRender == id) {
            showPhoto(id)
        }
    }
}

/** The settled picture of `render`: the photo's from now, at the same zoom. */
internal fun AppModel.adjustSettled(render: String, picture: PanePicture) {
    val shown = (photo as? Latest.Loaded)?.value
    if (shown == null || shown.render != render) return picture.release()
    viewerZoom.replaced(shown.picture, picture)
    setPhoto(Latest.Loaded(shown.copy(picture = picture)))
}

/**
 * Adjust left `render`, its last write in. Its pictures came under the
 * reframe they were made with: one changed, or a screen behind its saved
 * value (`redraw`), is read again, while the photo still shows it, viewed
 * or retouched (the Retouch tab chosen straight from Adjust), which then
 * reopens on it (`PaintModel.photoChanged`).
 */
internal fun AppModel.adjustClosed(render: String, redraw: Boolean) {
    val shown = photo.shown ?: return
    if (shown.render != render) return
    val retouching = (mode as? RenderMode.Retouching)?.open
    val current = when {
        mode == RenderMode.Viewing -> true
        retouching != null -> retouching.renderId == render && retouching.stage == RetouchStage.Painting
        else -> false
    }
    if (!current) return
    val reframed = adjust.lastReframe?.let { it != shown.result.reframe() } ?: false
    if (!redraw && !reframed) return
    stateLog.debug {
        "adjust: closed, the render read again (redraw ${if (redraw) "yes" else "no"}, reframed ${if (reframed) "yes" else "no"}, ${mode.logName})"
    }
    launch { showPhoto(render) }
}

/** The reframe the result's pictures show under: Adjust's as it moves, else the one they came with. */
val AppModel.shownReframe: Reframe?
    get() = adjust.value?.reframe() ?: photo.shown?.result?.reframe()

/**
 * Where `picture`, a turned and flipped picture of the render shown of any
 * angle, lies in the result's pane, under its crop, or in the crop tool,
 * on the canvas at `canvas` (ADR-149, ADR-171). `null`, the whole picture,
 * in the other panes, and for one drawn under another turn until the next
 * lands. A straightened result shows as the result's pane does until a
 * compare has it unstraightened.
 */
fun AppModel.layout(picture: PanePicture, canvas: Double? = null): PaneLayout? {
    val shown = photo.shown ?: return null
    val reframe = shownReframe ?: return null
    val pane = when (viewer.pane) {
        Pane.RESULT, Pane.CROP -> viewer.pane
        Pane.UNCROPPED, Pane.RETOUCH, Pane.STORED -> if (shown.picture.angle == 0.0) return null else Pane.RESULT
    }
    val framing = RenderFraming(shown.result.width(), shown.result.height(), reframe, adjust.status?.pin, pane)
    if (framing.size(picture.angle) != picture.size) return null
    return PaneLayout.of(framing, if (pane == Pane.CROP) canvas ?: shown.picture.angle else null, picture.angle)
}
