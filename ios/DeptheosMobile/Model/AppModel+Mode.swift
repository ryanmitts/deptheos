import Foundation

private let stateLog = AppLog(category: "state")

/// What is being done to the render shown: nothing, Retouch or Adjust, so
/// the two can never both be open (ADR-163, ADR-171).
///
/// Lifecycle: viewing, retouching a render (Retouch's canvas, view and
/// touch) or adjusting one (Adjust's status, picture and tool). Its case
/// changed only by `setMode` (`AppModel.swift`); inside a case only `PaintModel` and
/// `AdjustModel` change anything, through `whileRetouching` and
/// `whileAdjusting`:
///
///     viewing ──the Retouch tab, P──▶ retouching ──the Stack or View tab, P, or its render deleted──▶ viewing
///     viewing ──the Adjust tab, A──▶ adjusting ──the Stack or View tab, A, Esc, or its render deleted──▶ viewing
///     retouching ◀──the Adjust or Retouch tab, through viewing──▶ adjusting
///     retouching, adjusting ──another render, another stack, a stack started, the Library──▶ viewing
///
/// Retouch's states inside its case are `PaintModel.Open`'s; Adjust's are
/// `AdjustModel.Open`'s.
enum RenderMode {
    case viewing
    case retouching(PaintModel.Open)
    case adjusting(AdjustModel.Open)

    var logName: String {
        switch self {
        case .viewing: "viewing"
        case .retouching(let open): "retouching \(open.renderID)"
        case .adjusting(let open): "adjusting \(open.renderID)"
        }
    }
}

extension AppModel {
    /// Nothing is being done to the render shown.
    var viewing: Bool {
        if case .viewing = mode { true } else { false }
    }

    var retouching: Bool {
        if case .retouching = mode { true } else { false }
    }

    var adjusting: Bool {
        if case .adjusting = mode { true } else { false }
    }
}
