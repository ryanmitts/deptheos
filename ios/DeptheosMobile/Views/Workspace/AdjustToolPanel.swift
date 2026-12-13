import SwiftUI
import UIKit
@preconcurrency import DeptheosEngine

/// Adjust's photo (ADR-171): Before while held, else the result with a
/// drag's preview or the clipping marks over it, the crop tool on it in
/// Crop and the white balance eyedropper's tap. It runs full bleed and keeps
/// the viewer's zoom (`model.viewerZoom`).
struct AdjustPhoto: View {
    @Environment(AppModel.self) private var model
    let chrome: ChromeDepths

    private var adjust: AdjustModel { model.adjust }
    private var tool: Tool { model.adjustView?.tool ?? .sliders }

    var body: some View {
        let holding = model.adjustView?.before == true
        if let picture = (holding ? adjust.before.map(model.laidOut) : nil) ?? model.resultPicture {
            let overlay = holding ? nil : adjust.overlay(previewing: model.adjustView?.preview == true)
            ZoomableImage(
                picture: picture, keepsFrame: true, fitRequest: model.fitRequest,
                below: chrome.below, extraChromeInsets: chrome.extra, controlsHidden: chrome.hidden,
                remembered: model.viewerZoom,
                onZoom: { model.viewerZoom = $0 },
                onImageTap: tool == .eyedropper ? { point in pickWhite(at: point, of: picture, under: overlay) } : nil,
                adjustOverlay: overlay,
                onView: { zoom, visible in
                    adjust.viewChanged(zoom: zoom, visible: visible, angle: picture.angle)
                },
                crop: holding ? nil : cropTool(on: picture))
                .accessibilityPhoto(.app(model.adjustTitle))
        } else {
            Color.viewer
        }
    }

    /// The crop tool, on a picture laid out for it (`AppModel.laidOut`).
    private func cropTool(on picture: PanePicture) -> CropTool? {
        guard case .crop(let aspect, _) = tool, picture.layout?.canvas != nil,
              let result = model.result?.stack, let value = adjust.value
        else { return nil }
        let stored = result.storedSize
        let frame = CropFrame(width: stored.width, height: stored.height, reframe: value.reframe())
        let guide = model.preferences.crop.guide
        return CropTool(
            frame: frame, area: frame.area(), aspect: aspect, guide: guide,
            changed: { [adjust] in adjust.setReframe($0) }, ended: { [adjust] in adjust.commit() })
    }

    /// The stored pixel seen at `point` (fractions of `picture`): the
    /// preview's where one covers it, which can be of another angle.
    private func pickWhite(at point: CGPoint, of picture: PanePicture, under overlay: AdjustOverlay?) -> Bool {
        guard let framing = picture.layout?.framing else { return false }
        var (angle, p) = (picture.angle, CGPoint(x: point.x * picture.size.width, y: point.y * picture.size.height))
        if let overlay, overlay.shows == .preview {
            let at = framing.offset(of: overlay.angle, on: picture.angle)
            let over = CGPoint(x: p.x - at.x, y: p.y - at.y)
            if overlay.covers.contains(over) { (angle, p) = (overlay.angle, over) }
        }
        guard let pixel = framing.storedPixelOn(angle: angle, p: PicturePoint(x: p.x, y: p.y)) else { return false }
        adjust.eyedrop(at: pixel)
        model.view(.tool(tool: .sliders))
        return true
    }
}

/// Adjust's keys while adjusting: Esc leaves the eyedropper or Crop (its
/// reframe put back), else Adjust; J the clipping marks; W the eyedropper.
struct AdjustKeys: View {
    @Environment(AppModel.self) private var model

    private var tool: Tool { model.adjustView?.tool ?? .sliders }

    var body: some View {
        ZStack {
            Button("", action: escape)
                .keyboardShortcut(.escape, modifiers: [])
            Button("", action: model.adjust.toggleClipping)
                .keyboardShortcut("j", modifiers: [])
            Button("") {
                switch tool {
                case .sliders: model.view(.tool(tool: .eyedropper))
                case .eyedropper: model.view(.tool(tool: .sliders))
                case .crop: break
                }
            }
            .keyboardShortcut("w", modifiers: [])
        }
        // A key typed into a field is text.
        .disabled(model.editingText)
        .frame(width: 0, height: 0)
        .opacity(0)
        .accessibilityHidden(true)
    }

