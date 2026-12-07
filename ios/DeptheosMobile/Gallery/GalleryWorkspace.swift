#if DEBUG
import ImageIO
import SwiftUI

/// A number a tool sets, as the gallery's stand-in for the engine's.
struct Param: Identifiable {
    let name: String
    let range: ClosedRange<Double>
    var neutral: Double? = 0
    var reset = 0.0
    var unit = ""
    var decimals = 0

    var id: String { name }

    func text(_ value: Double) -> String {
        let number = String(format: "%.\(decimals)f", value)
        return (neutral == 0 && value > 0 ? "+" : "") + number + unit
    }
}

/// One drag of the brush, in fractions of the picture.
struct GalleryStroke: Equatable {
    var points: [CGPoint]
    var width: Double
    var hardness: Double
    var opacity: Double
    var erase: Bool
    /// The frame painted from.
    var source: Int
}

/// What Retouch and Adjust have done to a render: what Undo steps through.
struct GalleryEdit: Equatable {
    var values: [String: Double] = [:]
    var strokes: [GalleryStroke] = []
    var turns = 0
    var flipped = false
    var angle = 0.0
    var aspect = "Original"
}

/// The mock workspace's state. Nothing here reaches the engine: the result
/// and depth map are pictures of a real hornet stack, the adjustments are
/// SwiftUI's color effects, and paint is drawn from the frames' pictures.
@Observable final class Workspace {
    enum Tool: String, CaseIterable { case stack, view, retouch, adjust }
    /// Lifecycle: set up, stacking (its progress), or stacked. Stack starts
    /// a run, which ends stacked; Cancel puts back what it started from.
    enum Run: Equatable { case setup, stacking(Double), stacked }
    /// The tray under the photo, or over it as the app has it now.
    enum Fit: String, CaseIterable { case above, over }

    var tool = Tool.stack
    var run = Run.setup
    var look = SliderLook.thin
    var fit = Fit.above
    var solid = false
    /// The panel folded away, the tabs left: a tap on the tab chosen.
    var collapsed = false
    /// Bar and tray away, the photo alone: a tap on the photo.
    var chromeHidden = false
    /// Export's panel in the tool's place.
    var exporting = false
    var format = "JPEG"
    var depth = "16-bit"
    /// A line over the photo for a moment ("Saved to Photos").
    var notice: String?

    var folder: URL?
    var result: UIImage?
    var map: UIImage?
    var thumbs: [UIImage] = []
    @ObservationIgnored private var frames: [Int: UIImage] = [:]
    var excluded: Set<Int> = []
    /// Every frame by name: a sheet, or a side bar where the window has room for one.
    var listOpen = false
    var sidebarOpen = true
    /// Which of the stack's sources the list shows.
    enum Sources: String, CaseIterable { case frames = "Frames", renders = "Renders" }
    var sources = Sources.frames
    /// Each frame's share of the result, from the depth map; empty until read.
    var shares: [Double] = []
    /// The depth map as a small grid of frame numbers, for Contribution.
    @ObservationIgnored private var grid: [UInt8] = []
    @ObservationIgnored private var cover: (frame: Int, image: UIImage)?

    var method = "Pyramid"
    var renders: [String] = []
    /// A render's method and settings, beside its name.
    var renderLines: [String] = []
    var render = 0
    var starred: Set<Int> = []

    var layout = "Result"
    /// The frame shown alone in the result's place.
    var shownFrame: Int?
    /// The frame compared with, and painted from.
    var partner = 32
    var flipped = false

    var eraser = false
    var brushParam = "Size"
    /// The eye held: the source in the painted picture's place.
    var peeking = false
    /// Sharpest Frame armed: the next tap on the picture picks its frame.
    var picking = false

    var group = "Tone"
    var active = "Exposure"
    var before = false
    var cropping = false

    /// Settings that are not part of a render's edit: Smoothness, the brush, Quality.
    var values: [String: Double] = [:]
    var edit = GalleryEdit()
    var undone: [GalleryEdit] = []
    var redone: [GalleryEdit] = []

    var stacked: Bool { run == .stacked }

    // MARK: Edits

    /// Before a change to `edit`, so Undo has what it was.
    func begin() {
        undone.append(edit)
        redone = []
    }

    func undo() {
        guard let last = undone.popLast() else { return }
        redone.append(edit)
        edit = last
    }

    func redo() {
        guard let next = redone.popLast() else { return }
        undone.append(edit)
        edit = next
    }

