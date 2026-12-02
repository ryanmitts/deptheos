import SwiftUI
@preconcurrency import DeptheosEngine

private let stateLog = AppLog(category: "state")

/// The tool on the photo beside the sliders, held by `AdjustSessionView`
/// and changed only by its `setPhotoTool`. That Crop is up is the engine's
/// view's to say; this follows it.
///
/// Lifecycle: none, eyedropping (a tap on the photo picks the white
/// balance) or cropping (the crop's shape while dragging it, and the
/// reframe Crop opened on, which Esc puts back).
///
///     none ◀──the eyedropper's button, a pick or Esc──▶ eyedropping
///     none, eyedropping ──Crop opened──▶ cropping
///     cropping ──a shape picked──▶ cropping
///     cropping ──Crop left──▶ none
enum AdjustPhotoTool {
    case none
    case eyedropping
    case cropping(aspect: CropAspect, opened: Reframe?)

    var logName: String {
        switch self {
        case .none: "none"
        case .eyedropping: "eyedropping"
        case .cropping: "cropping"
        }
    }
}

/// Adjust over Stacking (ADR-171): the photo with the preview over it, the
/// toolbar, and the deck. In a window taller than wide the deck is a bottom
/// group bar with an overlay slider drawer that fades out while dragging; in a
/// wider one it is a column beside the photo. A change of shape keeps the
/// heading and tool, which live here and in the engine's view.
struct AdjustSessionView: View {
    @Environment(AppModel.self) private var model
    /// The heading whose sliders the drawer shows.
    @State private var group: DeptheosEngine.Group = .tone
    /// Whether the portrait overlay drawer is expanded above the group bar.
    @State private var drawerOpen = true
    /// The slider currently being dragged in portrait, so the rest of the
    /// drawer can fade out to leave the photo unobstructed.
    @State private var draggingSlider: DeptheosEngine.Slider?
    /// Where the deck sits, from the window's shape.
    @State private var place = DeckPlace.under
    /// The strip's histogram, over the photo's corner.
    @AppStorage("adjustHistogramShown") private var histogramShown = false
    /// The tool on the photo, changed only by `setPhotoTool`.
    @State private var photoTool = AdjustPhotoTool.none

    private var adjust: AdjustModel { model.adjust }
    private var column: Bool { place != .under }

    private func setPhotoTool(_ new: AdjustPhotoTool) {
        if photoTool.logName != new.logName {
            stateLog.debug("adjust photo tool: \(photoTool.logName, privacy: .public) → \(new.logName, privacy: .public)")
        }
        photoTool = new
    }

    /// The eyedropper is up; turned on only outside Crop.
    private var eyedropping: Binding<Bool> {
        Binding(
            get: { if case .eyedropping = photoTool { true } else { false } },
            set: { on in
                switch (photoTool, on) {
                case (.none, true): setPhotoTool(.eyedropping)
                case (.eyedropping, false): setPhotoTool(.none)
                default: break
                }
            })
    }

    /// The crop's shape; picking one keeps the reframe Crop opened on.
    private var aspect: Binding<CropAspect> {
        Binding(
            get: { if case .cropping(let aspect, _) = photoTool { aspect } else { .original } },
            set: { new in
                let opened: Reframe? = if case .cropping(_, let opened) = photoTool { opened } else { nil }
                setPhotoTool(.cropping(aspect: new, opened: opened))
            })
    }