    /// The eyedropper off, or Crop closed with the reframe it opened on put
    /// back, as one change with any drag going on; from the sliders, the
    /// Viewing Stage.
    private func escape() {
        let adjust = model.adjust
        switch tool {
        case .eyedropper:
            model.view(.tool(tool: .sliders))
        case .crop(_, let opened):
            adjust.setReframe(opened)
            adjust.commit()
            model.view(.tool(tool: .sliders))
        case .sliders:
            model.selectTab(nil)
        }
    }
}

/// Copy and Paste Adjustments: the menu bar's and the More menu's.
enum AdjustCommands {
    static let copy = LocalizedStringResource(
        "Copy Adjustments", comment: "Menu item: copies the adjustments of the render shown, to paste onto another.")
    static let paste = LocalizedStringResource(
        "Paste Adjustments", comment: "Menu item: sets the copied sliders on the render shown, its crop kept.")
}

/// Adjust's Photomator-style panel: pinned header with title, optional
/// Before/Histogram (in inspector column) and Done, compact section jump pills
/// (`WB · Tone · Presence · Detail · Vignette · Crop`), and a scrollable list
/// of grouped semantic colored horizontal sliders (or Crop controls).
struct AdjustToolPanel: View {
    @Environment(AppModel.self) private var model
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Binding var choice: AdjustChoice
    /// True in the trailing non-modal inspector column (iPad / landscape phone).
    let inInspector: Bool
    /// Shows the live histogram inside the inspector column header.
    let histogramShown: Bool
    let onClose: () -> Void
    /// Scroll target bumped when tapping a section jump pill.
    @State private var scrollTarget: DeptheosEngine.Group?
    @State private var scrollToken = 0

    private var adjust: AdjustModel { model.adjust }
    private var ready: Bool { adjust.status?.phase == .ready }
    private var tool: Tool { model.adjustView?.tool ?? .sliders }

    var body: some View {
        VStack(spacing: 0) {
            header
                .padding(.horizontal, 16)
                .padding(.top, inInspector ? 12 : 14)
                .padding(.bottom, 8)

            if inInspector, histogramShown, !tool.isCrop, model.adjustView?.before != true,
               let histogram = adjust.histogram {
                AdjustHistogramView(histogram: histogram)
                    .frame(height: 60)
                    .padding(.horizontal, 16)
                    .padding(.bottom, 8)
            }

            if let phase = adjust.status?.phase, phase != .ready {
                AdjustPhaseLine(phase: phase)
                    .padding(.horizontal, 16)
                    .padding(.bottom, 8)
            }

            groupsBar
                .disabled(!ready)
                .padding(.bottom, 8)

            Divider()
                .overlay(Color.white.opacity(0.10))

            if tool.isCrop {
                ScrollView {
                    VStack(spacing: 12) {
                        AdjustCropDeck(aspect: aspect)
                        HStack {
                            Spacer(minLength: 0)
                            KitPill(Self.doneCrop, symbol: "checkmark", prominent: true) {
                                model.view(.tool(tool: .sliders))
                            }
                            .accessibilityIdentifier("adjust-crop-done")
                        }
                    }
                    .padding(16)
                }
                .disabled(!ready)
            } else {
                slidersBody
                    .disabled(!ready)
            }
        }
        .dynamicTypeSize(...DynamicTypeSize.accessibility1)
        .onChange(of: adjust.panel?.groups.map(\.group)) { _, groups in
            if let groups, !groups.contains(choice.group), let first = groups.first {
                choice.group = first
            }
        }
    }

    // MARK: Header

    private var header: some View {
        HStack(spacing: Kit.gap) {
            Text("Adjust", comment: "Heading of the Adjust sheet and inspector panel.")
                .font(.headline)
            Spacer(minLength: 0)
            if inInspector {
                AdjustBeforeButton()
                    .disabled(!ready)
            }
            Button(action: onClose) {
                Image(systemName: "checkmark")
                    .font(.footnote.weight(.bold))
                    .frame(width: Kit.symbolSide, height: Kit.symbolSide)
            }
            .buttonStyle(.glassProminent)
            .tint(Kit.cta)
            .buttonBorderShape(.circle)
            .accessibilityLabel(LocalizedStringResource(
                "Done Adjusting", comment: "Button in Adjust's header: closes Adjust back to the Viewing Stage."))
            .accessibilityIdentifier("adjust-done")
        }
    }

    // MARK: Section jump pills

