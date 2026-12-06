import CoreGraphics
import Foundation
import Observation
@preconcurrency import DeptheosEngine

/// Each lifecycle transition, one line.
private let stateLog = AppLog(category: "state")

/// A picture over the settled one, and the shown pixels it covers.
struct AdjustOverlay {
    nonisolated enum Shows {
        /// A drag's preview, or the view on screen as it settles.
        case preview
        /// The clipping overlay's marks, clear but where the picture clips.
        case marks
    }

    let shows: Shows
    let image: CGImage
    /// In the pixels of the canvas it was drawn on: turned and flipped,
    /// uncropped.
    let covers: CGRect
    /// That canvas's angle, whatever the value's is now.
    let angle: Double
}

/// What one row of sliders changes: a slider, or the crop tool's angle,
/// which no Copy, Paste or Reset All takes.
enum AdjustControl {
    case slider(AdjustSliderInfo)
    case angle(AdjustAngleInfo)

    var label: String {
        switch self {
        case .slider(let info): info.label
        case .angle(let info): info.label
        }
    }

    var help: String {
        switch self {
        case .slider(let info): info.help
        case .angle(let info): info.help
        }
    }

    var range: ClosedRange<Double> {
        switch self {
        case .slider(let info): info.min...info.max
        case .angle(let info): info.min...info.max
        }
    }

    var step: Double {
        switch self {
        case .slider(let info): info.step
        case .angle(let info): info.step
        }
    }

    var neutral: Double {
        switch self {
        case .slider(let info): info.defaultValue
        case .angle: 0
        }
    }

    var identifier: String {
        switch self {
        case .slider(let info): "adjust-slider-\(String(describing: info.slider))"
        case .angle: "adjust-slider-angle"
        }
    }

    func current(in value: AdjustValue) -> Double {
        switch self {
        case .slider(let info): value.get(slider: info.slider)
        case .angle: value.angle()
        }
    }

    func text(in value: AdjustValue) -> String {
        switch self {
        case .slider(let info): value.text(slider: info.slider)
        case .angle: value.angleText(value: value.angle())
        }
    }

    /// `number`'s place on the track, 0 to 1.
    func position(of number: Double, in value: AdjustValue) -> Double {
        switch self {
        case .slider(let info): value.position(slider: info.slider, value: number)
        case .angle: adjustAnglePosition(value: number)
        }
    }

    func number(at position: Double, in value: AdjustValue) -> Double {
        switch self {
        case .slider(let info): value.valueAt(slider: info.slider, p: position)
        case .angle: adjustAngleAt(p: position)
        }
    }

    func parse(_ text: String, in value: AdjustValue) -> Double? {
        switch self {
        case .slider(let info): value.parse(slider: info.slider, text: text)
        case .angle: adjustAngleParse(text: text)
        }
    }

    func isDefault(in value: AdjustValue) -> Bool {
        switch self {
        case .slider(let info): value.isDefault(slider: info.slider)
        case .angle: value.angle() == 0
        }
    }

    func isInert(in value: AdjustValue) -> Bool {
        switch self {
        case .slider(let info): value.isInert(slider: info.slider)
        case .angle: false
        }
    }
}

/// Before, asked under a turn and flip.
struct BeforeAsked: LoadRequest {
    let ticket: Ticket
    let turn: Turn
    let flip: Flip
}

/// Before drawn: the render as stored with its paint, turned and flipped.
struct BeforeMade: LoadMade {
    let request: Ticket
    let picture: PanePicture
    let turn: Turn
    let flip: Flip
}

