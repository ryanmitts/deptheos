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

/// Parametric adjustments and crop for a render: what Adjust Undo steps through.
struct GalleryAdjustState: Equatable {
    var values: [String: Double] = [:]
    var turns = 0
    var flipped = false
    var angle = 0.0
    var aspect = "Original"
}

/// What Retouch and Adjust have done to a render.
struct GalleryEdit: Equatable {
    var adjust = GalleryAdjustState()
    var strokes: [GalleryStroke] = []

    var values: [String: Double] {
        get { adjust.values }
        set { adjust.values = newValue }
    }
    var turns: Int {
        get { adjust.turns }
        set { adjust.turns = newValue }
    }
    var flipped: Bool {
        get { adjust.flipped }
        set { adjust.flipped = newValue }
    }
    var angle: Double {
        get { adjust.angle }
        set { adjust.angle = newValue }
    }
    var aspect: String {
        get { adjust.aspect }
        set { adjust.aspect = newValue }
    }
}

/// The mock workspace's state. Nothing here reaches the engine: the result
/// and depth map are pictures of a real hornet stack, the adjustments are
/// SwiftUI's color effects, and paint is drawn from the frames' pictures.
@Observable final class Workspace {
    enum Tool: String, CaseIterable { case stack, view, retouch, adjust }
    /// Lifecycle: set up, stacking (its progress), or stacked. Stack starts
    /// a run, which ends stacked; Cancel puts back what it started from.
    enum Run: Equatable { case setup, stacking(Double), stacked }
    /// The tray floating over the photo (default, avoids photo jumps), or boxed under it.
    enum Fit: String, CaseIterable { case over, above }

    var tool = Tool.stack
    var run = Run.setup
    var look = SliderLook.hybrid
    var fit = Fit.over
    var solid = false
    /// The panel folded away, the tabs left: a tap on the tab chosen or swipe down.
    var collapsed = false
    /// Bar and tray away, the photo alone: a tap on the photo.
    var chromeHidden = false
    /// Export sheet open.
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
    /// Scrubbing the Source rail in Retouch: auto-previews the source frame.
    var scrubbingSource = false
    /// Sharpest Frame armed: the next tap on the picture picks its frame.
    var picking = false

    var group = "Tone"
    var active = "Exposure"
    var before = false
    var cropping = false

    /// Settings that are not part of a render's edit: Smoothness, the brush, Quality.
    var values: [String: Double] = [:]
    var edit = GalleryEdit()
    /// Tool-scoped undo/redo stacks (matching production's separate PaintSession & AdjustSession).
    var retouchUndone: [[GalleryStroke]] = []
    var retouchRedone: [[GalleryStroke]] = []
    var adjustUndone: [GalleryAdjustState] = []
    var adjustRedone: [GalleryAdjustState] = []

    var stacked: Bool { run == .stacked }

    // MARK: Edits (tool-scoped undo/redo)

    var canUndo: Bool {
        switch tool {
        case .retouch: !retouchUndone.isEmpty
        case .adjust: !adjustUndone.isEmpty
        default: false
        }
    }

    var canRedo: Bool {
        switch tool {
        case .retouch: !retouchRedone.isEmpty
        case .adjust: !adjustRedone.isEmpty
        default: false
        }
    }

    func beginRetouch() {
        retouchUndone.append(edit.strokes)
        retouchRedone = []
    }

    func beginAdjust() {
        adjustUndone.append(edit.adjust)
        adjustRedone = []
    }

    func undo() {
        switch tool {
        case .retouch:
            guard let last = retouchUndone.popLast() else { return }
            retouchRedone.append(edit.strokes)
            edit.strokes = last
            say("Undid Brush Stroke")
        case .adjust:
            guard let last = adjustUndone.popLast() else { return }
            adjustRedone.append(edit.adjust)
            edit.adjust = last
            say("Undid Adjustment")
        default: break
        }
    }

    func redo() {
        switch tool {
        case .retouch:
            guard let next = retouchRedone.popLast() else { return }
            retouchUndone.append(edit.strokes)
            edit.strokes = next
            say("Redid Brush Stroke")
        case .adjust:
            guard let next = adjustRedone.popLast() else { return }
            adjustUndone.append(edit.adjust)
            edit.adjust = next
            say("Redid Adjustment")
        default: break
        }
    }

