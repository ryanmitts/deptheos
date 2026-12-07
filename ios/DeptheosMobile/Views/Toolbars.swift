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
    /// controls get the whole width. Not the sources' sheet, whose bar
    /// carries the list's commands.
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
    /// The sources are the narrow window's sheet, not the side bar.
    @Entry var phoneLayout = false
}
