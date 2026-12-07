#if DEBUG
import SwiftUI
import UIKit

/// The workspace's photo: the result with its paint, adjustments and crop,
/// a frame alone, or the two compared, by the tool and what it has chosen.
/// A tap hides the bar and tray outside painting/split; in Retouch a drag on
/// the picture paints.
struct WorkspacePhoto: View {
    @Bindable var space: Workspace
    @Environment(\.kitShort) private var short
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    /// The stroke under the finger.
    @State private var live: GalleryStroke?
    @State private var split: CGFloat = 0.5

    private var motion: Animation? { reduceMotion ? nil : .snappy(duration: 0.25) }
    /// Keeps photo overlays clear of the floating top bar.
    private var topOverlayPad: CGFloat {
        space.chromeHidden ? 8 : (space.fit == .over || short ? 60 : 8)
    }
    /// Suppress tap-to-hide during active painting or split dragging so a tap
    /// never paints a stray dot or jumps the divider.
    private var canTapPhotoForChrome: Bool {
        if UIAccessibility.isVoiceOverRunning { return false }
        if space.chromeHidden { return true }
        if space.tool == .retouch { return false }
        if space.tool == .view && space.layout == "Split" { return false }
        return true
    }

    var body: some View {
        Group {
            if let result = space.result {
                shown(result)
            } else {
                ProgressView()
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .contentShape(Rectangle())
        .onTapGesture {
            if canTapPhotoForChrome { space.chromeHidden.toggle() }
        }
        .overlay(alignment: .topLeading) {
            if let tag {
                if showsFrameAlone && space.stacked {
                    Button { space.shownFrame = nil } label: {
                        HStack(spacing: 5) {
                            T(tag).font(.caption.weight(.semibold))
                            Image(systemName: "xmark.circle.fill").font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        .padding(.horizontal, 10).padding(.vertical, 6)
                        .hudPill()
                    }
                    .buttonStyle(KitPress())
                    .accessibilityLabel(T("\(tag), return to Result"))
                    .padding(.leading, 12)
                    .padding(.top, topOverlayPad)
                } else {
                    T(tag).font(.caption.weight(.semibold))
                        .padding(.horizontal, 10).padding(.vertical, 5)
                        .hudPill()
                        .padding(.leading, 12)
                        .padding(.top, topOverlayPad)
                }
            }
        }
        .overlay(alignment: .topTrailing) {
            if space.tool == .adjust && space.stacked && !space.chromeHidden {
                KitHold(pressing: $space.before, name: "Before") {
                    T("Before").font(Kit.strong).padding(.horizontal, 12).frame(height: Kit.chip)
                }
                .padding(.trailing, 12)
                .padding(.top, topOverlayPad)
            }
        }
        .overlay(alignment: .bottom) {
            VStack(spacing: 8) {
                if let notice = space.notice {
                    T(notice).font(.footnote.weight(.semibold))
                        .padding(.horizontal, 14).padding(.vertical, 8)
                        .hudPill()
                        .transition(.opacity)
                }
                if space.chromeHidden {
                    KitPill(title: "Show Controls", symbol: "eye") { space.chromeHidden = false }
                }
            }
            .padding(12)
        }
        .onChange(of: space.notice) { _, newValue in
            if let newValue {
                AccessibilityNotification.Announcement(newValue).post()
            }
        }
        .animation(motion, value: space.edit.turns)
        .animation(motion, value: space.edit.flipped)
        .animation(motion, value: space.edit.aspect)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.2), value: space.notice)
    }

    private var showsFrameAlone: Bool {
        guard space.shownFrame != nil else { return false }
        return !space.stacked || space.tool == .stack || (space.tool == .view && space.layout == "Result")
    }

    private var showingSource: Bool {
        space.peeking || space.scrubbingSource
    }

    private var tag: String? {
        if space.before { return "Before" }
        if space.picking { return "Tap where it should be sharp" }
        if !space.stacked || showsFrameAlone {
            let frame = space.shownFrame ?? 0
            return "Frame \(frame + 1) · \(Workspace.name(frame))"
        }
        let partner = "Frame \(space.partner + 1)"
        switch space.tool {
        case .view:
            switch space.layout {
            case "Split", "Side by Side": return "Result  |  \(partner)"
            case "Flicker": return space.flipped ? partner : "Result"
            case "Contribution": return "Contribution · \(partner)"
            case "Depth Map": return "Depth Map"
            default: return nil
            }
        case .retouch: return showingSource ? "Source: \(partner)" : nil
        case .adjust: return space.cropping ? "Crop" : nil
        case .stack: return nil
        }
    }

    @ViewBuilder private func shown(_ result: UIImage) -> some View {
        if !space.stacked || showsFrameAlone {
            plain(space.frame(space.shownFrame ?? 0))
        } else {
            switch space.tool {
            case .stack: picture(result)
            case .view: compared(result)
            case .retouch:
                if showingSource {
                    plain(space.frame(space.partner))
                } else {
                    picture(result, painting: !space.chromeHidden)
                }
            case .adjust: picture(result, effects: !space.before, cropping: space.cropping)
            }
        }
    }

    @ViewBuilder private func plain(_ image: UIImage?) -> some View {
        if let image {
            Image(uiImage: image).resizable().scaledToFit()
                .accessibilityHidden(true)
        }
    }

    // MARK: Compared

    @ViewBuilder private func compared(_ result: UIImage) -> some View {
        switch space.layout {
        case "Split":
            picture(result).overlay { GeometryReader { splitOver($0.size) } }
        case "Side by Side":
            GeometryReader { geo in
                let layout = geo.size.height > geo.size.width
                    ? AnyLayout(VStackLayout(spacing: 4)) : AnyLayout(HStackLayout(spacing: 4))
                layout {
                    picture(result)
                    plain(space.frame(space.partner))
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
        case "Flicker":
            if space.flipped { plain(space.frame(space.partner)) } else { picture(result) }
        case "Contribution":
            plain(space.frame(space.partner)).overlay {
                if let tint = space.contribution(of: space.partner) {
                    Image(uiImage: tint).resizable().interpolation(.medium)
                        .accessibilityHidden(true)
                }
            }
        case "Depth Map":
            plain(space.map)
        default:
            picture(result)
        }
    }

    /// The frame over the result's right side, and the line dragged between.
    private func splitOver(_ size: CGSize) -> some View {
        let x = size.width * split
        return ZStack(alignment: .topLeading) {
            if let frame = space.frame(space.partner) {
                Image(uiImage: frame).resizable()
                    .frame(width: size.width, height: size.height)
                    .mask { Rectangle().padding(.leading, x) }
                    .accessibilityHidden(true)
            }
            Rectangle().fill(Color.white)
                .frame(width: 2, height: size.height)
                .shadow(color: .black.opacity(0.5), radius: 1)
                .offset(x: x - 1)
            Circle().fill(Color.white)
                .frame(width: 28, height: 28)
                .shadow(color: .black.opacity(0.4), radius: 2)
                .overlay {
                    Image(systemName: "chevron.left.chevron.right")
                        .font(.caption2.weight(.bold)).foregroundStyle(Color.black)
                }
                .offset(x: x - 14, y: size.height / 2 - 14)
        }
        .contentShape(Rectangle())
        .allowsHitTesting(!space.chromeHidden)
        .gesture(DragGesture(minimumDistance: 0).onChanged {
            split = min(max($0.location.x / max(size.width, 1), 0.02), 0.98)
        })
    }

    // MARK: The picture

    /// The result turned, flipped and straightened, in its crop; the crop
    /// tool shows the whole canvas with the crop marked on it.
    private func picture(
        _ result: UIImage, effects: Bool = true, painting: Bool = false, cropping: Bool = false
    ) -> some View {
        let edit = space.edit
        let aspect = result.size.width / max(result.size.height, 1)
        let quarter = edit.turns % 2 != 0
        let canvasAspect = quarter ? 1 / aspect : aspect
        let chosen = Workspace.aspects.first { $0.name == edit.aspect }?.ratio.map { CGFloat($0) }
        let cropAspect = chosen ?? canvasAspect
        let radians = abs(edit.angle) * .pi / 180
        // Enough to leave no corner empty.
        let grow = cos(radians) + max(canvasAspect, 1 / canvasAspect) * sin(radians)
        return Color.clear
            .aspectRatio(cropping ? canvasAspect : cropAspect, contentMode: .fit)
            .overlay {
                GeometryReader { geo in
                    let width = max(geo.size.width, geo.size.height * canvasAspect)
                    let canvas = CGSize(width: width, height: width / canvasAspect)
                    flat(result, effects: effects, painting: painting)
                        .frame(
                            width: quarter ? canvas.height : canvas.width,
                            height: quarter ? canvas.width : canvas.height)
                        .scaleEffect(x: edit.flipped ? -1 : 1)
                        .rotationEffect(.degrees(Double(edit.turns) * 90 + edit.angle))
                        .scaleEffect(grow)
                        .position(x: geo.size.width / 2, y: geo.size.height / 2)
                }
            }
            .clipped()
            .overlay { if cropping { CropMarks(aspect: cropAspect) } }
    }

    /// The result's pixels: paint, then the adjustments as color effects.
    private func flat(_ result: UIImage, effects: Bool, painting: Bool) -> some View {
        let values = effects ? space.edit.values : [:]
        let get = { (key: String) in values[key] ?? 0 }
        let exposure = get("Exposure") / 10
            + (get("Highlights") + get("Whites") + get("Shadows") + get("Blacks")) / 1200
        let contrast = 1 + get("Contrast") / 200 + get("Clarity") / 500 + get("Texture") / 800
            + (get("Whites") - get("Blacks")) / 800
        let saturation = 1 + (get("Saturation") + get("Vibrance") * 0.6) / 100
        let warm = get("Temperature") / 100, tint = get("Tint") / 100
        let wash = Color(
            red: 1 + min(warm, 0) * 0.3 + min(tint, 0) * 0.2,
            green: 1 - abs(warm) * 0.06 - max(tint, 0) * 0.2,
            blue: 1 - max(warm, 0) * 0.3 + min(tint, 0) * 0.2)
        let strokes = space.edit.strokes + (live.map { [$0] } ?? [])
        var sources: [Int: UIImage] = [:]
        for stroke in strokes where !stroke.erase && sources[stroke.source] == nil {
            sources[stroke.source] = space.frame(stroke.source)
        }
        return Image(uiImage: result).resizable()
            .accessibilityHidden(true)
            .overlay { PaintLayer(strokes: strokes, sources: sources) }
            .brightness(exposure)
            .contrast(contrast)
            .saturation(saturation)
            .colorMultiply(wash)
            .overlay { vignette(amount: get("Amount") / 100, midpoint: (values["Midpoint"] ?? 50) / 100) }
            .overlay { if painting { brushing } }
    }

    @ViewBuilder private func vignette(amount: Double, midpoint: Double) -> some View {
        if amount != 0 {
            GeometryReader { geo in
                let reach = hypot(geo.size.width, geo.size.height) / 2
                RadialGradient(
                    colors: [.clear, (amount < 0 ? Color.black : .white).opacity(abs(amount) * 0.8)],
                    center: .center, startRadius: reach * midpoint * 0.9, endRadius: reach)
            }
            .allowsHitTesting(false)
        }
    }

    /// A drag paints a stroke; with Sharpest Frame armed, a tap picks the
    /// frame the depth map names there.
    private var brushing: some View {
        GeometryReader { geo in
            let place = { (at: CGPoint) in
                CGPoint(x: at.x / max(geo.size.width, 1), y: at.y / max(geo.size.height, 1))
            }
            Color.clear
                .contentShape(Rectangle())
                .gesture(
                    DragGesture(minimumDistance: 0)
                        .onChanged { touch in
                            guard !space.picking else { return }
                            if live == nil {
                                let get = { (name: String) in
                                    space.values[name] ?? Workspace.brush.first { $0.name == name }?.reset ?? 0
                                }
                                live = GalleryStroke(
                                    points: [place(touch.location)], width: get("Size") / 1200,
                                    hardness: get("Hardness"), opacity: get("Opacity") / 100,
                                    erase: space.eraser, source: space.partner)
                            } else {
                                live?.points.append(place(touch.location))
                            }
                        }
                        .onEnded { touch in
                            if space.picking {
                                if let frame = space.sharpest(at: place(touch.location)) {
                                    space.partner = frame
                                    space.brushParam = "Source"
                                    space.say("Sharpest here: Frame \(frame + 1)")
                                }
                                space.picking = false
                            } else if let stroke = live {
                                space.beginRetouch()
                                space.edit.strokes.append(stroke)
                            }
                            live = nil
                        })
        }
    }
}

/// Each stroke shows its frame's pixels through its shape; an eraser's
/// takes away what the strokes before it showed.
private struct PaintLayer: View {
    let strokes: [GalleryStroke]
    let sources: [Int: UIImage]

    var body: some View {
        Canvas { context, size in
            let whole = CGRect(origin: .zero, size: size)
            var resolved: [Int: GraphicsContext.ResolvedImage] = [:]
            for (index, image) in sources { resolved[index] = context.resolve(Image(uiImage: image)) }
            context.drawLayer { all in
                for stroke in strokes {
                    let points = stroke.points.map { CGPoint(x: $0.x * size.width, y: $0.y * size.height) }
                    guard let first = points.first else { continue }
                    var path = Path()
                    path.move(to: first)
                    for point in points.dropFirst() { path.addLine(to: point) }
                    if points.count == 1 { path.addLine(to: CGPoint(x: first.x + 0.1, y: first.y)) }
                    let width = stroke.width * size.width
                    let style = StrokeStyle(lineWidth: width, lineCap: .round, lineJoin: .round)
                    let soft = (1 - stroke.hardness) * width / 3
                    let ink = GraphicsContext.Shading.color(.white.opacity(stroke.opacity))
                    if stroke.erase {
                        all.blendMode = .destinationOut
                        all.drawLayer { mark in
                            mark.addFilter(.blur(radius: soft))
                            mark.stroke(path, with: ink, style: style)
                        }
                        all.blendMode = .normal
                    } else if let image = resolved[stroke.source] {
                        all.drawLayer { inner in
                            inner.drawLayer { mark in
                                mark.addFilter(.blur(radius: soft))
                                mark.stroke(path, with: ink, style: style)
                            }
                            inner.blendMode = .sourceIn
                            inner.draw(image, in: whole)
                        }
                    }
                }
            }
        }
        .allowsHitTesting(false)
    }
}

/// The crop on the canvas: dimmed outside, thirds inside. It is not dragged here.
private struct CropMarks: View {
    let aspect: CGFloat

    var body: some View {
        GeometryReader { geo in
            let width = min(geo.size.width, geo.size.height * aspect)
            let rect = CGRect(
                x: (geo.size.width - width) / 2, y: (geo.size.height - width / aspect) / 2,
                width: width, height: width / aspect)
            ZStack {
                Path { path in
                    path.addRect(CGRect(origin: .zero, size: geo.size))
                    path.addRect(rect)
                }
                .fill(Color.black.opacity(0.55), style: FillStyle(eoFill: true))
                Path { path in
                    for third in 1...2 {
                        let part = CGFloat(third) / 3
                        path.move(to: CGPoint(x: rect.minX + rect.width * part, y: rect.minY))
                        path.addLine(to: CGPoint(x: rect.minX + rect.width * part, y: rect.maxY))
                        path.move(to: CGPoint(x: rect.minX, y: rect.minY + rect.height * part))
                        path.addLine(to: CGPoint(x: rect.maxX, y: rect.minY + rect.height * part))
                    }
                }
                .stroke(Color.white.opacity(0.45), lineWidth: 0.5)
                Path(rect).stroke(Color.white, lineWidth: 1.5)
            }
        }
        .allowsHitTesting(false)
    }
}
#endif
