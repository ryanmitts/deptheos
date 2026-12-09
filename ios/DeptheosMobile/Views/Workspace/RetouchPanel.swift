import SwiftUI
@preconcurrency import DeptheosEngine

/// What the Retouch panel's control row sets: the source, or one of the
/// brush's settings.
enum RetouchChip: String, CaseIterable, Hashable {
    case source
    case size
    case hardness
    case opacity
    case flow
    case tolerance
}

/// The Retouch tab's panel: Brush or Eraser, the eye (held, the source in
/// the painted result's place) and Sharpest Frame; then a chip for the
/// source and each brush setting, the chosen one's control under them. The
/// Source rail scrubbed shows the frame (`WorkspaceView`). While the canvas
/// opens, or after it failed, that in its place.
struct RetouchPanel: View {
    @Environment(AppModel.self) private var model
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Binding var chip: RetouchChip
    /// Size or Hardness dragged: the brush ring on the photo.
    let previewBrush: (Bool) -> Void
    /// Bumped per Paint From pick, for its haptic.
    @State private var pickTaps = 0

    private var paint: PaintModel { model.paint }

    var body: some View {
        VStack(spacing: Kit.gap) {
            switch paint.canvasState {
            case .opening?:
                Label {
                    Text(Self.openingLabel)
                } icon: {
                    ProgressView().controlSize(.small)
                }
                .font(.footnote)
                .foregroundStyle(.secondary)
                .frame(maxWidth: .infinity, minHeight: Kit.control)
            case .failed(let reason, _)?:
                HStack(spacing: Kit.gap) {
                    Text(reason)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                    Spacer(minLength: 0)
                    KitPill(Self.retry, prominent: true) { paint.retryOpen() }
                }
            case .ready?, nil:
                controls
            }
        }
        .dynamicTypeSize(...DynamicTypeSize.accessibility1)
        .sensoryFeedback(.impact(weight: .light), trigger: pickTaps)
        .onChange(of: chip) { _, chip in
            if chip != .size, chip != .hardness { previewBrush(false) }
        }
        .onDisappear { previewBrush(false) }
    }

    static let openingLabel = LocalizedStringResource(
        "Opening for Retouch…", comment: "Retouch's panel while the render opens for painting, which can't start until it has.")
    static let retry = LocalizedStringResource(
        "Retry", comment: "Retouch's panel after the render couldn't open for painting: opens it again.")

    @ViewBuilder
    private var controls: some View {
        // Brush and Eraser as symbols where their names don't fit.
        ViewThatFits(in: .horizontal) {
            toolRow(iconsOnly: false)
            toolRow(iconsOnly: true)
        }
        chips
        control
            .frame(minHeight: Kit.control)
    }

    /// Brush or Eraser.
    private func toolRow(iconsOnly: Bool) -> some View {
        HStack(spacing: Kit.gap) {
            brushEraser(iconsOnly: iconsOnly)
            Spacer(minLength: 0)
            eye
            picker
        }
    }

    private func brushEraser(iconsOnly: Bool) -> some View {
        KitTabs(
            tabs: [
                KitTab(false, title: Self.brush, symbol: "paintbrush.pointed"),
                KitTab(true, title: Self.eraser, symbol: "eraser"),
            ],
            selection: Binding(
                get: { paint.erasing },
                set: { $0 ? paint.useEraser() : paint.useBrush() }),
            equal: false, iconsOnly: iconsOnly)
            .fixedSize()
            .accessibilityIdentifier("retouch-brush-eraser")
    }

    static let brush = LocalizedStringResource("Brush", comment: "Retouch's panel: the brush tool, which paints from the source.")
    static let eraser = LocalizedStringResource("Eraser", comment: "Retouch's panel: the eraser tool, which paints the render back as stacked.")

    // MARK: Chips

    private var chips: some View {
        let ranges = paint.ranges
        return ScrollView(.horizontal) {
            HStack(spacing: 6) {
                KitChip(title: .app(Self.source), value: sourceText, on: chip == .source, edited: false) { pick(.source) }
                paramChip(.size, title: BrushWords.size, value: paint.sizeValue)
                paramChip(.hardness, title: BrushWords.hardness, value: paint.hardnessValue)
                paramChip(.opacity, title: BrushWords.opacity, value: paint.opacityValue)
                paramChip(.flow, title: BrushWords.flow, value: paint.flowValue)
                KitChip(
                    Self.colorMatch,
                    value: paint.toleranceOn ? PaintModel.percent(paint.tolerance) : String(localized: Self.off),
                    on: chip == .tolerance,
                    edited: paint.toleranceOn && paint.tolerance != ranges.tolerance.defaultValue
                ) { pick(.tolerance) }
            }
            .padding(.trailing, 14)
        }
        .scrollIndicators(.hidden)
        .kitScrollFade()
    }

