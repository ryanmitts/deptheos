import CoreGraphics
import Foundation
@preconcurrency import DeptheosEngine

private let stateLog = AppLog(category: "state")

/// Adjust on the result shown (ADR-153, ADR-171): the engine's session
/// draws, `AdjustModel` shows what it says, and each settled picture
/// becomes the result's display.
extension AppModel {
    func startAdjust(_ engine: Engine) {
        adjust.app = self
        adjust.onSettled = { [weak self] id, image, picture in
            guard let self, let shown = result, shown.renderID == id else { return }
            let canvas = DisplayCanvas(picture) ?? shown.canvas
            // The same render, drawn again, keeps its zoom.
            if let replaced = shown.display, let zoom = viewerZoom, zoom.image == ObjectIdentifier(replaced) {
                let visible = visible(zoom.visible, of: shown.canvas, on: canvas)
                viewerZoom = ViewerZoom(image: ObjectIdentifier(image), visible: visible)
            }
            setResult(shown.showing(image, picture: .made(picture), renderID: id, canvas: canvas))
        }
        adjust.onClosed = { [weak self] id, redraw in
            guard let self, let shown = result, shown.renderID == id else { return }
            // Its pictures come under the reframe they were made with: one
            // changed, or a screen behind its saved value, is read again.
            let saved = shown.stack.reframe()
            let reframed = adjust.lastReframe.map { $0 != saved } ?? false
            guard redraw || reframed else { return }
            // The Retouch tab chosen before this landed opened Retouch on
            // the render as it was read: it opens again once read again.
            let reopen = paint.renderID == id
            guard viewing || reopen else { return }
            stateLog.debug("adjust: closed, the render read again (redraw \(redraw ? "yes" : "no", privacy: .public), reframed \(reframed ? "yes" : "no", privacy: .public), Retouch reopened \(reopen ? "yes" : "no", privacy: .public))")
            if reopen { stopPainting() }
            Task {
                let before = self.viewGeneration
                await self.showResult(of: id)
                // Only while nothing else was asked for meanwhile.
                guard reopen, self.viewGeneration == before + 1, self.viewing, self.tab == .view,
                      self.result?.renderID == id
                else { return }
                self.startPainting()
            }
        }
        adjust.onRewritten = { [weak self] id in self?.history.thumbnailRewritten(id) }
        adjust.onNotice = { [weak self] text in self?.showBriefNotice(text) }
        adjust.start(engine)
    }

    /// Adjust can open on the render shown, in the engine's rules
    /// (`enabled`).
    var canAdjust: Bool { enabled.edit }

    /// Adjust the result: the view becomes Adjust's (the result alone).
    func startAdjusting() {
        guard canAdjust, let result else {
            stateLog.debug("adjust: not opened: \(self.result == nil ? "no result" : "busy", privacy: .public)")
            return
        }
        stopPainting()
        adjust.open(result.stack, renderID: result.renderID)
        guard adjusting else { return }
        view(.adjust(on: true))
    }

    /// Back to the result, its adjustments written.
    func stopAdjusting() {
        guard adjusting else { return }
        adjust.close()
        view(.adjust(on: false))
    }

    /// Retouch or Adjust left: another render, another stack, a delete.
    func leaveMode() {
        stopPainting()
        stopAdjusting()
    }
}

extension AppModel {
    var adjustTitle: LocalizedStringResource {
        let number = history.renders.first { $0.id == adjust.renderID }?.number
        return number.map {
            LocalizedStringResource(
                "Adjusting #\($0)",
                comment: "The title in Adjust. The placeholder is the number of the render being adjusted.")
        } ?? LocalizedStringResource("Adjusting", comment: "The title in Adjust, when the render's number isn't known.")
    }

    /// Copy Adjustments: the render shown's, after its queued writes.
    func copyAdjustments() async {
        guard let engine, let id = adjust.renderID ?? result?.renderID else { return }
        do {
            copiedAdjustments = try await engine.renderAdjustments(renderId: id)
        } catch {
            report(error)
        }
    }

    /// Paste Adjustments: onto the render adjusted, or the one shown,
    /// its crop and process version kept. Never canceled; shown again only
    /// while it is still the render shown.
    func pasteAdjustments() {
        guard let copied = copiedAdjustments else { return }
        if adjusting {
            adjust.paste(copied)
            return
        }
        guard let engine, let id = result?.renderID else { return }
        let generation = viewGeneration
        Task {
            do {
                try await engine.pasteAdjustments(renderId: id, copied: copied)
                history.thumbnailRewritten(id)
                guard viewGeneration == generation, viewing, result?.renderID == id else { return }
                await showResult(of: id)
            } catch {
                report(error)
            }
        }
    }
}

extension AppModel {
    /// The reframe the result's pictures show under: Adjust's as it moves,
    /// else the one they came with.
    var shownReframe: Reframe? {
        adjust.value?.reframe() ?? result?.stack.reframe()
    }

    /// The result's display as its pane draws it: the crop alone where the
    /// view shows the result reframed, the whole canvas in the crop tool,
    /// uncropped elsewhere (ADR-171).
    var resultPicture: PanePicture? {
        result?.displayPane.map(laidOut)
    }

