import SwiftUI
@preconcurrency import DeptheosEngine

/// Adjust's photo (ADR-171): Before while held, else the result with a
/// drag's preview or the clipping marks over it, the crop tool on it in
/// Crop and the white balance eyedropper's tap. It runs full bleed; the
/// chrome's depth only sets what it fits inside.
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
    /// View tab.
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
            model.selectTab(.view)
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

/// The Adjust tab's panel: a chip per heading and Crop, each dotted once
/// edited, under a trailing fade; then the heading's sliders as chips over
/// one ruler, or Crop's tools. While the ruler is dragged the rest fades,
/// so the photo shows. The heading and the slider each shows are the
/// workspace's (`AdjustChoice`), kept through a change of shape.
struct AdjustToolPanel: View {
    @Environment(AppModel.self) private var model
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Binding var choice: AdjustChoice
    /// The ruler is being dragged.
    @State private var dragging = false

    private var adjust: AdjustModel { model.adjust }
    private var ready: Bool { adjust.status?.phase == .ready }
    private var tool: Tool { model.adjustView?.tool ?? .sliders }

    var body: some View {
        VStack(spacing: Kit.gap) {
            if let phase = adjust.status?.phase, phase != .ready {
                AdjustPhaseLine(phase: phase)
                    .frame(minHeight: Kit.control)
            }
            Group {
                groups
                    .opacity(dragging ? 0 : 1)
                    .allowsHitTesting(!dragging)
                if tool.isCrop {
                    AdjustCropDeck(aspect: aspect)
                } else if let panel = adjust.panel, let value = adjust.value,
                          let info = panel.groups.first(where: { $0.group == choice.group }) ?? panel.groups.first {
                    if info.sliders.count > 1 || info.group == .whiteBalance {
                        HStack(spacing: 6) {
                            if info.sliders.count > 1 {
                                chips(info, value: value)
                            } else {
                                Spacer(minLength: 0)
                            }
                            if info.group == .whiteBalance {
                                AdjustEyedropperButton(eyedropping: eyedropping)
                            }
                        }
                        .opacity(dragging ? 0 : 1)
                        .allowsHitTesting(!dragging)
                    }
                    if let shown = shown(in: info) {
                        AdjustSliderRow(control: .slider(shown), value: value, style: .ruler) { editing in
                            withAnimation(reduceMotion ? nil : .easeInOut(duration: editing ? 0.14 : 0.18)) {
                                dragging = editing
                            }
                        }
                    }
                }
            }
            .disabled(!ready)
        }
        .dynamicTypeSize(...DynamicTypeSize.accessibility1)
        .onChange(of: adjust.panel?.groups.map(\.group)) { _, groups in
            if let groups, !groups.contains(choice.group), let first = groups.first { choice.group = first }
        }
        // Leaving mid-drag leaves nothing faded.
        .onDisappear { dragging = false }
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

    /// A chip per heading, then Crop.
    @ViewBuilder
    private var groups: some View {
        if let panel = adjust.panel, let value = adjust.value {
            ScrollView(.horizontal) {
                HStack(spacing: 6) {
                    ForEach(panel.groups, id: \.group) { info in
                        let edited = info.sliders.contains { !value.isDefault(slider: $0.slider) }
                        KitChip(verbatim: info.label, on: !tool.isCrop && choice.group == info.group, edited: edited) {
                            choice.group = info.group
                            if tool != .sliders { model.view(.tool(tool: .sliders)) }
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
                .padding(.trailing, 14)
            }
            .scrollIndicators(.hidden)
            .kitScrollFade()
        }
    }

    static let crop = LocalizedStringResource("Crop", comment: "A chip in Adjust's panel: crop, turn and flip.")

    /// The slider on the ruler: the one picked for the heading, else its first.
    private func shown(in info: AdjustGroupInfo) -> AdjustSliderInfo? {
        info.sliders.first { $0.slider == choice.slider[info.group] } ?? info.sliders.first
    }

    /// The heading's sliders, each with its value and a dot once moved.
    private func chips(_ info: AdjustGroupInfo, value: AdjustValue) -> some View {
        let picked = shown(in: info)?.slider
        return ScrollView(.horizontal) {
            HStack(spacing: 6) {
                ForEach(info.sliders, id: \.slider) { each in
                    KitChip(
                        verbatim: each.label, value: value.text(slider: each.slider), on: each.slider == picked,
                        edited: !value.isDefault(slider: each.slider)
                    ) {
                        choice.slider[info.group] = each.slider
                    }
                    .accessibilityIdentifier("adjust-chip-\(String(describing: each.slider))")
                }
            }
            .padding(.trailing, 14)
        }
        .scrollIndicators(.hidden)
        .kitScrollFade()
        .sensoryFeedback(.selection, trigger: picked)
    }
}

/// The heading Adjust's panel shows and the slider each heading has on
/// the ruler: the workspace's, so a change of shape keeps them.
struct AdjustChoice: Equatable {
    var group: DeptheosEngine.Group = .tone
    var slider: [DeptheosEngine.Group: DeptheosEngine.Slider] = [:]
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
            .accessibilityAddTraits(.isToggle)
            .accessibilityIdentifier("adjust-eyedropper")
            .help(LocalizedStringResource(
                "White balance eyedropper: tap something neutral gray in the photo",
                comment: "Pointer tooltip of Adjust's eyedropper."))
    }
}

/// One slider or the crop tool's angle (ADR-171) on a `ParamSlider`: its
/// value as the engine words it, on the engine's track (the kelvin
/// track's bend is its). A change goes on until let go, then commits; a
/// double tap on the label resets it, and a tap on the value types one,
/// on the render it was asked for.
struct AdjustSliderRow: View {
    @Environment(AppModel.self) private var model
    let control: AdjustControl
    let value: AdjustValue
    var style = ParamSlider.Style.track
    var onEditingChanged: (Bool) -> Void = { _ in }

    var body: some View {
        let adjust = model.adjust
        let (control, value) = (control, value)
        ParamSlider(
            verbatim: control.label,
            value: ParamValue(
                current: control.current(in: value), range: control.range, step: control.step,
                neutral: control.neutral, text: control.text(in: value),
                isDefault: control.isDefault(in: value), isInert: control.isInert(in: value),
                position: { control.position(of: $0, in: value) },
                number: { control.number(at: $0, in: value) },
                set: { adjust.set(control, to: $0) },
                commit: { adjust.commit() },
                reset: { adjust.reset(control) },
                beginTyping: {
                    guard adjust.status?.phase == .ready, let id = adjust.renderID else { return nil }
                    return { adjust.type($0, for: control, on: id) }
                }),
            style: style, help: control.help, typingScope: adjust.renderID, onEditing: onEditingChanged)
            .font(.subheadline)
            .accessibilityIdentifier(control.identifier)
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
