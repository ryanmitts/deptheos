package com.deptheos.app.model

import com.deptheos.app.R
import java.io.File
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import uniffi.deptheos_ffi.RenderInfo

// The Library's writes as they change the screen: a delete moves what it
// takes into Recently Deleted at once, the notice offering Undo (ADR-140).

/** The stack on screen's name, else its first frame's folder; `null` with neither. */
val AppModel.stackName: String?
    get() {
        history.renders.lastOrNull { it.stack == working.stack }?.let { return it.stackName }
        return working.list.files.firstOrNull()?.let { File(it).parentFile?.name }
    }

/** `name`, or "Untitled stack" in the engine's words. */
fun AppModel.named(name: String?): String = name ?: words?.untitledStack().orEmpty()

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
        val asked = working
        val (deletion, baseNow) = history.delete(ids, asked.base) ?: return@launch
        // The base was deleted: the newest left in its stack is, while that
        // stack and base are still the ones on screen.
        if (baseNow != asked.base && working.stack == asked.stack && working.base == asked.base) {
            setWorking(working.copy(base = baseNow))
            keepWorking()
        }
        // The deleted picture goes at once; the base's lands in its place.
        if (shownRender in deletion.renders) {
            generation += 1
            setPhoto(Latest.None)
            baseRender?.let { showPhoto(it) } ?: showFirstFrame()
        }
        // With no render left, View has nothing to show.
        if (working.stack == asked.stack && stackRenders.isEmpty()) setViewingStack(true)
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

/**
 * Delete the whole Library (Settings asks first): every stack and the
 * working version, which an empty stack replaces; settings stay, and so
 * do the frames. Never canceled. What went wrong, if not all went.
 */
suspend fun AppModel.deleteLibrary(): String? = withContext(NonCancellable) {
    val engine = engine ?: return@withContext null
    if (busy) return@withContext null
    val fresh = newWorking()
    appLog.info { "deleting the Library: ${history.renders.size} renders, ${history.failures.size} failed stacks" }
    val failure = try {
        engine.deleteLibrary()
        null
    } catch (e: Exception) {
        message(e)
    }
    // As at a first launch, whatever stayed: what did is listed again.
    generation += 1
    setPhoto(Latest.None)
    history.libraryDeleted()
    library.setSelecting(LibrarySelecting.Off)
    // Recently Deleted went with it: nothing is left to undo.
    setDeleteUndo(DeleteUndo.None)
    setWorking(fresh)
    keepWorking()
    history.refresh()
    failure
}
