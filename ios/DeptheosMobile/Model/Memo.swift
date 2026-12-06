import DeptheosEngine
import Foundation
import Observation
import UIKit

/// An answer kept with the key it was worked out for, so a view asking
/// several times a redraw doesn't ask the engine again.
///
/// Invariant: read only through `answer`, which hands out the kept value
/// only while its key equals the one asked with, else remakes it. So it
/// can't disagree with its inputs, as long as `Key` holds all of them.
struct Memo<Key: Equatable, Value> {
    private var kept: (key: Key, value: Value)?

    mutating func answer(for key: Key, make: (Key) -> Value) -> Value {
        if let kept, kept.key == key { return kept.value }
        let value = make(key)
        kept = (key, value)
        return value
    }
}

private let memoLog = AppLog(category: "state")

/// An engine answer asked on the pool (ADR-143), kept with the key it was
/// asked for so a view reading it several times a redraw asks once. A read
/// with a new key asks; until the answer lands the last one stands in
/// where `standsIn` allows, so nothing flickers. An answer lands only while
/// its key is still the one asked. An ask stopped by leaving the
/// foreground is asked again once back (`askAgain`); one that fails is
/// kept, for `failure`, until the key changes.
///
/// Lifecycle: waiting (what stands in), asking (the key, its task, what
/// stands in), stopped (what stands in), answered (the key, the value),
/// failed (the key, the error). Changed only by `answer`, the landing of
/// the task it starts, and `askAgain`.
///
///     waiting(s), answered(j, v), failed(j, _), stopped(s) ──k read──▶ asking(k, standing in: s or v)
///     asking(j, t, s) ──k read──▶ asking(k, standing in: s), t canceled
///     asking(k, _, _) ──k's answer lands──▶ answered(k, v)
///     asking(k, _, s) ──canceled in front──▶ waiting(s), asked again at the next read
///     asking(k, _, s) ──canceled away──▶ stopped(s)
///     stopped(s) ──back in front (askAgain)──▶ waiting(s), asked again at the next read
///     asking(k, _, _) ──failed──▶ failed(k, error)
@Observable
final class EngineMemo<Key: Equatable & Sendable, Value: Sendable> {
    private enum State {
        case waiting(standing: Value?)
        case asking(Key, Task<Void, Never>, standing: Value?)
        case stopped(Key, standing: Value?)
        case answered(Key, Value)
        case failed(Key, any Error)

        var name: String {
            switch self {
            case .waiting: "waiting"
            case .asking: "asking"
            case .stopped: "stopped"
            case .answered: "answered"
            case .failed: "failed"
            }
        }
    }

    /// In the log.
    @ObservationIgnored private let name: String
    /// Whether the answer for the first key may stand in for the second.
    @ObservationIgnored private let standsIn: (Key, Key) -> Bool
    @ObservationIgnored private var state = State.waiting(standing: nil)
    /// Bumped as an ask ends, so the views that read it redraw.
    private var landings = 0

    init(name: String, standsIn: @escaping (Key, Key) -> Bool = { _, _ in true }) {
        self.name = name
        self.standsIn = standsIn
    }

    /// The answer for `key`: meanwhile the one standing in, `nil` before
    /// any or once its ask failed. `ask` is the engine's call.
    func answer(for key: Key, ask: @escaping (Key) async throws -> Value) -> Value? {
        _ = landings
        let standing: Value?
        switch state {
        case .answered(let asked, let value):
            if asked == key { return value }
            standing = standsIn(asked, key) ? value : nil
        case .asking(let asked, let task, let held):
            if asked == key { return held }
            task.cancel()
            standing = held
        case .stopped(let asked, let held):
            // Away: asked again only once back.
            if asked == key { return held }
            standing = held
        case .failed(let asked, _):
            if asked == key { return nil }
            standing = nil
        case .waiting(let held):
            standing = held
        }
        let task = Task { [weak self] in
            do {
                let value = try await ask(key)
                self?.land(key, .success(value))
            } catch {
                self?.land(key, .failure(error))
            }
        }
        set(.asking(key, task, standing: standing))
        return standing
    }

    /// Why the ask for `key` failed, while that is the last word on it.
    func failure(for key: Key) -> (any Error)? {
        _ = landings
        if case .failed(let asked, let error) = state, asked == key { return error }
        return nil
    }

    /// Back in front: a stopped ask is asked again at the next read.
    func askAgain() {
        guard case .stopped(_, let standing) = state else { return }
        set(.waiting(standing: standing))
        landings &+= 1
    }

    private func land(_ key: Key, _ result: Result<Value, any Error>) {
        guard case .asking(let asked, _, let standing) = state, asked == key else {
            let name = name
            memoLog.debug("\(name, privacy: .public) answer dropped: overtaken")
            return
        }
        switch result {
        case .success(let value):
            set(.answered(key, value))
        case .failure(let error) where Self.canceled(error):
            if UIApplication.shared.applicationState == .background {
                set(.stopped(key, standing: standing))
                return
            }
            set(.waiting(standing: standing))
        case .failure(let error):
            let name = name
            memoLog.error("\(name, privacy: .public): \(AppModel.message(error).string, privacy: .public)")
            set(.failed(key, error))
        }
        landings &+= 1
    }

    private static func canceled(_ error: any Error) -> Bool {
        if case EngineError.Canceled = error { return true }
        return error is CancellationError
    }

    private func set(_ new: State) {
        let (name, old) = (name, state.name)
        state = new
        memoLog.debug("\(name, privacy: .public): \(old, privacy: .public) → \(new.name, privacy: .public)")
    }
}