    func setting(_ param: Param) -> Binding<Double> {
        Binding(get: { self.values[param.name] ?? param.reset }, set: { self.values[param.name] = $0 })
    }

    func adjusting(_ param: Param) -> Binding<Double> {
        Binding(get: { self.edit.values[param.name] ?? param.reset }, set: { self.edit.values[param.name] = $0 })
    }

    func edited(_ params: [Param]) -> Bool {
        params.contains { (edit.values[$0.name] ?? $0.reset) != $0.reset }
    }

    var reframed: Bool {
        edit.turns % 4 != 0 || edit.flipped || edit.angle != 0 || edit.aspect != "Original"
    }

    func say(_ words: String) {
        notice = words
        Task {
            try? await Task.sleep(for: .seconds(1.6))
            if notice == words { notice = nil }
        }
    }

    // MARK: Frames

    func show(_ index: Int) {
        shownFrame = index == shownFrame ? nil : index
    }

    func toggle(_ index: Int) {
        if excluded.contains(index) { excluded.remove(index) } else { excluded.insert(index) }
    }

    /// A frame's picture, read once.
    func frame(_ index: Int) -> UIImage? {
        if let made = frames[index] { return made }
        guard let folder, let made = Self.small(Self.file(index, in: folder), side: 1600) else { return nil }
        frames[index] = made
        return made
    }

    /// The frame the depth map names at a point of the picture, in fractions.
    func sharpest(at point: CGPoint) -> Int? {
        guard let image = map?.cgImage, let space = CGColorSpace(name: CGColorSpace.sRGB) else { return nil }
        var pixel = [UInt8](repeating: 0, count: 4)
        guard let context = CGContext(
            data: &pixel, width: 1, height: 1, bitsPerComponent: 8, bytesPerRow: 4, space: space,
            bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)
        else { return nil }
        let width = CGFloat(image.width), height = CGFloat(image.height)
        let x = min(max(point.x, 0), 1) * (width - 1), y = min(max(point.y, 0), 1) * (height - 1)
        context.draw(image, in: CGRect(x: 0.5 - x, y: 0.5 - height + y, width: width, height: height))
        var hue: CGFloat = 0
        UIColor(red: CGFloat(pixel[0]) / 255, green: CGFloat(pixel[1]) / 255, blue: CGFloat(pixel[2]) / 255, alpha: 1)
            .getHue(&hue, saturation: nil, brightness: nil, alpha: nil)
        // The map's colors run from blue, the first frame, to red, the last.
        return Int(((1 - min(hue, 0.66) / 0.66) * 65).rounded())
    }

    static let gridSize = (width: 240, height: 160)

    /// Reads the depth map once into frame numbers and each frame's share.
    func readMap() {
        guard grid.isEmpty, let image = map?.cgImage, let space = CGColorSpace(name: CGColorSpace.sRGB) else { return }
        let (width, height) = Self.gridSize
        var pixels = [UInt8](repeating: 0, count: width * height * 4)
        guard let context = CGContext(
            data: &pixels, width: width, height: height, bitsPerComponent: 8, bytesPerRow: width * 4, space: space,
            bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)
        else { return }
        context.draw(image, in: CGRect(x: 0, y: 0, width: width, height: height))
        var counts = [Double](repeating: 0, count: 66)
        var made = [UInt8](repeating: 0, count: width * height)
        for at in 0..<(width * height) {
            let index = Self.frame(
                red: Double(pixels[at * 4]) / 255, green: Double(pixels[at * 4 + 1]) / 255,
                blue: Double(pixels[at * 4 + 2]) / 255)
            made[at] = UInt8(index)
            counts[index] += 1
        }
        grid = made
        let most = counts.max() ?? 1
        shares = counts.map { $0 / max(most, 1) }
    }

    /// The map's colors run from blue, the first frame, to red, the last.
    static func frame(red: Double, green: Double, blue: Double) -> Int {
        let high = max(red, green, blue), low = min(red, green, blue), span = high - low
        var hue = 0.0
        if span > 0 {
            if high == red { hue = ((green - blue) / span).truncatingRemainder(dividingBy: 6) }
            else if high == green { hue = (blue - red) / span + 2 }
            else { hue = (red - green) / span + 4 }
            hue /= 6
            if hue < 0 { hue += 1 }
        }
        return Int(((1 - min(hue, 0.66) / 0.66) * 65).rounded())
    }