    var body: some View {
        NavigationStack {
            HStack(spacing: 0) {
                VStack(spacing: 0) {
                    // The photo fits above the slim bottom group bar; the
                    // portrait drawer floats over its lower edge and dissolves
                    // while dragging a slider so the photo never jumps.
                    ZStack(alignment: .bottom) {
                        ZStack(alignment: .topTrailing) {
                            Color.viewer.ignoresSafeArea()
                            photo
                                .scrollEdgeEffectHidden(true, for: .all)
                                .ignoresSafeArea(.container, edges: column ? .all : [.top, .horizontal])
                            if !column, histogramShown,
                               model.adjustView?.tool != .crop,
                               model.adjustView?.before != true,
                               let histogram = adjust.histogram {
                                AdjustHistogramView(histogram: histogram)
                                    .frame(width: 132, height: 48)
                                    .padding(12)
                            }
                            if model.adjustView?.before == true {
                                Text(LocalizedStringResource("Before", comment: "Adjust: held, the photo shows without its adjustments."))
                                    .font(.caption.weight(.semibold))
                                    .foregroundStyle(Color.hudText)
                                    .padding(.horizontal, 10)
                                    .padding(.vertical, 5)
                                    .background(Capsule().fill(Color.hud))
                                    .overlay(Capsule().strokeBorder(Color.hudBorder, lineWidth: 1))
                                    .frame(maxWidth: .infinity, alignment: .top)
                                    .padding(.top, 12)
                                    .allowsHitTesting(false)
                            }
                        }
                        if !column, drawerOpen {
                            AdjustCompactDrawer(
                                group: $group,
                                drawerOpen: $drawerOpen,
                                draggingSlider: $draggingSlider,
                                eyedropping: eyedropping,
                                aspect: aspect
                            )
                            .padding(.horizontal, 8)
                            .padding(.bottom, 8)
                            .transition(.move(edge: .bottom).combined(with: .opacity))
                        }
                    }
                    if !column {
                        AdjustCompactDock(
                            group: $group,
                            drawerOpen: $drawerOpen,
                            eyedropping: eyedropping,
                            aspect: aspect
                        )
                        .opacity(draggingSlider == nil ? 1 : 0)
                        .allowsHitTesting(draggingSlider == nil)
                        .animation(.easeInOut(duration: 0.15), value: draggingSlider != nil)
                        .background(Color.viewer.ignoresSafeArea())
                    }
                }
                if case .beside(let width) = place {
                    AdjustDeck(group: $group, eyedropping: eyedropping, aspect: aspect)
                        .frame(width: width)
                        .background(.background.secondary)
                }
            }
            .measure("adjust deck place", for: DeckPlace.self) { DeckPlace(for: $0.size) } action: { place = $0 }
            // A typed value's keyboard covers the deck: nothing moves.
            .ignoresSafeArea(.keyboard)
            #if DEBUG
            .background { if E2E.adjusting != nil { E2EAdjustHook() } }
            #endif
            .navigationTitle(Text(model.adjustTitle))
            .navigationBarTitleDisplayMode(.inline)
            .barsNeverMinimize()
            .toolbar { toolbar }
            .toolbarColorScheme(.dark, for: .navigationBar, .bottomBar)
            .background {
                if inTool {
                    Button("", action: leaveTool)
                        .keyboardShortcut(.escape, modifiers: [])
                        .frame(width: 0, height: 0)
                        .opacity(0)
                        .accessibilityHidden(true)
                }
                // The lights' key, with the histogram shown or not.
                Button("", action: adjust.toggleClipping)
                    .keyboardShortcut("j", modifiers: [])
                    .frame(width: 0, height: 0)
                    .opacity(0)
                    .accessibilityHidden(true)
            }
        }
        .environment(\.colorScheme, .dark)
        .onChange(of: model.adjustView?.tool, initial: true) { _, tool in
            guard tool == .crop else {
                if case .cropping = photoTool { setPhotoTool(.none) }
                return
            }
            let opened = adjust.value?.reframe()
            let shape = opened.map { cropAspectOpening(reframe: $0) } ?? aspect.wrappedValue
            setPhotoTool(.cropping(aspect: shape, opened: opened))
        }
    }

    /// The picture shown: Before while held, else the result with a drag's
    /// preview or the clipping marks over it.
    @ViewBuilder
    private var photo: some View {
        let holding = model.adjustView?.before == true
        if let picture = (holding ? adjust.before.map(model.laidOut) : nil) ?? model.resultPicture {
            let overlay = holding ? nil : adjust.overlay(previewing: model.adjustView?.preview == true)
            ZoomableImage(
                picture: picture, keepsFrame: true, fitRequest: model.fitRequest,
                onImageTap: eyedropping.wrappedValue ? { point in pickWhite(at: point, of: picture, under: overlay) } : nil,
                adjustOverlay: overlay,
                onView: { zoom, visible in
                    adjust.viewChanged(zoom: zoom, visible: visible, angle: picture.angle)
                },
                crop: holding ? nil : cropTool(on: picture))
                .accessibilityPhoto(.app(model.adjustTitle))
        }
    }

    /// The eyedropper or Crop is up: Esc leaves it before Adjust.
    private var inTool: Bool { eyedropping.wrappedValue || model.adjustView?.tool == .crop }

