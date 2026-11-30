import SwiftUI
import UIKit
@preconcurrency import DeptheosEngine

/// A picture in a scroll view, a point per full-size pixel (`imageSize`),
/// so 100% is a zoom scale of one over the screen scale: the viewer's panes
/// (`ZoomingScrollView`) and Retouch's canvas (`PaintScrollView`). It holds
/// the picture and its cover (whole or left of Split's divider), each tiled
/// at the zoom (`TiledPictureView`, ADR-164), keeps its zoom with the
/// others in `sync`, and tells a subclass where it settled
/// (`reportOwnZoom`).
class TiledZoomView: UIScrollView, UIScrollViewDelegate {
    /// What zooms: the part of the picture shown (`shownWindow`), clipping it.
    let windowView = UIView()
    /// A point per image pixel: touches in it are image coordinates. Inside
    /// `windowView`, placed so only the window shows.
    let pictureView = TiledPictureView()
    /// Whole or left of Split's divider: its own picture, stretched over
    /// the same full size, tiled the same.
    let coverView = TiledPictureView()
    private let splitMask = CALayer()
    /// A fraction of the width; `nil` when the cover, if any, is whole.
    private var split: CGFloat?
    /// In image pixels: the picture's size at zoom 1; zero before one.
    private(set) var imageSize = CGSize.zero
    /// In image pixels: the part shown and fitted, a render's crop (ADR-171)
    /// or the crop tool's canvas, which a picture of another angle's covers
    /// in part (`PaneLayout`), else the whole picture. The content size at
    /// zoom 1.
    private(set) var shownWindow = CGRect.zero
    private(set) weak var sync: ZoomSync?
    /// What the controls cover at the bottom past the safe area.
    private(set) var below = Below.row(0)
    /// Extra chrome depth past the safe area (e.g., Retouch's top bar or
    /// landscape side rails).
    private(set) var extraChromeInsets = UIEdgeInsets.zero
    /// True in photo-only mode (controls hidden): fit expands edge to edge.
    private(set) var controlsHidden = false
    private var lastLayoutBounds = CGSize.zero
    private var lastLayoutSafeArea = UIEdgeInsets.zero

    /// The clear-rect insets that fit frames inside: `safeAreaInsets` plus
    /// non-sheet chrome, or `.zero` when controls are hidden.
    var fitInsets: UIEdgeInsets {
        guard !controlsHidden else { return .zero }
        var insets = safeAreaInsets
        insets.top += extraChromeInsets.top
        insets.left += extraChromeInsets.left
        insets.bottom += extraChromeInsets.bottom
        insets.right += extraChromeInsets.right
        if case .row(let height) = below {
            insets.bottom += height
        }
        return insets
    }

    /// Full pan clearance when zoomed in (includes a low sheet's depth).
    var panMargins: UIEdgeInsets {
        var margins = safeAreaInsets
        margins.top += extraChromeInsets.top
        margins.left += extraChromeInsets.left
        margins.bottom += extraChromeInsets.bottom
        margins.right += extraChromeInsets.right
        switch below {
        case .row(let height): margins.bottom += height
        case .sheet(let depth): margins.bottom = max(margins.bottom, depth)
        }
        return margins
    }

