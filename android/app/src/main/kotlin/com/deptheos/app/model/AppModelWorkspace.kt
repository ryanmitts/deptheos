package com.deptheos.app.model

import android.view.accessibility.AccessibilityManager
import androidx.compose.runtime.snapshotFlow
import com.deptheos.app.R
import kotlinx.coroutines.flow.first
import uniffi.deptheos_ffi.CompareLayout
import uniffi.deptheos_ffi.Tool
import uniffi.deptheos_ffi.ViewState
import uniffi.deptheos_ffi.WorkMode
import uniffi.deptheos_ffi.enabledNow

// The workspace's three tools over the Viewing Stage: Stack (`viewingStack`),
// Retouch and Adjust (`RenderMode`). `workTab == null` is the Viewing Stage.

/** The active tool, or `null` for the Viewing Stage. A running stack shows Stack's progress. */
val AppModel.workTab: WorkTab?
    get() = when (mode) {
        is RenderMode.Retouching -> WorkTab.RETOUCH
        is RenderMode.Adjusting -> WorkTab.ADJUST
        RenderMode.Viewing -> if (running !is Running.Idle || viewingStack) WorkTab.STACK else null
    }

/** Retouch and Adjust could open on the render shown once the mode open has left. */
private val AppModel.editable: Boolean
    get() = enabledNow(now.copy(mode = WorkMode.VIEWING)).edit

/**
 * `tab` can be chosen now: Stack always, Retouch and Adjust with a result
 * and no stack running, and not while the Add Frames page asks.
 */
fun AppModel.canSelect(tab: WorkTab): Boolean {
    val asking = adding.showsPage && panel is Panel.Sources
    return when (tab) {
        WorkTab.STACK -> true
        WorkTab.RETOUCH, WorkTab.ADJUST -> !asking && (workTab == tab || editable)
    }
}

/** Why `tab` can't be chosen now, for its notice. */
fun AppModel.blockedText(tab: WorkTab): String = string(
    when {
        tab == WorkTab.STACK -> R.string.workspace_blocked
        photo.shown == null && running is Running.Idle -> R.string.workspace_blocked_no_result
        running !is Running.Idle -> R.string.workspace_blocked_running
        else -> R.string.workspace_blocked
    },
)

/**
 * Choose `tab`, or `null` to return to the Viewing Stage. Leaving Retouch
 * or Adjust runs what Done did; switching between tools happens in one tap.
 */
fun AppModel.selectTab(tab: WorkTab?) {
    if (tab == workTab) return
    if (tab != null && !canSelect(tab)) return
    stateLog.debug { "tab: ${workTab ?: "view"} → ${tab ?: "view"}" }
    tabSwitch?.cancel()
    tabSwitch = null
    when (tab) {
        null -> setViewingStack(false)
        WorkTab.STACK -> setViewingStack(true)
        WorkTab.RETOUCH, WorkTab.ADJUST -> setViewingStack(false)
    }
    closeSources()
    showControls()
    leaveMode()
    val open: (() -> Unit) = when (tab) {
        null, WorkTab.STACK -> return
        WorkTab.RETOUCH -> ({ paint.start() })
        WorkTab.ADJUST -> ({ startAdjusting() })
    }
    if (mode == RenderMode.Viewing) return open()
    // Retouch saves its last strokes as it leaves.
    tabSwitch = launch {
        snapshotFlow { mode }.first { it == RenderMode.Viewing }
        tabSwitch = null
        open()
    }
}

/** Retouch or Adjust left the way Done left them. */
internal fun AppModel.leaveMode() {
    when (mode) {
        is RenderMode.Adjusting -> stopAdjusting()
        is RenderMode.Retouching -> paint.done()
        RenderMode.Viewing -> Unit
    }
}

/**
 * Back: the crop tool (its reframe put back), the eyedropper, Sharpest
 * Frame and hidden controls close first; then Sources closes; then an open
 * tool closes back to the Viewing Stage; then the Library.
 */
fun AppModel.goBack() {
    val crop = viewer.adjustView?.tool is Tool.Crop
    when {
        adjust.eyedropping -> adjust.eyedropping = false
        adjusting && crop -> adjust.cancelCrop()
        paint.open?.touch == PaintTouch.PICKS_FRAME -> paint.toggleFramePicker()
        panel is Panel.PhotoOnly -> showControls()
        panel is Panel.Sources -> closeSources()
        workTab != null && running is Running.Idle -> selectTab(null)
        else -> leaveForLibrary()
    }
}

/** The bar's Back, and Back's last step: Retouch or Adjust left as Done left them, then the Library. */
fun AppModel.leaveForLibrary() {
    tabSwitch?.cancel()
    tabSwitch = null
    leaveMode()
    showLibrary()
}

/** Opens Sources on `tab`, or toggles the wide-window side bar. */
fun AppModel.showSources(tab: SourcesTab) {
    if (sidebar == Sidebar.None) openSources(tab) else toggleSidebar(tab)
}

/** The side bar's tab while it shows: with room, viewing (Retouch and Adjust hide it, as on iOS). */
val AppModel.sidebarTab: SourcesTab?
    get() = (sidebar as? Sidebar.Shown)?.tab?.takeIf { mode == RenderMode.Viewing }

/**
 * A tap on the photo can hide the controls: not while painting, splitting
 * or cropping, where a tap does its own work, nor with TalkBack on.
 */
internal val AppModel.tapHidesControls: Boolean
    get() {
        if (mode is RenderMode.Retouching) return false
        if (viewer.adjustView?.tool is Tool.Crop) return false
        val split = (viewer.state as? ViewState.Compare)?.compare?.layout == CompareLayout.Split
        if (split && comparing) return false
        val access = context.getSystemService(AccessibilityManager::class.java)
        return access?.isTouchExplorationEnabled != true
    }

/** The stack's run began: its progress is Stack's. */
internal fun AppModel.runStarted() {
    setViewingStack(true)
    closeSources()
    showControls()
}

/** Whether a stack opens with the Stack tool open: true before the first render, else false (Viewing Stage). */
internal val AppModel.landingStack: Boolean
    get() = working.base == null || running !is Running.Idle

/** Compare with Result from a render's menu: closes Sources and lands on the Viewing Stage comparing. */
fun AppModel.compareWithRender(id: String) {
    closeSources()
    if (mode == RenderMode.Viewing) setViewingStack(false)
    viewer.compareWithRender(id)
}