    /// Esc: the eyedropper off, or Crop closed with the reframe it opened
    /// on put back, as one change with any drag going on.
    private func leaveTool() {
        switch photoTool {
        case .eyedropping:
            setPhotoTool(.none)
        case .cropping(_, let opened):
            if let opened { adjust.setReframe(opened) }
            fallthrough
        case .none:
            adjust.commit()
            model.view(.tool(tool: .sliders))
        }
    }

    /// The crop tool, on a picture laid out for it (`AppModel.laidOut`).
    private func cropTool(on picture: PanePicture) -> CropTool? {
        guard model.adjustView?.tool == .crop, picture.layout?.canvas != nil,
              let result = model.result?.stack, let value = adjust.value
        else { return nil }
        let stored = result.storedSize
        let frame = CropFrame(width: stored.width, height: stored.height, reframe: value.reframe())
        let guide = model.preferences.crop.guide
        return CropTool(
            frame: frame, area: frame.area(), aspect: aspect.wrappedValue, guide: guide,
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
        eyedropping.wrappedValue = false
        return true
    }

    @ToolbarContentBuilder
    private var toolbar: some ToolbarContent {
        ToolbarItemGroup(placement: .topBarLeading) {
            Button(
                LocalizedStringResource("Undo", comment: "Adjust toolbar: takes back the last adjustment."),
                systemImage: "arrow.uturn.backward"
            ) { adjust.undo() }
                .disabled((adjust.status?.undo ?? 0) == 0)
                .keyboardShortcut("z", modifiers: .command)
                .accessibilityIdentifier("adjust-undo")
            Button(
                LocalizedStringResource("Redo", comment: "Adjust toolbar: puts back the adjustment taken back."),
                systemImage: "arrow.uturn.forward"
            ) { adjust.redo() }
                .disabled((adjust.status?.redo ?? 0) == 0)
                .keyboardShortcut("z", modifiers: [.command, .shift])
                .accessibilityIdentifier("adjust-redo")
        }
        .keptVisible()

        ToolbarItem(placement: .primaryAction) {
            Menu {
                Button(ViewerDeck.zoomToFit, systemImage: ViewerDeck.zoomToFitSymbol) {
                    model.fitRequest += 1
                }
                Button(
                    LocalizedStringResource("Export…", comment: "Toolbar button: opens the Export sheet for the result shown."),
                    systemImage: "square.and.arrow.up"
                ) { model.present(.export) }
                    .disabled(!model.canExport)
                Divider()
                Button(AdjustCommands.copy, systemImage: "doc.on.doc") {
                    Task { await model.copyAdjustments() }
                }
                Button(AdjustCommands.paste, systemImage: "doc.on.clipboard") {
                    model.pasteAdjustments()
                }
                .disabled(model.copiedAdjustments == nil)
                if !column {
                    Toggle(isOn: $histogramShown) {
                        Label(
                            LocalizedStringResource("Show Histogram", comment: "Adjust menu toggle: the histogram over the photo's corner, when the sliders are under the photo."),
                            systemImage: "chart.bar.xaxis")
                    }
                }
                Divider()
                Button(
                    LocalizedStringResource("Reset All", comment: "Adjust menu button: every slider back to its start, as one undoable change."),
                    systemImage: "arrow.counterclockwise"
                ) { adjust.resetAll() }
                    .disabled(adjust.value?.isNeutral() ?? true)
            } label: {
                Label(
                    LocalizedStringResource("More", comment: "Adjust toolbar menu for Zoom to Fit, Export, Copy and Paste Adjustments and Reset All."),
                    systemImage: "ellipsis.circle")
            }
            .accessibilityIdentifier("adjust-more")
        }
        .keptVisible()

        ToolbarItem(placement: .confirmationAction) {
            Button(role: .confirm) {
                model.stopAdjusting()
            } label: {
                Label(
                    LocalizedStringResource("Done", comment: "Toolbar button in Adjust: leaves Adjust, its adjustments kept."),
                    systemImage: "checkmark")
            }
            .buttonStyle(.glassProminent)
            .tint(.accentFill)
            .keyboardShortcut(inTool ? nil : KeyboardShortcut(.escape, modifiers: []))
            .accessibilityIdentifier("adjust-done")
        }
        .keptVisible()
    }
}

/// Where Adjust's deck sits: under the photo in a window taller than wide,
/// beside it in a wider one, narrower where the window is.
nonisolated enum DeckPlace: Equatable, Sendable {
    case under
    case beside(width: CGFloat)

    init(for size: CGSize) {
        self = size.width > size.height ? .beside(width: size.width >= 1000 ? 340 : 300) : .under
    }
}

/// Copy and Paste Adjustments: the menu bar's and Adjust's menu.
enum AdjustCommands {
    static let copy = LocalizedStringResource(
        "Copy Adjustments", comment: "Menu item: copies the adjustments of the render shown, to paste onto another.")
    static let paste = LocalizedStringResource(
        "Paste Adjustments", comment: "Menu item: sets the copied sliders on the render shown, its crop kept.")
}

/// Adjust's controls in a column beside the photo: the tool, Before, status,
/// histogram, and every heading's sliders.
struct AdjustDeck: View {
    @Environment(AppModel.self) private var model
    @Binding var group: DeptheosEngine.Group
    @Binding var eyedropping: Bool
    @Binding var aspect: CropAspect