    /// Update chrome insets and photo-only state. Call inside `context.animate`
    /// so fit-framing transitions smoothly with SwiftUI chrome animations.
    func updateChrome(
        below: Below, extraInsets: UIEdgeInsets = .zero, controlsHidden: Bool = false
    ) {
        guard below != self.below || extraInsets != extraChromeInsets || controlsHidden != self.controlsHidden
        else { return }
        self.below = below
        self.extraChromeInsets = extraInsets
        self.controlsHidden = controlsHidden
        guard imageSize != .zero, bounds.width > 0 else { return }
        keepZoomRange(fitting: shownWindow.size, fitInsets: fitInsets, panMargins: panMargins)
        updateSplitMask()
        updateTiles()
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        delegate = self
        showsVerticalScrollIndicator = false
        showsHorizontalScrollIndicator = false
        decelerationRate = .fast
        contentInsetAdjustmentBehavior = .never
        hideEdgeEffects()
        windowView.clipsToBounds = true
        addSubview(windowView)
        windowView.addSubview(pictureView)
        // Stretched over full size: magnified pixels stay sharp, reduced
        // ones smoothed.
        coverView.layer.magnificationFilter = .nearest
        coverView.layer.minificationFilter = .trilinear
        coverView.isHidden = true
        coverView.isUserInteractionEnabled = false
        coverView.layer.zPosition = 0.5
        splitMask.backgroundColor = UIColor.black.cgColor
        pictureView.addSubview(coverView)
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    /// Once.
    func join(_ sync: ZoomSync?) {
        guard let sync, self.sync !== sync else { return }
        self.sync = sync
        sync.add(self)
    }

    /// Lay out and fit at `size`, the cover over the same, showing
    /// `window` of it (the whole when `nil`).
    func layOut(at size: CGSize, window: CGRect? = nil) {
        let window = window ?? CGRect(origin: .zero, size: size)
        layOutZoomed(windowView, at: window.size)
        place(size, window: window)
        zoomToFit(window.size, fitInsets: fitInsets, panMargins: panMargins)
    }

    /// Show `window` of a picture of `size` where the window laid out is,
    /// the zoom as it is: one of the same size.
    func place(_ size: CGSize, window: CGRect) {
        imageSize = size
        shownWindow = window
        withoutAnimation {
            pictureView.frame = CGRect(origin: CGPoint(x: -window.minX, y: -window.minY), size: size)
            coverView.frame = CGRect(origin: .zero, size: size)
        }
    }

    /// Left of `split` (a fraction of the width) or whole; `nil` uncovers.
    func cover(with picture: PanePicture?, split: CGFloat?) {
        self.split = split
        withoutAnimation {
            coverView.frame = CGRect(origin: .zero, size: imageSize)
            coverView.isHidden = picture == nil
            coverView.layer.mask = split == nil ? nil : splitMask
        }
        coverView.show(base: picture?.base, source: picture?.source)
        updateSplitMask()
        updateTiles()
    }

    // MARK: For subclasses

    /// Take the zoom to show once there are bounds: each layout, after the
    /// zoom range is kept.
    func settleZoom() {}

    /// A pinch, or set: what follows it on screen.
    func zoomChanged() {}

    func reportOwnZoom() {}

    /// Another view's brush ring at `center` (fractions of the image),
    /// `radius` a fraction of its width; `nil` hides it.
    func showGhost(center: CGPoint?, radius: CGFloat) {}

    func peerSettled() {}

    // MARK: Zoom

    /// Sized, so it has a zoom to share.
    var hasImage: Bool { imageSize != .zero && bounds.width > 0 }

    /// Take `other`'s zoom relative to each one's fit: the same share of
    /// the image in view, at the same place. The images may differ in size
    /// (a frame and a cropped result, a preview), so scale and offset
    /// aren't copied.
    func follow(_ other: TiledZoomView) {
        let otherSize = other.shownWindow.size
        guard imageSize != .zero, otherSize != .zero, bounds.width > 0,
            other.bounds.width > 0, other.minimumZoomScale > 0
        else { return }
        let relative = other.zoomScale / other.fitZoomScale
        // Within this view's range: a smaller image's 100% is further in.
        let target = min(max(fitZoomScale * relative, minimumZoomScale), maximumZoomScale)
        if relative <= 1.0001 {
            // At fit or under it: centered, at the same share of fit.
            if abs(zoomScale - target) > 0.0001 { zoomScale = target }
            centerContent(fitInsets: fitInsets, panMargins: panMargins)
            contentOffset = CGPoint(x: -contentInset.left, y: -contentInset.top)
            return
        }
        if abs(zoomScale - target) > 0.0001 { zoomScale = target }
        // The image point at the other's center, as fractions of its image.
        let center = other.convert(CGPoint(x: other.bounds.midX, y: other.bounds.midY), to: other.windowView)
        let fx = center.x / otherSize.width
        let fy = center.y / otherSize.height
        let offset = CGPoint(
            x: fx * shownWindow.width * zoomScale - bounds.width / 2,
            y: fy * shownWindow.height * zoomScale - bounds.height / 2)
        let clamped = clampedOffset(offset)
        if abs(clamped.x - contentOffset.x) > 0.5 || abs(clamped.y - contentOffset.y) > 0.5 {
            contentOffset = clamped
        }
    }

    /// Kept inside the content and its insets, as a drag would.
    func clampedOffset(_ offset: CGPoint) -> CGPoint {
        CGPoint(
            x: min(max(offset.x, -contentInset.left), max(contentSize.width - bounds.width + contentInset.right, -contentInset.left)),
            y: min(max(offset.y, -contentInset.top), max(contentSize.height - bounds.height + contentInset.bottom, -contentInset.top)))
    }

    override func safeAreaInsetsDidChange() {
        super.safeAreaInsetsDidChange()
        if safeAreaInsets != lastLayoutSafeArea {
            lastLayoutSafeArea = safeAreaInsets
            keepZoomRange(fitting: shownWindow.size, fitInsets: fitInsets, panMargins: panMargins)
            updateSplitMask()
            updateTiles()
        }
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        if bounds.size != lastLayoutBounds || safeAreaInsets != lastLayoutSafeArea {
            lastLayoutBounds = bounds.size
            lastLayoutSafeArea = safeAreaInsets
            keepZoomRange(fitting: shownWindow.size, fitInsets: fitInsets, panMargins: panMargins)
        }
        settleZoom()
        updateSplitMask()
        updateTiles()
    }

    /// At the zoom's level: the picture's and the cover's.
    func updateTiles() {
        guard bounds.width > 0, imageSize != .zero else { return }
        let visible = convert(bounds, to: pictureView)
        let scale = zoomScale * screenPixelScale
        pictureView.update(visible: visible, scale: scale)
        // The cover lies over the whole of the picture, in its points.
        if !coverView.isHidden { coverView.update(visible: visible, scale: scale) }
    }

    /// In the picture's own coordinates.
    private func updateSplitMask() {
        guard let split, !coverView.isHidden else { return }
        let x = convert(CGPoint(x: contentOffset.x + bounds.width * split, y: 0), to: pictureView).x
        withoutAnimation {
            splitMask.frame = CGRect(x: 0, y: 0, width: min(max(x, 0), imageSize.width), height: imageSize.height)
        }
    }

    /// Told to the others in its sync too.
    private func reportZoom() {
        reportOwnZoom()
        sync?.settled(self)
    }

    func withoutAnimation(_ body: () -> Void) {
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        body()
        CATransaction.commit()
    }

    // MARK: UIScrollViewDelegate

    func viewForZooming(in scrollView: UIScrollView) -> UIView? { windowView }

    func scrollViewDidZoom(_ scrollView: UIScrollView) {
        centerContent(fitInsets: fitInsets, panMargins: panMargins)
        updateSplitMask()
        updateTiles()
        zoomChanged()
        sync?.moved(self)
    }

    func scrollViewDidScroll(_ scrollView: UIScrollView) {
        updateSplitMask()
        updateTiles()
        sync?.moved(self)
    }

    func scrollViewDidEndZooming(_ scrollView: UIScrollView, with view: UIView?, atScale scale: CGFloat) {
        reportZoom()
    }

    func scrollViewDidEndDragging(_ scrollView: UIScrollView, willDecelerate decelerate: Bool) {
        if !decelerate { reportZoom() }
    }

    func scrollViewDidEndDecelerating(_ scrollView: UIScrollView) {
        reportZoom()
    }
}

/// Zoom and position shared across Side by Side and Top and Bottom panes,
/// and Retouch's canvas and source; in Retouch the brush ring shows on the
/// source at the same image point.
final class ZoomSync {
    private var views: [WeakView] = []
    private var following = false