    static let source = LocalizedStringResource(
        "Source", comment: "A chip in Retouch's panel: what the brush paints from, a frame, another render or the original. Its value is the source.")
    static let colorMatch = LocalizedStringResource(
        "Color Match", comment: "A chip in Retouch's panel: paints only where the source's colors are close to the result's.")
    static let off = LocalizedStringResource("Off", comment: "The value on Retouch's Color Match chip while it is off.")

    /// "Frame 23", "#3", "Original".
    private var sourceText: String {
        paint.label(of: paint.selection, renders: model.history.renders).string
    }

    private func paramChip(_ param: RetouchChip, title: LocalizedStringResource, value: ParamValue) -> some View {
        KitChip(title, value: value.text, on: chip == param, edited: !value.isDefault) { pick(param) }
    }

    private func pick(_ next: RetouchChip) {
        withAnimation(reduceMotion ? nil : .snappy(duration: 0.18)) { chip = next }
    }

    // MARK: The chosen chip's control

    @ViewBuilder
    private var control: some View {
        @Bindable var paint = model.paint
        switch chip {
        case .source:
            HStack(spacing: Kit.gap) {
                paintFrom
                rail
            }
        case .size:
            ParamSlider(BrushWords.size, value: paint.sizeValue, onEditing: previewBrush)
        case .hardness:
            ParamSlider(BrushWords.hardness, value: paint.hardnessValue, onEditing: previewBrush)
        case .opacity:
            ParamSlider(BrushWords.opacity, value: paint.opacityValue)
        case .flow:
            ParamSlider(BrushWords.flow, value: paint.flowValue)
        case .tolerance:
            HStack(spacing: 10) {
                Toggle(BrushWords.onlyWhereColorsMatch, isOn: $paint.toleranceOn)
                    .labelsHidden()
                    .tint(.accentColor)
                ParamSlider(BrushWords.within, value: paint.toleranceValue)
                    .disabled(!paint.toleranceOn)
                    .opacity(paint.toleranceOn ? 1 : 0.4)
            }
        }
    }

    /// The frames, a render, or the original.
    private var paintFrom: some View {
        let renders = model.history.renders
        let source = paint.selection
        return Menu {
            paintFromMenu
        } label: {
            PaintFromLabel(source: source, renders: renders)
                .padding(.horizontal, 10)
                .frame(height: Kit.chip)
                .background(paint.sourceFrame == nil ? Kit.selected : Kit.fill, in: Capsule())
                .frame(minHeight: Kit.control)
                .contentShape(Rectangle())
        }
        .fixedSize()
        .tint(.primary)
        .accessibilityLabel(Self.paintFromTitle)
        .accessibilityValue(Text(verbatim: spoken(source, renders: renders)))
        .help(Self.paintFromTitle)
    }

    private func spoken(_ source: SourceKind?, renders: [RenderInfo]) -> String {
        if case .render(let id)? = source, let render = renders.first(where: { $0.id == id }) {
            return render.spokenNumber
        }
        return paint.label(of: source, renders: renders).string
    }

    @ViewBuilder
    private var paintFromMenu: some View {
        Toggle(isOn: Binding(get: { paint.sourceFrame != nil }, set: { _ in
            guard paint.sourceFrame == nil else { return }
            pickTaps += 1
            paint.useFrames()
        })) {
            Label { Text(FramesSection.frames) } icon: { Image(systemName: Self.framesSymbol) }
        }
        .disabled(paint.frames.isEmpty)
        if !model.paintRenders.isEmpty {
            Section {
                ForEach(model.paintRenders, id: \.id) { render in
                    Toggle(isOn: Binding(get: { paint.sourceRender == render.id }, set: { _ in
                        guard paint.sourceRender != render.id else { return }
                        pickTaps += 1
                        model.paintFrom(render: render.id)
                    })) {
                        Label { Text(render.menuTitle) } icon: { Image(systemName: RenderInfo.symbol) }
                    }
                    .accessibilityLabel(Text(verbatim: render.spokenLabel))
                }
            }
        }
        Section {
            Toggle(isOn: Binding(get: { paint.erasing }, set: { _ in
                guard !paint.erasing else { return }
                pickTaps += 1
                paint.useEraser()
            })) {
                Label { Text(Self.originalLabel) } icon: { Image(systemName: Self.originalSymbol) }
                Text("Paints the render back as stacked", comment: "Under Original, the last item of the Paint From menu in Retouch's panel.")
            }
        }
    }

    static let framesSymbol = "photo.stack"
    static let originalSymbol = "eraser"

    static let originalLabel = LocalizedStringResource(
        "Original", comment: "What the brush paints from: the render as stacked, which the eraser and Original in the Paint From menu paint back. After 'Source · ' over the source's picture.")

    static let paintFromTitle = LocalizedStringResource(
        "Paint From", comment: "VoiceOver label and pointer tooltip of the Paint From menu in Retouch's panel: the frames, the renders and the original the brush can paint from. Its value is what is painted from.")