    private var adjust: AdjustModel { model.adjust }

    var body: some View {
        VStack(spacing: 10) {
            HStack(alignment: .center, spacing: 12) {
                toolPicker
                Spacer(minLength: 0)
                AdjustBeforeButton()
            }
            .disabled(!ready)
            // Outside the disabled controls, so Try Again can be tapped.
            if let phase = adjust.status?.phase, phase != .ready {
                AdjustPhaseLine(phase: phase)
            }
            Group { controls }
                .disabled(!ready)
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 12)
        .frame(maxWidth: .infinity)
        .onChange(of: adjust.panel?.groups.map(\.group)) { _, groups in
            if let groups, !groups.contains(group), let first = groups.first { group = first }
        }
    }

    private var ready: Bool { adjust.status?.phase == .ready }

    /// The crop deck, or the sliders.
    @ViewBuilder
    private var controls: some View {
        if model.adjustView?.tool == .crop {
            AdjustCropDeck(aspect: $aspect)
        } else if let panel = adjust.panel, let value = adjust.value {
            if let histogram = adjust.histogram {
                AdjustHistogramView(histogram: histogram).frame(height: 80)
            }
            ScrollView {
                VStack(alignment: .leading, spacing: 18) {
                    ForEach(panel.groups, id: \.group) { info in
                        VStack(alignment: .leading, spacing: 8) {
                            Text(info.label).font(.headline)
                            VStack(spacing: 6) {
                                ForEach(info.sliders, id: \.slider) { slider in
                                    AdjustSliderRow(control: .slider(slider), value: value)
                                }
                            }
                            if info.group == .whiteBalance {
                                HStack { AdjustEyedropperButton(eyedropping: $eyedropping); Spacer() }
                            }
                        }
                    }
                }
                .padding(.bottom, 12)
            }
            .scrollIndicators(.automatic)
        }
    }

    private var toolPicker: some View {
        Picker(
            LocalizedStringResource("Tool", comment: "Adjust: picks between the sliders and Crop."),
            selection: Binding(
                get: { model.adjustView?.tool ?? .sliders },
                set: { model.view(.tool(tool: $0)) })
        ) {
            Text(LocalizedStringResource("Adjust", comment: "Adjust's tool picker: the sliders.")).tag(Tool.sliders)
            Text(LocalizedStringResource("Crop", comment: "Adjust's tool picker: crop, turn and flip.")).tag(Tool.crop)
        }
        .pickerStyle(.segmented)
        .fixedSize()
        .accessibilityIdentifier("adjust-tool")
    }
}

/// Portrait overlay drawer above the bottom group bar: shows all sliders of the
/// selected group (or Crop's controls). While dragging any slider, the glass
/// backdrop, header, and other sliders dissolve out so the photo stays
/// unobstructed while the active slider stays put under the finger.
private struct AdjustCompactDrawer: View {
    @Environment(AppModel.self) private var model
    @Binding var group: DeptheosEngine.Group
    @Binding var drawerOpen: Bool
    @Binding var draggingSlider: DeptheosEngine.Slider?
    @Binding var eyedropping: Bool
    @Binding var aspect: CropAspect

