@preconcurrency import DeptheosEngine
import Foundation

/// Putting the list in an order, off the main actor: capture time reads
/// every frame's. Stack waits for it.
///
/// Lifecycle: idle or running (the order, its task). Changed only by
/// `AppModel.setSorting`; leaving running cancels its task.
///
///     any ──an order chosen; a change to the list put it in name order──▶ running
///     running ──the list changed while it read──▶ running (sorted again)
///     running ──shown, it failed, or another working version on screen──▶ idle
enum Sorting {
    case idle
    /// The list takes the order when it lands.
    case running(FrameOrder, Task<Void, Never>)

    var isRunning: Bool {
        if case .running = self { true } else { false }
    }

    var name: String {
        switch self {
        case .idle: "idle"
        case .running(.name, _): "running, by name"
        case .running(.captureTime, _): "running, by capture time"
        }
    }
}

extension AppModel {
    /// The order the list is in, or is being sorted into.
    var frameOrder: FrameOrder {
        if case .running(let order, _) = sorting { order } else { list.order }
    }

    /// Sort by Name, Sort by Capture Time.
    func sortFrames(by order: FrameOrder) {
        guard !held, order != frameOrder else { return }
        sortList(into: order)
    }

    /// Show `list`, its frames added, removed, relinked or of another pair
    /// source. The engine may have put it in name order rather than read
    /// the disk; it is then sorted back.
    func setChangedList(_ list: ListInfo) {
        // Before the change, which may take it.
        let order = frameOrder
        setList(list)
        sortBack(into: order)
    }

    /// Sort the list into `order`, unless it is in it and not being sorted.
    func sortBack(into order: FrameOrder) {
        if sorting.isRunning || list.order != order { sortList(into: order) }
    }

    /// The list keeps the order it is in until the result lands, even while
    /// `held`; only another working version drops it. Lasting: it reads no
    /// GPU, and leaving the app mustn't lose the order.
    private func sortList(into order: FrameOrder) {
        let from = list
        setSorting(.running(order, Task { [weak self] in
            guard let lease = await self?.accessInFull(from.files), !Task.isCancelled else { return }
            let sorted: ListInfo
            do {
                sorted = try await Request.lasting().run {
                    try await listSort(request: $0, list: from, order: order, words: AppWords.words)
                }
            } catch {
                guard !Task.isCancelled, let self else { return }
                setSorting(.idle)
                report(error)
                return
            }
            withExtendedLifetime(lease) {}
            // Canceled once `sorting` has moved on.
            guard !Task.isCancelled, let self else { return }
            guard list == from else { return sortList(into: order) }
            setSorting(.idle)
            setList(sorted)
        }))
    }

    /// `access`, in a task of its own: a folder it finds moved changes the
    /// list, which cancels the caller but mustn't cut the relink short.
    private func accessInFull(_ files: [String]) async -> Lease {
        await Task { await access(files) }.value
    }

    /// The engine's frame order warning for the list, over it. Not while
    /// it is sorted, nor with a frame in iCloud, not downloaded: reading
    /// their times would download them all.
    var orderWarning: OrderWarningInfo? {
        guard engine != nil, !rows.isEmpty, !sorting.isRunning else { return nil }
        let key = OrderKey(
            files: list.files, source: list.source, order: list.order, unavailable: Set(unavailable.keys))
        return orderWarningMemo.answer(for: key) { [weak self] key in
            guard let lease = await self?.accessInFull(key.files), !Task.isCancelled else { return nil }
            defer { withExtendedLifetime(lease) {} }
            do {
                let away = try await Blocking.run(.interactive) {
                    key.files.contains { FrameFiles.state(of: $0) == .inCloud }
                }
                if away { return .some(nil) }
                let list = ListInfo(files: key.files, excluded: [], source: key.source, order: key.order)
                return .some(try await Request().run {
                    try await DeptheosEngine.orderWarning(request: $0, list: list, words: AppWords.words)
                })
            } catch {
                Self.unanswered("frame order", error)
                return nil
            }
        } ?? nil
    }
}

/// The key of `AppModel.orderWarningMemo`: what the frame order check
/// reads. Excluding frames doesn't change it.
nonisolated struct OrderKey: Equatable {
    let files: [String]
    let source: Source
    let order: FrameOrder
    /// A frame found again, or downloaded, is checked again.
    let unavailable: Set<String>
}