    private struct WeakView {
        weak var view: TiledZoomView?
    }

    func add(_ view: TiledZoomView) {
        views.removeAll { $0.view == nil || $0.view === view }
        views.append(WeakView(view: view))
    }

    private func others(than view: TiledZoomView) -> [TiledZoomView] {
        views.compactMap(\.view).filter { $0 !== view }
    }

    /// From the first other view with an image.
    func catchUp(_ view: TiledZoomView) {
        guard !following, let other = others(than: view).first(where: { $0.hasImage }) else { return }
        following = true
        defer { following = false }
        view.follow(other)
    }

    func moved(_ source: TiledZoomView) {
        guard !following else { return }
        following = true
        defer { following = false }
        for other in others(than: source) {
            other.follow(source)
        }
    }

    func settled(_ source: TiledZoomView) {
        for other in others(than: source) { other.peerSettled() }
    }

    /// `center` in fractions of the image, or `nil` when it went.
    func ghost(from source: TiledZoomView, center: CGPoint?, radius: CGFloat) {
        for other in others(than: source) { other.showGhost(center: center, radius: radius) }
    }
}

/// A picture in a scroll view (`PanePicture`): fits on open, on a size
/// change and on `fitRequest`; pinch or double-tap to zoom. With
/// `keepsFrame`, a new image of another size keeps a zoomed-in view's
/// relative zoom and place (a frame in the result's place, Flicker).
/// `onHold` reports a hold. With `split`, `overlay` covers left of it; with
/// `sync`, zoom follows the others. `below` is what the controls cover
/// at the bottom past the safe area (`ZoomToFit.swift`). A new view starts at `remembered` for the same
/// image and reports to `onZoom` as it settles.
struct ZoomableImage: UIViewRepresentable {
    let picture: PanePicture
    var keepsFrame = false
    var onHold: ((Bool) -> Void)?
    var overlay: PanePicture?
    var split: CGFloat?
    var fitRequest = 0
    var sync: ZoomSync?
    var below = Below.row(0)
    var extraChromeInsets = UIEdgeInsets.zero
    var controlsHidden = false
    var remembered: ViewerZoom?
    var onZoom: ((ViewerZoom?) -> Void)?
    /// At fractions of the picture: `true` when it did something, else the
    /// tap toggles the controls.
    var onImageTap: ((CGPoint) -> Bool)?
    /// Adjust's drag picture, or its clipping marks, over the part covered.
    var adjustOverlay: AdjustOverlay?
    /// As it changes: screen pixels per picture pixel, and the part of the
    /// picture in sight, in its pixels (Adjust's next preview).
    var onView: ((CGFloat, CGRect) -> Void)?
    /// Adjust's crop tool over the uncropped picture.
    var crop: CropTool?

