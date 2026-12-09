import Foundation
import UIKit
@preconcurrency import DeptheosEngine

private let captureLog = AppLog(category: "capture")

/// A burst from the camera, made a stack.
extension AppModel {
    /// Named for when it was taken.
    func newCaptureFolder() throws -> URL {
        try AppFiles.newFolder(in: "Captures", named: "Capture")
    }

    enum CaptureOpen: Equatable {
        case opened
        /// Not stacked, and why: the camera, still open, says so itself (an
        /// alert under its cover would never show).
        case declined(ErrorMessage)
        /// Already reported.
        case failed
    }

    /// A burst too short to stack is thrown away; one that finished while
    /// the app was busy is kept.
    func openCapture(_ folder: URL) async -> CaptureOpen {
        // Kept in Captures, to add from Files later.
        let busyNow = CaptureOpen.declined(ErrorMessage(.app(LocalizedStringResource(
            "The burst is saved in Captures but wasn't stacked, because Deptheos was busy. Add it from Files when it finishes.",
            comment: "Alert text: a camera burst finished while a stack or batch ran. Captures is the name of the app's folder and Files the system app."))))
        guard !busy else { return busyNow }
        let path = folder.standardizedFileURL.path
        let empty = listClear(list: ListInfo(files: [], excluded: [], source: .raw, order: .name))
        let captured: ListInfo
        do {
            captured = try await Request().run { try await listAdd(request: $0, list: empty, paths: [path]) }
        } catch {
            // Kept, as when busy: the camera says so, and why.
            return .declined(ErrorMessage(.app(LocalizedStringResource(
                "The burst is saved in Captures but couldn't be read to stack it. \(Self.message(error).string) Add it from Files.",
                comment: "Alert text: a camera burst's frames couldn't be listed to make a stack. The placeholder is the engine's sentence saying why. Captures is the name of the app's folder and Files the system app."))))
        }
        // A stack, a batch or an open may have started while it listed.
        guard !busy else { return busyNow }
        guard listRows(list: captured).count >= 2 else {
            discardCapture(folder)
            return .declined(ErrorMessage(.app(LocalizedStringResource(
                "The burst had fewer than 2 frames, so it wasn't stacked. In Sweep, keep holding the shutter while you move.",
                comment: "Alert text: a camera burst too short to stack. Sweep is the name of a camera mode."))))
        }
        let burst = newWorking(captured.files, settings: settings)
        let switched = await switchStack(to: burst.stack, opening: .capture(burst.stack), fallback: burst) { _ in
            setViewingStack(true)
            setScreen(.stacking)
            showTray()
            await loadSourcePreview()
        }
        return switched ? .opened : .failed
    }

    /// Start stacking the burst about to be shot, of at most `most`
    /// frames, as it is shot; `shown`, the stack so far is made. None
    /// while the engine is down or the app is busy: the burst is then
    /// stacked after, as any other.
    func beginLiveStack(most: Int, shown: Bool) -> LiveStack? {
        guard let engine, !busy else { return nil }
        var settings = settings
        settings.algorithm = .pyramid(smoothness: stackSettings.smoothness)
        captureLog.info("live stack: begun for at most \(most) frames; \(memoryReading(), privacy: .public)")
        let live = LiveStack(
            engine: engine, most: most, settings: settings, alignment: preferences.alignment,
            stacking: preferences.stacking, side: shown ? Self.liveSide : nil)
        setRunning(.live(live))
        return live
    }

    /// Stop the live stack and let it go: its burst was discarded, or is
    /// stacked after.
    func cancelLiveStack() {
        guard case .live(let live) = running else { return }
        live.cancel()
        setRunning(.idle)
    }

    /// The burst has ended: its live stack, once its last frame is in.
    /// `nil` when there was none or it wasn't made, and the burst is still
    /// to be stacked.
    func finishLiveStack() async -> StackResult? {
        guard case .live(let live) = running else { return nil }
        let made = await live.finish()
        // Unless it was canceled and let go of while it finished.
        if liveStack === live { setRunning(.idle) }
        let took = Date.now.timeIntervalSince(live.started)
        switch made {
        case .success(let stack):
            captureLog.info("live stack: made of \(stack.frames().count) frames, \(took, format: .fixed(precision: 1)) s after it began; \(memoryReading(), privacy: .public)")
            return stack
        case .failure(let error):
            captureLog.info("live stack: not made (\(Self.message(error).string, privacy: .public)); the burst is stacked after")
            return nil
        }
    }

    /// Keep a burst's live stack as the first render of the stack
    /// `openCapture` just opened on it; `false` if it couldn't be kept,
    /// which is said.
    func keepLiveStack(_ made: StackResult) async -> Bool {
        stackSettings.algorithm = .pyramid
        showTray()
        saveList()
        viewGeneration += 1
        let listed = rows.flatMap(\.files)
        if let error = await keep(
            made, listed: listed, into: stackID, made: .stacked(base: base), generation: viewGeneration)
        {
            errorMessage = ErrorMessage(
                title: LocalizedStringResource(
                    "The stack didn't finish", comment: "Alert title when a stack fails; the text says why."),
                text: error)
            UINotificationFeedbackGenerator().notificationOccurred(.error)
            return false
        }
        UINotificationFeedbackGenerator().notificationOccurred(.success)
        if viewing { setViewingStack(false) }
        return true
    }

    func discardCapture(_ folder: URL) {
        try? FileManager.default.removeItem(at: folder)
    }
}
