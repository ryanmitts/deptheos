import SwiftUI
import UIKit
@preconcurrency import DeptheosEngine

private let stateLog = AppLog(category: "state")

/// The crop tool on the photo (ADR-171): the crop over the uncropped
/// picture as shown, dimmed outside, with its handles; past the picture,
/// at an angle, the backdrop rather than the canvas's black. Every drag is the
/// engine's (`CropFrame.drag`, or `CropFrame.rotated` outside the crop);
/// the app only draws its answer. `area` is on the value's own canvas.
struct CropTool {
    let frame: CropFrame
    let area: CropArea
    let aspect: CropAspect
    let guide: Guide
    /// A drag's reframe as it moves.
    let changed: (Reframe) -> Void
    /// The drag is over: one change.
    let ended: () -> Void
}

/// What a press in the crop tool holds: one of the crop's handles, or the
/// picture outside it, which a drag turns.
enum CropHold: Hashable {
    case handle(CropHandle)
    case picture
}

/// Drawn in the pixels of the canvas laid out, inside `windowView`.
final class CropMarkView: UIView {
    /// The canvas past the turned picture, drawn as the backdrop over the
    /// dimming, as past the canvas.
    private let empty = CAShapeLayer()
    private let dim = CAShapeLayer()
    private let border = CAShapeLayer()
    private let grid = CAShapeLayer()
    private let handles = CAShapeLayer()
    private var area: CropArea?
    /// The picture's corners, at an angle a tilted quadrilateral.
    private var corners: [CGPoint] = []
    private var guide = Guide.thirds
    /// What is dimmed around the crop.
    private var extent = CGRect.zero
    private var zoom: CGFloat = 1

    override init(frame: CGRect) {
        super.init(frame: frame)
        isUserInteractionEnabled = false
        empty.fillRule = .evenOdd
        empty.fillColor = UIColor(Color.viewer).cgColor
        dim.fillRule = .evenOdd
        dim.fillColor = UIColor.black.withAlphaComponent(0.55).cgColor
        border.fillColor = nil
        border.strokeColor = UIColor.white.withAlphaComponent(0.9).cgColor
        grid.fillColor = nil
        grid.strokeColor = UIColor.white.withAlphaComponent(0.35).cgColor
        handles.fillColor = nil
        handles.strokeColor = UIColor.white.cgColor
        for layer in [dim, empty, grid, border, handles] { self.layer.addSublayer(layer) }
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    /// `tool`'s canvas at `offset` on this one, `extent` dimmed around its
    /// crop.
    func show(_ tool: CropTool?, at offset: CGPoint, over extent: CGRect, zoom: CGFloat) {
        area = tool.map {
            CropArea(
                left: $0.area.left + offset.x, top: $0.area.top + offset.y,
                right: $0.area.right + offset.x, bottom: $0.area.bottom + offset.y)
        }
        corners = tool.map {
            $0.frame.pictureCorners().map { CGPoint(x: $0.x + offset.x, y: $0.y + offset.y) }
        } ?? []
        if let tool { guide = tool.guide }
        self.extent = extent
        self.zoom = max(zoom, 0.0001)
        isHidden = area == nil
        redraw()
    }

    private func redraw() {
        guard let area else { return }
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        defer { CATransaction.commit() }
        let rect = CGRect(x: area.left, y: area.top, width: area.right - area.left, height: area.bottom - area.top)
        let past = UIBezierPath(rect: extent)
        if let first = corners.first {
            let picture = UIBezierPath()
            picture.move(to: first)
            for corner in corners.dropFirst() { picture.addLine(to: corner) }
            picture.close()
            past.append(picture)
        }
        empty.path = past.cgPath
        let outside = UIBezierPath(rect: extent)
        outside.append(UIBezierPath(rect: rect))
        dim.path = outside.cgPath
        border.path = UIBezierPath(rect: rect).cgPath
        border.lineWidth = 1 / zoom
        let lines = UIBezierPath()
        for line in cropGuideLines(guide: guide, area: area) {
            lines.move(to: CGPoint(x: line.x0, y: line.y0))
            lines.addLine(to: CGPoint(x: line.x1, y: line.y1))
        }
        grid.path = lines.cgPath
        grid.lineWidth = 1 / zoom
        // An L at each corner and a bar at each side's middle, 18 points.
        let l = min(18 / zoom, rect.width / 3, rect.height / 3)
        let marks = UIBezierPath()
        for (corner, dx, dy) in [
            (CGPoint(x: rect.minX, y: rect.minY), 1.0, 1.0), (CGPoint(x: rect.maxX, y: rect.minY), -1.0, 1.0),
            (CGPoint(x: rect.maxX, y: rect.maxY), -1.0, -1.0), (CGPoint(x: rect.minX, y: rect.maxY), 1.0, -1.0),
        ] {
            marks.move(to: CGPoint(x: corner.x + dx * l, y: corner.y))
            marks.addLine(to: corner)
            marks.addLine(to: CGPoint(x: corner.x, y: corner.y + dy * l))
        }
        for (a, b) in [
            (CGPoint(x: rect.midX - l / 2, y: rect.minY), CGPoint(x: rect.midX + l / 2, y: rect.minY)),
            (CGPoint(x: rect.midX - l / 2, y: rect.maxY), CGPoint(x: rect.midX + l / 2, y: rect.maxY)),
            (CGPoint(x: rect.minX, y: rect.midY - l / 2), CGPoint(x: rect.minX, y: rect.midY + l / 2)),
            (CGPoint(x: rect.maxX, y: rect.midY - l / 2), CGPoint(x: rect.maxX, y: rect.midY + l / 2)),
        ] {
            marks.move(to: a)
            marks.addLine(to: b)
        }
        handles.path = marks.cgPath
        handles.lineWidth = 3 / zoom
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        redraw()
    }
}

/// One finger on a crop handle, or inside the crop, drags it, and outside
/// the crop turns the picture under it; two pan and zoom the photo.
final class CropDrag: NSObject, UIGestureRecognizerDelegate {
    /// Lifecycle: `idle`, `crop` or `turn`, changed only by `setDrag`: a
    /// press that moves holds a handle (`crop`) or the picture (`turn`),
    /// and letting go, a cancel or the tool closing ends it. Each holds
    /// what it started from, which a cancel puts back.
    ///
    ///     idle ──one finger moves, on a handle or in the crop──▶ crop
    ///     idle ──one finger moves, outside it──▶ turn
    ///     crop, turn ──let go, canceled, or the tool closed──▶ idle
    private enum Drag {
        case idle
        case crop(CropHandle, from: CropArea)
        /// The frame as it began, and where the finger was from the crop's
        /// center.
        case turn(CropFrame, from: PicturePoint)