    func makeUIView(context: Context) -> ZoomingScrollView {
        let view = ZoomingScrollView()
        view.pendingZoom = remembered
        return view
    }

    func updateUIView(_ view: ZoomingScrollView, context: Context) {
        context.animate {
            view.updateChrome(
                below: below, extraInsets: extraChromeInsets, controlsHidden: controlsHidden)
        }
        view.onZoom = onZoom
        view.onHold = onHold
        view.onTap = context.environment.viewerTap?.perform
        view.onImageTap = onImageTap
        view.onView = onView
        view.show(picture, keepingFrame: keepsFrame)
        view.showOverlay(adjustOverlay)
        view.showCrop(crop)
        // The overlay only with a divider to show it left of.
        view.cover(with: split == nil ? nil : overlay, split: split)
        view.requestFit(fitRequest)
        view.join(sync)
    }
}

/// The viewer's pane: a `TiledZoomView` with a hold, taps, and Retouch's
/// brush ring as the source's pane. The cover is the compare (or the result,
/// swapped), left of the divider.
final class ZoomingScrollView: TiledZoomView {
    /// Light over dark (Retouch's source).
    private let ghostDark = CAShapeLayer()
    private let ghostLight = CAShapeLayer()
    private var ghost: (center: CGPoint, radius: CGFloat)?
    private var fitRequest = 0
    /// Names the picture for the zoom kept in the model (`ViewerZoom`).
    private var shownImage: CGImage?
    private var shownSource: (any TileSource)?
    /// The picture's angle and layout, the crop tool's on the canvas laid
    /// out.
    private var shownAngle = 0.0
    private(set) var shownLayout: PaneLayout?
    /// Took its sync's zoom since its image was fitted (`catchUp`).
    private var caughtUp = false
    private let hold = UILongPressGestureRecognizer()
    private let tap = UITapGestureRecognizer()
    /// Taken once the image and view have sizes.
    var pendingZoom: ViewerZoom?
    /// `nil` at fit.
    var onZoom: ((ViewerZoom?) -> Void)?
    /// The controls over the photo hide or show.
    var onTap: (() -> Void)? {
        didSet { tap.isEnabled = onTap != nil || onImageTap != nil }
    }
    /// At fractions of the picture, asked first: `true` when it did
    /// something, else `onTap`.
    var onImageTap: ((CGPoint) -> Bool)? {
        didSet { tap.isEnabled = onTap != nil || onImageTap != nil }
    }
    var onHold: ((Bool) -> Void)? {
        didSet { hold.isEnabled = onHold != nil }
    }
    var onView: ((CGFloat, CGRect) -> Void)?
    /// Adjust's drag picture or clipping marks, over the tiles and the cover.
    private let overlayLayer = CALayer()
    /// Adjust's crop tool, over everything.
    private let cropMark = CropMarkView()
    private lazy var cropDrag = CropDrag(self)
    /// What a press would hold, for the pointer's cursor.
    var cropHover: CropHold? {
        didSet { if cropHover != oldValue { pointer.invalidate() } }
    }
    private lazy var pointer = UIPointerInteraction(delegate: self)

