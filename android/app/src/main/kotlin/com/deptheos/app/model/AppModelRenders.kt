package com.deptheos.app.model

import uniffi.deptheos_ffi.RenderInfo

// The stack's renders as the sources and the View panel list them: a tap shows one,
// nothing else; its menu has Render Info, Revert, Rename, the star and
// the deletes, which go into Recently Deleted with Undo (ADR-140, ADR-142).

/** The stack on screen's renders, oldest first. */
val AppModel.stackRenders: List<RenderInfo>
    get() = history.renders.filter { it.stack == working.stack }

/** The render on its way to the screen, if one of this stack is. */
val AppModel.renderLoading: String?
    get() = ((opening as? Opening.Of)?.target as? Opening.Target.Result)?.id

/**
 * Show render `id` of the stack on screen; the list and settings stay. A
 * render asked for while another loads replaces that request; the render
 * shown asked for again drops what was on its way.
 */
fun AppModel.showStackRender(id: String) {
    if (held || renderLoading == id) return
    if (shownRender == id) {
        val opening = opening as? Opening.Of ?: return
        // Back to the render shown: what was on its way drops.
        setPhoto(photo.abandoned())
        endOpening(opening.generation)
        return
    }
    launch { showRender(id) }
}

/** Delete Other Renders: all of `render`'s stack but it and the starred. */
fun AppModel.othersOf(render: RenderInfo): List<String> =
    history.renders.filter { it.stack == render.stack && it.id != render.id && !it.picked }.map { it.id }

/** Rename Render: a blank name clears it. A Library write. */
fun AppModel.renameRender(id: String, name: String) {
    val trimmed = name.trim().ifEmpty { null }
    launch {
        write { engine -> engine.renameRender(id, trimmed) } ?: return@launch
        history.refresh()
    }
}

/** Render Info's render, while it is in the history. */
val AppModel.renderInfoRender: RenderInfo?
    get() {
        val id = (presented as? Presented.RenderInfo)?.render ?: return null
        return history.renders.firstOrNull { it.id == id }
    }

/** The renders are shown, in the sheet or beside the photo. */
val AppModel.rendersShown: Boolean
    get() = (panel as? Panel.Sources)?.tab == SourcesTab.RENDERS || (roomy && sidebar == SourcesTab.RENDERS)

/** Render Info of `id`, in the sources in place of the renders. */
fun AppModel.showRenderInfo(id: String) {
    if (!rendersShown) setPanel(Panel.Sources(SourcesTab.RENDERS, Panel.Height.TALL))
    present(Presented.RenderInfo(id))
}

/** The sources changed: Render Info closes once the renders are no longer shown. */
internal fun AppModel.sourcesChanged() {
    if (presented is Presented.RenderInfo && !rendersShown) present(Presented.None)
}
