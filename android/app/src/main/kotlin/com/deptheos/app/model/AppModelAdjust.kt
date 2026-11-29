package com.deptheos.app.model

import androidx.compose.ui.unit.IntRect
import com.deptheos.app.R
import com.deptheos.app.ui.viewer.PanePicture
import kotlinx.coroutines.CancellationException
import uniffi.deptheos_ffi.Pane
import uniffi.deptheos_ffi.Reframe
import uniffi.deptheos_ffi.ViewEvent

// Adjust on the render shown (ADR-153, ADR-171), as iOS's
// `Model/AppModel+Adjust.swift`: the engine's session draws, `adjust`
// shows what it says, and each settled picture becomes the photo's.

/** Adjust is open. */
val AppModel.adjusting: Boolean get() = mode is RenderMode.Adjusting

/** A render is shown, landed, and nothing is stacking or opening. */
val AppModel.canAdjust: Boolean
    get() = mode == RenderMode.Viewing && photo is Latest.Loaded && running is Running.Idle && !busy

/** Adjust the render shown: the view becomes Adjust's (the result alone). */
fun AppModel.startAdjusting() {
    val shown = photo.shown
    if (!canAdjust || shown == null) {
        stateLog.debug { "adjust: not opened: ${if (shown == null) "no result" else "busy"}" }
        return
    }
    setPanel(Panel.Closed)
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

/** Paste Adjustments onto the render adjusted, its crop and process version kept: one change. */
fun AppModel.pasteAdjustments() {
    val copied = adjust.copied ?: return
    if (adjusting) adjust.paste(copied)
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
 * value (`redraw`), is read again.
 */
internal fun AppModel.adjustClosed(render: String, redraw: Boolean) {
    val shown = photo.shown ?: return
    if (shown.render != render || mode != RenderMode.Viewing) return
    val reframed = adjust.lastReframe?.let { it != shown.result.reframe() } ?: false
    if (!redraw && !reframed) return
    stateLog.debug { "adjust: closed, the render read again (redraw ${if (redraw) "yes" else "no"}, reframed ${if (reframed) "yes" else "no"})" }
    launch { showPhoto(render) }
}

/** The reframe the result's pictures show under: Adjust's as it moves, else the one they came with. */
val AppModel.shownReframe: Reframe?
    get() = adjust.value?.reframe() ?: photo.shown?.result?.reframe()

/**
 * The crop of the render shown, as a window of `picture` (turned and
 * flipped, uncropped), where the view's pane is the result and the
 * picture is that size (one drawn under another turn shows whole until
 * the next lands); else `null`, the whole picture (ADR-171).
 */
fun AppModel.cropWindow(picture: PanePicture): IntRect? {
    if (viewer.pane != Pane.RESULT) return null
    val result = photo.shown?.result ?: return null
    val reframe = shownReframe ?: return null
    if (reframe.crop == null) return null
    return AdjustModel.framing(result, reframe).use { framing ->
        val shown = framing.size()
        if (shown.x.toInt() != picture.size.width || shown.y.toInt() != picture.size.height) return@use null
        framing.cropMark()?.let { IntRect(it.x.toInt(), it.y.toInt(), (it.x + it.width).toInt(), (it.y + it.height).toInt()) }
    }
}
