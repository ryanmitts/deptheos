package com.deptheos.app.model

import uniffi.deptheos_ffi.RevertInfo

/**
 * Which screen is up: the Library, home; the pages reached from it; and
 * Stacking, one stack over it with a way back.
 *
 * Lifecycle: library, recentlyDeleted, settings or stacking. Changed only
 * by `AppModel.setScreen`.
 *
 *     library ──a tile opened, New Stack, a sample tried, a failed stack tried again──▶ stacking
 *     library ──Recently Deleted──▶ recentlyDeleted
 *     library ──Settings──▶ settings
 *     stacking, recentlyDeleted, settings ──Back──▶ library
 */
sealed interface Screen {
    data object Library : Screen
    data object RecentlyDeleted : Screen
    data object Settings : Screen
    data object Stacking : Screen
}

/**
 * What is presented over the screen, one at a time, each modal.
 *
 * Rename Render and Revert's question are drawn by the workspace, or by
 * its sources sheet while that is up; Render Info goes into the sources
 * in place of the renders.
 *
 * Lifecycle: none, renaming a stack (its id and the name it starts with),
 * renaming a render (likewise), Render Info (the render's id), asking
 * to revert (the engine's question), exporting (the Export sheet's
 * model), New Batch (its sheet's model) or the camera (its model).
 * Changed only by `AppModel.present` and `AppModel.dismiss`, and Render
 * Info by `sourcesChanged`.
 *
 *     none ──Rename Stack… (a tile's menu, the workspace's title)──▶ renameStack(stack)
 *     none ──Rename Render… (a render's menu)──▶ renameRender(render)
 *     none ──Render Info (a render's menu, the workspace's title)──▶ renderInfo(render), the sources on the renders
 *     none ──Revert that would lose changes──▶ confirmRevert(revert)
 *     none ──Export (the workspace's bar, a tile's menu once its render loads)──▶ export(sheet), the sources sheet closed
 *     none ──New Batch… (the Library's menu)──▶ batch(sheet)
 *     none ──Split into N Stacks (the added notice)──▶ batch(sheet), the sources sheet closed
 *     none ──Take Burst (the Library, the Frames list, Add)──▶ camera(model), the sources sheet closed
 *     camera ──closed, or its burst opened as a stack──▶ none
 *     any ──its buttons, Back, dismissed──▶ none
 *     export ──the file saved──▶ none
 *     renderInfo ──the sources off the renders──▶ none
 */
sealed interface Presented {
    data object None : Presented
    data class RenameStack(val stack: String, val initial: String) : Presented
    data class Export(val sheet: ExportSheetModel) : Presented
    data class RenameRender(val render: String, val initial: String) : Presented
    data class RenderInfo(val render: String) : Presented
    data class ConfirmRevert(val revert: RevertInfo) : Presented
    data class Batch(val sheet: BatchSheetModel) : Presented
    /** Take Burst's camera, over everything (`AppModelCamera.kt`). */
    data class Camera(val camera: CameraModel) : Presented

    val logName: String
        get() = when (this) {
            None -> "none"
            is RenameStack -> "rename stack"
            is Export -> "export"
            is RenameRender -> "rename render"
            is RenderInfo -> "render info"
            is ConfirmRevert -> "confirm revert"
            is Batch -> "new batch"
            is Camera -> "camera"
        }
}

/**
 * What is over the workspace's photo: the tray, its panel open or folded
 * to its tabs; the stack's frames and renders in a sheet; or nothing, a
 * tap or Hide Controls having hidden it all. A window with room shows the
 * frames and renders beside the photo instead (`Sidebar`), so a sheet
 * asked for there opens them there and leaves the tray open.
 *
 * Lifecycle: open, folded, sources (`SourcesTab`, `Height`) or
 * photoOnly. Changed only by `AppModel.setPanel` and its kin
 * (`toggleTray`, `toggleControls`, `showControls`, `revealViewer`,
 * `closeSources`).
 *
 *     open ◀──the grabber tapped or swiped down, the chosen tab tapped again──▶ folded
 *     open, folded ──All Frames, Add Frames' page, left-out frames' Show, Render Info──▶ sources(tab, height)
 *     sources(frames) ◀──the sheet's switch──▶ sources(renders)
 *     low ◀──dragged · a frame or render tapped (tall → low)──▶ tall
 *     sources ──dragged down, Back, Stack, Retouch, Adjust, Export, the Library──▶ open
 *     open, folded ──a tap on the photo, Hide Controls──▶ photoOnly
 *     photoOnly ──a tap, Back, Show Controls, a sheet opened, another stack──▶ open, or the sheet
 */