    /// The frame painted from, with marks on those painted from so far.
    private var rail: some View {
        let frames = model.railFrames
        return FocusRail(
            frames: frames,
            selection: Binding(
                get: { paint.sourceFrame.flatMap { file in frames.firstIndex { $0.path == file } } },
                set: { index in
                    if let index, frames.indices.contains(index) { paint.scrub(to: frames[index].path) }
                }),
            marks: model.paintedMarks(in: frames))
            .background(Kit.fill, in: Capsule())
            .frame(maxWidth: .infinity)
            .environment(\.automationLoupe, Automation.flag("RailLoupe"))
    }

    // MARK: The eye and Sharpest Frame

    private var eye: some View {
        KitHold(Self.showSource, symbol: "eye", onSymbol: "eye.fill", on: paint.peeking, latches: true) {
            paint.setPeeking($0)
        }
        .help(paint.onlyPencilPaints ? Self.holdHint : Self.eyeHint)
        .accessibilityIdentifier("retouch-eye")
    }

    static let showSource = LocalizedStringResource(
        "Show the source", comment: "VoiceOver label of the eye in Retouch's panel: shows what the brush paints from in place of the painted result.")
    static let eyeHint = LocalizedStringResource(
        "Touch and hold the eye to see the source",
        comment: "Retouch: the eye's pointer tooltip, when a finger paints too.")
    /// When only the Pencil paints, a finger's hold shows the source.
    static let holdHint = LocalizedStringResource(
        "Touch and hold to see the source", comment: "Paint mode hint, when only Apple Pencil paints: a finger's touch and hold shows the source.")

    private var picker: some View {
        KitIconButton(Self.sharpestFrame, symbol: "eyedropper", on: paint.touch == .picksFrame, accent: true) {
            paint.toggleFramePicker()
        }
        .disabled(!paint.canPickAtPoint)
        .accessibilityAddTraits(.isToggle)
        .accessibilityHint(Self.pickHint)
        .help(Self.pickHint)
    }

    static let sharpestFrame = LocalizedStringResource(
        "Sharpest Frame", comment: "Button in Retouch's panel (VoiceOver label): the next tap on the photo paints from the frame sharpest there.")
    static let pickHint = LocalizedStringResource(
        "Tap the photo to paint from the frame sharpest there",
        comment: "Retouch: the hint over the photo while Sharpest Frame is on, and that button's VoiceOver hint and pointer tooltip.")
}

/// Retouch's keys, while retouching whether or not the panel shows: [ and
/// ] the size, with Shift the hardness, \ the eye, E and B the eraser and
/// brush, K Sharpest Frame.
struct RetouchKeys: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        let paint = model.paint
        ZStack {
            Button { paint.scaleRadius(by: PaintModel.smallerStep) } label: { EmptyView() }
                .keyboardShortcut("[", modifiers: [])
            Button { paint.scaleRadius(by: PaintModel.largerStep) } label: { EmptyView() }
                .keyboardShortcut("]", modifiers: [])
            Button { paint.nudgeHardness(by: -PaintModel.hardnessStep) } label: { EmptyView() }
                .keyboardShortcut("[", modifiers: .shift)
            Button { paint.nudgeHardness(by: PaintModel.hardnessStep) } label: { EmptyView() }
                .keyboardShortcut("]", modifiers: .shift)
            Button { paint.togglePeek() } label: { EmptyView() }
                .keyboardShortcut("\\", modifiers: [])
            Button { paint.useEraser() } label: { EmptyView() }
                .keyboardShortcut("e", modifiers: [])
            Button { paint.useBrush() } label: { EmptyView() }
                .keyboardShortcut("b", modifiers: [])
            Button { if paint.canPickAtPoint { paint.toggleFramePicker() } } label: { EmptyView() }
                .keyboardShortcut("k", modifiers: [])
        }
        // A key typed into a field is text.
        .disabled(model.editingText)
        .opacity(0)
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
}

/// Paint From's label: the source led by its kind's symbol ("Frames", "#2
/// ★", "Original"), with the chevron.
private struct PaintFromLabel: View {
    @Environment(AppModel.self) private var model
    let source: SourceKind?
    let renders: [RenderInfo]

    var body: some View {
        HStack(spacing: 4) {
            Image(systemName: symbol).font(.caption)
            Text(text)
                .monospacedDigit()
                .lineLimit(1)
            if render?.picked == true {
                Image(systemName: "star.fill").font(.caption2).foregroundStyle(.yellow)
            }
            Image(systemName: "chevron.down")
                .font(.caption2.weight(.semibold))
                .foregroundStyle(.secondary)
        }
        .font(Kit.strong)
        .foregroundStyle(.primary)
    }

    private var render: RenderInfo? {
        guard case .render(let id)? = source else { return nil }
        return renders.first { $0.id == id }
    }

    private var symbol: String {
        switch source {
        case .frame?, nil: RetouchPanel.framesSymbol
        case .render?: RenderInfo.symbol
        case .original?: RetouchPanel.originalSymbol
        }
    }

    private var text: UserText {
        switch source {
        case .frame?, nil: .app(FramesSection.frames)
        case .render?, .original?: model.paint.label(of: source, renders: renders)
        }
    }
}
