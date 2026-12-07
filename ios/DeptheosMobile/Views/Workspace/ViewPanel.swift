import SwiftUI
@preconcurrency import DeptheosEngine

/// The View tab's panel: the stack's renders as a strip, newest first,
/// with the star; the layouts as chips (Result, the compare layouts with
/// Flip in Flicker, Contribution, Depth Map) and what the result is
/// compared with; and the focus rail. In Result a frame scrubbed to shows
/// alone, its label over the photo a way back (ADR-149).
struct ViewPanel: View {
    @Environment(AppModel.self) private var model
    @Environment(\.accessibilityVoiceOverEnabled) private var voiceOver
    let compact: Bool

    var body: some View {
        let frames = model.railFrames
        VStack(spacing: compact ? Kit.gap : Kit.pad) {
            HStack(spacing: Kit.gap) {
                RenderStrip()
                star
            }
            layouts
            if !frames.isEmpty {
                rail(frames)
            }
        }
        .dynamicTypeSize(...DynamicTypeSize.accessibility1)
        .onChange(of: announced) { _, text in
            guard voiceOver, let text else { return }
            AccessibilityNotification.Announcement(text.string).post()
        }
    }

    /// A result is shown, to compare and look into.
    private var hasResult: Bool { model.result?.display != nil }

    // MARK: The star

    @ViewBuilder
    private var star: some View {
        let render = model.shownRender
        let starred = render?.picked == true
        KitIconButton(
            starred
                ? LocalizedStringResource("Unstar", comment: "Render menu item: takes the star off the render.")
                : LocalizedStringResource("Star", comment: "Render menu item: marks the render to keep."),
            symbol: starred ? "star.fill" : "star", on: starred
        ) {
            if let render { Task { await model.history.togglePicked(render) } }
        }
        .disabled(render == nil)
        .accessibilityIdentifier("star")
    }

    // MARK: Layouts

    private var layouts: some View {
        let layout = model.comparing ? model.compareState?.layout.kind : nil
        let canCompare = hasResult && model.compareFrame != nil
        return ScrollView(.horizontal) {
            HStack(spacing: 6) {
                KitChip(CompareLayout.resultLabel, on: model.viewState.isResultAlone) {
                    withAnimation(.snappy) { model.showResultAlone() }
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

/// The stack's renders, newest first: a tap shows one, the one shown
/// ringed; each has the Renders list's menu (`renderMenu`).
private struct RenderStrip: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        ScrollViewReader { proxy in
            ScrollView(.horizontal) {
                LazyHStack(spacing: 6) {
                    ForEach(model.stackRenders, id: \.id) { render in
                        cell(render).id(render.id)
                    }
                }
                .padding(.trailing, 12)
            }
            .scrollIndicators(.hidden)
            .kitScrollFade()
            .frame(height: Kit.control)
            .frame(maxWidth: .infinity, alignment: .leading)
            .onChange(of: model.result?.renderID) { _, id in
                guard let id else { return }
                withAnimation(.snappy) { proxy.scrollTo(id, anchor: .center) }
            }
        }
        .disabled(model.held)
    }

    /// A thumbnail with its number on it, as tall as the star beside.
    private func cell(_ render: RenderInfo) -> some View {
        let shown = model.result?.renderID == render.id
        let loading = model.opening?.target.render == render.id
        let shape = RoundedRectangle(cornerRadius: 6, style: .continuous)
        return Button {
            Task { await model.open(render) }
        } label: {
            Group {
                if let image = model.history.thumbnails[render.id] {
                    Image(decorative: image, scale: 1).resizable().scaledToFill()
                } else {
                    Color.white.opacity(0.08)
                }
            }
            .frame(width: 56, height: 38)
            .clipShape(shape)
            .overlay(alignment: .bottomLeading) {
                Text(render.numberLabel)
                    .font(.caption2.weight(.semibold))
                    .monospacedDigit()
                    .lineLimit(1)
                    .foregroundStyle(.white)
                    .padding(.horizontal, 4)
                    .padding(.vertical, 1)
                    .background(.black.opacity(0.55), in: Capsule())
                    .padding(3)
            }
            .overlay(alignment: .topTrailing) {
                if render.picked {
                    Image(systemName: "star.fill").font(.system(size: 9)).foregroundStyle(.yellow)
                        .padding(3).shadow(color: .black, radius: 1)
                }
            }
            .overlay {
                if shown {
                    shape.strokeBorder(Kit.on, lineWidth: 2.5)
                }
                if loading { ProgressView().controlSize(.small) }
            }
            .frame(height: Kit.control)
            .contentShape(Rectangle())
        }
        .buttonStyle(KitPress())
        .showsThumbnail(of: render.id)
        .renderMenu(render)
        .accessibilityLabel(Text(verbatim: render.spokenLabel))
        .accessibilityAddTraits(shown ? .isSelected : [])
    }
}