/// Adjust: the sliders and the reframe on a render, as on the desktop. The
/// engine's session (`AdjustSession`, ADR-153) holds the value, its undo,
/// the drawing and the writes; this shows what it says and sends it each
/// change. No adjust logic is here.
@Observable
final class AdjustModel {
    /// Adjust on one render: `AppModel.mode`'s adjusting case
    /// (`RenderMode`), entered by `open` and left by `close`; inside it only
    /// `AdjustModel`'s methods change anything, through `whileOpen`
    /// (ADR-153, ADR-171).
    ///
    /// Lifecycle: the case's own data. The session's status (opening,
    /// ready, away or failed) and picture are the engine's, read as it
    /// tells; Before is a `Latest`:
    ///
    ///     before: none ──Before first held──▶ loading ──drawn──▶ loaded
    ///             loaded ──a turn or flip──▶ loading
    ///             any ──away, or a critical shed──▶ none
    ///     overlay: none or marks ──a tick, or the view on screen──▶ preview ──settled──▶ marks, or none
    ///              none ◀──the clipping overlay off or on──▶ marks
    ///              any ──the engine drops what is marked, away or a critical shed──▶ none
    struct Open {
        let renderID: String
        let result: StackResult
        /// The reframe the viewer's pictures came under as Adjust opened.
        let opened: Reframe
        var status: AdjustStatus?
        var panel: AdjustPanel?
        var overlay: AdjustOverlay?
        var histogram: AdjustHistogram?
        var before = Latest<BeforeAsked, BeforeMade>.none
    }

    /// Whose mode holds Adjust's `Open`: set once at launch.
    @ObservationIgnored weak var app: AppModel?
    @ObservationIgnored private var session: AdjustSession?
    @ObservationIgnored private let beforeLoad = LatestLoad(name: "adjust before")
    /// The last view told, so a scroll that moves nothing tells nothing.
    @ObservationIgnored private var toldView: (zoom: Float, visible: PictureRegion, angle: Double)?
    /// Renders whose thumbnail rewrite hasn't landed: asked again once
    /// back in front (a rewrite in the background is refused).
    @ObservationIgnored private var unrewritten: Set<String> = []
    /// Rewrites asked by `back` that haven't answered, so another `back`
    /// doesn't ask them twice.
    @ObservationIgnored private var rewriting: Set<String> = []
    /// The reframe Adjust last showed, kept past its close, for the viewer
    /// to tell whether its pictures still match.
    @ObservationIgnored private(set) var lastReframe: Reframe?

    /// The settled picture of `id`, its image and picture.
    var onSettled: ((String, CGImage, Picture) -> Void)?
    /// Adjust left `id`; `redraw`: what is on screen isn't its saved value.
    var onClosed: ((String, Bool) -> Void)?
    var onRewritten: ((String) -> Void)?
    var onNotice: ((UserText) -> Void)?

    private var adjusting: Open? {
        if case .adjusting(let open)? = app?.mode { open } else { nil }
    }

    var renderID: String? { adjusting?.renderID }
    var status: AdjustStatus? { adjusting?.status }
    var panel: AdjustPanel? { adjusting?.panel }
    var histogram: AdjustHistogram? { adjusting?.histogram }
    /// What is drawn over the settled picture: a preview while the view
    /// shows one (`previewing`), else the clipping overlay's marks.
    func overlay(previewing: Bool) -> AdjustOverlay? {
        adjusting?.overlay.flatMap { ($0.shows == .preview) == previewing ? $0 : nil }
    }

    /// The clipping overlay is on.
    var clippingShown: Bool { adjusting?.status?.clippingShown == true }
    var before: PanePicture? { adjusting?.before.shown?.picture }
    var value: AdjustValue? { adjusting?.status?.value }

    private func whileOpen(_ change: (inout Open) -> Void) {
        app?.whileAdjusting(change)
    }

    /// The session, its updates read on the main actor in order
    /// (`AdjustObserverBridge.reports`).
    func start(_ engine: Engine) {
        guard session == nil else { return }
        let observer = AdjustObserverBridge()
        Task { [weak self] in
            for await report in observer.reports {
                guard let self else { return }
                self.take(report)
            }
        }
        session = engine.adjustSession(observer: observer, displaySide: AppModel.displaySide)
        Task { [weak self] in
            for await _ in NotificationCenter.default.notifications(named: ProcessInfo.thermalStateDidChangeNotification) {
                self?.thermalChanged()
            }
        }
        thermalChanged()
    }

