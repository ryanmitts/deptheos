import SwiftUI
@preconcurrency import DeptheosEngine

/// Centered upper row of the Viewing Stage: interactive Liquid Glass Focus
/// Rail (when the stack has more than one frame) paired with a compact 1-tap
/// Flip pill while Flicker is active.
struct ViewerRailRow: View {
    @Environment(AppModel.self) private var model
    @Environment(\.accessibilityVoiceOverEnabled) private var voiceOver

    private var hasResult: Bool { model.result?.display != nil }
    private var showingFrameOverResult: Bool {
        model.showsFrameAlone && hasResult && model.stacking == nil && !model.comparing
    }
    private var isFlicker: Bool {
        guard model.comparing, case .flicker? = model.compareState?.layout else { return false }
        return true
    }

    var body: some View {
        let frames = model.railFrames
        let showRail = frames.count > 1
        if showRail || isFlicker || showingFrameOverResult {
            GlassEffectContainer(spacing: Kit.gap) {
                HStack(spacing: Kit.gap) {
                    if showingFrameOverResult {
                        resultPill
                            .transition(.scale(scale: 0.85).combined(with: .opacity))
                    }
                    if showRail {
                        rail(frames)
                            .frame(maxWidth: 320)
                    }
                    if isFlicker {
                        flipPill
                    }
                }
            }
            .animation(.snappy(duration: 0.22), value: showingFrameOverResult)
            .dynamicTypeSize(...DynamicTypeSize.accessibility1)
            .onChange(of: announced) { _, text in
                guard voiceOver, let text else { return }
                AccessibilityNotification.Announcement(text.string).post()
            }
        }
    }