sealed interface Panel {
    data object Open : Panel
    data object Folded : Panel
    /** The stack's frames or renders, as the switch at their head shows. */
    data class Sources(val tab: SourcesTab, val height: Height) : Panel
    /** Every control over the photo hidden. */
    data object PhotoOnly : Panel

    /** How much of the screen the sheet takes: partly or fully expanded. */
    enum class Height { LOW, TALL }

    /** The bar and tray show. */
    val controls: Boolean get() = this != PhotoOnly
}

/** Frames or renders, as the switch heading the sources picks. */
enum class SourcesTab { FRAMES, RENDERS }

/**
 * The frames and renders beside the photo, in a window with room for
 * them (ADR-178). They show only while viewing with the controls up;
 * Retouch and Adjust have the photo to themselves, as on iOS.
 *
 * Lifecycle: none (a window without room: the sources are the sheet,
 * `Panel.Sources`), shown (`SourcesTab`) or hidden. Changed only by
 * `AppModel.setSidebar` and its kin (`windowChanged`, `toggleSidebar`).
 *
 *     none ──the window widens──▶ shown(frames), or the sheet's tab, the sheet closed
 *     shown, hidden ──the window narrows──▶ none
 *     shown(tab) ──All Frames, or Renders, on the tab shown──▶ hidden
 *     hidden ──All Frames, Renders, Render Info, Add Frames' page──▶ shown(tab)
 *     shown(frames) ◀──the switch at its head──▶ shown(renders)
 */
sealed interface Sidebar {
    data object None : Sidebar
    data class Shown(val tab: SourcesTab) : Sidebar
    data object Hidden : Sidebar

    val logName: String
        get() = when (this) {
            None -> "none"
            is Shown -> "shown (${tab.name.lowercase()})"
            Hidden -> "hidden"
        }
}

/** The workspace's tabs: Retouch and Adjust are `RenderMode`'s, Stack and View `ViewingTab`'s. */
enum class WorkTab { STACK, VIEW, RETOUCH, ADJUST }

/**
 * Which of Stack and View the workspace shows while viewing; Retouch and
 * Adjust are `RenderMode`'s own.
 *
 * Lifecycle: stack or view. Changed only by `AppModel.setViewingTab`.
 *
 *     stack ◀──the tabs──▶ view
 *     stack ──Retouch, Adjust (left to view), a render's Compare with Result──▶ view
 *     view ──the stack's last render deleted──▶ stack
 *     any ──a stack opened──▶ view with a render shown, else stack
 *     view ──Stack (the run starts)──▶ stack ──its render kept and shown──▶ view
 */
enum class ViewingTab { STACK, VIEW }

/**
 * What is being done to the render shown (ADR-163, ADR-171).
 *
 * Lifecycle: viewing, adjusting a render (Adjust's status, pictures and
 * Before, `AdjustOpen`) or retouching one (its `RetouchOpen`, whose own
 * states are `PaintModel`'s). Changed only by `AppModel.setMode`; inside
 * Adjust only `AdjustModel` changes anything, through
 * `AppModel.whileAdjusting`, and inside Retouch only `PaintModel`,
 * through `AppModel.whileRetouching`. One mode never opens over the
 * other: each opens only from viewing, the workspace's tabs leaving the
 * one open first (`AppModel.selectTab`).
 *
 *     viewing ──the Adjust tab──▶ adjusting ──another tab, Back, or its render no longer shown──▶ viewing
 *     viewing ──the Retouch tab──▶ retouching ──another tab, Back, or the photo replaced──▶ viewing
 */
sealed interface RenderMode {
    data object Viewing : RenderMode
    data class Adjusting(val open: AdjustOpen) : RenderMode
    data class Retouching(val open: RetouchOpen) : RenderMode

    val logName: String
        get() = when (this) {
            Viewing -> "viewing"
            is Adjusting -> "adjusting"
            is Retouching -> "retouching"
        }
}
