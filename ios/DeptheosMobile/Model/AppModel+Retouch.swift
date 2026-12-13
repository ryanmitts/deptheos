import CoreGraphics
import Foundation
@preconcurrency import DeptheosEngine

private let appLog = AppLog(category: "app")

/// Retouching: starting and stopping it, what the brush can paint from, and
/// the titles.
extension AppModel {
    /// Newest first.
    var paintRenders: [RenderInfo] {
        stackRenders.filter { $0.id != paint.renderID }
    }

    /// Picked on screen at once, painted from once the session has read it.
    func paintFrom(render id: String) {
        paint.pickRender(id)
    }

    /// ← and →: from a render, the render `step` places on (newest first);
    /// from a frame, the frame; from the original, the first or last frame.
    func stepPaintSource(by step: Int) async {
        guard paint.active else { return }
        if let id = paint.sourceRender {
            let renders = paintRenders
            guard let at = renders.firstIndex(where: { $0.id == id }) else { return }
            let next = min(max(at + step, 0), renders.count - 1)
            if next != at { paintFrom(render: renders[next].id) }
            return
        }
        paint.stepFrame(by: step)
    }

    /// The rail places of frames some painted pixel came from.
    func paintedMarks(in frames: [RailFrame]) -> IndexSet {
        let painted = paint.paintedFrom
        return IndexSet(frames.indices.filter { painted.contains(frames[$0].path) })
    }

    /// Goes after a few seconds, unless another took its place.
    func showBriefNotice(_ text: UserText) {
        notice = text
        Task { [weak self] in
            try? await Task.sleep(for: .seconds(4))
            if self?.notice == text { self?.notice = nil }
        }
    }

    /// "12 strokes".
    var strokesText: LocalizedStringResource {
        LocalizedStringResource(
            "\(paint.undoCount) strokes",
            comment: "In paint mode, under the title: how many strokes can be undone. The placeholder is how many; zero reads 'No strokes'.")
    }

    /// "Retouching #4".
    var retouchTitle: LocalizedStringResource {
        let number = history.renders.first { $0.id == paint.renderID }?.number
        return number.map {
            LocalizedStringResource(
                "Retouching #\($0)",
                comment: "The title in paint mode. The placeholder is the number of the render being retouched.")
        } ?? LocalizedStringResource("Retouching", comment: "The title in paint mode, when the render's number isn't known.")
    }

    func startPaint(_ engine: Engine) {
        paint.app = self
        paint.onPresented = { [weak self] id, painted in self?.paintPresented(id, painted) }
        paint.onLeft = { [weak self] id, left in self?.paintLeft(id, left) }
        paint.onRewritten = { [weak self] id in self?.history.thumbnailRewritten(id) }
        paint.onFailed = { [weak self] message in self?.errorMessage = ErrorMessage(message) }
        paint.onNotice = { [weak self] text in self?.showBriefNotice(text) }
        paint.start(engine)
    }

    /// The paint's picture of render `id`, or `nil` as stacked, while the
    /// result shown waits for it.
    private func paintPresented(_ id: String, _ painted: (image: CGImage, picture: Picture)?) {
        guard let shown = result, shown.renderID == id, !paint.active else { return }
        // Only while still asked for: Adjust's settled picture, or the
        // render read again, has taken its place.
        guard case .painting = shown.displayPicture else {
            appLog.debug("paint's picture landed after another took its place: dropped")
            return
        }
        // Nothing painted (reset, or unshowable, which was said): the
        // result as stacked, its picture remade by `fitPictures`.
        if painted == nil, shown.display === shown.plainDisplay {
            var plain = shown
            plain.displayPicture = .none
            setResult(plain)
            return
        }
        let image = painted?.image ?? shown.plainDisplay
        let canvas = painted.flatMap { DisplayCanvas($0.picture) } ?? shown.plainCanvas
        // The same render, painted or not, so it keeps its zoom.
        if let replaced = shown.display, let image, let zoom = viewerZoom,
           zoom.image == ObjectIdentifier(replaced) {
            let visible = visible(zoom.visible, of: shown.canvas, on: canvas)
            viewerZoom = ViewerZoom(image: ObjectIdentifier(image), visible: visible)
        }
        // A stack started since: the paint shows, its picture asked for
        // again if the stack ends without a result (`fitPictures`).
        let wanted = wantsPictures(of: shown)
        if !wanted, painted != nil { appLog.debug("paint's picture landed while a stack runs: dropped") }
        let picture = DisplayPicture(wanted ? painted?.picture : nil)
        setResult(shown.showing(image, picture: picture, renderID: id, canvas: canvas))
    }

