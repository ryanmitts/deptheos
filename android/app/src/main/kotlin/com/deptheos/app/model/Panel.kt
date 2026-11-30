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
 * Those of a render are drawn in Stacking's sheet, over it; Render Info
 * goes into the sheet in place of the renders, as nothing is over a
 * sheet (ADR-163).
 *
 * Lifecycle: none, renaming a stack (its id and the name it starts with),
 * renaming a render (likewise), Render Info (the render's id), asking
 * to revert (the engine's question), exporting (the Export sheet's
 * model), New Batch (its sheet's model) or the camera (its model). Changed only by `AppModel.present` and `AppModel.dismiss`, and
 * for the sheet's by `AppModel.setPanel` (`sheetChanged`).
 *
 *     none ──Rename Stack… (a tile's menu)──▶ renameStack(stack)
 *     none ──Rename Render… (a render's menu)──▶ renameRender(render)
 *     none ──Render Info (a render's menu)──▶ renderInfo(render)
 *     none ──Revert that would lose changes──▶ confirmRevert(revert)
 *     none ──Export… (Stacking's bar, a tile's menu once its render loads)──▶ export(sheet), Stacking's sheet closed
 *     none ──New Batch… (the Library's menu)──▶ batch(sheet)
 *     none ──Split into N Stacks (the added notice)──▶ batch(sheet), Stacking's sheet closed
 *     none ──Take Burst (the Library, the Frames list)──▶ camera(model), Stacking's sheet closed
 *     camera ──closed, or its burst opened as a stack──▶ none
 *     any ──its buttons, Back, dismissed──▶ none
 *     export ──the file saved──▶ none
 *     renameRender, confirmRevert ──the sheet closed──▶ none
 *     renderInfo ──the sheet off the renders──▶ none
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
 * What is over Stacking's photo: its controls, nothing (a tap hid them),
 * or the sheet. The sheet is one `ModalBottomSheet` whose content
 * changes, so nothing is ever over another sheet (ADR-163).
 *
 * Lifecycle: closed, sources (`SourcesTab`) or settings, each with its
 * `Height`, or photoOnly. Changed only by `AppModel.setPanel` and its kin
 * (`togglePanel`, `toggleControls`, `showControls`, `revealViewer`).
 *
 *     closed ──Frames, a stack never stacked opened──▶ sources(frames)
 *     closed ──Stack Settings──▶ settings
 *     sources, settings ──their own button──▶ closed
 *     sources(frames) ◀──the sources' switch──▶ sources(renders)
 *     sources, settings ──the other's button (same height)──▶ that one
 *     any sheet ──dragged down, Back, Stack, the Library──▶ closed
 *     low ◀──dragged · a render tapped (tall → low)──▶ tall
 *     closed ──a tap on the photo──▶ photoOnly
 *     photoOnly ──a tap, a sheet opened, another stack──▶ closed, or a sheet
 */
sealed interface Panel {
    data object Closed : Panel
    /** The stack's frames or renders, as the switch at their head shows. */
    data class Sources(val tab: SourcesTab, override val height: Height) : Panel
    /** Stack Settings, with Stack in its bar. */
    data class Settings(override val height: Height) : Panel
    /** Every control over the photo hidden. */
    data object PhotoOnly : Panel

    /** By the button that opens it. */
    enum class Side { SOURCES, SETTINGS }

    /** How much of the screen the sheet takes: partly or fully expanded. */
    enum class Height { LOW, TALL }

    val height: Height? get() = null

    val isOpen: Boolean get() = height != null

    val side: Side?
        get() = when (this) {
            Closed, PhotoOnly -> null
            is Sources -> Side.SOURCES
            is Settings -> Side.SETTINGS
        }

    fun at(height: Height): Panel = when (this) {
        Closed, PhotoOnly -> this
        is Sources -> copy(height = height)
        is Settings -> Settings(height)
    }

    companion object {
        /** The sources on their frames. */
        fun open(side: Side, height: Height): Panel = when (side) {
            Side.SOURCES -> Sources(SourcesTab.FRAMES, height)
            Side.SETTINGS -> Settings(height)
        }
    }
}

/** Frames or renders, as the switch heading the sources sheet picks. */
enum class SourcesTab { FRAMES, RENDERS }

/**
 * What is being done to the render shown (ADR-163, ADR-171).
 *
 * Lifecycle: viewing, adjusting a render (Adjust's status, pictures and
 * Before, `AdjustOpen`) or retouching one (its `RetouchOpen`, whose own
 * states are `PaintModel`'s). Changed only by `AppModel.setMode`; inside
 * Adjust only `AdjustModel` changes anything, through
 * `AppModel.whileAdjusting`, and inside Retouch only `PaintModel`,
 * through `AppModel.whileRetouching`. One mode never opens over the
 * other: each opens only from viewing.
 *
 *     viewing ──Adjust──▶ adjusting ──Done, Back, or its render no longer shown──▶ viewing
 *     viewing ──Retouch──▶ retouching ──Done, Back, or the photo replaced──▶ viewing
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
