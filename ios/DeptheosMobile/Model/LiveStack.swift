import CoreGraphics
import Foundation
@preconcurrency import DeptheosEngine

/// Each lifecycle transition, one line.
private let stateLog = AppLog(category: "state")

/// A burst stacked as it is shot: the camera pushes each frame's file to
/// `feed` once it is written, and the engine stacks them with Pyramid in
/// the order shot. The frames stay on disk, so a live stack that fails or
/// is canceled leaves the burst to be stacked as any other.
@Observable
final class LiveStack {
    /// Where a live stack is.
    ///
    /// Lifecycle: stacking (the frames taken in, and those shot and
    /// waiting), finishing or ended. Changed only by `set`, from the
    /// engine's steps and the run's return.
    ///
    ///     stacking ──the burst ended and every frame is in──▶ finishing ──made──▶ ended
    ///     stacking or finishing ──failed or canceled──▶ ended
    enum State: Equatable {
        case stacking(taken: Int, waiting: Int)
        case finishing
        case ended

        fileprivate var name: String {
            switch self {
            case .stacking: "stacking"
            case .finishing: "finishing"
            case .ended: "ended"
            }
        }
    }

    private(set) var state = State.stacking(taken: 0, waiting: 0)
    /// The stack so far.
    private(set) var preview: CGImage?
    private nonisolated let feed = LiveFeed()
    let started = Date.now
    @ObservationIgnored private let request = Request.lasting()
    /// The engine's run, which returns once `finish` has ended the feed.
    @ObservationIgnored private var run: Task<Result<StackResult, Error>, Never>?

    /// Starts at once, waiting for the burst's first frame. `most` is the
    /// most frames the burst can bring, and `side` the stack so far's
    /// longest side (`nil`: not made).
    init(
        engine: Engine, most: Int, settings: StackSettings, alignment: AlignmentPreferences,
        stacking: StackingPreferences, side: UInt32?
    ) {
        let (feed, request) = (feed, request)
        let observer = LiveStackObserverBridge(request: request)
        let listening = Task { [weak self] in
            for await news in observer.news {
                guard let self else { continue }
                if let step = news.step { self.heard(step) }
                if let preview = news.preview, self.preview !== preview { self.preview = preview }
            }
        }
        run = Task { [weak self] in
            let made: Result<StackResult, Error>
            do {
                made = .success(try await request.run {
                    try await engine.liveStack(
                        feed: feed, mostFrames: UInt32(most), settings: settings, alignment: alignment, stacking: stacking,
                        previewSide: side, request: $0, observer: observer)
                })
            } catch {
                made = .failure(error)
            }
            // What it sent before it returned lands first.
            observer.finish()
            await listening.value
            self?.set(.ended)
            return made
        }
    }

    private func set(_ next: State) {
        if state.name != next.name {
            stateLog.debug("live stack: \(self.state.name, privacy: .public) → \(next.name, privacy: .public)")
        }
        state = next
    }

    private func heard(_ step: LiveStep) {
        guard state != .ended else { return }
        switch step {
        case .waiting: break
        case .taking(let taken, _, let waiting): set(.stacking(taken: Int(taken), waiting: Int(waiting)))
        case .finishing, .completed: set(.finishing)
        }
    }

    /// A frame written whole to `url`, in the order shot. From the
    /// camera's queue; it never blocks.
    nonisolated func push(_ url: URL) {
        feed.push(path: url.standardizedFileURL.path)
    }

    /// The burst has ended: the stack once its last frame is in, or why
    /// there is none.
    func finish() async -> Result<StackResult, Error> {
        feed.finish()
        return await run?.value ?? .failure(CancellationError())
    }

    /// Stop it; `finish` then says it was canceled.
    func cancel() {
        request.cancel()
    }
}
