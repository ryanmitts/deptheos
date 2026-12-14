package com.deptheos.app.model

import com.deptheos.app.R
import java.io.File
import uniffi.deptheos_ffi.CompareWith
import uniffi.deptheos_ffi.RenderInfo
import uniffi.deptheos_ffi.ViewLight
import uniffi.deptheos_ffi.ViewState

// What the viewer's modes read of the model, as iOS's
// `Model/AppModel+View.swift`: the rail's frames, the labels over the
// panes and the title's subtitle. The view itself is `viewer`'s
// (`ViewerModel.kt`).

/** `file`'s number in the list, from 1. */
fun AppModel.frameNumber(file: String?): Int? = rows.indexOfFirst { it.file == file }.takeIf { it >= 0 }?.plus(1)

/** A comparison is on screen: the view's, where the engine's rules let one show (`AppModel.enabled`). */
val AppModel.comparing: Boolean
    get() = viewer.state is ViewState.Compare && enabled.compare

/** What the result is compared with: a render's id, or the frame compared (`ViewerModel.compareFrame`). */
val AppModel.compareTarget: CompareSource?
    get() = when (val target = (viewer.state as? ViewState.Compare)?.compare?.target) {
        is CompareWith.Frame -> viewer.compareFrame?.let { CompareSource.Frame(it, false) }
        is CompareWith.Render -> CompareSource.Render(target.id)
        null -> null
    }

/** The others of its stack, newest first, to compare with. */
val AppModel.compareRenders: List<RenderInfo>
    get() = stackRenders.filter { it.id != shownRender }.asReversed()

/** The render shown, or the one an open lands on. */
val AppModel.namedRender: RenderInfo?
    get() {
        val id = shownRender ?: (opening as? Opening.Of)?.target?.let { target ->
            when (target) {
                is Opening.Target.Stack -> target.landing?.render
                is Opening.Target.Result -> target.id
                is Opening.Target.Revert -> target.id
                is Opening.Target.NewStack, is Opening.Target.Sample, is Opening.Target.Failure -> null
            }
        }
        return history.renders.firstOrNull { it.id == id }
    }

/** "#4", in the engine's words. */
fun AppModel.numberLabel(render: RenderInfo): String = words?.renderName(render.number, null, false) ?: "#${render.number}"

/** "Frame 23 · spider-24.jpg"; with `short` "Frame 23". */
fun AppModel.frameLabel(file: String, short: Boolean = false): String {
    val name = File(file).name
    val number = frameNumber(file) ?: return name
    return if (short) string(R.string.viewer_frame, number) else string(R.string.viewer_frame_named, number, name)
}

/** "#3", or "Render" when its number isn't known. */
fun AppModel.renderLabel(id: String): String =
    history.renders.firstOrNull { it.id == id }?.let(::numberLabel) ?: string(R.string.viewer_render)

/** What `source` is, as a pane's label names it; with `short` a frame by its number alone. */
fun AppModel.label(source: CompareSource, short: Boolean = false): String = when (source) {
    is CompareSource.Frame -> frameLabel(source.path, short)
    is CompareSource.Render -> renderLabel(source.id)
}

/** "Result · #4", or "Result". */
val AppModel.resultLabel: String
    get() = history.renders.firstOrNull { it.id == shownRender }?.number
        ?.let { string(R.string.viewer_result_number, it.toInt()) } ?: string(R.string.viewer_result)

/** "Depth Map", or "Depth Map · Frame 18". */
fun AppModel.depthMapLabel(lit: String?): String =
    frameNumber(lit)?.let { string(R.string.viewer_depth_map_frame, it) } ?: string(R.string.viewer_depth_map)

/** The frame lit's picture's frame, or a left-out frame marked; `null` with the map whole. */
val AppModel.shownLitFile: String?
    get() = when (val light = (viewer.state as? ViewState.Map)?.light) {
        is ViewLight.Marked -> light.frame
        is ViewLight.Lit -> viewer.lit.latest.shown?.frame
        ViewLight.Whole, null -> null
    }

/** "Frame 23 vs #4", "#3 vs #4" while comparing. */
val AppModel.compareTitle: String?
    get() {
        if (!comparing) return null
        val number = history.renders.firstOrNull { it.id == shownRender }?.number?.toInt()
        return when (val target = compareTarget ?: return null) {
            is CompareSource.Frame -> {
                val frame = frameNumber(target.path)
                when {
                    frame != null && number != null -> string(R.string.viewer_frame_vs, frame, number)
                    number != null -> string(R.string.viewer_frame_vs_unknown, number)
                    frame != null -> string(R.string.viewer_frame, frame)
                    else -> string(R.string.viewer_frame_unknown)
                }
            }
            is CompareSource.Render -> {
                val compared = history.renders.firstOrNull { it.id == target.id }
                when {
                    compared != null && number != null -> string(R.string.viewer_render_vs, compared.number.toInt(), number)
                    number != null -> string(R.string.viewer_render_vs_unknown, number)
                    compared != null -> numberLabel(compared)
                    else -> string(R.string.viewer_render)
                }
            }
        }
    }

/**
 * Under the stack's name: "Frame 23 vs #4" while comparing, the render
 * shown ("#4", "#3 · Edited" while the working version differs from its
 * base), "Not stacked yet" with frames and no render.
 */
val AppModel.viewerSubtitle: String?
    get() {
        compareTitle?.let { return it }
        namedRender?.let { render ->
            val number = numberLabel(render)
            return if (showing(working.base)?.edited == true) string(R.string.viewer_edited, number) else number
        }
        return if (stackRenders.isEmpty() && rows.isNotEmpty()) string(R.string.viewer_not_stacked) else null
    }

/**
 * The rail's frames: the render shown's, each with its share (none
 * without a frame map), whether it was left out and, while the depth map
 * shows, its legend color, so the rail is the map's key. Before a first
 * render, the list's.
 */
val AppModel.railFrames: List<RailFrame>
    get() {
        val facts = viewer.facts.takeIf { photo.shown != null } ?: return rows.map { RailFrame(it.file, null, false) }
        val mapShown = viewer.state is ViewState.Map && facts.hasFrameMap && running is Running.Idle
        val legend = if (mapShown) facts.legend else emptyMap()
        // Without a frame map, the render's included frames, those left out among them.
        val render = history.renders.firstOrNull { it.id == shownRender }
        val given = render?.let { r -> r.frames.zip(r.included).filter { it.second }.map { it.first } } ?: facts.frames
        return railOf(facts.contributions, given, facts.leftOut.keys, legend)
    }

/** The frame on screen by its rail place: none for the result, a render or the whole map. */
fun AppModel.railSelection(frames: List<RailFrame>): Int? {
    val file = shownFrame ?: return null
    return frames.indexOfFirst { it.path == file }.takeIf { it >= 0 }
}

/** The frame the viewer shows: alone, compared with, or lit on the map; none for the result, a render or the whole map. */
val AppModel.shownFrame: String?
    get() = when (val now = viewer.state) {
        is ViewState.Frame -> viewer.selected
        is ViewState.Compare -> if (now.compare.target is CompareWith.Frame) viewer.compareFrame else null
        is ViewState.Map -> when (val light = now.light) {
            is ViewLight.Lit -> light.frame
            is ViewLight.Marked -> light.frame
            ViewLight.Whole -> null
        }
        ViewState.Result -> null
    }