    static func legend(_ index: Int) -> Color {
        Color(hue: 0.66 * (1 - Double(index) / 65), saturation: 0.85, brightness: 0.95)
    }

    /// Where a frame is what the result was made from, as a tint to lay over it.
    func contribution(of frame: Int) -> UIImage? {
        if let cover, cover.frame == frame { return cover.image }
        guard !grid.isEmpty, let space = CGColorSpace(name: CGColorSpace.sRGB) else { return nil }
        let (width, height) = Self.gridSize
        var pixels = [UInt8](repeating: 0, count: width * height * 4)
        for at in 0..<(width * height) where abs(Int(grid[at]) - frame) <= 1 {
            // Premultiplied: the accent at two thirds.
            pixels[at * 4] = 40
            pixels[at * 4 + 1] = 150
            pixels[at * 4 + 2] = 170
            pixels[at * 4 + 3] = 170
        }
        guard let context = CGContext(
            data: &pixels, width: width, height: height, bitsPerComponent: 8, bytesPerRow: width * 4, space: space,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue),
            let image = context.makeImage()
        else { return nil }
        let made = UIImage(cgImage: image)
        cover = (frame, made)
        return made
    }

    static func name(_ index: Int) -> String { String(format: "hornet-%02d.jpg", index + 1) }
    static func file(_ index: Int, in folder: URL) -> URL { folder.appendingPathComponent(name(index)) }

    static func small(_ url: URL, side: Int) -> UIImage? {
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: side,
        ]
        guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
        else { return nil }
        return UIImage(cgImage: image)
    }

    // MARK: What there is to set

    static let methods = ["Pyramid", "Depth", "Wavelet"]
    static let layouts = ["Result", "Split", "Side by Side", "Flicker", "Contribution", "Depth Map"]
    static let aspects: [(name: String, ratio: Double?)] = [
        ("Original", nil), ("1:1", 1), ("4:3", 4.0 / 3), ("3:2", 1.5), ("16:9", 16.0 / 9), ("4:5", 0.8),
    ]
    static let formats = ["JPEG", "PNG", "TIFF", "DNG"]
    static let smoothness = Param(name: "Smoothness", range: 0...10, neutral: nil, reset: 4, decimals: 1)
    static let quality = Param(name: "Quality", range: 1...100, neutral: nil, reset: 92)
    static let straighten = Param(name: "Straighten", range: -45...45, unit: "°", decimals: 1)
    static let brush: [Param] = [
        Param(name: "Size", range: 1...200, neutral: nil, reset: 30, unit: " px"),
        Param(name: "Hardness", range: 0...1, neutral: nil, reset: 0.8, decimals: 2),
        Param(name: "Opacity", range: 0...100, neutral: nil, reset: 100, unit: "%"),
    ]
    static let groups: [(name: String, params: [Param])] = [
        ("White Balance", [
            Param(name: "Temperature", range: -100...100),
            Param(name: "Tint", range: -100...100),
        ]),
        ("Tone", [
            Param(name: "Exposure", range: -5...5, unit: " EV", decimals: 2),
            Param(name: "Contrast", range: -100...100),
            Param(name: "Highlights", range: -100...100),
            Param(name: "Shadows", range: -100...100),
            Param(name: "Whites", range: -100...100),
            Param(name: "Blacks", range: -100...100),
        ]),
        ("Presence", [
            Param(name: "Texture", range: -100...100),
            Param(name: "Clarity", range: -100...100),
            Param(name: "Vibrance", range: -100...100),
            Param(name: "Saturation", range: -100...100),
        ]),
        ("Vignette", [
            Param(name: "Amount", range: -100...100),
            Param(name: "Midpoint", range: 0...100, neutral: nil, reset: 50),
        ]),
    ]
}

/// The gallery's proposal for Stacking: the photo, a slim bar over it, and
/// one tray whose tabs follow the work (Stack, View, Retouch, Adjust). The
/// tray is at the foot in every window: under the photo, over it in a
/// short window with its rows side by side, and beside a frames side bar
/// in one with room.
struct GalleryWorkspace: View {
    @Environment(\.dismiss) private var dismiss
    @State private var space = Workspace()