    /// `picture`, a turned and flipped picture of the result shown of any
    /// angle, where it lies in the result's pane or the crop tool. One
    /// drawn under another turn shows whole until the next lands.
    func laidOut(_ picture: PanePicture) -> PanePicture {
        guard let result, let pane = layoutPane, let framing = framing(of: result, in: pane),
              framing.size(at: picture.angle) == picture.size
        else { return picture }
        var laid = picture
        laid.layout = PaneLayout(
            framing, canvas: pane == .crop ? result.canvas.angle : nil, of: picture.angle)
        return laid
    }

    /// The pane the result is laid out for: the result's where it shows
    /// straightened alone, until a compare has it unstraightened.
    private var layoutPane: Pane? {
        switch resultPane {
        case .result, .crop: resultPane
        case .uncropped, .retouch, .stored: result.flatMap { $0.canvas.angle == 0 ? nil : .result }
        }
    }

    /// How `pane` shows `result` under the value now, whatever angle its
    /// pictures were drawn at.
    private func framing(of result: ShownResult, in pane: Pane) -> PaneFraming? {
        guard let reframe = shownReframe else { return nil }
        let stored = result.stack.storedSize
        let framing = PaneFraming(width: stored.width, height: stored.height, reframe: reframe, pane: pane)
        return adjust.status.map { framing.pinned(pin: $0.pin) } ?? framing
    }

    /// The canvas of `result` unstraightened: Retouch's.
    func levelCanvas(of result: ShownResult) -> DisplayCanvas {
        guard result.canvas.angle != 0, let framing = framing(of: result, in: .result) else { return result.canvas }
        return DisplayCanvas(size: framing.size(at: 0))
    }

    /// `fractions` of the canvas `from` as fractions of `to`, with the same
    /// point of the result in the middle.
    func visible(_ fractions: CGRect, of from: DisplayCanvas, on to: DisplayCanvas) -> CGRect {
        guard from.angle != to.angle, let result, let framing = framing(of: result, in: .result) else { return fractions }
        let center = PicturePoint(x: fractions.midX * from.size.width, y: fractions.midY * from.size.height)
        let same = framing.samePoint(from: from.angle, to: to.angle, p: center)
        let width = fractions.width * from.size.width / to.size.width
        let height = fractions.height * from.size.height / to.size.height
        return CGRect(
            x: same.x / to.size.width - width / 2, y: same.y / to.size.height - height / 2,
            width: width, height: height)
    }
}

extension AppModel {
    /// The result beside what it is compared with: the display, or
    /// unstraightened once that is made (`levelLoad`).
    var comparedResult: PanePicture? {
        guard let result else { return nil }
        guard result.canvas.angle != 0 else { return result.displayPane }
        return levelLoad.shown.flatMap { $0.display === result.display ? $0.pane : nil }
    }

    /// Make the unstraightened result while a compare shows a straightened
    /// one, again if its display changed or its picture was let go of. One
    /// that couldn't be made isn't asked for again.
    func fitLevelResult(background: Bool) {
        guard let result, result.canvas.angle != 0, let display = result.display, viewState.compare != nil else {
            return setLevelLoad(.none)
        }
        guard !background, wantsPictures(of: result) else {
            let held = levelLoad.abandoned.map { $0.picture == nil ? $0 : $0.flat }
            return setLevelLoad(held)
        }
        switch levelLoad {
        case .loading(let request, _) where request.display === display: return
        case .failed(let request) where request.display === display: return
        case .loaded(let level) where level.display === display && level.picture != nil: return
        case .none, .loading, .loaded, .failed: break
        }
        let request = LevelRequest(ticket: levelLoads.ticket(), display: display)
        setLevelLoad(levelLoad.asking(request) { $0.display === display })
        let stack = result.stack
        levelLoads.load(
            request,
            latest: { [weak self] in self?.levelLoad },
            set: { [weak self] in self?.setLevelLoad($0) },
            make: {
                let made = try await Request().load {
                    try await stack.picture(request: $0, of: .comparedResult, baseSide: Self.displaySide)
                }
                guard let made, let flat = made.base, let size = PanePicture.size(of: made.picture) else { return nil }
                let base = try await Blocking.run { flat.makeCGImage().map(Self.preparedForDisplay) }
                return base.map {
                    LevelResult(request: request.ticket, display: display, base: $0, picture: made.picture, size: size)
                }
            })
    }

    /// The one place `levelLoad` changes, logged.
    private func setLevelLoad(_ load: Latest<LevelRequest, LevelResult>) {
        if case .none = levelLoad, case .none = load { return }
        let (old, new) = (levelLoad.logName, load.logName)
        levelLoad = load
        if old != new { stateLog.debug("level result: \(old, privacy: .public) → \(new, privacy: .public)") }
    }
}

extension Tool {
    /// The crop tool is up.
    var isCrop: Bool { if case .crop = self { true } else { false } }
}

extension AppModel {
    /// Crop opened on the value now: its shape the reframe's own
    /// (`cropAspectOpening`), the reframe kept for Esc to put back.
    func openCrop() {
        guard let reframe = adjust.value?.reframe() else { return }
        view(.tool(tool: .crop(aspect: cropAspectOpening(reframe: reframe), opened: reframe)))
    }
}
