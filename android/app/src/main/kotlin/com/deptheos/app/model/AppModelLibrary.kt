package com.deptheos.app.model

import com.deptheos.app.R
import java.io.File
import uniffi.deptheos_ffi.RenderInfo

// The Library's writes as they change the screen: a delete moves what it
// takes into Recently Deleted at once, the notice offering Undo (ADR-140).

/** The stack on screen's name, else its first frame's folder; `null` with neither. */
val AppModel.stackName: String?
    get() {
        history.renders.lastOrNull { it.stack == working.stack }?.let { return it.stackName }
        return working.list.files.firstOrNull()?.let { File(it).parentFile?.name }
    }

/** `name`, or "Untitled stack". */
fun AppModel.named(name: String?): String = name ?: string(R.string.untitled_stack)

/**
 * Delete whole stacks, everything of each into Recently Deleted, the
 * notice offering Undo. The stack on screen among them gives way to an
 * empty new stack.
 */
fun AppModel.deleteStacks(stacks: List<String>) {
    if (stacks.isEmpty() || busy) return
    launch {
        val fresh = newWorking()
        val deletion = history.deleteStacks(stacks) ?: return@launch
        library.setSelecting(LibrarySelecting.Off)
        if (working.stack in deletion.stacks) {
            generation += 1
            setPhoto(Latest.None)
            setWorking(fresh)
            keepWorking()
        }
        offerUndo(deletion.records)
    }
}

/** Keep Only Starred, and every delete of renders: into Recently Deleted, the notice offering Undo. */
fun AppModel.deleteRenders(ids: List<String>) {
    if (ids.isEmpty() || busy) return
    launch {
        val (deletion, baseNow) = history.delete(ids, working.base) ?: return@launch
        // The base was deleted: the newest left in its stack is.
        if (baseNow != working.base) {
            setWorking(working.copy(base = baseNow))
            keepWorking()
        }
        // The deleted picture goes at once; the base's lands in its place.
        if (shownRender in ids) {
            generation += 1
            setPhoto(Latest.None)
            baseRender?.let { showPhoto(PhotoOf.Render(it)) } ?: showFirstFrame()
        }
        offerUndo(deletion.records)
    }
}

/** Rename Stack: a blank name goes back to its folder's. */
fun AppModel.renameStack(stack: String, name: String) {
    launch { history.renameStack(stack, name) }
}

fun AppModel.togglePicked(render: RenderInfo) {
    launch { history.togglePicked(render) }
}
