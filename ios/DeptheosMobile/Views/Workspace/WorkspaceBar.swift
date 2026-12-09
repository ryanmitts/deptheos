import SwiftUI
@preconcurrency import DeptheosEngine

/// The workspace's slim bar over the photo: Back to the Library, the
/// leading side-bar toggle in wide windows, the stack's plain name over
/// what is shown, Star while viewing, the tool's More menu, and Export. It
/// replaces the system's navigation bar, which would box the photo.
struct WorkspaceBar: View {
    @Environment(AppModel.self) private var model
    @Environment(\.accessibilityVoiceOverEnabled) private var voiceOver
    /// A wide window: the subtitle says the method and frames too.
    let wide: Bool
    /// The side-bar toggle after Back in wide windows; nil on phones.
    let stackButton: StackButton?
    /// A fold across the bar, from its leading edge.
    let fold: FoldSplit?
    /// Rename Stack… picked.
    let rename: () -> Void
    @Binding var histogramShown: Bool
    @State private var confirmReset = false

    var body: some View {
        // Across a fold, Back and the name before it and the buttons after.
        HStack(spacing: 0) {
            HStack(spacing: Kit.gap) {
                KitIconButton(Self.back, symbol: "chevron.backward") { model.leaveWorkspace() }
                    .accessibilityHint(LocalizedStringResource(
                        "Shows every stack", comment: "VoiceOver hint of the back button to the Library."))
                    .help(LocalizedStringResource(
                        "Back to the Library", comment: "Pointer tooltip of the back button to the Library."))
                    .accessibilityIdentifier("workspace-back")
                if let stackButton {
                    KitIconButton(
                        StackButton.label, symbol: StackButton.sidebarSymbol,
                        on: stackButton.selected, action: stackButton.action
                    )
                    .stackButtonWords()
                }
                titleBlock
                    .layoutPriority(1)
                Spacer(minLength: 0)
            }
            .frame(width: fold.map { $0.leading - Kit.pad })
            .layoutPriority(1)
            Color.clear.frame(width: fold?.gutter ?? Kit.gap, height: 1)
            HStack(spacing: Kit.gap) {
                Spacer(minLength: 0)
                if model.viewing, model.shownRender != nil {
                    star
                }
                more
                KitIconButton(Self.export, symbol: "square.and.arrow.up") { model.present(.export) }
                    .disabled(!model.canExport)
                    .accessibilityIdentifier("export")
                    .help(LocalizedStringResource(
                        "Export the result shown", comment: "Pointer tooltip of the Export button in the workspace's bar."))
            }
            .frame(width: fold.map { $0.trailing - Kit.pad })
        }
        .padding(.horizontal, Kit.pad)
        .padding(.vertical, 6)
        .dynamicTypeSize(...DynamicTypeSize.accessibility1)
        .confirmationDialog(
            Text("Reset the retouching?", comment: "Title of the dialog after Reset Retouching…."),
            isPresented: $confirmReset, titleVisibility: .visible
        ) {
            Button(LocalizedStringResource("Reset", comment: "Destructive button of the Reset the retouching? dialog."), role: .destructive) {
                model.paint.reset()
            }
        } message: {
            Text(
                "Every painted pixel goes back to the stacked result, and the undo history is cleared. This can't be undone.",
                comment: "Text of the Reset the retouching? dialog.")
        }
    }

    static let back = LocalizedStringResource(
        "Library", comment: "Back button at the leading edge of the workspace's bar: back to the Library.")
    static let export = LocalizedStringResource(
        "Export", comment: "Button at the trailing edge of the workspace's bar: opens the Export sheet for the result shown.")
    static let renameStack = LocalizedStringResource(
        "Rename Stack…", comment: "Stack menu item: asks for a new name for the stack.")

    // MARK: The title