    @ViewBuilder
    private var groupsBar: some View {
        if let panel = adjust.panel, let value = adjust.value {
            ScrollView(.horizontal) {
                HStack(spacing: 6) {
                    ForEach(panel.groups, id: \.group) { info in
                        let edited = info.sliders.contains { !value.isDefault(control: $0.control) }
                        KitChip(
                            title: Self.shortGroupLabel(info),
                            value: nil,
                            on: !tool.isCrop && choice.group == info.group,
                            edited: edited
                        ) {
                            choice.group = info.group
                            if tool != .sliders { model.view(.tool(tool: .sliders)) }
                            scrollTarget = info.group
                            scrollToken += 1
                        }
                        .accessibilityIdentifier("adjust-group-\(String(describing: info.group))")
                    }
                    let reframe = value.reframe()
                    let cropEdited = reframe.angle != 0 || reframe.crop != nil || reframe.flip != .none
                        || reframe.turn != .none
                    KitChip(Self.crop, on: tool.isCrop, edited: cropEdited) {
                        if !tool.isCrop { model.openCrop() }
                    }
                    .accessibilityIdentifier("adjust-crop")
                }
                .padding(.horizontal, 16)
            }
            .scrollIndicators(.hidden)
            .kitScrollFade()
        }
    }

    /// Compact pill labels ("WB", "Detail", or the engine's label).
    private static func shortGroupLabel(_ info: AdjustGroupInfo) -> UserText {
        switch info.group {
        case .whiteBalance:
            .app(LocalizedStringResource("WB", comment: "Compact section jump pill for White Balance in Adjust."))
        case .sharpening:
            .app(LocalizedStringResource("Detail", comment: "Compact section jump pill for Sharpening/Detail in Adjust."))
        default:
            .verbatim(info.label)
        }
    }

    static let crop = LocalizedStringResource("Crop", comment: "A chip in Adjust's panel: crop, turn and flip.")
    static let doneCrop = LocalizedStringResource("Done Crop", comment: "Button in Adjust's Crop controls: returns to the adjustment sliders.")

    // MARK: Grouped colored sliders

    @ViewBuilder
    private var slidersBody: some View {
        if let panel = adjust.panel, let value = adjust.value {
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(spacing: 14) {
                        ForEach(panel.groups, id: \.group) { info in
                            sectionCard(info, value: value)
                                .id(info.group)
                        }
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, 12)
                }
                .onChange(of: scrollToken) { _, _ in
                    guard let target = scrollTarget else { return }
                    if reduceMotion {
                        proxy.scrollTo(target, anchor: .top)
                    } else {
                        withAnimation(.snappy(duration: 0.25)) {
                            proxy.scrollTo(target, anchor: .top)
                        }
                    }
                }
            }
        }
    }

    private func sectionCard(_ info: AdjustGroupInfo, value: AdjustValue) -> some View {
        let edited = info.sliders.contains { !value.isDefault(control: $0.control) }
        return VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 6) {
                Text(verbatim: info.label)
                    .font(.footnote.weight(.semibold))
                    .foregroundStyle(.secondary)
                    .textCase(.uppercase)
                if edited {
                    EditedDot()
                }
                Spacer(minLength: 0)
                if info.group == .whiteBalance {
                    AdjustEyedropperButton(eyedropping: eyedropping)
                }
            }
            ForEach(info.sliders, id: \.control) { slider in
                AdjustSliderRow(info: slider, value: value, style: .track)
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 10)
        .background(Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
    }

    /// The crop's shape; picking one keeps the reframe Crop opened on.
    private var aspect: Binding<CropAspect> {
        Binding(
            get: { if case .crop(let aspect, _) = tool { aspect } else { .original } },
            set: { model.view(.aspect(aspect: $0)) })
    }

    /// The eyedropper is up; turned on only from the sliders.
    private var eyedropping: Binding<Bool> {
        Binding(
            get: { tool == .eyedropper },
            set: { on in
                switch (tool, on) {
                case (.sliders, true): model.view(.tool(tool: .eyedropper))
                case (.eyedropper, false): model.view(.tool(tool: .sliders))
                default: break
                }
            })
    }
}

/// The active Adjust section, kept in `WorkspaceView` across shape changes.
struct AdjustChoice: Equatable {
    var group: DeptheosEngine.Group = .whiteBalance
}

/// Held: the render without its adjustments.
struct AdjustBeforeButton: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        KitHold(
            LocalizedStringResource("Before", comment: "Adjust: held, the photo shows without its adjustments."),
            on: model.adjustView?.before == true,
            hint: LocalizedStringResource(
                "Touch and hold to see the photo without its adjustments",
                comment: "VoiceOver hint on Adjust's Before button.")
        ) { model.view(.holdBefore(held: $0)) }
            .accessibilityIdentifier("adjust-before")
            .help(LocalizedStringResource(
                "Hold to see the render without its adjustments", comment: "Pointer tooltip of Adjust's Before button."))
    }
}