    var body: some View {
        GeometryReader { geo in
            // A phone on its side: the tray floats over the photo, its rows side by side.
            let short = geo.size.height < 520
            // An iPad: room for the frames in a side bar.
            let roomy = geo.size.width >= 900 && !short
            let chrome = !space.chromeHidden
            HStack(spacing: 0) {
                if roomy, chrome, space.sidebarOpen {
                    FrameSidebar(space: space).frame(width: 300)
                }
                ZStack {
                    Color.viewer.ignoresSafeArea()
                    if space.fit == .above, !short {
                        VStack(spacing: 0) {
                            if chrome { bar }
                            WorkspacePhoto(space: space)
                            if chrome { tray(short: false, roomy: roomy) }
                        }
                    } else {
                        WorkspacePhoto(space: space)
                        if chrome {
                            VStack(spacing: 0) {
                                bar
                                Spacer(minLength: 0)
                                tray(short: short, roomy: roomy)
                            }
                        }
                    }
                }
            }
            .background(Color.viewer.ignoresSafeArea())
            .environment(\.kitShort, short)
        }
        .environment(\.kitSolid, space.solid)
        .animation(.snappy(duration: 0.28), value: space.tool)
        .animation(.snappy(duration: 0.28), value: space.group)
        .animation(.snappy(duration: 0.28), value: space.look)
        .animation(.snappy(duration: 0.28), value: space.run)
        .animation(.snappy(duration: 0.28), value: space.collapsed)
        .animation(.snappy(duration: 0.28), value: space.chromeHidden)
        .animation(.snappy(duration: 0.28), value: space.exporting)
        .animation(.snappy(duration: 0.28), value: space.cropping)
        .animation(.snappy(duration: 0.28), value: space.brushParam)
        .onChange(of: space.tool) {
            space.collapsed = false
            space.exporting = false
            space.cropping = false
            space.picking = false
            space.shownFrame = nil
        }
        .task { await load() }
        .task {
            // `-GalleryTool adjust`, `-GalleryLook bar`, `-GallerySetup YES`,
            // `-GalleryLayout Split`, `-GalleryCrop YES`, `-GalleryExport YES`.
            if let look = Automation.string("GalleryLook").flatMap(SliderLook.init(rawValue:)) { space.look = look }
            // Stacked from the start, so every tab is live; `-GallerySetup YES` or Start Over for a new stack.
            if space.renders.isEmpty, !Automation.flag("GallerySetup") { finishStack() }
            if let tool = Automation.string("GalleryTool").flatMap(Workspace.Tool.init(rawValue:)) {
                space.tool = tool
            }
            if let layout = Automation.string("GalleryLayout") { space.layout = layout }
            // After the tool's change has closed what the last tool had open.
            try? await Task.sleep(for: .milliseconds(400))
            if Automation.flag("GalleryCrop") { space.cropping = true }
            if Automation.flag("GalleryExport") { space.exporting = true }
            // `-GalleryPaint YES`: two strokes from the first frame, one soft, and an eraser's across them.
            if Automation.flag("GalleryPaint") {
                let line = { (y: Double) in (2...8).map { CGPoint(x: Double($0) / 10, y: y) } }
                space.edit.strokes = [
                    GalleryStroke(points: line(0.4), width: 0.08, hardness: 1, opacity: 1, erase: false, source: 0),
                    GalleryStroke(points: line(0.6), width: 0.08, hardness: 0.2, opacity: 1, erase: false, source: 0),
                    GalleryStroke(
                        points: [CGPoint(x: 0.5, y: 0.3), CGPoint(x: 0.5, y: 0.7)], width: 0.04, hardness: 1,
                        opacity: 1, erase: true, source: 0),
                ]
            }
        }
    }

    private func finishStack() {
        space.renders.append("\(space.method) #\(space.renders.count + 1)")
        space.renderLines.append(
            "\(space.method) · Smoothness \(Workspace.smoothness.text(space.values["Smoothness"] ?? 4))")
        space.render = space.renders.count - 1
        space.run = .stacked
    }

    // MARK: The bar

    private var bar: some View {
        HStack(spacing: Kit.gap) {
            KitIconButton(symbol: "chevron.backward", name: "Back") { dismiss() }
            VStack(alignment: .leading, spacing: 0) {
                T("Hornet").font(.headline)
                T(subtitle).font(.caption).foregroundStyle(.secondary)
            }
            .lineLimit(1)
            Spacer(minLength: 4)
            if space.tool == .retouch || space.tool == .adjust {
                KitIconButton(symbol: "arrow.uturn.backward", name: "Undo") { space.undo() }
                    .disabled(space.undone.isEmpty)
                KitIconButton(symbol: "arrow.uturn.forward", name: "Redo") { space.redo() }
                    .disabled(space.redone.isEmpty)
            }
            options
            KitIconButton(symbol: "square.and.arrow.up", name: "Export", on: space.exporting) {
                space.exporting.toggle()
                space.collapsed = false
            }
            .disabled(!space.stacked)
        }
        .padding(.horizontal, Kit.pad)
        .padding(.vertical, 6)
    }

