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