struct AdjustPhaseLine: View {
    @Environment(AppModel.self) private var model
    let phase: AdjustPhase

    var body: some View {
        switch phase {
        case .opening:
            Label(
                LocalizedStringResource("Opening the render…", comment: "Over Adjust's sliders while the render opens."),
                systemImage: "hourglass")
                .font(.footnote).foregroundStyle(.secondary)
        case .away:
            Label(
                LocalizedStringResource(
                    "Adjust picks up where it was when you're back",
                    comment: "Over Adjust's sliders while the app is away and Adjust has let go of the GPU."),
                systemImage: "pause.circle")
                .font(.footnote).foregroundStyle(.secondary)
        case .failed(let message):
            HStack {
                Text(message).font(.footnote).foregroundStyle(.secondary)
                Spacer()
                Button(LocalizedStringResource("Try Again", comment: "Adjust: opens the render again after a failure.")) {
                    model.adjust.retry()
                }
            }
        case .ready:
            EmptyView()
        }
    }
}

struct AdjustEyedropperButton: View {
    @Binding var eyedropping: Bool

    var body: some View {
        KitIconButton(
            LocalizedStringResource(
                "White Balance Eyedropper",
                comment: "Adjust: a tap on something neutral gray in the photo then sets the white balance."),
            symbol: "eyedropper", on: eyedropping, accent: true
        ) { eyedropping.toggle() }
            .controlSize(.small)
            .accessibilityAddTraits(.isToggle)
            .accessibilityIdentifier("adjust-eyedropper")
            .help(LocalizedStringResource(
                "White balance eyedropper: tap something neutral gray in the photo",
                comment: "Pointer tooltip of Adjust's eyedropper."))
    }
}

/// One slider or the crop tool's angle (ADR-171) on a `ParamSlider`: its
/// value as the engine words it, on the engine's track (the kelvin
/// track's bend is its) with a semantic colored horizontal gradient.
struct AdjustSliderRow: View {
    @Environment(AppModel.self) private var model
    let info: AdjustControlInfo
    let value: AdjustValue
    var style = ParamSlider.Style.track
    var onEditingChanged: (Bool) -> Void = { _ in }

    var body: some View {
        let adjust = model.adjust
        let (control, value) = (info.control, value)
        ParamSlider(
            verbatim: info.label,
            value: ParamValue(
                current: value.get(control: control), range: info.min...info.max, step: info.step,
                neutral: info.defaultValue, text: value.text(control: control),
                isDefault: value.isDefault(control: control), isInert: value.isInert(control: control),
                position: { value.position(control: control, value: $0) },
                number: { value.valueAt(control: control, p: $0) },
                set: { adjust.set(control, to: $0) },
                commit: { adjust.commit() },
                reset: { adjust.reset(control) },
                beginTyping: {
                    guard adjust.status?.phase == .ready, let id = adjust.renderID else { return nil }
                    return { adjust.type($0, for: control, on: id) }
                }),
            style: style,
            help: info.help,
            trackGradient: style == .track ? Self.gradient(for: control) : nil,
            typingScope: adjust.renderID,
            onEditing: onEditingChanged)
            .font(.subheadline)
            .accessibilityIdentifier(identifier)
    }

    private var identifier: String {
        guard case .slider(let slider) = info.control else { return "adjust-slider-angle" }
        return "adjust-slider-\(String(describing: slider))"
    }

    /// Muted opponent-color gradient for White Balance (`Temperature` and
    /// `Tint`), centered at 0.50 so the surround stays balanced while the
    /// detent tick marks the as-shot neutral. All other sliders stay plain
    /// native neutral tracks with directional active fills.
    private static func gradient(for control: AdjustControl) -> ParamTrackGradient? {
        guard case .slider(let slider) = control else { return nil }
        let neutral = UIColor(white: 0.525, alpha: 0.68) // #868686 achromatic
        switch slider {
        case .temperature:
            return ParamTrackGradient(stops: [
                .init(color: UIColor(red: 0.345, green: 0.553, blue: 0.780, alpha: 0.68), location: 0), // #588DC7
                .init(color: neutral, location: 0.5),
                .init(color: UIColor(red: 0.788, green: 0.596, blue: 0.298, alpha: 0.68), location: 1), // #C9984C
            ])
        case .tint:
            return ParamTrackGradient(stops: [
                .init(color: UIColor(red: 0.365, green: 0.620, blue: 0.404, alpha: 0.68), location: 0), // #5D9E67
                .init(color: neutral, location: 0.5),
                .init(color: UIColor(red: 0.678, green: 0.420, blue: 0.655, alpha: 0.68), location: 1), // #AD6BA7
            ])
        default:
            return nil
        }
    }
}