    private var subtitle: String {
        switch space.run {
        case .setup: "Not stacked yet"
        case .stacking: "Stacking"
        case .stacked:
            space.renders.indices.contains(space.render)
                ? space.renders[space.render] + (space.starred.contains(space.render) ? " ★" : "") : ""
        }
    }

    /// What the gallery compares, not part of the proposal.
    private var options: some View {
        Menu {
            Picker(selection: $space.look) {
                ForEach(SliderLook.allCases) { T($0.title).tag($0) }
            } label: { T("Slider") }
            Picker(selection: $space.fit) {
                T("Tray under the photo").tag(Workspace.Fit.above)
                T("Tray over the photo").tag(Workspace.Fit.over)
            } label: { T("Tray") }
            Picker(selection: $space.solid) {
                T("Glass panels").tag(false)
                T("Solid panels").tag(true)
            } label: { T("Panels") }
            Button {
                space.run = .setup
                space.tool = .stack
                space.renders = []
                space.starred = []
                space.renderLines = []
                space.edit = GalleryEdit()
                space.undone = []
                space.redone = []
            } label: { T("Start Over") }
        } label: {
            Image(systemName: "wand.and.sparkles")
                .font(.body.weight(.medium))
                .frame(width: Kit.control, height: Kit.control)
                .background(Kit.fill, in: Circle())
        }
        .foregroundStyle(.primary)
        .accessibilityLabel(T("Gallery Options"))
    }

    // MARK: The tray

    private var tabs: some View {
        KitTabs(
            tabs: [
                KitTab(id: Workspace.Tool.stack, title: "Stack", symbol: "square.3.layers.3d"),
                KitTab(id: .view, title: "View", symbol: "square.split.2x1", enabled: space.stacked),
                KitTab(id: .retouch, title: "Retouch", symbol: "paintbrush.pointed", enabled: space.stacked),
                KitTab(id: .adjust, title: "Adjust", symbol: "slider.horizontal.3", enabled: space.stacked),
            ],
            selection: $space.tool,
            onReselect: {
                if space.exporting { space.exporting = false } else { space.collapsed.toggle() }
            },
            onBlocked: { _ in space.say("Stack the frames first") })
    }

    /// At the foot, in every shape of window: the tool's panel, then the tabs.
    private func tray(short: Bool, roomy: Bool) -> some View {
        VStack(spacing: Kit.gap) {
            if !space.collapsed {
                panel
                    .padding(short ? 10 : Kit.pad)
                    .frame(maxWidth: short ? 700 : 560)
                    .kitPanel()
            }
            tabs.frame(maxWidth: 560)
        }
        .padding(.horizontal, Kit.gap)
        .padding(.bottom, 4)
        .environment(\.kitRoomy, roomy)
    }

    @ViewBuilder private var panel: some View {
        if space.exporting {
            GalleryExportPanel(space: space)
        } else {
            switch space.tool {
            case .stack: GalleryStackPanel(space: space, finish: finishStack)
            case .view: GalleryViewPanel(space: space)
            case .retouch: GalleryRetouchPanel(space: space)
            case .adjust: GalleryAdjustPanel(space: space)
            }
        }
    }

    // MARK: Pictures

    private func load() async {
        guard space.result == nil,
              let folder = Bundle.main.url(forResource: "hornet", withExtension: nil)
                ?? Bundle.main.url(forResource: "hornet-01", withExtension: "jpg")?.deletingLastPathComponent()
        else { return }
        space.folder = folder
        space.result = Bundle.main.url(forResource: "gallery-result", withExtension: "jpg")
            .flatMap { UIImage(contentsOfFile: $0.path) }
        space.map = Bundle.main.url(forResource: "gallery-map", withExtension: "jpg")
            .flatMap { UIImage(contentsOfFile: $0.path) }
        space.readMap()
        for index in 0..<66 {
            if let thumb = Workspace.small(Workspace.file(index, in: folder), side: 120) { space.thumbs.append(thumb) }
            await Task.yield()
        }
    }
}
#endif