    /// Prominent 1-tap pill beside the Focus Rail while viewing a source frame:
    /// jumps straight back to the stacked render without reaching for the top bar.
    private var resultPill: some View {
        Button {
            withAnimation(.snappy) { model.showResultAlone() }
        } label: {
            HStack(spacing: 5) {
                Image(systemName: "square.3.layers.3d.top.filled")
                    .font(.footnote.weight(.semibold))
                Text(ViewWords.resultLabel)
                    .font(Kit.strong)
                    .lineLimit(1)
            }
            .padding(.horizontal, 6)
            .frame(minHeight: Kit.symbolSide)
        }
        .buttonStyle(.glassProminent)
        .tint(Kit.cta)
        .buttonBorderShape(.capsule)
        .accessibilityLabel(LocalizedStringResource(
            "Back to the Result", comment: "VoiceOver label of the Result pill beside the focus rail while viewing a frame: a tap shows the result again."))
        .help(LocalizedStringResource(
            "Show the result again", comment: "Pointer tooltip of the Result pill beside the focus rail."))
        .accessibilityIdentifier("rail-back-to-result")
    }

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
            reselectClears: model.litFrame != nil || showingFrameOverResult)
            .kitGlassCapsule(interactive: true)
            .environment(\.automationLoupe, Automation.flag("RailLoupe"))
    }

    /// 1-tap Flicker flip pill beside the rail, tinted while showing the source.
    private var flipPill: some View {
        let showing: Bool = if case .flicker(let showing)? = model.compareState?.layout { showing } else { false }
        return Button {
            model.flip()
        } label: {
            HStack(spacing: 5) {
                Image(systemName: "arrow.left.arrow.right")
                    .font(.footnote.weight(.semibold))
                Text(ViewWords.flipLabel)
                    .font(Kit.strong)
                    .lineLimit(1)
            }
            .padding(.horizontal, 4)
            .frame(minHeight: Kit.symbolSide)
        }
        .kitGlassButton(lit: showing)
        .buttonBorderShape(.capsule)
        .accessibilityValue(showing
            ? LocalizedStringResource(
                "Showing what it is compared with",
                comment: "VoiceOver value of Flip in Flicker: the frame or render is shown in place of the result.")
            : LocalizedStringResource(
                "Showing the result", comment: "VoiceOver value of Flip in Flicker: the result is shown."))
        .help(LocalizedStringResource(
            "Switch between the result and what it is compared with", comment: "Pointer tooltip of Flip in Flicker."))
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

/// Right-hand detached Liquid Glass circle in the Viewing Stage dock: opens a
/// native `Menu` for Result, Compare layouts, Contribution, Depth Map, and
/// Compare With, morphing its glyph to the active lens or layout when active.
struct ViewMenuButton: View {
    @Environment(AppModel.self) private var model

    private var hasResult: Bool { model.result?.display != nil }
    private var canCompare: Bool { hasResult && model.compareFrame != nil }

    /// Active lens or compare mode's symbol and label; `nil` at rest.
    private var active: (symbol: String, label: LocalizedStringResource)? {
        if model.comparing, let layout = model.compareState?.layout.kind {
            return (layout.systemImage, layout.label)
        }
        if model.showsDepthMap {
            return (ViewWords.depthMapSymbol, ViewWords.depthMap)
        }
        if model.contributionChosen {
            return (ViewWords.contributionSymbol, ViewWords.contributionLabel)
        }
        return nil
    }

    var body: some View {
        let shown = active
        let symbol = shown?.symbol ?? ViewWords.viewSymbol
        Menu {
            menuItems
        } label: {
            Image(systemName: symbol)
                .font(.body.weight(.medium))
                .frame(width: Kit.symbolSide, height: Kit.symbolSide)
                .contentTransition(.symbolEffect(.replace))
        }
        .kitGlassButton(lit: shown != nil)
        .buttonBorderShape(.circle)
        .disabled(!hasResult)
        .opacity(hasResult ? 1 : 0.4)
        .accessibilityLabel(ViewWords.viewLabel)
        .accessibilityValue(Text(shown?.label ?? CompareLayout.resultLabel))
        .accessibilityAddTraits(shown != nil ? .isSelected : [])
        .accessibilityIdentifier("viewer-compare")
        .accessibilityShowsLargeContentViewer {
            Label(ViewWords.viewLabel, systemImage: symbol)
        }
        .help(ViewWords.viewLabel)
    }

    @ViewBuilder
    private var menuItems: some View {
        let layout = model.comparing ? model.compareState?.layout.kind : nil
        Section {
            Toggle(isOn: Binding(
                get: { model.viewState.isResultAlone },
                set: { _ in withAnimation(.snappy) { model.showResultAlone() } })
            ) {
                Label(CompareLayout.resultLabel, systemImage: ViewWords.resultSymbol)
            }
            .disabled(!hasResult)
        }
        Section {
            ForEach(CompareLayout.Kind.allCases, id: \.self) { kind in
                Toggle(isOn: Binding(
                    get: { layout == kind },
                    set: { _ in withAnimation(.snappy) { model.setLayout(kind) } })
                ) {
                    Label(kind.label, systemImage: kind.systemImage)
                }
                .disabled(!canCompare)
            }
        }
        if model.canShowContribution || model.result?.map != nil {
            Section {
                if model.canShowContribution {
                    Toggle(isOn: Binding(
                        get: { model.contributionChosen },
                        set: { _ in withAnimation(.snappy) { model.toggleContribution() } })
                    ) {
                        Label(ViewWords.contributionLabel, systemImage: ViewWords.contributionSymbol)
                    }
                }
                if model.result?.map != nil {
                    Toggle(isOn: Binding(
                        get: { model.showsDepthMap },
                        set: { _ in withAnimation(.snappy) { model.toggleDepthMap() } })
                    ) {
                        Label(ViewWords.depthMap, systemImage: ViewWords.depthMapSymbol)
                    }
                    .accessibilityIdentifier("view-depth-map")
                }
            }
        }
        if !model.compareRenders.isEmpty, canCompare {
            compareWithSubmenu
        }
    }

    private var compareWithSubmenu: some View {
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
            Label(ViewWords.compareWithLabel, systemImage: "rectangle.on.rectangle")
        }
    }
}
