import Foundation
@preconcurrency import DeptheosEngine

private let stateLog = AppLog(category: "state")

/// The workspace's three tools: Stack, Retouch and Adjust. None selected
/// (`AppModel.tab == nil`) is the Viewing Stage. Derived, never kept:
/// Retouch and Adjust are `RenderMode`'s cases, Stack is `viewingStack`
/// while viewing.
enum WorkspaceTab: String, CaseIterable, Hashable {
    case stack
    case retouch
    case adjust

    var label: LocalizedStringResource {
        switch self {
        case .stack: LocalizedStringResource("Stack", comment: "Workspace tab: the frames, the method and its settings, and Stack.")
        case .retouch: LocalizedStringResource("Retouch", comment: "Workspace tab: paints the result back from a frame or another render.")
        case .adjust: LocalizedStringResource("Adjust", comment: "Workspace tab: the result's light, color, crop and turn.")
        }
    }

    var symbol: String {
        switch self {
        case .stack: "square.3.layers.3d"
        case .retouch: "paintbrush.pointed"
        case .adjust: "slider.horizontal.3"
        }
    }
}

extension AppModel {
    /// The active tool, or `nil` for the Viewing Stage. A running stack
    /// always shows Stack's progress.
    var tab: WorkspaceTab? {
        switch mode {
        case .retouching: .retouch
        case .adjusting: .adjust
        case .viewing: (stacking != nil || batchRun != nil || viewingStack) ? .stack : nil
        }
    }

    /// The stack has a render to look at and none is being made.
    var canView: Bool {
        stacking == nil && (result != nil || !stackRenders.isEmpty)
    }

    func tabEnabled(_ tab: WorkspaceTab) -> Bool {
        switch tab {
        case .stack: true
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

    /// A tool chosen, or `nil` to return to the Viewing Stage: Retouch and
    /// Adjust open through their own ways in, leaving either runs what Done
    /// did. Retouch left after changes stays until its paint shows, and the
    /// tab chosen last opens then (`paintLeft`). Not while Files' questions
    /// hold Sources.
    func selectTab(_ new: WorkspaceTab?) {
        guard !sourcesHeld else { return }
        if let new, !tabEnabled(new) { return }
        if retouching, new != .retouch, stopPainting(waiting: true, then: new) {
            stateLog.debug("tab: \(new?.rawValue ?? "view", privacy: .public) once Retouch's paint shows")
            return
        }
        let old = tab
        switch new {
        case nil:
            leaveMode()
            setViewingStack(false)
        case .stack:
            leaveMode()
            setViewingStack(true)
        case .retouch where !retouching:
            leaveMode()
            setViewingStack(false)
            startPainting()
        case .adjust where !adjusting:
            leaveMode()
            setViewingStack(false)
            startAdjusting()
        case .retouch, .adjust:
            break
        }
        stateLog.debug("tab: \(old?.rawValue ?? "view", privacy: .public) → \(self.tab?.rawValue ?? "view", privacy: .public) (asked \(new?.rawValue ?? "view", privacy: .public))")
        showTray()
    }

    /// The workspace left for the Library, Retouch or Adjust left first.
    func leaveWorkspace() {
        leaveMode()
        setScreen(.library)
    }

    /// Where a stack lands on open: the Viewing Stage once it has a render,
    /// else Stack.
    func landOnTab() {
        setViewingStack(baseRender == nil && stackRenders.isEmpty)
    }
}