    private var adjust: AdjustModel { model.adjust }
    private var ready: Bool { adjust.status?.phase == .ready }
    private var isDragging: Bool { draggingSlider != nil }
    private var holdingBefore: Bool { model.adjustView?.before == true }

    var body: some View {
        VStack(spacing: 8) {
            if let phase = adjust.status?.phase, phase != .ready {
                AdjustPhaseLine(phase: phase)
                    .padding(.horizontal, 8)
            }
            Group {
                if model.adjustView?.tool == .crop {
                    VStack(spacing: 8) {
                        drawerHeader(
                            title: Text(LocalizedStringResource("Crop", comment: "Adjust's tool picker: crop, turn and flip.")),
                            showEyedropper: false
                        )
                        AdjustCropDeck(aspect: $aspect)
                    }
                    .padding(.horizontal, 8)
                } else if let panel = adjust.panel, let value = adjust.value,
                          let info = panel.groups.first(where: { $0.group == group }) ?? panel.groups.first {
                    VStack(spacing: 2) {
                        drawerHeader(title: Text(info.label), showEyedropper: info.group == .whiteBalance)
                            .padding(.horizontal, 10)
                            .opacity(isDragging ? 0 : 1)
                            .allowsHitTesting(!isDragging)
                        groupSliders(info, value: value)
                    }
                }
            }
            .disabled(!ready)
        }
        .padding(.horizontal, 6)
        .padding(.vertical, 8)
        .frame(maxWidth: 560)
        .background {
            RoundedRectangle(cornerRadius: 22)
                .fill(.clear)
                .glassEffect(.regular, in: RoundedRectangle(cornerRadius: 22))
                .opacity(isDragging ? 0 : 1)
        }
        .opacity(holdingBefore ? 0 : 1)
        .allowsHitTesting(!holdingBefore)
        .animation(.easeInOut(duration: 0.15), value: isDragging)
        .animation(.easeInOut(duration: 0.12), value: holdingBefore)
        .onChange(of: adjust.panel?.groups.map(\.group)) { _, groups in
            if let groups, !groups.contains(group), let first = groups.first { group = first }
        }
    }

    private func drawerHeader(title: Text, showEyedropper: Bool) -> some View {
        HStack(spacing: 8) {
            title.font(.subheadline.weight(.semibold))
            if showEyedropper {
                AdjustEyedropperButton(eyedropping: $eyedropping)
            }
            Spacer(minLength: 0)
            Button {
                withAnimation(.easeInOut(duration: 0.2)) { drawerOpen = false }
            } label: {
                Image(systemName: "chevron.down")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.secondary)
                    .frame(width: 28, height: 28)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(LocalizedStringResource("Hide Sliders", comment: "Adjust portrait drawer: collapses the sliders to show more of the photo."))
        }
    }

    @ViewBuilder
    private func groupSliders(_ info: AdjustGroupInfo, value: AdjustValue) -> some View {
        let rows = VStack(spacing: 0) {
            ForEach(info.sliders, id: \.slider) { each in
                let active = draggingSlider == each.slider
                AdjustSliderRow(control: .slider(each), value: value) { editing in
                    withAnimation(.easeInOut(duration: editing ? 0.14 : 0.18)) {
                        if editing {
                            draggingSlider = each.slider
                        } else if draggingSlider == each.slider {
                            draggingSlider = nil
                        }
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
                .background {
                    if active {
                        RoundedRectangle(cornerRadius: 14)
                            .fill(Color.hud)
                            .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(Color.hudBorder, lineWidth: 1))
                    }
                }
                .opacity(isDragging && !active ? 0 : 1)
                .allowsHitTesting(!isDragging || active)
            }
        }
        if info.sliders.count > 4 {
            ScrollView {
                rows
                    .padding(.vertical, 2)
            }
            .frame(maxHeight: 272)
            .scrollIndicators(.visible)
            .scrollDisabled(isDragging)
        } else {
            rows
        }
    }
}

/// Portrait bottom bar: flat tabs for each slider group plus Crop (with edited
/// dots), and Before pinned on the trailing edge. Tapping the active tab
/// collapses or re-opens the drawer.
private struct AdjustCompactDock: View {
    @Environment(AppModel.self) private var model
    @Binding var group: DeptheosEngine.Group
    @Binding var drawerOpen: Bool
    @Binding var eyedropping: Bool
    @Binding var aspect: CropAspect

