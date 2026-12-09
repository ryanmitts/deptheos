import SwiftUI
@preconcurrency import DeptheosEngine

/// The Viewing Stage's lightweight bottom strip (no card container):
/// a slim Focus Rail beside a Compare toggle. Tapping Compare (or having
/// a compare layout, depth map or contribution active) reveals one
/// scrollable row of layout chips right above the rail.
struct ViewerStrip: View {
    @Environment(AppModel.self) private var model
    @Environment(\.accessibilityVoiceOverEnabled) private var voiceOver
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var compareOpen = false

    var body: some View {
        let frames = model.railFrames
        VStack(spacing: Kit.gap) {
            if showsLayouts {
                layouts
                    .transition(reduceMotion ? .opacity : .opacity.combined(with: .move(edge: .bottom)))
            }
            if !frames.isEmpty || hasResult {
                HStack(spacing: Kit.gap) {
                    if !frames.isEmpty {
                        rail(frames)
                    } else {
                        Spacer(minLength: 0)
                    }
                    if hasResult {
                        compareButton
                    }
                }
            }
        }
        .animation(reduceMotion ? nil : .snappy(duration: 0.22), value: showsLayouts)
        .dynamicTypeSize(...DynamicTypeSize.accessibility1)
        .onChange(of: hasResult) { _, has in
            if !has { compareOpen = false }
        }
        .onChange(of: announced) { _, text in
            guard voiceOver, let text else { return }
            AccessibilityNotification.Announcement(text.string).post()
        }
    }

    private var hasResult: Bool { model.result?.display != nil }

    private var compareActive: Bool {
        model.comparing || model.showsDepthMap || model.contributionChosen
    }

    private var showsLayouts: Bool {
        hasResult && (compareOpen || compareActive)
    }

    private var compareButton: some View {
        KitIconButton(
            ViewWords.compareLabel,
            symbol: "square.split.2x1",
            on: showsLayouts
        ) {
            if compareActive && !compareOpen {
                withAnimation(.snappy) { model.showResultAlone() }
            } else {
                compareOpen.toggle()
            }
        }
        .accessibilityIdentifier("viewer-compare")
        .help(ViewWords.compareLabel)
    }

    // MARK: Layouts

    private var layouts: some View {
        let layout = model.comparing ? model.compareState?.layout.kind : nil
        let canCompare = hasResult && model.compareFrame != nil
        return ScrollView(.horizontal) {
            HStack(spacing: 6) {
                KitChip(CompareLayout.resultLabel, on: model.viewState.isResultAlone) {
                    withAnimation(.snappy) {
                        model.showResultAlone()
                        compareOpen = false
                    }
                }
                .disabled(!hasResult)
                ForEach(CompareLayout.Kind.allCases, id: \.self) { kind in
                    KitChip(kind.label, on: layout == kind) {
                        withAnimation(.snappy) { model.setLayout(kind) }
                    }
                    .disabled(!canCompare)
                    if kind == .flicker, layout == .flicker {
                        flip
                    }
                }
                if model.canShowContribution {
                    KitChip(ViewWords.contributionLabel, on: model.contributionChosen) {
                        withAnimation(.snappy) { model.toggleContribution() }
                    }
                }
                if model.result?.map != nil {
                    KitChip(ViewWords.depthMap, on: model.showsDepthMap) {
                        withAnimation(.snappy) { model.toggleDepthMap() }
                    }
                    .accessibilityIdentifier("view-depth-map")
                }
                if !model.compareRenders.isEmpty, canCompare {
                    compareWith
                }
            }
            .padding(.trailing, 14)
        }
        .scrollIndicators(.hidden)
        .kitScrollFade()
    }