/// The histogram of the picture under its crop: luminance filled, the
/// channels over it, and a light in each corner, lit when its end clips.
/// A tap on either light turns the clipping overlay on or off; touches
/// elsewhere go through to the photo.
struct AdjustHistogramView: View {
    @Environment(AppModel.self) private var model
    let histogram: AdjustHistogram

    var body: some View {
        Canvas { context, size in
            func path(_ heights: [Float]) -> Path {
                var path = Path()
                path.move(to: CGPoint(x: 0, y: size.height))
                for (i, tall) in heights.enumerated() {
                    let x = size.width * CGFloat(i) / CGFloat(max(heights.count - 1, 1))
                    let y = size.height * (1 - CGFloat(tall))
                    path.addLine(to: CGPoint(x: x, y: y))
                }
                path.addLine(to: CGPoint(x: size.width, y: size.height))
                path.closeSubpath()
                return path
            }
            context.fill(path(histogram.luminance), with: .color(.white.opacity(0.25)))
            for (heights, color) in [(histogram.red, Color.red), (histogram.green, .green), (histogram.blue, .blue)] {
                context.stroke(path(heights), with: .color(color.opacity(0.7)), lineWidth: 1)
            }
        }
        .background(RoundedRectangle(cornerRadius: 6).fill(.black.opacity(0.3)))
        .allowsHitTesting(false)
        .accessibilityElement()
        .accessibilityLabel(Text(LocalizedStringResource("Histogram", comment: "VoiceOver label of Adjust's histogram.")))
        .accessibilityValue(Text(clippingText))
        .overlay(alignment: .topLeading) {
            light(
                lit: histogram.shadowsClipped ? .cyan : nil, corner: .topLeading, identifier: "adjust-shadows-clipped",
                label: LocalizedStringResource("Shadow Clipping", comment: "VoiceOver label of the histogram's left light, which turns the clipping overlay on or off."))
        }
        .overlay(alignment: .topTrailing) {
            light(
                lit: histogram.highlightsClipped ? .orange : nil, corner: .topTrailing, identifier: "adjust-highlights-clipped",
                label: LocalizedStringResource("Highlight Clipping", comment: "VoiceOver label of the histogram's right light, which turns the clipping overlay on or off."))
        }
    }

    /// One light, in a finger's room; ringed while the overlay is on.
    private func light(
        lit: Color?, corner: Alignment, identifier: String, label: LocalizedStringResource
    ) -> some View {
        let shown = model.adjust.clippingShown
        return Button(action: model.adjust.toggleClipping) {
            RoundedRectangle(cornerRadius: 2)
                .fill(lit ?? .clear)
                .strokeBorder(lit ?? .white.opacity(0.5), lineWidth: 1)
                .frame(width: 8, height: 8)
                .padding(3)
                .overlay {
                    if shown { RoundedRectangle(cornerRadius: 4).strokeBorder(Color.white, lineWidth: 1) }
                }
                .frame(width: 44, height: 44, alignment: corner)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(Text(label))
        .accessibilityValue(Text(
            lit == nil
                ? LocalizedStringResource("Not clipped", comment: "VoiceOver value of a clipping light that is off.")
                : LocalizedStringResource("Clipped", comment: "VoiceOver value of a clipping light that is lit.")))
        .accessibilityHint(Text(
            shown
                ? LocalizedStringResource("Hides clipping on the photo", comment: "VoiceOver hint on a clipping light while the clipping overlay is on.")
                : LocalizedStringResource("Shows clipping on the photo", comment: "VoiceOver hint on a clipping light while the clipping overlay is off.")))
        .accessibilityAddTraits(shown ? [.isToggle, .isSelected] : .isToggle)
        .accessibilityIdentifier(identifier)
    }

    private var clippingText: LocalizedStringResource {
        switch (histogram.shadowsClipped, histogram.highlightsClipped) {
        case (true, true):
            LocalizedStringResource("Shadows and highlights clipped", comment: "VoiceOver value of Adjust's histogram.")
        case (true, false):
            LocalizedStringResource("Shadows clipped", comment: "VoiceOver value of Adjust's histogram.")
        case (false, true):
            LocalizedStringResource("Highlights clipped", comment: "VoiceOver value of Adjust's histogram.")
        case (false, false):
            LocalizedStringResource("Nothing clipped", comment: "VoiceOver value of Adjust's histogram.")
        }
    }
}
