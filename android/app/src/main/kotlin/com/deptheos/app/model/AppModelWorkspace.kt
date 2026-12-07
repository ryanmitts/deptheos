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

// The workspace's four tabs over one stack: Stack and View while viewing
// (`ViewingTab`), Retouch and Adjust the render modes, each entered and
// left through its own paths.

/** The tab shown: the mode's, else the viewing tab. */
val AppModel.workTab: WorkTab
    get() = when (mode) {
        is RenderMode.Retouching -> WorkTab.RETOUCH
        is RenderMode.Adjusting -> WorkTab.ADJUST
        RenderMode.Viewing -> when (viewingTab) {
            ViewingTab.STACK -> WorkTab.STACK
            ViewingTab.VIEW -> WorkTab.VIEW
        }
    }

/** Retouch and Adjust could open on the render shown once the mode open has left. */
private val AppModel.editable: Boolean
    get() = enabledNow(now.copy(mode = WorkMode.VIEWING)).edit

/** `tab` can be chosen now: Stack always, the others with a result and no stack running. */
fun AppModel.canSelect(tab: WorkTab): Boolean = when (tab) {
    WorkTab.STACK -> true
    WorkTab.VIEW -> photo.shown != null && running is Running.Idle
    WorkTab.RETOUCH, WorkTab.ADJUST -> workTab == tab || editable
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
 * Choose `tab`. Stack and View leave Retouch or Adjust as Done did; Retouch
 * and Adjust open once the mode open has left, if no other tab was chosen
 * meanwhile.
 */
fun AppModel.selectTab(tab: WorkTab) {
    if (tab == workTab || !canSelect(tab)) return
    stateLog.debug { "tab: $workTab → $tab" }
    tabSwitch?.cancel()
    tabSwitch = null
    when (tab) {
        WorkTab.STACK -> setViewingTab(ViewingTab.STACK)
        // Retouch and Adjust leave to View, whatever ends them.
        WorkTab.VIEW, WorkTab.RETOUCH, WorkTab.ADJUST -> setViewingTab(ViewingTab.VIEW)
    }
    closeSources()
    if (panel == Panel.Folded) setPanel(Panel.Open)
    leaveMode()
    val open: (() -> Unit) = when (tab) {
        WorkTab.STACK, WorkTab.VIEW -> return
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
private fun AppModel.leaveMode() {
    when (mode) {
        is RenderMode.Adjusting -> stopAdjusting()
        is RenderMode.Retouching -> paint.done()
        RenderMode.Viewing -> Unit
    }
}

/**
 * Back: the crop tool (its reframe put back), the eyedropper, Sharpest
 * Frame and hidden controls close first; then the Library, Retouch or
 * Adjust left as Done left them. Never back through the tabs.
 */
fun AppModel.goBack() {
    val crop = viewer.adjustView?.tool is Tool.Crop
    when {
        adjust.eyedropping -> adjust.eyedropping = false
        adjusting && crop -> adjust.cancelCrop()
        paint.open?.touch == PaintTouch.PICKS_FRAME -> paint.toggleFramePicker()
        panel == Panel.PhotoOnly -> showControls()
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

/** All Frames or Renders: in the sheet, or with room the side bar shown on `tab` or hidden. */
fun AppModel.showSources(tab: SourcesTab) {
    if (sidebar == Sidebar.None) setPanel(Panel.Sources(tab, Panel.Height.LOW)) else toggleSidebar(tab)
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
    setViewingTab(ViewingTab.STACK)
    closeSources()
    showControls()
}

/** The tab a stack opens on: View with a render to show and nothing running, else Stack. */
internal val AppModel.landingTab: ViewingTab
    get() = if (working.base != null && running is Running.Idle) ViewingTab.VIEW else ViewingTab.STACK

/** Compare with Result from a render's menu: on View, where the compare and its controls show. */
fun AppModel.compareWithRender(id: String) {
    revealViewer()
    if (mode == RenderMode.Viewing && canSelect(WorkTab.VIEW)) setViewingTab(ViewingTab.VIEW)
    viewer.compareWithRender(id)
}
