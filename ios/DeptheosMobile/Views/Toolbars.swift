import SwiftUI

extension View {
    /// The navigation bar is not minimized as a list scrolls (iOS 27).
    @ViewBuilder
    func barsNeverMinimize() -> some View {
        if #available(iOS 27, *) {
            toolbarMinimizationBehavior(.never, for: .navigationBar)
        } else {
            self
        }
    }

    /// A sheet whose bar has one item keeps it horizontal where the system
    /// would make it a side bar (the Duo's outer display, iOS 27.1), so its
    /// controls get the whole width.
    @ViewBuilder
    func singleItemSheetBar() -> some View {
        if #available(iOS 27.1, *) {
            toolbarVerticalBehavior(.disabled)
        } else {
            self
        }
    }
}

extension ToolbarContent {
    /// Last to go to the overflow menu when the bar runs short (iOS 27).
    @ToolbarContentBuilder
    func keptVisible() -> some ToolbarContent {
        if #available(iOS 27, *) {
            visibilityPriority(.high)
        } else {
            self
        }
    }

    /// First to go to the overflow menu when the bar runs short (iOS 27).
    @ToolbarContentBuilder
    func seldomUsed() -> some ToolbarContent {
        if #available(iOS 27, *) {
            visibilityPriority(.low)
        } else {
            self
        }
    }
}

extension EnvironmentValues {
    /// The sources are the narrow window's sheet or landscape column, not
    /// the wide window's side bar.
    @Entry var phoneLayout = false
    /// Where the stack's list is shown.
    @Entry var sourcesHost = SourcesHost.sidebar
    /// Called when a render or frame is tapped in Sources, so the native
    /// sheet drops from `.large` to `.medium` to keep the photo live above.
    @Entry var onSourcesReveal: SourcesRevealAction?
    /// The system's side bar edge (iPhone Duo, iOS 27.1), copied by
    /// `VerticalBarEdgeReader`; `nil` where bars are horizontal and before
    /// iOS 27.1.
    @Entry var verticalBarEdge: HorizontalEdge? = nil
}

/// Copies `toolbarVerticalEdge` (iOS 27.1) into `verticalBarEdge`, which
/// earlier iOS reads as `nil`.
struct VerticalBarEdgeReader: ViewModifier {
    var onChange: ((HorizontalEdge?) -> Void)? = nil

    func body(content: Content) -> some View {
        if #available(iOS 27.1, *) {
            content.modifier(Reader(onChange: onChange))
        } else {
            content
        }
    }

    @available(iOS 27.1, *)
    private struct Reader: ViewModifier {
        @Environment(\.toolbarVerticalEdge) private var edge
        let onChange: ((HorizontalEdge?) -> Void)?

        func body(content: Content) -> some View {
            content
                .environment(\.verticalBarEdge, edge)
                .onChange(of: edge, initial: true) { _, new in
                    onChange?(new)
                }
        }
    }
}

/// Wrapper for the Sources reveal callback so `@Entry` doesn't store a raw
/// closure.
struct SourcesRevealAction {
    let perform: () -> Void
    func callAsFunction() { perform() }
}

/// Where the stack's list is shown: the wide window's side bar, a phone's
/// trailing column on its side, or a native bottom sheet upright.
enum SourcesHost {
    case sidebar
    case column
    case sheet
}

/// Inset grouped in the side bar, the phone's column and the native sheet.
private struct SourcesListStyle: ViewModifier {
    func body(content: Content) -> some View {
        content.listStyle(.insetGrouped)
    }
}

extension View {
    /// The sources' lists' style (`SourcesListStyle`).
    func sourcesListStyle() -> some View {
        modifier(SourcesListStyle())
    }
}
