import Foundation
@preconcurrency import DeptheosEngine

/// The app's two screens: the Library, home; and the workspace, one stack
/// over it with a way back (`WorkspaceView`).
///
/// Lifecycle: library or stacking. Changed only by `setScreen`
/// (`Model/AppModel.swift`).
///
/// `library` → `stacking`: a tile opened, New Stack, a burst taken, a
/// failed stack tried again, a batch's progress tapped.
/// `stacking` → `library`: Back, at the leading edge of the workspace's
/// bar; a batch finishing.
enum AppScreen: Hashable {
    case library
    case stacking
}

/// What is presented over the screen, one at a time, each modal: Export,
/// Render Info (a sheet in a wide window, pushed onto the sources' renders
/// in a narrow one), the menu bar's Revert confirmation, New Batch on a folder
/// just added (the Library presents its own), or the camera. Export, New
/// Batch and the camera close the sources' sheet first.
///
/// Lifecycle: none, export, renderInfo (its render), revert (what it
/// reverts to), batch (its folder) or camera. Changed only by `present` and
/// `dismiss`.
///
///     none ──Export (bar, ⌘E)──▶ export, the sheet closed
///     none ──Render Info (title menu, More, a render's menu, ⌘I)──▶ renderInfo(id)
///     none ──Stack ▸ Revert to #n, More, when it would lose changes──▶ revert
///     none ──Split into N Stacks (the added notice)──▶ batch(folder), the sheet closed
///     none ──Take Burst (Library, Add, sources, ⇧⌘N)──▶ camera, the sheet closed
///     any ──another of these, from the menu bar──▶ that one
///     export ──Done, dragged down──▶ none
///     renderInfo ──Close, its way back, the sources' sheet closed or turned to the frames──▶ none
///     revert ──Revert, Cancel──▶ none
///     batch ──Start, Cancel, dragged down──▶ none
///     camera ──closed, a burst taken──▶ none
enum Presented: Equatable {
    case none
    case export
    case renderInfo(String)
    case revert(RevertInfo)
    case batch(BatchFolder)
    case camera

    var name: String {
        switch self {
        case .none: "none"
        case .export: "export"
        case .renderInfo: "render info"
        case .revert: "revert"
        case .batch: "new batch"
        case .camera: "camera"
        }
    }
}

/// A folder New Batch opens on, with Auto sort chosen.
struct BatchFolder: Identifiable, Equatable {
    let path: String
    var id: String { path }
}

/// What is over the workspace's photo besides its top bar: the tray (the
/// tool's panel over the tabs, or the tabs alone, folded), the stack's
/// sources as a sheet in a window too narrow for a side bar (All Frames),
/// or nothing (a tap hid every control). The sheet covers without
/// rescaling the photo; a low one's depth only limits how far a zoomed
/// photo drags clear. A wide window shows the sources in a side bar
/// instead (`WorkspaceView`), so it never holds `sources` for long.
///
/// Lifecycle: open, folded, sources (`SourcesTab`, with its `Height`) or
/// photoOnly. Changed only by `setPanel` and its kin in
/// `Model/AppModel.swift` (`toggleTray`, `showTray`, `closeSheet`,
/// `revealViewer`, `toggleControls`, `showControls`):
///
///     open ──the chosen tab again, the grabber tapped or swiped down──▶ folded
///     folded ──a tab, the grabber──▶ open
///     open, folded ──All Frames, No Frames' Add Frames, Show (frames left out), Render Info or Files' questions in a narrow window──▶ sources
///     sources(frames) ◀──the sources' switch──▶ sources(renders)
///     sources ──Close, dragged down, Stack, the camera, Export, the Library, a wide window──▶ open
///     low ◀──dragged · a frame or render tapped (tall → low)──▶ tall
///     open, folded ──a tap on the photo, View ▸ Hide Controls (not while VoiceOver runs)──▶ photoOnly
///     photoOnly ──a tap, View ▸ Show Controls, VoiceOver, another stack, a notice, a tab──▶ open
enum Panel: Equatable {
    /// The tray with its tool's panel over the tabs.
    case open
    /// The tabs alone.
    case folded
    /// The stack's frames or renders, as the switch at their head shows.
    case sources(SourcesTab, Height)
    /// Every control over the photo hidden: bar, tray and labels.
    case photoOnly

    /// How much of the screen the sheet takes.
    enum Height: Equatable {
        /// Covers the photo's lower half; the photo above stays in use.
        case low
        case tall
    }

    var isSheet: Bool { height != nil }

    var hidesControls: Bool { self == .photoOnly }

    var height: Height? {
        if case .sources(_, let height) = self { height } else { nil }
    }

    func at(_ height: Height) -> Panel {
        if case .sources(let tab, _) = self { .sources(tab, height) } else { self }
    }
}

/// Frames or renders, as the switch heading the sources picks, in the
/// side bar or the All Frames sheet.
enum SourcesTab: Equatable {
    case frames
    case renders
}