    private var adjust: AdjustModel { model.adjust }
    private var ready: Bool { adjust.status?.phase == .ready }
    private var tool: Tool { model.adjustView?.tool ?? .sliders }

    var body: some View {
        HStack(spacing: 8) {
            if let panel = adjust.panel, let value = adjust.value {
                ScrollView(.horizontal) {
                    HStack(spacing: 6) {
                        ForEach(panel.groups, id: \.group) { info in
                            let selected = tool == .sliders && group == info.group
                            let edited = info.sliders.contains { !value.isDefault(slider: $0.slider) }
                            tabButton(label: Text(info.label), selected: selected, open: selected && drawerOpen, edited: edited) {
                                if selected {
                                    withAnimation(.easeInOut(duration: 0.2)) { drawerOpen.toggle() }
                                } else {
                                    group = info.group
                                    if tool != .sliders { model.view(.tool(tool: .sliders)) }
                                    withAnimation(.easeInOut(duration: 0.2)) { drawerOpen = true }
                                }
                            }
                        }
                        let reframe = value.reframe()
                        let cropEdited = reframe.angle != 0 || reframe.crop != nil || reframe.flip != .none
                            || reframe.turn != .none
                        let cropSelected = tool == .crop
                        tabButton(
                            label: Text(LocalizedStringResource("Crop", comment: "Adjust's tool picker: crop, turn and flip.")),
                            selected: cropSelected,
                            open: cropSelected && drawerOpen,
                            edited: cropEdited
                        ) {
                            if cropSelected {
                                withAnimation(.easeInOut(duration: 0.2)) { drawerOpen.toggle() }
                            } else {
                                eyedropping = false
                                aspect = cropAspectOpening(reframe: reframe)
                                model.view(.tool(tool: .crop))
                                withAnimation(.easeInOut(duration: 0.2)) { drawerOpen = true }
                            }
                        }
                    }
                }
                .scrollIndicators(.hidden)
            } else {
                Spacer(minLength: 0)
            }
            AdjustBeforeButton()
        }
        .disabled(!ready)
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
        .frame(maxWidth: 560)
        .glassEffect(.regular, in: RoundedRectangle(cornerRadius: 22))
        .padding(.horizontal, 8)
        .padding(.bottom, 4)
    }

    private func tabButton(label: Text, selected: Bool, open: Bool, edited: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 4) {
                label.lineLimit(1)
                if edited {
                    Circle().frame(width: 5, height: 5).accessibilityHidden(true)
                }
            }
        }
        .buttonStyle(.bordered)
        .tint(open ? .accentFill : (selected ? .primary : .secondary))
        .controlSize(.small)
        .accessibilityAddTraits(selected ? .isSelected : [])
    }
}

/// Held: the render without its adjustments.
private struct AdjustBeforeButton: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        Text(LocalizedStringResource("Before", comment: "Adjust: held, the photo shows without its adjustments."))
            .font(.subheadline.weight(.medium))
            .padding(.horizontal, 12)
            .padding(.vertical, 6)
            .background(Capsule().fill(model.adjustView?.before == true ? Color.accentFill : Color.white.opacity(0.12)))
            .onLongPressGesture(minimumDuration: 0, maximumDistance: 40, perform: {}) { pressing in
                model.view(.holdBefore(held: pressing))
            }
            .accessibilityAddTraits(.isButton)
            .accessibilityHint(LocalizedStringResource(
                "Touch and hold to see the photo without its adjustments",
                comment: "VoiceOver hint on Adjust's Before button."))
            .accessibilityIdentifier("adjust-before")
            .help(LocalizedStringResource(
                "Hold to see the render without its adjustments", comment: "Pointer tooltip of Adjust's Before button."))
    }
}

private struct AdjustPhaseLine: View {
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

private struct AdjustEyedropperButton: View {
    @Binding var eyedropping: Bool

    var body: some View {
        Button {
            eyedropping.toggle()
        } label: {
            Label(
                LocalizedStringResource("White Balance Eyedropper", comment: "Adjust: a tap on something neutral gray in the photo then sets the white balance."),
                systemImage: "eyedropper")
                .labelStyle(.iconOnly)
        }
        .buttonStyle(.bordered)
        .tint(eyedropping ? .accentFill : .secondary)
        .controlSize(.small)
        .keyboardShortcut("w", modifiers: [])
        .accessibilityIdentifier("adjust-eyedropper")
        .help(LocalizedStringResource(
            "White balance eyedropper: tap something neutral gray in the photo",
            comment: "Pointer tooltip of Adjust's eyedropper."))
    }
}

/// A slider's value being typed, on the render it was asked for.
@Observable
private final class TypedValue {
    let renderID: String
    var text = ""