    override init(frame: CGRect) {
        super.init(frame: frame)
        // Stretched over full size: magnified pixels stay sharp, reduced
        // ones smoothed.
        pictureView.layer.magnificationFilter = .nearest
        pictureView.layer.minificationFilter = .trilinear
        overlayLayer.isHidden = true
        overlayLayer.zPosition = 0.75
        overlayLayer.magnificationFilter = .linear
        overlayLayer.minificationFilter = .trilinear
        pictureView.layer.addSublayer(overlayLayer)
        cropMark.isHidden = true
        cropMark.layer.zPosition = 2
        windowView.addSubview(cropMark)
        for (layer, color) in [(ghostDark, UIColor.black), (ghostLight, .white)] {
            layer.fillColor = nil
            layer.strokeColor = color.withAlphaComponent(0.6).cgColor
            layer.lineDashPattern = nil
            layer.isHidden = true
            layer.zPosition = 1
            pictureView.layer.addSublayer(layer)
        }
        let doubleTap = UITapGestureRecognizer(target: self, action: #selector(toggleZoom))
        doubleTap.numberOfTapsRequired = 2
        addGestureRecognizer(doubleTap)
        tap.addTarget(self, action: #selector(tapped))
        tap.require(toFail: doubleTap)
        tap.isEnabled = false
        addGestureRecognizer(tap)
        hold.minimumPressDuration = 0.3
        hold.addTarget(self, action: #selector(held))
        hold.isEnabled = false
        addGestureRecognizer(hold)
        NotificationCenter.default.addObserver(
            self, selector: #selector(enteredBackground),
            name: UIApplication.didEnterBackgroundNotification, object: nil)
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    /// In the background the pane lets go of its tiles and their pictures,
    /// keeping the flat ones, whether or not the model's change reaches it
    /// (`AppModel.fitPictures`).
    @objc private func enteredBackground() {
        shownSource = nil
        pictureView.dropSource()
        coverView.dropSource()
    }

    /// Show `picture`. One of another size is laid out at its own size and
    /// fitted by the same rule, so switching images never changes framing
    /// at fit. With `keepingFrame`, a zoomed view stays as far in relative
    /// to each fit, on the same part of the picture, as
    /// `TiledZoomView.follow` does. The crop tool keeps the canvas laid out
    /// until a drag ends, so a picture that lands in one moves nothing
    /// under the finger.
    func show(_ picture: PanePicture, keepingFrame: Bool = false) {
        let image = picture.base
        var layout = picture.layout
        if let next = layout, next.canvas != nil, cropDrag.dragging, let held = shownLayout?.canvas {
            layout = PaneLayout(next.framing, canvas: held, of: picture.angle)
        }
        let window = layout?.part ?? CGRect(origin: .zero, size: picture.size)
        let (before, from) = (shownLayout, shownAngle)
        // The framing follows the value even where the layout is the same.
        shownLayout = layout
        guard image !== shownImage || picture.source !== shownSource || picture.size != imageSize
            || window != self.shownWindow || before != layout || from != picture.angle
        else { return }
        shownImage = image
        shownSource = picture.source
        shownAngle = picture.angle
        // The crop tool draws pictures past its canvas.
        windowView.clipsToBounds = layout?.canvas == nil
        let size = picture.size
        if let canvas = layout?.canvas, canvas == before?.canvas, window.size == shownWindow.size {
            pictureView.show(base: image, source: nil)
            place(size, window: window)
        } else if size != imageSize || window != self.shownWindow {
            // Where the view is in the image shown before, when zoomed in. A
            // new window of the same picture keeps the point in the middle
            // (the crop put on or taken off), and so does one of another
            // angle.
            let keeps = keepingFrame || size == imageSize || from != picture.angle
            var kept: (scale: CGFloat?, relative: CGFloat, center: CGPoint)?
            if keeps, imageSize != .zero, bounds.width > 0, minimumZoomScale > 0,
               zoomScale > fitZoomScale * 1.0001 {
                let center = convert(CGPoint(x: bounds.midX, y: bounds.midY), to: pictureView)
                // The crop tool's pixels stay the size they are.
                let scale = before?.canvas != nil && layout?.canvas != nil ? zoomScale : nil
                kept = (
                    scale, zoomScale / fitZoomScale,
                    moved(center, from: (imageSize, from, before), to: (size, picture.angle, layout)))
            }
            // The base alone until laid out: tiles are asked only once in
            // their geometry.
            pictureView.show(base: image, source: nil)
            layOut(at: size, window: window)
            if let kept {
                zoomScale = min(kept.scale ?? fitZoomScale * kept.relative, maximumZoomScale)
                centerContent(fitInsets: fitInsets, panMargins: panMargins)
                let offset = CGPoint(
                    x: (kept.center.x - window.minX) * zoomScale - bounds.width / 2,
                    y: (kept.center.y - window.minY) * zoomScale - bounds.height / 2)
                contentOffset = clampedOffset(offset)
                reportOwnZoom()
            }
            caughtUp = false
        }
        pictureView.show(base: image, source: picture.source)
        updateTiles()
    }

    /// A picture shown: its size, angle and layout.
    private typealias Shown = (size: CGSize, angle: Double, layout: PaneLayout?)

    /// Where `point` of the picture `from` is on `to`: where it lies over
    /// it in the panes that straighten, the same point of the photo from
    /// one that doesn't, else the same part of the picture.
    private func moved(_ point: CGPoint, from: Shown, to: Shown) -> CGPoint {
        let part = CGPoint(x: point.x / from.size.width, y: point.y / from.size.height)
        let same = CGPoint(x: part.x * to.size.width, y: part.y * to.size.height)
        guard from.angle != to.angle, let framing = (to.layout ?? from.layout)?.framing else { return same }
        if from.layout != nil, to.layout != nil {
            let offset = framing.offset(of: from.angle, on: to.angle)
            return CGPoint(x: point.x + offset.x, y: point.y + offset.y)
        }
        // A frame or the map can be drawn smaller than the render.
        let (on, at) = (framing.size(at: from.angle), framing.size(at: to.angle))
        let found = framing.samePoint(
            from: from.angle, to: to.angle, p: PicturePoint(x: part.x * on.width, y: part.y * on.height))
        return CGPoint(x: found.x * to.size.width / at.width, y: found.y * to.size.height / at.height)
    }

    /// Over the part of the picture it covers, where its own canvas lies on
    /// the picture's; `nil` hides it.
    func showOverlay(_ overlay: AdjustOverlay?) {
        withoutAnimation {
            overlayLayer.isHidden = overlay == nil
            overlayLayer.contents = overlay?.image
            if let overlay {
                let at = shownLayout?.framing.offset(of: overlay.angle, on: shownAngle) ?? .zero
                overlayLayer.frame = overlay.covers.offsetBy(dx: at.x, dy: at.y)
            }
        }
    }

    /// The crop tool, or `nil` outside it, which ends a drag where it is.
    func showCrop(_ tool: CropTool?) {
        if tool != nil, pointer.view == nil { addInteraction(pointer) }
        if tool == nil { cropDrag.end() }
        cropDrag.tool = tool
        cropDrag.pan.isEnabled = tool != nil
        showCropMark()
    }

    /// Where the value's canvas, whose pixels the crop is in, lies on the
    /// one laid out.
    var cropOffset: CGPoint {
        guard let layout = shownLayout, let canvas = layout.canvas else { return .zero }
        let at = layout.framing.offsetOn(angle: canvas)
        return CGPoint(x: at.x, y: at.y)
    }

    private func showCropMark() {
        cropMark.frame = CGRect(origin: .zero, size: shownWindow.size)
        // Dimmed past the canvas laid out, where a picture can be.
        let picture = overlayLayer.isHidden ? pictureView.frame : pictureView.frame.union(
            overlayLayer.frame.offsetBy(dx: pictureView.frame.minX, dy: pictureView.frame.minY))
        cropMark.show(cropDrag.tool, at: cropOffset, over: picture.union(cropMark.frame), zoom: zoomScale)
    }

    override func zoomChanged() {
        if ghost != nil { updateGhost() }
        if !cropMark.isHidden { showCropMark() }
    }

    override func updateTiles() {
        super.updateTiles()
        guard let onView, bounds.width > 0, imageSize != .zero else { return }
        let visible = convert(bounds, to: pictureView).intersection(CGRect(origin: .zero, size: imageSize))
        guard !visible.isNull, visible.width > 0 else { return }
        onView(zoomScale * screenPixelScale, visible)
    }

    /// When `request` is new.
    func requestFit(_ request: Int) {
        guard request != fitRequest else { return }
        fitRequest = request
        setZoomScale(fitZoomScale, animated: true)
        onZoom?(nil)
    }

    /// The model's zoom for the image, once sized; a pane just fitted to a
    /// new image takes its sync's zoom, so one isn't left at fit.
    override func settleZoom() {
        if let pending = pendingZoom, let shownImage, bounds.width > 0, imageSize != .zero {
            pendingZoom = nil
            if pending.image == ObjectIdentifier(shownImage) {
                show(fraction: pending.visible, of: pictureView, size: imageSize)
                sync?.moved(self)
            }
        }
        if !caughtUp, hasImage {
            caughtUp = true
            sync?.catchUp(self)
        }
    }

    override func reportOwnZoom() {
        guard let shownImage else { return }
        onZoom?(visibleFraction(of: pictureView, size: imageSize).map {
            ViewerZoom(image: ObjectIdentifier(shownImage), visible: $0)
        })
    }

    override func showGhost(center: CGPoint?, radius: CGFloat) {
        ghost = center.map { ($0, radius) }
        updateGhost()
    }


    /// The same width on screen at any zoom.
    private func updateGhost() {
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        defer { CATransaction.commit() }
        guard let ghost, imageSize != .zero else {
            ghostDark.isHidden = true
            ghostLight.isHidden = true
            return
        }
        let r = ghost.radius * imageSize.width
        let path = CGPath(ellipseIn: CGRect(x: -r, y: -r, width: 2 * r, height: 2 * r), transform: nil)
        let scale = max(zoomScale, 0.0001)
        for (layer, width) in [(ghostDark, 3.0), (ghostLight, 1.0)] {
            layer.path = path
            layer.lineWidth = width / scale
            layer.position = CGPoint(x: ghost.center.x * imageSize.width, y: ghost.center.y * imageSize.height)
            layer.isHidden = false
        }
    }

    @objc private func held(_ press: UILongPressGestureRecognizer) {
        switch press.state {
        case .began: onHold?(true)
        case .ended, .cancelled, .failed: onHold?(false)
        default: break
        }
    }

    @objc private func tapped(_ tap: UITapGestureRecognizer) {
        let point = tap.location(in: pictureView)
        if let onImageTap, imageSize.width > 0, imageSize.height > 0,
           pictureView.bounds.contains(point),
           onImageTap(CGPoint(x: point.x / imageSize.width, y: point.y / imageSize.height))
        {
            return
        }
        onTap?()
    }

    /// Fit ↔ 100% at the point tapped (`toggleActualPixels`).
    @objc private func toggleZoom(_ tap: UITapGestureRecognizer) {
        toggleActualPixels(at: tap.location(in: windowView))
    }
}

extension ZoomingScrollView: UIPointerInteractionDelegate {
    /// Over a crop handle, a cursor of the way it drags; outside the crop,
    /// an arc, as a drag there turns the picture.
    func pointerInteraction(_ interaction: UIPointerInteraction, styleFor region: UIPointerRegion) -> UIPointerStyle? {
        let handle: CropHandle
        switch cropHover {
        case nil: return nil
        case .picture:
            let arc = UIBezierPath(
                arcCenter: .zero, radius: 9, startAngle: -0.2, endAngle: 1.5 * .pi, clockwise: true)
            let ring = arc.cgPath.copy(strokingWithWidth: 3, lineCap: .round, lineJoin: .round, miterLimit: 1)
            return UIPointerStyle(shape: .path(UIBezierPath(cgPath: ring)))
        case .handle(let held): handle = held
        }
        switch handle {
        case .inside: return UIPointerStyle(shape: .path(UIBezierPath(ovalIn: CGRect(x: -6, y: -6, width: 12, height: 12))))
        case .left, .right: return UIPointerStyle(shape: .verticalBeam(length: 18), constrainedAxes: [])
        case .top, .bottom: return UIPointerStyle(shape: .horizontalBeam(length: 18), constrainedAxes: [])
        case .topLeft, .topRight, .bottomLeft, .bottomRight:
            return UIPointerStyle(shape: .roundedRect(CGRect(x: -7, y: -7, width: 14, height: 14), radius: 2))
        }
    }

    func pointerInteraction(_ interaction: UIPointerInteraction, regionFor request: UIPointerRegionRequest, defaultRegion: UIPointerRegion) -> UIPointerRegion? {
        cropHover.map { UIPointerRegion(rect: bounds, identifier: "\($0)" as NSString) }
    }
}