    private func take(_ report: AdjustObserverBridge.Report) {
        switch report {
        case .state:
            refresh()
        case .preview(let overlay, let histogram):
            guard adjusting != nil else { return }
            whileOpen {
                $0.overlay = overlay
                $0.histogram = histogram
            }
            app?.view(.previewed)
        case .settled(let id, let image, let picture, let histogram, let marks):
            guard adjusting?.renderID == id else { return }
            whileOpen {
                $0.histogram = histogram
                $0.overlay = marks
            }
            if let image { onSettled?(id, image, picture) }
            app?.view(.settled)
        case .marked(let marks):
            // A preview over the settled picture stays.
            guard let open = adjusting, open.overlay?.shows != .preview else { return }
            whileOpen { $0.overlay = marks }
        case .dropMarked:
            dropOverlay()
        case .counted(let id, let histogram):
            guard adjusting?.renderID == id else { return }
            whileOpen { $0.histogram = histogram }
        case .closed(let id, let redraw):
            onClosed?(id, redraw)
        case .rewritten(let id):
            unrewritten.remove(id)
            onRewritten?(id)
        case .notice(let message):
            onNotice?(.verbatim(message))
        }
    }

    /// The session's status, a Before that is held drawn again on a turn or
    /// flip.
    private func refresh() {
        guard let session, let open = adjusting else { return }
        let status = session.status()
        if let status, status.renderId != open.renderID { return }
        whileOpen {
            $0.status = status
            if $0.panel == nil { $0.panel = session.panel() }
        }
        if let status { lastReframe = status.value.reframe() }
        if case .failed(let message) = status?.phase {
            stateLog.debug("adjust: failed: \(message, privacy: .public)")
        }
        askBefore()
    }

    // MARK: Open and close

    /// Adjust render `renderID` of `result`, its pictures handed over under
    /// `reframe`. Another mode must be closed first.
    func open(_ result: StackResult, renderID: String) {
        guard let session, let app, app.viewing else {
            stateLog.debug("adjust: not opened: \(self.session == nil ? "no session" : "another mode", privacy: .public)")
            return
        }
        do {
            try session.open(result: result, renderId: renderID)
        } catch {
            stateLog.info("adjust: open refused: \(error.localizedDescription, privacy: .public)")
            app.report(error)
            return
        }
        toldView = nil
        lastReframe = nil
        app.setMode(.adjusting(Open(renderID: renderID, result: result, opened: result.reframe())))
        refresh()
    }

    /// Leave Adjust, a change in progress committed: the mode goes at once,
    /// `onClosed` once its write is in.
    func close() {
        guard let open = adjusting else { return }
        // Changed: its thumbnail is drawn again, asked again if refused.
        if (open.status?.undo ?? 0) > 0 { unrewritten.insert(open.renderID) }
        session?.leave()
        app?.setMode(.viewing)
    }

    // MARK: Changes

    func set(_ slider: Slider, to value: Double) { session?.setSlider(slider: slider, value: value) }
    func setReframe(_ reframe: Reframe) { session?.setReframe(reframe: reframe) }
    func set(_ control: AdjustControl, to number: Double) {
        switch control {
        case .slider(let info): set(info.slider, to: number)
        // From the crop as the change began, the engine's.
        case .angle: session?.straighten(angle: number)
        }
    }
    /// `text` typed as `control`'s value on render `id`, as one change.
    /// Nothing changes if it isn't a number or another render is open.
    func type(_ text: String, for control: AdjustControl, on id: String) {
        guard renderID == id, let value, let typed = control.parse(text, in: value) else { return }
        set(control, to: typed)
        commit()
    }
    /// The change ends: written and undoable if the value moved.
    func commit() { session?.commit() }
    func undo() { session?.undo() }
    func redo() { session?.redo() }
    func reset(_ control: AdjustControl) {
        switch control {
        case .slider(let info): session?.reset(slider: info.slider)
        case .angle:
            set(control, to: control.neutral)
            commit()
        }
    }
    func resetAll() { session?.resetAll() }
    func paste(_ copied: AdjustValue) { session?.paste(copied: copied) }
    func retry() { session?.retry() }
    /// The clipping overlay on or off.
    func toggleClipping() { session?.toggleClipping() }

