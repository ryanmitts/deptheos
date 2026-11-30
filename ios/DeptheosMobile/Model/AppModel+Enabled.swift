import Foundation
@preconcurrency import DeptheosEngine

/// What the commands can do now, in the engine's rules
/// (`deptheos_app::enabled`), as Android's `model/AppModelEnabled.kt`.
extension AppModel {
    /// What the model holds that decides what is enabled.
    var now: AppNow {
        let shown: RenderShown =
            switch result {
            case nil: .nothing
            case let result?: result.display == nil ? .held : .landed
            }
        let run: RunState =
            switch running {
            case .idle: .idle
            case .live, .stacking: .stacking
            case .batch(_, let stack): stack == nil ? .batchBetween : .stacking
            }
        let openingKind: OpeningKind =
            switch opening?.target {
            case nil: .none
            case .result?: .render
            case _?: .stack
            }
        let workMode: WorkMode =
            switch mode {
            case .viewing: .viewing
            case .retouching: .retouching
            case .adjusting: .adjusting
            }
        // Every stack the Library shows a tile for.
        let stacks = Set(history.renders.map(\.stack) + history.failures.map(\.stack) + libraryUnstacked.map(\.stack))
        let library: LibraryRead =
            history.read == .read
            ? .read(
                stacks: UInt32(stacks.count), renders: UInt32(history.renders.count),
                unreadable: history.unreadable.items) : .unread
        return AppNow(
            shown: shown, run: run, opening: openingKind, mode: workMode,
            adding: adding.waits || sampleCopy != .idle, covered: presented != .none, library: library)
    }

    /// What can be done now.
    var enabled: Enabled { enabledNow(now: now) }
}