    /// Flicker's other side, lit while it shows.
    private var flip: some View {
        let showing: Bool = if case .flicker(let showing)? = model.compareState?.layout { showing } else { false }
        return KitIconButton(ViewWords.flipLabel, symbol: "arrow.left.arrow.right", on: showing) {
            model.flip()
        }
        .accessibilityValue(showing
            ? LocalizedStringResource(
                "Showing what it is compared with",
                comment: "VoiceOver value of Flip in Flicker: the frame or render is shown in place of the result.")
            : LocalizedStringResource(
                "Showing the result", comment: "VoiceOver value of Flip in Flicker: the result is shown."))
        .help(LocalizedStringResource(
            "Switch between the result and what it is compared with", comment: "Pointer tooltip of Flip in Flicker."))
    }

    /// The frame on the rail, or another render, the result is compared with.
    private var compareWith: some View {
        let target = model.comparing ? model.compareWith : nil
        return Menu {
            if let frame = model.compareFrame {
                Section {
                    Toggle(isOn: Binding(get: { target?.framePath != nil }, set: { _ in
                        withAnimation(.snappy) { model.compare(withFrame: frame) }
                    })) {
                        Text(model.label(of: .frame(path: frame, overlay: .none)))
                    }
                }
            }
            Section(ViewWords.rendersSection) {
                ForEach(model.compareRenders, id: \.id) { render in
                    let method = AlgorithmKind(render.settings.algorithm).label
                    Toggle(isOn: Binding(get: { target?.renderID == render.id }, set: { _ in
                        withAnimation(.snappy) { model.compare(withRender: render.id) }
                    })) {
                        Label {
                            Text("\(method) \(render.nameLabel(starred: true).string)")
                            Text(verbatim: AppWords.words.algorithmSummary(algorithm: render.settings.algorithm))
                        } icon: {
                            Image(systemName: RenderInfo.symbol)
                        }
                    }
                    .accessibilityLabel(Text(verbatim: render.spokenLabel))
                }
            }
        } label: {
            HStack(spacing: 4) {
                Text(ViewWords.compareWithLabel).font(Kit.strong)
                Image(systemName: "chevron.down").font(.caption2.weight(.semibold)).foregroundStyle(.secondary)
            }
            .lineLimit(1)
            .foregroundStyle(target?.renderID != nil ? Color.white : .primary)
            .padding(.horizontal, 12)
            .frame(height: Kit.chip)
            .background(target?.renderID != nil ? Kit.selected : Kit.fill, in: Capsule())
            .frame(minHeight: Kit.control)
            .contentShape(Rectangle())
        }
    }

    // MARK: The rail

    /// A scrubber: in Result a frame alone, in a compare what is compared
    /// with, over the depth map its legend, where scrubbing lights a frame
    /// and a tap on the lit one or a drag past the first shows the whole
    /// map (VoiceOver: `DepthMapLabel`).
    private func rail(_ frames: [RailFrame]) -> some View {
        FocusRail(
            frames: frames,
            selection: Binding(
                get: { model.railSelection(in: frames) },
                set: { index in
                    if let index, frames.indices.contains(index) {
                        model.scrub(to: frames[index].path)
                    } else if model.litFrame != nil {
                        model.unlightMap()
                    } else {
                        model.showResultAlone()
                    }
                }),
            homeBeforeFirst: hasResult && !model.comparing,
            reselectClears: model.litFrame != nil)
            .background(Kit.fill, in: Capsule())
            .environment(\.automationLoupe, Automation.flag("RailLoupe"))
    }

    /// Said by VoiceOver on change: "Comparing with Frame 23", "Comparing
    /// with render 3" (a word, not "number 3").
    private var announced: UserText? {
        guard model.comparing, let target = model.compareWith else { return nil }
        if let id = target.renderID, let number = model.history.renders.first(where: { $0.id == id })?.number {
            return .app(LocalizedStringResource(
                "Comparing with render \(number)",
                comment: "VoiceOver announcement when the result is now compared with another render. The placeholder is the render's number in its stack."))
        }
        guard let file = target.framePath, let number = model.frameNumber(of: file) else { return nil }
        let name = UserText.app(frameLabel(number))
        return .app(LocalizedStringResource(
            "Comparing with \(name.string)",
            comment: "VoiceOver announcement when what the result is compared with changes. The placeholder is a frame, such as 'Frame 23'."))
    }
}
