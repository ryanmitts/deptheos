import SwiftUI
@preconcurrency import DeptheosEngine

/// Opens the stack's renders and frames: a native sheet upright on a phone,
/// a trailing column on a phone on its side, or the 300 pt leading side bar
/// in a wide window (`sidebar.leading` in the top bar).
struct StackButton {
    /// The side bar is shown (wide windows).
    let selected: Bool
    let action: () -> Void

    static let label = LocalizedStringResource(
        "Renders and Frames",
        comment: "VoiceOver label of the Sources button (beside the tools on a phone, or after Back on a wide window): opens the stack's list of renders and frames, or in a wide window shows or hides it beside the photo.")
    /// Phone dock glyph: distinct from the Stack tab's layered icon.
    static let symbol = "photo.on.rectangle.angled"
    /// Wide-window top-bar glyph: standard leading side bar toggle.
    static let sidebarSymbol = "sidebar.leading"
}

extension View {
    /// The Sources button's hint, tooltip and test id.
    func stackButtonWords() -> some View {
        accessibilityHint(LocalizedStringResource(
            "Shows the stack's renders and frames",
            comment: "VoiceOver hint of the Sources button."))
            .help(StackButton.label)
            .accessibilityIdentifier("stack-button")
    }
}

/// Detached 44 pt round icon button at the leading end of the phone's 3-tool
/// dock: opens the native Sources sheet (portrait) or trailing column
/// (landscape). No photo thumbnail or shifting count badge; the counts are
/// spoken as its accessibility value.
struct SourcesDockButton: View {
    @Environment(AppModel.self) private var model
    let button: StackButton

    var body: some View {
        KitIconButton(StackButton.label, symbol: StackButton.symbol, on: button.selected, action: button.action)
            .accessibilityValue(spokenCounts)
            .stackButtonWords()
    }

    private var spokenCounts: Text {
        let renders = model.stackRenders.count
        let frames = model.rows.count
        if renders > 0 {
            return Text(LocalizedStringResource(
                "\(renders) renders, \(frames) frames",
                comment: "VoiceOver value of the Sources button when the stack has renders."))
        }
        return Text(LocalizedStringResource(
            "\(frames) frames",
            comment: "VoiceOver value of the Sources button before the first render."))
    }
}

/// Undo and Redo in Retouch and Adjust, anchored above the tool tray's
/// leading edge so the top bar never crowds and the thumb stays close.
struct UndoRedoPills: View {
    @Environment(AppModel.self) private var model
    let toast: (LocalizedStringResource) -> Void

    var body: some View {
        HStack(spacing: Kit.gap) {
            KitIconButton(Self.undoLabel, symbol: "arrow.uturn.backward") { undo() }
                .disabled(!canUndo)
                .keyboardShortcut("z", modifiers: .command)
                .accessibilityIdentifier(model.adjusting ? "adjust-undo" : "retouch-undo")
            KitIconButton(Self.redoLabel, symbol: "arrow.uturn.forward") { redo() }
                .disabled(!canRedo)
                .keyboardShortcut("z", modifiers: [.command, .shift])
                .accessibilityIdentifier(model.adjusting ? "adjust-redo" : "retouch-redo")
        }
    }

    static let undoLabel = LocalizedStringResource(
        "Undo", comment: "Button in Retouch and Adjust: takes back the last stroke or adjustment.")
    static let redoLabel = LocalizedStringResource(
        "Redo", comment: "Button in Retouch and Adjust: puts back what Undo took back.")

    private var canUndo: Bool {
        model.retouching ? model.paint.undoCount > 0 : (model.adjust.status?.undo ?? 0) > 0
    }

    private var canRedo: Bool {
        model.retouching ? model.paint.redoCount > 0 : (model.adjust.status?.redo ?? 0) > 0
    }

    private func undo() {
        if model.retouching {
            model.paint.undo()
            toast(LocalizedStringResource("Stroke undone", comment: "A short notice over the photo after Undo in Retouch."))
        } else {
            model.adjust.undo()
            toast(LocalizedStringResource("Adjustment undone", comment: "A short notice over the photo after Undo in Adjust."))
        }
    }

    private func redo() {
        if model.retouching {
            model.paint.redo()
            toast(LocalizedStringResource("Stroke redone", comment: "A short notice over the photo after Redo in Retouch."))
        } else {
            model.adjust.redo()
            toast(LocalizedStringResource("Adjustment redone", comment: "A short notice over the photo after Redo in Adjust."))
        }
    }
}
