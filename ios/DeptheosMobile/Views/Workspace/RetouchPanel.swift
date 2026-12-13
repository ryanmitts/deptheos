import SwiftUI
@preconcurrency import DeptheosEngine

/// Retouch's compact floating Liquid Glass brush bar: Brush/Eraser toggle,
/// Source Focus Rail with Paint From menu, Eye peek, Sharpest Frame dropper,
/// Brush Settings (native `.popover` on wide windows, compact `.sheet` on
/// phones), and Done. No grabber pill, keeping the canvas unobstructed for
/// finger and Apple Pencil painting.
struct RetouchPanel: View {
    @Environment(AppModel.self) private var model
    /// Wide window (iPad / Duo inner): Brush Settings opens as a `.popover`.
    let wide: Bool
    /// Size or Hardness dragged: shows the centered brush ring on the canvas.
    let previewBrush: (Bool) -> Void
    let onClose: () -> Void
    /// Brush settings popover (wide) or compact sheet (phone).
    @State private var brushSettingsOpen = false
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
                .padding(.horizontal, 16)
                .frame(minHeight: Kit.control)
                .kitGlassCapsule(interactive: false)
            case .failed(let reason, _)?:
                HStack(spacing: Kit.gap) {
                    Text(reason)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                    Spacer(minLength: 0)
                    KitPill(Self.retry, prominent: true) { paint.retryOpen() }
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 10)
                .frame(maxWidth: Kit.panelWidth)
                .kitPanel()
            case .ready?, nil:
                controls
            }
        }
        // Leaving, the engine waits for the paint's display: nothing changes it.
        .disabled(paint.leaving)
        .dynamicTypeSize(...DynamicTypeSize.accessibility1)
        .sensoryFeedback(.impact(weight: .light), trigger: pickTaps)
        .onChange(of: brushSettingsOpen) { _, open in
            if !open { previewBrush(false) }
        }
        .onDisappear { previewBrush(false) }
        .sheet(isPresented: Binding(
            get: { !wide && brushSettingsOpen },
            set: { if !$0 { brushSettingsOpen = false } })
        ) {
            BrushSettingsView(previewBrush: previewBrush, onDone: { brushSettingsOpen = false })
                .presentationDetents([.height(340), .medium])
                .presentationDragIndicator(.visible)
                .presentationBackgroundInteraction(.enabled(upThrough: .height(340)))
                .preferredColorScheme(.dark)
        }
    }

    static let openingLabel = LocalizedStringResource(
        "Opening for Retouch…", comment: "Retouch's panel while the render opens for painting, which can't start until it has.")
    static let retry = LocalizedStringResource(
        "Retry", comment: "Retouch's panel after the render couldn't open for painting: opens it again.")

    @ViewBuilder
    private var controls: some View {
        if !model.railFrames.isEmpty {
            GlassEffectContainer(spacing: Kit.gap) {
                HStack(spacing: Kit.gap) {
                    paintFrom
                    rail
                }
            }
            .frame(maxWidth: 460)
        }
        GlassEffectContainer(spacing: 6) {
            HStack(spacing: 6) {
                brushEraser(iconsOnly: !wide)
                brushSettingsButton
                eye
                picker
                doneButton
            }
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
            .kitGlassCapsule(interactive: false)
            .accessibilityIdentifier("retouch-brush-eraser")
    }

    private var brushSettingsButton: some View {
        KitIconButton(Self.brushSettingsLabel, symbol: "slider.horizontal.3", on: brushSettingsOpen) {
            brushSettingsOpen.toggle()
        }
        .accessibilityValue(Text(paint.radiusLabel))
        .accessibilityIdentifier("retouch-brush-settings")
        .help(Self.brushSettingsLabel)
        .popover(isPresented: Binding(
            get: { wide && brushSettingsOpen },
            set: { if !$0 { brushSettingsOpen = false } })
        ) {
            BrushSettingsView(previewBrush: previewBrush, onDone: { brushSettingsOpen = false })
                .frame(width: 320)
                .preferredColorScheme(.dark)
        }
    }

    private var doneButton: some View {
        Button(action: onClose) {
            Image(systemName: "checkmark")
                .font(.body.weight(.semibold))
                .frame(width: Kit.symbolSide, height: Kit.symbolSide)
        }
        .buttonStyle(.glassProminent)
        .tint(Kit.cta)
        .buttonBorderShape(.circle)
        .accessibilityLabel(LocalizedStringResource(
            "Done Retouching", comment: "Button in Retouch's floating brush bar: closes Retouch back to the Viewing Stage."))
        .accessibilityIdentifier("retouch-done")
    }

    static let brush = LocalizedStringResource("Brush", comment: "Retouch's panel: the brush tool, which paints from the source.")
    static let eraser = LocalizedStringResource("Eraser", comment: "Retouch's panel: the eraser tool, which paints the render back as stacked.")
    static let brushSettingsLabel = LocalizedStringResource(
        "Brush Settings", comment: "Button in Retouch's brush bar: opens Size, Hardness, Opacity, Flow and Color Match.")

    // MARK: Paint From and Source Rail

    /// The frames, a render, or the original.
    private var paintFrom: some View {
        let renders = model.history.renders
        let source = paint.selection
        return Menu {
            paintFromMenu
        } label: {
            PaintFromLabel(source: source, renders: renders)
                .padding(.horizontal, 6)
                .frame(minHeight: Kit.symbolSide)
        }
        .kitGlassButton(lit: paint.sourceFrame == nil)
        .buttonBorderShape(.capsule)
        .fixedSize()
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
            .kitGlassCapsule(interactive: true)
            .frame(maxWidth: .infinity)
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

/// Brush settings content for Retouch's native popover (iPad) or compact
/// sheet (phone): Size, Hardness, Opacity, Flow, and Color Match.
private struct BrushSettingsView: View {
    @Environment(AppModel.self) private var model
    let previewBrush: (Bool) -> Void
    let onDone: () -> Void

    var body: some View {
        @Bindable var paint = model.paint
        ScrollView {
            VStack(spacing: 14) {
                HStack {
                    Text(RetouchPanel.brushSettingsLabel)
                        .font(.headline)
                    Spacer(minLength: 0)
                    Button(action: onDone) {
                        Image(systemName: "xmark")
                            .font(.footnote.weight(.bold))
                            .frame(width: 24, height: 24)
                    }
                    .buttonStyle(.glass)
                    .buttonBorderShape(.circle)
                    .controlSize(.small)
                    .accessibilityLabel(LocalizedStringResource(
                        "Close Brush Settings", comment: "Button in Retouch's brush settings popover/sheet: closes it."))
                }
                ParamSlider(BrushWords.size, value: paint.sizeValue, onEditing: previewBrush)
                ParamSlider(BrushWords.hardness, value: paint.hardnessValue, onEditing: previewBrush)
                ParamSlider(BrushWords.opacity, value: paint.opacityValue)
                ParamSlider(BrushWords.flow, value: paint.flowValue)
                Divider().overlay(Color.white.opacity(0.12))
                Toggle(BrushWords.matchTone, isOn: $paint.matchTone)
                    .tint(.accentColor)
                Toggle(BrushWords.onlyWhereColorsMatch, isOn: $paint.toleranceOn)
                    .tint(.accentColor)
                if paint.toleranceOn {
                    ParamSlider(BrushWords.within, value: paint.toleranceValue)
                }
            }
            .padding(16)
        }
        .font(.subheadline)
    }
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