        var name: String {
            switch self {
            case .idle: "idle"
            case .crop: "crop"
            case .turn: "turn"
            }
        }
    }

    let pan = UIPanGestureRecognizer()
    let hover = UIHoverGestureRecognizer()
    weak var view: ZoomingScrollView?
    var tool: CropTool?
    private var drag = Drag.idle
    var dragging: Bool {
        if case .idle = drag { false } else { true }
    }
    /// A handle's reach, in screen points.
    private static let reach: CGFloat = 28

    init(_ view: ZoomingScrollView) {
        self.view = view
        super.init()
        pan.maximumNumberOfTouches = 1
        pan.delegate = self
        pan.addTarget(self, action: #selector(panned))
        hover.addTarget(self, action: #selector(hovered))
        view.addGestureRecognizer(pan)
        view.addGestureRecognizer(hover)
        view.panGestureRecognizer.require(toFail: pan)
    }

    private func setDrag(_ new: Drag) {
        stateLog.debug("crop drag: \(self.drag.name, privacy: .public) → \(new.name, privacy: .public)")
        drag = new
    }

    /// `gesture`'s place on the value's canvas.
    private func point(of gesture: UIGestureRecognizer, in view: ZoomingScrollView) -> CGPoint {
        let (at, offset) = (gesture.location(in: view.windowView), view.cropOffset)
        return CGPoint(x: at.x - offset.x, y: at.y - offset.y)
    }

    private func hold(at point: CGPoint) -> CropHold? {
        guard let tool, let view else { return nil }
        let reach = Double(Self.reach / max(view.zoomScale, 0.0001))
        let handle = tool.frame.handleAt(area: tool.area, x: Double(point.x), y: Double(point.y), reach: reach)
        return handle.map(CropHold.handle) ?? .picture
    }

    /// `point` from the center of the crop drawn now.
    private func aroundCrop(_ point: CGPoint, _ tool: CropTool) -> PicturePoint {
        PicturePoint(
            x: Double(point.x) - (tool.area.left + tool.area.right) / 2,
            y: Double(point.y) - (tool.area.top + tool.area.bottom) / 2)
    }

    func gestureRecognizerShouldBegin(_ gesture: UIGestureRecognizer) -> Bool {
        gesture !== pan || tool != nil
    }

    @objc private func panned(_ pan: UIPanGestureRecognizer) {
        guard let view, let tool else { return }
        switch pan.state {
        case .began:
            let point = point(of: pan, in: view)
            switch hold(at: point) {
            case .handle(let handle): setDrag(.crop(handle, from: tool.area))
            case .picture: setDrag(.turn(tool.frame, from: aroundCrop(point, tool)))
            case nil: break
            }
        case .changed:
            move(tool, in: view)
        case .ended:
            move(tool, in: view)
            end()
        case .cancelled, .failed:
            switch drag {
            case .idle: return
            case .crop(_, let from): tool.changed(tool.frame.reframed(area: from))
            case .turn(let frame, _): tool.changed(frame.reframed(area: frame.area()))
            }
            end()
        default:
            break
        }
    }

    private func move(_ tool: CropTool, in view: ZoomingScrollView) {
        switch drag {
        case .idle:
            return
        case .crop(let handle, let from):
            let by = pan.translation(in: view.windowView)
            let area = tool.frame.drag(
                from: from, handle: handle, dx: Double(by.x), dy: Double(by.y), aspect: tool.aspect)
            tool.changed(tool.frame.reframed(area: area))
        case .turn(let frame, let from):
            let to = aroundCrop(point(of: pan, in: view), tool)
            if let turned = frame.rotated(from: from, to: to) { tool.changed(turned) }
        }
    }

    /// The drag going on, if any, ends where it is, as one change; its
    /// later moves do nothing.
    func end() {
        guard dragging else { return }
        setDrag(.idle)
        tool?.ended()
    }

    /// With a pointer: the cursor says what a press would hold.
    @objc private func hovered(_ hover: UIHoverGestureRecognizer) {
        guard let view else { return }
        view.cropHover = hover.state == .ended ? nil : hold(at: point(of: hover, in: view))
    }
}