    /// White balance from stored pixel `pixel`, at its center.
    func eyedrop(at pixel: PicturePixel) {
        session?.eyedrop(x: Double(pixel.x) + 0.5, y: Double(pixel.y) + 0.5)
    }

    /// The viewer's zoom (screen pixels per shown pixel) over `visible`, in
    /// the pixels of the shown picture, drawn at `angle`.
    func viewChanged(zoom: CGFloat, visible: CGRect, angle: Double) {
        guard let session, let open = adjusting, let status = open.status else { return }
        let size = open.result.storedSize
        let framing = PaneFraming(
            width: size.width, height: size.height, reframe: status.value.reframe(), pane: .crop)
        guard
            let region = framing.visibleOn(
                angle: angle, from: PicturePoint(x: Double(visible.minX), y: Double(visible.minY)),
                to: PicturePoint(x: Double(visible.maxX), y: Double(visible.maxY)))
        else { return }
        let told = (zoom: Float(zoom), visible: region, angle: angle)
        if let last = toldView, last.visible == region, last.angle == angle, abs(last.zoom - told.zoom) < 0.001 {
            return
        }
        toldView = told
        session.view(zoom: told.zoom, visible: region, angle: angle)
    }

    /// Before is held up (`AppModel.setView`): drawn if it isn't.
    func beforeHeld() { askBefore() }

    /// Before drawn once it is first held, then on each turn or flip; let
    /// go of (`dropBefore`), not until held again.
    private func askBefore() {
        guard let open = adjusting, let value = open.status?.value else { return }
        if case .none = open.before, app?.adjustView?.before != true { return }
        let reframe = value.reframe()
        let current = open.before.asked ?? open.before.shown.map {
            BeforeAsked(ticket: $0.request, turn: $0.turn, flip: $0.flip)
        }
        if let current, current.turn == reframe.turn, current.flip == reframe.flip { return }
        guard let session else { return }
        let request = BeforeAsked(ticket: beforeLoad.ticket(), turn: reframe.turn, flip: reframe.flip)
        let (result, id) = (open.result, open.renderID)
        let asked = Reframe(angle: 0, crop: nil, flip: reframe.flip, turn: reframe.turn)
        whileOpen { $0.before = $0.before.asking(request, keeping: { _ in false }) }
        stateLog.debug("adjust: Before asked \(request.ticket.number)")
        beforeLoad.load(
            request,
            latest: { [weak self] in
                guard let open = self?.adjusting, open.renderID == id else { return nil }
                return open.before
            },
            set: { [weak self] state in self?.whileOpen { $0.before = state } },
            make: {
                let pictured = try await Request().load {
                    try await session.before(
                        request: $0, result: result, renderId: id, reframe: asked, baseSide: AppModel.displaySide)
                }
                guard let pictured, let base = pictured.base else { return nil }
                let image = try await Blocking.run { base.makeCGImage().map(AppModel.preparedForDisplay) }
                guard let image else { return nil }
                return BeforeMade(
                    request: request.ticket, picture: PanePicture(image, picture: pictured.picture),
                    turn: request.turn, flip: request.flip)
            })
    }

    // MARK: Leaving and coming back

    /// To the background: a drag ends and keeps its write; the GPU copies
    /// and what is over the photo go until `back`, Before until held.
    func away() {
        session?.away()
        dropOverlay()
        dropBefore()
    }

    /// In front again: the copies are made again, and thumbnails the
    /// background refused are drawn again.
    func back(_ engine: Engine?) {
        session?.back()
        guard let engine else { return }
        for id in unrewritten where rewriting.insert(id).inserted {
            Task { [weak self] in
                let rewritten = (try? await engine.rewriteThumbnail(renderId: id)) == true
                self?.rewriting.remove(id)
                guard rewritten else { return }
                self?.unrewritten.remove(id)
                self?.onRewritten?(id)
            }
        }
    }

    /// A critical shed drops what is over the photo and Before too.
    func shed(_ level: MemoryShed) {
        session?.shed(level: level)
        if level == .critical {
            dropOverlay()
            dropBefore()
        }
    }