    /// Plain stack identity over what is shown; Rename Stack… and Render
    /// Info live in More, and renders live in Sources.
    private var titleBlock: some View {
        VStack(alignment: .leading, spacing: 0) {
            title
                .font(.headline)
            // The longest subtitle that fits, so it never runs under the
            // buttons.
            ViewThatFits(in: .horizontal) {
                ForEach(Array(subtitles.enumerated()), id: \.offset) { _, line in
                    line.font(.caption).foregroundStyle(.secondary)
                }
            }
        }
        .lineLimit(1)
        .foregroundStyle(.primary)
        .frame(minHeight: Kit.control)
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isHeader)
        .accessibilityIdentifier("stack-title")
    }

    /// The stack's name.
    private var title: Text {
        Text(verbatim: model.stackName ?? "")
    }

    /// The run's stage, the render shown and its state ("#4 · Edited");
    /// in Retouch and Adjust the render worked on ("Retouching #4 · 3
    /// strokes"). Longest first: the bar shows the first that fits.
    private var subtitles: [Text] {
        if let stacking = model.stacking, model.viewing { return [Text(stacking.label)] }
        switch model.mode {
        case .viewing:
            return wide
                ? [Text(model.viewerSubtitle(full: true)), Text(model.viewerSubtitle())]
                : [Text(model.viewerSubtitle())]
        case .retouching:
            return [Text(UserText.line([.app(model.retouchTitle), .app(model.strokesText)])), Text(model.retouchTitle)]
        case .adjusting:
            return [Text(model.adjustTitle)]
        }
    }

    // MARK: Star

    @ViewBuilder
    private var star: some View {
        if let render = model.shownRender {
            let starred = render.picked
            KitIconButton(
                starred
                    ? LocalizedStringResource("Unstar", comment: "Render menu item: takes the star off the render.")
                    : LocalizedStringResource("Star", comment: "Render menu item: marks the render to keep."),
                symbol: starred ? "star.fill" : "star", on: starred
            ) {
                Task { await model.history.togglePicked(render) }
            }
            .accessibilityIdentifier("star")
        }
    }

    // MARK: More

    /// What the tool does that has no place in its panel.
    private var more: some View {
        Menu {
            Button(ViewWords.zoomToFit, systemImage: ViewWords.zoomToFitSymbol) {
                model.fitRequest += 1
            }
            switch model.tab {
            case nil, .stack: viewingItems
            case .retouch: retouchItems
            case .adjust: adjustItems
            }
        } label: {
            Image(systemName: "ellipsis")
                .font(.body.weight(.medium))
                .foregroundStyle(.primary)
                .frame(width: Kit.control, height: Kit.control)
                .background(Kit.fill, in: Circle())
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .tint(.primary)
        .accessibilityLabel(Self.moreLabel)
        .accessibilityIdentifier("workspace-more")
        .help(Self.moreLabel)
    }

    static let moreLabel = LocalizedStringResource(
        "More", comment: "The menu in the workspace's bar of what the tool shown does besides its panel: Zoom to Fit, Render Info, Copy and Paste Adjustments, Hide Controls and the like.")

    @ViewBuilder
    private var viewingItems: some View {
        Section {
            Button(RenderInfoView.title, systemImage: "info.circle") {
                if let id = model.result?.renderID { model.present(.renderInfo(id)) }
            }
            .disabled(model.shownRender == nil)
            Button(Self.renameStack, systemImage: "pencil", action: rename)
                .disabled(!model.canRenameStack)
            let showing = model.showing
            if let revert = showing.revert {
                Button(ChangeLine.revertTitle(revert.number), systemImage: "arrow.counterclockwise") {
                    if revert.alert == nil {
                        Task { await model.revert(to: revert.render) }
                    } else {
                        model.present(.revert(revert))
                    }
                }
                .disabled(model.busy)
            }
        }
        adjustmentsItems
        Section {
            Button(AppCommands.hideControls, systemImage: "eye.slash") {
                withAnimation(.easeInOut(duration: 0.2)) { model.toggleControls(voiceOver: voiceOver) }
            }
            .disabled(voiceOver)
        }
    }

    @ViewBuilder
    private var adjustmentsItems: some View {
        Section {
            Button(AdjustCommands.copy, systemImage: "doc.on.doc") {
                Task { await model.copyAdjustments() }
            }
            .disabled(model.result == nil)
            Button(AdjustCommands.paste, systemImage: "doc.on.clipboard") {
                model.pasteAdjustments()
            }
            .disabled(model.copiedAdjustments == nil || model.busy)
        }
    }

    @ViewBuilder
    private var retouchItems: some View {
        let paint = model.paint
        Section {
            Picker(
                selection: Binding(
                    get: { paint.showsDepthMap ? nil : paint.view.layout.kind },
                    set: { kind in
                        guard let kind else { return }
                        if paint.showsDepthMap { paint.toggleDepthMap() }
                        paint.setLayout(kind)
                    })
            ) {
                ForEach(PaintLayout.Kind.allCases, id: \.self) { kind in
                    Label(kind.label, systemImage: kind.systemImage).tag(Optional(kind))
                }
            } label: {
                Text(LocalizedStringResource("Layout", comment: "Retouch's More menu: the choice of Painted, Split, Side by Side and Top and Bottom."))
            }
            .pickerStyle(.inline)
            Toggle(isOn: Binding(get: { paint.showsDepthMap }, set: { _ in paint.toggleDepthMap() })) {
                Label(ViewWords.depthMap, systemImage: ViewWords.depthMapSymbol)
            }
            .disabled(model.result?.map == nil)
        }
        if OnlyPencilToggle.offered {
            Section {
                Toggle(isOn: Binding(get: { paint.onlyPencilPaints }, set: { paint.onlyPencilPaints = $0 })) {
                    Label(
                        LocalizedStringResource(
                            "Only Pencil paints",
                            comment: "Switch in Retouch's More menu (iPad): a finger pans and zooms rather than paints."),
                        systemImage: "applepencil")
                    Text(paint.onlyPencilPaints
                         ? LocalizedStringResource(
                            "Fingers pan and zoom; hold to peek",
                            comment: "Subtitle under Only Pencil paints in Retouch's menu when on.")
                         : LocalizedStringResource(
                            "A finger paints; two fingers pan",
                            comment: "Subtitle under Only Pencil paints in Retouch's menu when off."))
                }
            }
        }
        Section {
            Button(
                LocalizedStringResource(
                    "Reset Retouching…", comment: "Retouch's More menu: asks, then takes the result back to as stacked."),
                systemImage: "arrow.counterclockwise",
                role: .destructive
            ) { confirmReset = true }
                .disabled(!paint.painted)
        }
    }

    @ViewBuilder
    private var adjustItems: some View {
        adjustmentsItems
        Section {
            Toggle(isOn: $histogramShown) {
                Label(
                    LocalizedStringResource("Show Histogram", comment: "Adjust's More menu: the histogram over the photo's corner."),
                    systemImage: "chart.bar.xaxis")
            }
            Button(
                LocalizedStringResource("Reset All", comment: "Adjust's More menu: every slider back to its start, as one undoable change."),
                systemImage: "arrow.counterclockwise"
            ) { model.adjust.resetAll() }
                .disabled(model.adjust.value?.isNeutral() ?? true)
        }
    }
}

extension View {
    /// While `stack` holds the id to rename, the name typed in `name`.
    func renameStackAlert(_ stack: Binding<String?>, name: Binding<String>) -> some View {
        modifier(RenameStackAlert(stack: stack, name: name))
    }
}

private struct RenameStackAlert: ViewModifier {
    @Environment(AppModel.self) private var model
    @Binding var stack: String?
    @Binding var name: String

    func body(content: Content) -> some View {
        content.alert(
            Text("Rename Stack", comment: "Title of the alert that renames a stack."),
            isPresented: Binding(get: { stack != nil }, set: { if !$0 { stack = nil } }),
            presenting: stack
        ) { stack in
            TextField(LocalizedStringResource("Name", comment: "Rename Stack alert: placeholder of the name field."), text: $name)
            Button(LocalizedStringResource("Rename", comment: "Rename Stack alert: gives the stack the name typed.")) {
                Task { await model.renameStack(stack, to: name) }
            }
            Button(LocalizedStringResource("Cancel", comment: "Rename Stack alert: closes it without renaming."), role: .cancel) {}
        } message: { _ in
            Text(
                "Every render of this stack takes the new name. Leave it empty to use the folder's name.",
                comment: "Rename Stack alert's text.")
        }
    }
}
