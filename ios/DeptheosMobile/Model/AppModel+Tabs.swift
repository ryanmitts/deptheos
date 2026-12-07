import Foundation
@preconcurrency import DeptheosEngine

private let stateLog = AppLog(category: "state")

/// The workspace's tools, one tab each. Derived, never kept: Retouch and
/// Adjust are `RenderMode`'s cases, Stack and View the `ViewingTab` while
/// viewing (`AppModel.tab`).
enum WorkspaceTab: String, CaseIterable, Hashable {
    case stack
    case view
    case retouch
    case adjust

    var label: LocalizedStringResource {
        switch self {
        case .stack: LocalizedStringResource("Stack", comment: "Workspace tab: the frames, the method and its settings, and Stack.")
        case .view: LocalizedStringResource("View", comment: "Workspace tab: the stack's renders, the compare layouts, the depth map and the focus rail.")
        case .retouch: LocalizedStringResource("Retouch", comment: "Workspace tab: paints the result back from a frame or another render.")
        case .adjust: LocalizedStringResource("Adjust", comment: "Workspace tab: the result's light, color, crop and turn.")
        }
    }

    var symbol: String {
        switch self {
        case .stack: "square.3.layers.3d"
        case .view: "square.split.2x1"
        case .retouch: "paintbrush.pointed"
        case .adjust: "slider.horizontal.3"
        }
    }
}

/// Stack or View: which of the two tabs shows while nothing is done to the
/// render (`RenderMode.viewing`); it changes only what the tray shows.
///
/// Lifecycle: stack or view. Changed only by `AppModel.setViewingTab`:
///
///     stack ──the View, Retouch or Adjust tab, a stack finishing, a stack with a render opened──▶ view
///     view ──the Stack tab, Stack, a stack never stacked opened, a burst taken, a failed stack tried again──▶ stack
enum ViewingTab {
    case stack
    case view
}

extension AppModel {
    /// The tab chosen: Retouch's and Adjust's are their modes, and a run
    /// shows Stack's progress.
    var tab: WorkspaceTab {
        switch mode {
        case .retouching: .retouch
        case .adjusting: .adjust
        case .viewing: viewingTab == .view && canView ? .view : .stack
        }
    }

    /// The stack has a render to look at and none is being made.
    var canView: Bool {
        stacking == nil && (result != nil || !stackRenders.isEmpty)
    }

    func tabEnabled(_ tab: WorkspaceTab) -> Bool {
        switch tab {
        case .stack: true
        case .view: canView
        // One edit tool leads to the other through viewing.
        case .retouch: retouching || adjusting || canPaint
        case .adjust: adjusting || retouching || canAdjust
        }
    }

    /// Why a tab that is off can't be chosen, when there is one to say.
    func whyTabOff(_ tab: WorkspaceTab) -> UserText? {
        guard tab != .stack else { return nil }
        if stacking != nil {
            return .app(LocalizedStringResource(
                "Not while a stack runs", comment: "Notice over the photo after a tap on View, Retouch or Adjust while a stack runs."))
        }
        if stackRenders.isEmpty, result == nil {
            return .app(LocalizedStringResource(
                "Stack the frames first", comment: "Notice over the photo after a tap on View, Retouch or Adjust before the stack has a render."))
        }
        return nil
    }

    /// A tab tapped: Retouch and Adjust open through their own ways in,
    /// Stack and View leave either through its way out (what Done did), and
    /// the tray opens on the tool.
    func selectTab(_ new: WorkspaceTab) {
        guard tabEnabled(new) else { return }
        let old = tab
        switch new {
        case .stack, .view:
            leaveMode()
            setViewingTab(new == .stack ? .stack : .view)
        case .retouch where !retouching:
            leaveMode()
            setViewingTab(.view)
            startPainting()
        case .adjust where !adjusting:
            leaveMode()
            setViewingTab(.view)
            startAdjusting()
        case .retouch, .adjust:
            break
        }
        stateLog.debug("tab: \(old.rawValue, privacy: .public) → \(self.tab.rawValue, privacy: .public) (asked \(new.rawValue, privacy: .public))")
        showTray()
    }

    /// The workspace left for the Library, Retouch or Adjust left first.
    func leaveWorkspace() {
        leaveMode()
        setScreen(.library)
    }

    /// The tab a stack opens on: View once it has a render, else Stack.
    func landOnTab() {
        setViewingTab(baseRender != nil || !stackRenders.isEmpty ? .view : .stack)
    }
}
