package com.deptheos.app.model

import uniffi.deptheos_ffi.FrameChoice
import uniffi.deptheos_ffi.ListRow
import uniffi.deptheos_ffi.Source
import uniffi.deptheos_ffi.listCanChoose
import uniffi.deptheos_ffi.listChoose
import uniffi.deptheos_ffi.listClear
import uniffi.deptheos_ffi.listRemove
import uniffi.deptheos_ffi.listSetIncluded
import uniffi.deptheos_ffi.listSetSource

// The Frames list's commands on the working version's list: include or
// exclude, remove, the pairs' source, and a frame shown.

fun AppModel.setIncluded(included: Boolean, files: List<String>) {
    if (held || files.isEmpty()) return
    setList(listSetIncluded(working.list, files, included))
}

fun AppModel.toggleIncluded(row: ListRow) = setIncluded(!row.included, listOf(row.file))

/** Include All, Exclude All. */
fun AppModel.setAllIncluded(included: Boolean) = setIncluded(included, rows.map { it.file })

/** Include Only This, Exclude Frames Before or After This, Keep Every Nth: the engine's rule (`listChoose`). */
fun AppModel.choose(choice: FrameChoice, files: List<String>) {
    if (canChoose(choice, files)) setList(listChoose(working.list, choice, files))
}

/** Whether `choose` would change anything. */
fun AppModel.canChoose(choice: FrameChoice, files: List<String>): Boolean =
    !held && listCanChoose(working.list, choice, files)

fun AppModel.remove(files: List<String>) {
    if (held) return
    frames.addedToExisting = null
    val left = listRemove(working.list, files)
    if (left.files.isEmpty()) return clearList()
    viewer.reselect(files, null)
    setChangedList(left)
}

/**
 * Remove All Frames, in the same stack; frames being read in drop. With
 * a base, its render is shown and Revert brings the frames back.
 */
fun AppModel.clearList() {
    if (held) return
    frames.dropAdded()
    if (adding is Adding.Reading) setAdding(Adding.None)
    setList(listClear(working.list))
    val base = baseRender
    if (base == null) {
        showFirstFrame()
    } else if (shownRender != base) {
        launch { showRender(base) }
    }
}

/** Shots with both a RAW and a JPEG file. */
val AppModel.hasPairs: Boolean get() = rows.any { it.isPair }

/** Use RAW / Use JPEG for the shots that have both; the frame shown follows its shot. */
fun AppModel.setPairSource(source: Source) {
    if (held || source == working.list.source) return
    val selected = viewer.selected?.let { path -> rows.firstOrNull { it.file == path } }
    setChangedList(listSetSource(working.list, source))
    val now = selected?.let { was -> rows.firstOrNull { it.stem == was.stem && it.files == was.files } } ?: return
    viewer.reselect(listOf(selected.file), now.file)
}

/** A frame tapped in the list: shown through the viewer (alone, compared with or lit), the Frames page closing. */
fun AppModel.showFrame(file: String) {
    if (held) return
    revealViewer()
    viewer.select(file)
}
