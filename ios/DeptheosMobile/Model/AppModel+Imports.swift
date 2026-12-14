import Foundation
@preconcurrency import DeptheosEngine

private let log = AppLog(category: "files")

/// Unused copies in Imports, and frames used in place copied in.
extension AppModel {
    /// The Imports folders the Library uses nothing of, with their size, by
    /// the engine's rule (`unusedCopies`): the frames being read in count as
    /// in use. None while the history is unread or the engine can't say: a
    /// wrong delete makes frames unreadable.
    func unusedImports() async -> (folders: [URL], bytes: Int64) {
        var reading: [String] = []
        if case .reading(let request) = adding { reading = request.paths }
        guard history.read == .read,
              let found = await ask({ try await $0.unusedCopies(request: $1, roots: [AppFiles.importsPath()], frames: reading) }) ?? nil
        else {
            log.info("unused copies: not counted, the Library's use of them isn't known")
            return ([], 0)
        }
        return (found.folders.map { URL(fileURLWithPath: $0) }, Int64(found.bytes))
    }

    /// Counted again now, off the main actor. How many went.
    func deleteUnusedImports() async -> Int {
        guard !busy, !adding.isActive else { return 0 }
        let unused = await unusedImports().folders
        guard !busy, !adding.isActive else { return 0 }
        // Removed through `Blocking`: a large copy takes a while.
        let deleted = (try? await Blocking.run(.background) {
            unused.count(where: { (try? FileManager.default.removeItem(at: $0)) != nil })
        }) ?? 0
        log.info("deleted \(deleted) unused import folders")
        return deleted
    }

    /// The list's frames' roots outside Deptheos, as last checked: what
    /// Copy Frames into Deptheos copies.
    var outsideFolders: [String] { listRoots.map(\.folder) }

    /// Copy Frames into Deptheos (ADR-145): each of `folders` is copied
    /// whole or not at all. Every frame the Library names under it goes, at
    /// the same path, into a new copy, renamed into Imports once whole
    /// (`ImportCopy`); the engine checks each copy by size and fingerprint
    /// and only then repoints the folder in one relink (`relinked`). A frame
    /// that can't be copied leaves the folder where it is, drops the copy,
    /// and is named.
    func copyFramesIn(_ folders: [String]) async {
        guard !busy, !adding.isActive, let engine, history.read == .read else { return }
        guard !folders.isEmpty else { return }
        setAdding(.planning(folders.map { ($0 as NSString).lastPathComponent }, .empty))
        var moved: [FolderMove] = []
        var failure: UserText?
        for folder in folders {
            guard let frames = await ask({ try await $0.framesToCopy(request: $1, folder: folder) }), !frames.isEmpty
            else { continue }
            let source = URL(fileURLWithPath: folder)
            // Read until the engine has checked the copy against them.
            let lease = await access(frames.map { source.appending(path: $0).path })
            let staging: ImportCopy
            do {
                staging = try AppFiles.newImport(named: source.lastPathComponent)
            } catch {
                failure = Self.message(error)
                continue
            }
            // Followed in Settings however quick: no sheet flashes there.
            let cancel = FetchCancel()
            setAdding(.fetching(FetchProgress(done: 0, total: frames.count, downloadOnly: false), cancel, .empty))
            let reason = (try? await Blocking.run(.background) { [weak self] in
                Self.copy(frames, from: source, to: staging.part, cancel: cancel) { done in
                    Task { @MainActor in self?.fetched(done) }
                }
            }) ?? nil
            let committed = (try? await Blocking.run(.background) {
                staging.commitOrDiscard(reason != nil && !cancel.isCanceled)
            }) ?? false
            guard let reason, !cancel.isCanceled else {
                // Canceled: nothing is copied.
                break
            }
            do {
                guard committed else { throw CocoaError(.fileWriteUnknown) }
                moved += try await engine.takeCopy(folder: folder, copy: staging.path)
                withExtendedLifetime(lease) {}
                log.info("copied \(frames.count) frames into Deptheos")
            } catch {
                // Whole, or not at all: the missing frames are named, with
                // the system's reason for the first.
                let copied = staging.folder
                try? await Blocking.run(.background) { try? FileManager.default.removeItem(at: copied) }
                let said = Self.message(error).string
                failure = .verbatim(reason.first.map { said + " " + $0 } ?? said)
            }
        }
        setAdding(.none)
        await relinked(moved)
        if let failure {
            errorMessage = ErrorMessage(.app(LocalizedStringResource(
                "A folder couldn't be copied into Deptheos, so its frames are still used where they are. \(failure.string)",
                comment: "Alert text after Copy into Deptheos in the Library. The placeholder is a sentence saying why, the system's or the app's.")))
        }
    }

    /// Copy each of `frames` from `source` to the same path under
    /// `staging`, downloading first if needed, reporting after each. `nil`
    /// when canceled; else the system's reason for the first failure, if
    /// any (the engine's check names the frames).
    nonisolated static func copy(
        _ frames: [String], from source: URL, to staging: URL, cancel: FetchCancel,
        progress: @Sendable (Int) -> Void
    ) -> [String]? {
        var reasons: [String] = []
        for (index, frame) in frames.enumerated() {
            if cancel.isCanceled { return nil }
            let target = staging.appending(path: frame)
            do {
                try FileManager.default.createDirectory(
                    at: target.deletingLastPathComponent(), withIntermediateDirectories: true)
                try FrameFiles.reading(source.appending(path: frame), cancel: cancel) { actual in
                    // On the device this is a clone: no space, no time.
                    try FileManager.default.copyItem(at: actual, to: target)
                }
            } catch is FrameFiles.Canceled {
                return nil
            } catch {
                if reasons.isEmpty { reasons.append(error.localizedDescription) }
            }
            progress(index + 1)
        }
        return reasons
    }
}