    init(renderID: String) { self.renderID = renderID }
}

/// One slider or the crop tool's angle: its label, its value as the engine
/// words it, and the track
/// in the engine's positions (the kelvin track's bend is its). A change
/// goes on until let go, then commits; a double tap on the label resets
/// it, and a tap on the value types one. VoiceOver reads the value, steps
/// it and types it.
struct AdjustSliderRow: View {
    @Environment(AppModel.self) private var model
    let control: AdjustControl
    let value: AdjustValue
    var onEditingChanged: ((Bool) -> Void)? = nil
    /// The finger's place while dragging, so the thumb doesn't wait on the
    /// engine's status.
    @State private var dragging: Double?
    /// The value being typed, in an alert.
    @State private var typing: TypedValue?

    private var adjust: AdjustModel { model.adjust }

    private func startTyping() {
        guard adjust.status?.phase == .ready, let id = adjust.renderID else { return }
        typing = TypedValue(renderID: id)
    }

    var body: some View {
        let current = control.current(in: value)
        let text = control.text(in: value)
        // The fill runs from here to the thumb.
        let neutral: Double? = control.position(of: control.neutral, in: value)
        let position = Binding<Double>(
            get: { dragging ?? control.position(of: current, in: value) },
            set: { p in
                dragging = p
                adjust.set(control, to: control.number(at: p, in: value))
            })
        VStack(spacing: 2) {
            HStack {
                Text(control.label)
                    .font(.subheadline)
                    .onTapGesture(count: 2) { adjust.reset(control) }
                Spacer()
                Button(action: startTyping) {
                    Text(text)
                        .font(.subheadline.monospacedDigit())
                        .foregroundStyle(control.isDefault(in: value) ? .secondary : .primary)
                        // A finger's room, the row as tall as its text.
                        .padding(.vertical, 12)
                        .padding(.leading, 24)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .padding(.vertical, -12)
            }
            Slider(
                value: position,
                in: 0...1,
                neutralValue: neutral,
                label: { Text(control.label) },
                onEditingChanged: { editing in
                    onEditingChanged?(editing)
                    if !editing {
                        dragging = nil
                        adjust.commit()
                    }
                })
            .accessibilityHidden(true)
        }
        // Dimmed while moving it changes nothing.
        .opacity(control.isInert(in: value) ? 0.5 : 1)
        .help(control.help)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(control.label))
        .accessibilityValue(Text(text))
        .accessibilityHint(Text(control.help))
        .accessibilityAdjustableAction { direction in
            let step = direction == .increment ? control.step : -control.step
            let next = min(max(current + step, control.range.lowerBound), control.range.upperBound)
            adjust.set(control, to: next)
            adjust.commit()
        }
        .accessibilityAction(named: LocalizedStringResource("Reset", comment: "VoiceOver action on an Adjust slider: back to its start.")) {
            adjust.reset(control)
        }
        .accessibilityAction(named: LocalizedStringResource("Type Value", comment: "VoiceOver action on an Adjust slider: types its value.")) {
            startTyping()
        }
        .accessibilityIdentifier(control.identifier)
        .alert(
            Text(control.label),
            isPresented: Binding(get: { typing != nil }, set: { if !$0 { typing = nil } }),
            presenting: typing
        ) { typed in
            // Empty, the value shown behind it. The decimal pad has no minus.
            TextField(text, text: Bindable(typed).text)
                .keyboardType(.numbersAndPunctuation)
                .autocorrectionDisabled()
            Button(LocalizedStringResource("Set", comment: "Adjust: in the alert that types a slider's value, sets it.")) {
                adjust.type(typed.text, for: control, on: typed.renderID)
            }
            Button(
                LocalizedStringResource("Cancel", comment: "Adjust: in the alert that types a slider's value, closes it, and nothing changes."),
                role: .cancel) {}
        }
        // Another render's value isn't this one's to set.
        .onChange(of: adjust.renderID) { typing = nil }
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