    func clearHistory() {
        retouchUndone = []
        retouchRedone = []
        adjustUndone = []
        adjustRedone = []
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
/// one tray whose tabs follow the work (Stack, View, Retouch, Adjust).
/// Portrait phones float the tray at the foot; landscape phones move the
/// tray to a trailing vertical column so the photo keeps full height; iPads
/// add a leading frames side bar.
struct GalleryWorkspace: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var space = Workspace()

    private var motion: Animation? { reduceMotion ? nil : .snappy(duration: 0.28) }

    var body: some View {
        GeometryReader { geo in
            // A phone in landscape: trailing vertical column so the photo keeps full height.
            let short = geo.size.width > geo.size.height && geo.size.height < 560
            // An iPad: room for the frames in a side bar.
            let roomy = geo.size.width >= 900 && !short
            let chrome = !space.chromeHidden
            HStack(spacing: 0) {
                if roomy, chrome, space.sidebarOpen {
                    FrameSidebar(space: space).frame(width: 300)
                }
                if short {
                    // Landscape phone: full-height photo on the left, inspector column on the right.
                    ZStack(alignment: .top) {
                        Color.viewer.ignoresSafeArea()
                        WorkspacePhoto(space: space)
                        if chrome { bar }
                    }
                    if chrome {
                        sideColumn(width: min(330, max(280, geo.size.width * 0.40)), roomy: false)
                    }
                } else {
                    ZStack {
                        Color.viewer.ignoresSafeArea()
                        if space.fit == .above {
                            VStack(spacing: 0) {
                                if chrome { bar }
                                WorkspacePhoto(space: space)
                                if chrome { tray(roomy: roomy) }
                            }
                        } else {
                            WorkspacePhoto(space: space)
                            if chrome {
                                VStack(spacing: 0) {
                                    bar
                                    Spacer(minLength: 0)
                                    tray(roomy: roomy)
                                }
                            }
                        }
                    }
                }
            }
            .background(Color.viewer.ignoresSafeArea())
            .environment(\.kitShort, short)
        }
        .ignoresSafeArea(.keyboard)
        .environment(\.kitSolid, space.solid)
        .animation(motion, value: space.tool)
        .animation(motion, value: space.group)
        .animation(motion, value: space.look)
        .animation(motion, value: space.run)
        .animation(motion, value: space.collapsed)
        .animation(motion, value: space.chromeHidden)
        .animation(motion, value: space.cropping)
        .animation(motion, value: space.brushParam)
        .onChange(of: space.tool) {
            space.collapsed = false
            space.cropping = false
            space.picking = false
            space.scrubbingSource = false
            space.shownFrame = nil
        }
        .sheet(isPresented: $space.exporting) {
            GalleryExportPanel(space: space)
                .environment(\.kitSolid, space.solid)
                .presentationDetents([.medium])
                .presentationDragIndicator(.visible)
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
            .layoutPriority(1)
            Spacer(minLength: 4)
            if space.tool == .retouch || space.tool == .adjust {
                KitIconButton(symbol: "arrow.uturn.backward", name: "Undo") { space.undo() }
                    .disabled(!space.canUndo)
                KitIconButton(symbol: "arrow.uturn.forward", name: "Redo") { space.redo() }
                    .disabled(!space.canRedo)
            }
            options
            KitIconButton(symbol: "square.and.arrow.up", name: "Export", on: space.exporting, accent: true) {
                space.exporting = true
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
                T("Tray over the photo").tag(Workspace.Fit.over)
                T("Tray under the photo").tag(Workspace.Fit.above)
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
                space.clearHistory()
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

    // MARK: The tray & landscape column

    private func tabs(collapsible: Bool) -> some View {
        KitTabs(
            tabs: [
                KitTab(id: Workspace.Tool.stack, title: "Stack", symbol: "square.3.layers.3d"),
                KitTab(id: .view, title: "View", symbol: "square.split.2x1", enabled: space.stacked),
                KitTab(id: .retouch, title: "Retouch", symbol: "paintbrush.pointed", enabled: space.stacked),
                KitTab(id: .adjust, title: "Adjust", symbol: "slider.horizontal.3", enabled: space.stacked),
            ],
            selection: $space.tool,
            collapsible: collapsible,
            collapsed: space.collapsed,
            onReselect: { if collapsible { space.collapsed.toggle() } },
            onBlocked: { _ in space.say("Stack the frames first") })
    }

    /// At the foot in portrait and iPad: the tool's panel (collapsible), then the tabs.
    private func tray(roomy: Bool) -> some View {
        VStack(spacing: Kit.gap) {
            if !space.collapsed {
                VStack(spacing: 6) {
                    Capsule()
                        .fill(Color.white.opacity(0.28))
                        .frame(width: 34, height: 4)
                        .padding(.top, 6)
                        .contentShape(Rectangle())
                        .onTapGesture { space.collapsed = true }
                        .gesture(
                            DragGesture(minimumDistance: 12).onEnded { value in
                                if value.translation.height > 24 { space.collapsed = true }
                            })
                        .accessibilityLabel(T("Fold Panel"))
                    panel
                        .padding(.horizontal, Kit.pad)
                        .padding(.bottom, Kit.pad)
                }
                .frame(maxWidth: 560)
                .kitPanel()
            }
            tabs(collapsible: true).frame(maxWidth: 560)
        }
        .padding(.horizontal, Kit.gap)
        .padding(.bottom, 4)
        .environment(\.kitRoomy, roomy)
    }

    /// Trailing vertical inspector in phone landscape: keeps full vertical height for the photo.
    private func sideColumn(width: CGFloat, roomy: Bool) -> some View {
        VStack(spacing: Kit.gap) {
            ScrollView {
                panel
                    .padding(Kit.pad)
            }
            .scrollIndicators(.hidden)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .kitPanel()
            tabs(collapsible: false)
        }
        .frame(width: width)
        .padding(.vertical, 6)
        .padding(.trailing, Kit.gap)
        .environment(\.kitRoomy, roomy)
    }

    @ViewBuilder private var panel: some View {
        switch space.tool {
        case .stack: GalleryStackPanel(space: space, finish: finishStack)
        case .view: GalleryViewPanel(space: space)
        case .retouch: GalleryRetouchPanel(space: space)
        case .adjust: GalleryAdjustPanel(space: space)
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