    /// A leave that waited ended: Retouch, if it waited on it, is left and
    /// the tab chosen meanwhile opens; the photo shows the paint's display,
    /// or as stacked. Late, a present's answer brings it.
    private func paintLeft(_ id: String, _ left: PaintObserverBridge.Left) {
        var waited = false
        var next: WorkspaceTab?
        if case .leaving(let then, _)? = paint.stage, paint.renderID == id {
            (waited, next) = (true, then)
            stopPainting()
        }
        switch left {
        case .painted(let image, let picture): paintPresented(id, (image, picture))
        case .asStacked: paintPresented(id, nil)
        case .late: appLog.debug("paint's picture is late: shown when it comes")
        }
        if waited { selectTab(next) }
    }

    /// Retouch can open on the render shown, in the engine's rules
    /// (`enabled`).
    var canPaint: Bool { enabled.edit }

    /// Retouch the result, from the frame selected if it is one of its
    /// frames, on its picture until the tiles come. The view's comparison
    /// and its loads go, and it shows what Retouch was left showing
    /// (`PaintModel.open`); no preview is asked for (`needsSourcePreview`).
    /// Leaving shows the result alone.
    func startPainting() {
        guard canPaint, let result else { return }
        stopAdjusting()
        let standIn = result.levelDisplay
            ?? levelLoad.shown.flatMap { $0.display === result.display ? $0.base : nil }
            ?? result.display
        paint.open(
            result.stack, renderID: result.renderID, frame: selectedFile, standIn: standIn,
            lease: result.lease)
        guard paint.active else { return }
        // Retouch opens where the viewer was zoomed on this render.
        if let display = result.display, let zoom = viewerZoom, zoom.image == ObjectIdentifier(display) {
            paint.zoom = visible(zoom.visible, of: result.canvas, on: levelCanvas(of: result))
        }
    }

    /// Back to the result, with its paint (`PaintModel.leave`). `waiting`
    /// (Done, a tab): after changes since the open, Retouch stays until the
    /// paint's display comes (`paintLeft`), then `next` opens. Else, and for
    /// anything else (another render, stack or screen), at once. Whether it
    /// waits.
    @discardableResult
    func stopPainting(waiting: Bool = false, then next: WorkspaceTab? = nil) -> Bool {
        guard paint.active else { return false }
        let zoom = paint.zoom
        // The paint as the canvas showed it, so the result never shows
        // without it; its whole picture follows.
        let left = paint.leave(waiting: waiting, then: next)
        guard case .left(let painted, let presenting) = left else { return true }
        paint.finish()
        guard let result else { return false }
        let id = result.renderID
        // Nothing painted or nothing to show it from: the result as stacked,
        // then its paint if any. Its picture is remade (`fitPictures`)
        // unless its paint comes first. The canvas isn't straightened.
        let display = painted ?? result.plainDisplay
        let level = levelCanvas(of: result)
        let canvas = painted == nil ? result.plainCanvas : level
        viewerZoom = zoom.flatMap { zoomed in
            display.map {
                ViewerZoom(image: ObjectIdentifier($0), visible: visible(zoomed, of: level, on: canvas))
            }
        }
        // The paint's picture is on its way (`paintPresented`), so
        // `fitPictures` doesn't ask.
        let picture: DisplayPicture = presenting ? .painting : .none
        setResult(result.showing(display, picture: picture, renderID: id, canvas: canvas))
        // The result alone shows the selected frame while held: its preview.
        requestSourcePreview()
        return false
    }
}
