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
/// Render Info (a sheet in a wide window, pushed inside the Frames page in
/// a narrow one), the menu bar's Revert confirmation, New Batch on a folder
/// just added (the Library presents its own), or the camera.
///
/// Lifecycle: none, export, renderInfo (its render), revert (what it
/// reverts to), batch (its folder) or camera. Changed only by `present` and
/// `dismiss`.
///
///     none ──Export (bar, ⌘E)──▶ export
///     none ──Render Info (title menu, More, a render's menu or swipe, ⌘I)──▶ renderInfo(id)
///     none ──Stack ▸ Revert to #n, More, when it would lose changes──▶ revert
///     none ──Split into N Stacks (the added notice)──▶ batch(folder)
///     none ──Take Burst (Library, Add, sources, ⇧⌘N)──▶ camera
///     any ──another of these, from the menu bar──▶ that one
///     export ──Done, dragged down──▶ none
///     renderInfo ──Close, its way back, the Frames page closed──▶ none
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

/// What is over the workspace's photo besides its top bar: the workspace's
/// controls (the Viewing Stage, or the active tool's tray), the stack's
/// renders and frames (a native sheet upright, a trailing column on a phone
/// on its side), or nothing (a tap hid every control). A wide window shows
/// the list in a permanent leading side bar instead (`WorkspaceView`), so
/// it never holds `sources` for long.
///
/// Lifecycle: open, sources (where its list opens) or photoOnly. Changed
/// only by `setPanel` and its kin in `Model/AppModel.swift` (`toggleTray`,
/// `showTray`, `showSources`, `showStackList`, `closeSources`, `pageBack`,
/// `revealViewer`, `toggleControls`, `showControls`):
///
///     open, photoOnly ──Sources, 66 of 66 frames, No Frames' Add Frames, Show (frames left out), Render Info or Files' questions in a narrow window──▶ sources
///     sources ──Close, swipe down, Esc, a batch started, a wide window──▶ open
///     any ──the Library──▶ open
///     open ──a tap on the photo, View ▸ Hide Controls (not while VoiceOver runs)──▶ photoOnly
///     photoOnly ──a tap, View ▸ Show Controls, VoiceOver, another stack, a notice, a tool──▶ open
///
/// Back ends a selection of frames before it leaves the column. While Files'
/// questions ask (`adding.showsSheet`), the sheet or column stays until
/// Cancel, Add or OK.
enum Panel: Equatable {
    /// The workspace's controls over the photo (Viewing Stage or active tool).
    case open
    /// The stack's renders and frames, opened at `SourcesPlace`.
    case sources(SourcesPlace)
    /// Every control over the photo hidden: bar, bottom chrome and labels.
    case photoOnly

    var showsSources: Bool {
        if case .sources = self { true } else { false }
    }

    var hidesControls: Bool { self == .photoOnly }
}

/// Where the stack's list opens: at its top, the renders first, or at its
/// frames (the Stack panel's frame count, Files' questions, frames left out).
enum SourcesPlace: Equatable {
    case top
    case frames
}
