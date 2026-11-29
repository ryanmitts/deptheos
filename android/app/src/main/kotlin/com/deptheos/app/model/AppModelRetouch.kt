package com.deptheos.app.model

import com.deptheos.app.R
import java.io.File
import uniffi.deptheos_ffi.RenderInfo
import uniffi.deptheos_ffi.SourceKind

// What Retouch reads of the model, as iOS's `Model/AppModel+Retouch.swift`:
// whether it can open, what the brush can paint from and the titles.
// Retouch itself is `paint`'s (`PaintModel.kt`).

/** A render is shown, nothing replaces it and nothing runs: Retouch can open on it. */
val AppModel.canRetouch: Boolean
    get() = photo.shown != null && !busy && running is Running.Idle && mode is RenderMode.Viewing

/** The stack's other renders, newest first: what Paint From offers besides the frames and the original. */
val AppModel.paintRenders: List<RenderInfo>
    get() {
        val open = paint.open ?: return emptyList()
        return stackRenders.filter { it.id != open.renderId }.asReversed()
    }

/** "Retouching #4", or "Retouching" when the render's number isn't known. */
val AppModel.retouchTitle: String
    get() {
        val number = history.renders.firstOrNull { it.id == paint.open?.renderId }?.number
        return number?.let { string(R.string.retouch_title, it.toInt()) } ?: string(R.string.retouch_title_unknown)
    }

/** "12 strokes": how many can be undone; "No strokes" for none. */
val AppModel.strokesText: String
    get() {
        val count = paint.undoCount
        return if (count == 0) {
            string(R.string.retouch_no_strokes)
        } else {
            context.resources.getQuantityString(R.plurals.retouch_strokes, count, count)
        }
    }

/** "Frame 23" (its place on the rail), "#3", "Original"; "None" with nothing picked. */
fun AppModel.paintSourceLabel(source: SourceKind?): String = when (source) {
    SourceKind.Original -> string(R.string.retouch_original)
    is SourceKind.Frame -> {
        val place = viewer.facts?.frames?.indexOf(source.path)?.takeIf { it >= 0 }
        place?.let { string(R.string.viewer_frame, it + 1) } ?: File(source.path).name
    }
    is SourceKind.Render ->
        history.renders.firstOrNull { it.id == source.render }?.let(::numberLabel) ?: string(R.string.retouch_another_render)
    null -> string(R.string.retouch_none)
}

/** "Source · Frame 23": over the source's picture. */
val AppModel.paintSourceTitle: String
    get() = string(R.string.retouch_source_label, paintSourceLabel(paint.selection))