    /// Before's full-size picture freed; the next hold draws it again.
    private func dropBefore() {
        guard let open = adjusting else { return }
        if case .none = open.before { return }
        stateLog.debug("adjust: Before \(open.before.logName, privacy: .public) -> none")
        whileOpen { $0.before = .none }
    }

    /// The overlay's pixels freed; the settled picture shows under it. The
    /// engine makes the marks again once back.
    private func dropOverlay() {
        guard adjusting?.overlay != nil else { return }
        stateLog.debug("adjust: overlay shown -> none")
        whileOpen { $0.overlay = nil }
        app?.view(.settled)
    }

    /// The render's stored pixels changed (its paint): drawn again.
    func storedChanged() { session?.storedChanged() }

    /// Serious or critical: a drag's ticks at fit draw smaller.
    private func thermalChanged() {
        let state = ProcessInfo.processInfo.thermalState
        session?.setHot(hot: state == .serious || state == .critical)
    }
}

extension StackResult {
    /// The stored picture's size, before any turn.
    var storedSize: (width: UInt32, height: UInt32) { (width(), height()) }
}

/// The session's updates, off the main actor, each into one stream read on
/// it in order. A preview's image is made here, reading the engine's pixels
/// in place (ADR-139).
nonisolated final class AdjustObserverBridge: AdjustObserver, @unchecked Sendable {
    enum Report: @unchecked Sendable {
        /// Only that it changed: the model reads the status then.
        case state
        case preview(AdjustOverlay, AdjustHistogram)
        /// `nil` image: one that can't be drawn.
        case settled(String, CGImage?, Picture, AdjustHistogram, AdjustOverlay?)
        case marked(AdjustOverlay?)
        case dropMarked
        case counted(String, AdjustHistogram)
        case closed(String, Bool)
        case rewritten(String)
        case notice(String)
    }

    let reports: AsyncStream<Report>
    private let continuation: AsyncStream<Report>.Continuation

    init() {
        (reports, continuation) = AsyncStream.makeStream(of: Report.self, bufferingPolicy: .unbounded)
    }

    func stateChanged() { continuation.yield(.state) }

    func previewed(preview: AdjustPreview, histogram: AdjustHistogram) {
        overlay(preview, histogram)
    }

    func onScreen(preview: AdjustPreview, histogram: AdjustHistogram) {
        overlay(preview, histogram)
    }

    private func overlay(_ preview: AdjustPreview, _ histogram: AdjustHistogram) {
        guard let overlay = made(preview, .preview) else { return }
        continuation.yield(.preview(overlay, histogram))
    }

    private func made(_ preview: AdjustPreview, _ shows: AdjustOverlay.Shows) -> AdjustOverlay? {
        guard let image = preview.makeCGImage(clear: shows == .marks) else { return nil }
        let c = preview.covers()
        let covers = CGRect(x: Int(c.x), y: Int(c.y), width: Int(c.width), height: Int(c.height))
        return AdjustOverlay(shows: shows, image: image, covers: covers, angle: preview.angle())
    }

    func settled(
        renderId: String, image: DisplayImage, picture: Picture, histogram: AdjustHistogram, marks: AdjustPreview?
    ) {
        let display = image.makeCGImage().map(AppModel.preparedForDisplay)
        let over = marks.flatMap { made($0, .marks) }
        continuation.yield(.settled(renderId, display, picture, histogram, over))
    }

    func marked(marks: AdjustPreview?) {
        continuation.yield(.marked(marks.flatMap { made($0, .marks) }))
    }

    func dropMarked() { continuation.yield(.dropMarked) }

    func counted(renderId: String, histogram: AdjustHistogram) {
        continuation.yield(.counted(renderId, histogram))
    }

    func closed(renderId: String, redraw: Bool) { continuation.yield(.closed(renderId, redraw)) }
    func rewritten(renderId: String) { continuation.yield(.rewritten(renderId)) }
    func notice(message: String) { continuation.yield(.notice(message)) }
}
