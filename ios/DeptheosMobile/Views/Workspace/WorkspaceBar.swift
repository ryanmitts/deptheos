import SwiftUI
@preconcurrency import DeptheosEngine

/// Labels and strings shared by the workspace's navigation toolbar and
/// Sources.
enum WorkspaceBar {
    static let back = LocalizedStringResource(
        "Library", comment: "Back button at the leading edge of the workspace's bar: back to the Library.")
    static let export = LocalizedStringResource(
        "Export", comment: "Button at the trailing edge of the workspace's bar: opens the Export sheet for the result shown.")
    static let renameStack = LocalizedStringResource(
        "Rename Stack…", comment: "Stack menu item: asks for a new name for the stack.")
    static let moreLabel = LocalizedStringResource(
        "More", comment: "The menu in the workspace's bar of what the tool shown does besides its panel: Zoom to Fit, Render Info, Copy and Paste Adjustments, Hide Controls and the like.")
}

/// The workspace's native `NavigationStack` toolbar: Back to the Library in
/// `.cancellationAction` (so iPhone Duo keeps it at the top of the vertical
/// bar), the leading side-bar toggle in wide windows, inline stack title and
/// subtitle, Star while viewing, Undo and Redo while retouching or adjusting,
/// Export, and `ToolbarOverflowMenu` for More.
struct WorkspaceToolbar: ViewModifier {
    @Environment(AppModel.self) private var model
    @Environment(\.accessibilityVoiceOverEnabled) private var voiceOver
    /// A wide window: shows the leading side-bar toggle and the full subtitle.
    let wide: Bool
    /// The wide-window leading side-bar toggle; nil on phones.
    let sidebarButton: StackButton?
    /// Every control hidden (photo-only mode).
    let hidden: Bool
    /// Rename Stack… picked.
    let rename: () -> Void
    /// Brief notice over the photo after Undo or Redo.
    let toast: (LocalizedStringResource) -> Void
    @Binding var histogramShown: Bool
    @State private var confirmReset = false

    func body(content: Content) -> some View {
        content
            .navigationTitle(title)
            .navigationBarTitleDisplayMode(.inline)
            .navigationBarBackButtonHidden(true)
            .toolbarBackgroundVisibility(.hidden, for: .navigationBar)
            .toolbarVisibility(hidden ? .hidden : .automatic, for: .navigationBar)
            .toolbarColorScheme(.dark, for: .navigationBar, .bottomBar)
            .barsNeverMinimize()
            .toolbar { toolbarContent }
            .confirmationDialog(
                Text("Reset the retouching?", comment: "Title of the dialog after Reset Retouching…."),
                isPresented: $confirmReset, titleVisibility: .visible
            ) {
                Button(
                    LocalizedStringResource("Reset", comment: "Destructive button of the Reset the retouching? dialog."),
                    role: .destructive
                ) {
                    model.paint.reset()
                }
            } message: {
                Text(
                    "Every painted pixel goes back to the stacked result, and the undo history is cleared. This can't be undone.",
                    comment: "Text of the Reset the retouching? dialog.")
            }
    }

    @ToolbarContentBuilder
    private var toolbarContent: some ToolbarContent {
        ToolbarItem(placement: .cancellationAction) {
            Button {
                model.leaveWorkspace()
            } label: {
                Label(WorkspaceBar.back, systemImage: "chevron.backward")
            }
            .accessibilityHint(LocalizedStringResource(
                "Shows every stack", comment: "VoiceOver hint of the back button to the Library."))
            .help(LocalizedStringResource(
                "Back to the Library", comment: "Pointer tooltip of the back button to the Library."))
            .accessibilityIdentifier("workspace-back")
        }
        .keptVisible()

        if let sidebarButton {
            ToolbarItem(placement: .topBarLeading) {
                Button(action: sidebarButton.action) {
                    Label(StackButton.label, systemImage: StackButton.sidebarSymbol)
                }
                .accessibilityAddTraits(sidebarButton.selected ? .isSelected : [])
                .accessibilityHint(LocalizedStringResource(
                    "Shows the stack's renders and frames",
                    comment: "VoiceOver hint of the Sources button."))
                .help(StackButton.label)
                .accessibilityIdentifier("sidebar-toggle")
            }
            .keptVisible()
        }

        ToolbarItem(placement: .principal) {
            titleBlock
        }
        .sharedBackgroundVisibility(.hidden)

        if model.retouching || model.adjusting {
            ToolbarItemGroup(placement: .primaryAction) {
                Button {
                    undo()
                } label: {
                    Label(Self.undoLabel, systemImage: "arrow.uturn.backward")
                }
                .disabled(!canUndo)
                .keyboardShortcut("z", modifiers: .command)
                .accessibilityIdentifier(model.adjusting ? "adjust-undo" : "retouch-undo")

                Button {
                    redo()
                } label: {
                    Label(Self.redoLabel, systemImage: "arrow.uturn.forward")
                }
                .disabled(!canRedo)
                .keyboardShortcut("z", modifiers: [.command, .shift])
                .accessibilityIdentifier(model.adjusting ? "adjust-redo" : "retouch-redo")
            }
            .keptVisible()
        }

        if model.viewing, let render = model.shownRender {
            ToolbarItem(placement: .primaryAction) {
                let starred = render.picked
                Button {
                    Task { await model.history.togglePicked(render) }
                } label: {
                    Label(
                        starred
                            ? LocalizedStringResource("Unstar", comment: "Render menu item: takes the star off the render.")
                            : LocalizedStringResource("Star", comment: "Render menu item: marks the render to keep."),
                        systemImage: starred ? "star.fill" : "star")
                }
                .tint(starred ? .yellow : nil)
                .accessibilityAddTraits(starred ? .isSelected : [])
                .accessibilityIdentifier("star")
            }
            .seldomUsed()
        }

        ToolbarItem(placement: .primaryAction) {
            Button {
                model.present(.export)
            } label: {
                Label(WorkspaceBar.export, systemImage: "square.and.arrow.up")
            }
            .disabled(!model.canExport)
            .accessibilityIdentifier("export")
            .help(LocalizedStringResource(
                "Export the result shown", comment: "Pointer tooltip of the Export button in the workspace's bar."))
        }
        .keptVisible()

        if #available(iOS 27.1, *) {
            ToolbarOverflowMenu {
                moreItems
            }
        } else {
            ToolbarItem(placement: .primaryAction) {
                Menu {
                    moreItems
                } label: {
                    Label(WorkspaceBar.moreLabel, systemImage: "ellipsis")
                }
                .accessibilityIdentifier("workspace-more")
                .help(WorkspaceBar.moreLabel)
            }
            .seldomUsed()
        }
    }

    // MARK: The title

    private var titleBlock: some View {
        VStack(spacing: 0) {
            title
                .font(.headline)
            ViewThatFits(in: .horizontal) {
                ForEach(Array(subtitles.enumerated()), id: \.offset) { _, line in
                    line.font(.caption).foregroundStyle(.secondary)
                }
            }
        }
        .lineLimit(1)
        .foregroundStyle(.primary)
        .shadow(color: .black.opacity(0.45), radius: 2, y: 1)
        .dynamicTypeSize(...DynamicTypeSize.accessibility1)
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isHeader)
        .accessibilityIdentifier("stack-title")
    }

    private var title: Text {
        Text(verbatim: model.stackName ?? "")
    }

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

    // MARK: More

    @ViewBuilder
    private var moreItems: some View {
        Button(ViewWords.zoomToFit, systemImage: ViewWords.zoomToFitSymbol) {
            model.fitRequest += 1
        }
        switch model.tab {
        case nil, .stack: viewingItems
        case .retouch: retouchItems
        case .adjust: adjustItems
        }
    }

    @ViewBuilder
    private var viewingItems: some View {
        Section {
            Button(RenderInfoView.title, systemImage: "info.circle") {
                if let id = model.result?.renderID { model.present(.renderInfo(id)) }
            }
            .disabled(model.shownRender == nil)
            Button(WorkspaceBar.renameStack, systemImage: "pencil", action: rename)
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

    // MARK: Undo and Redo

    private static let undoLabel = LocalizedStringResource(
        "Undo", comment: "Button in Retouch and Adjust: takes back the last stroke or adjustment.")
    private static let redoLabel = LocalizedStringResource(
        "Redo", comment: "Button in Retouch and Adjust: puts back what Undo took back.")

    private var canUndo: Bool {
        model.retouching ? model.paint.undoCount > 0 : (model.adjust.status?.undo ?? 0) > 0
    }

    private var canRedo: Bool {
        model.retouching ? model.paint.redoCount > 0 : (model.adjust.status?.redo ?? 0) > 0
    }

    private func undo() {
        if model.retouching {
            model.paint.undo()
            toast(LocalizedStringResource("Stroke undone", comment: "A short notice over the photo after Undo in Retouch."))
        } else {
            model.adjust.undo()
            toast(LocalizedStringResource("Adjustment undone", comment: "A short notice over the photo after Undo in Adjust."))
        }
    }

    private func redo() {
        if model.retouching {
            model.paint.redo()
            toast(LocalizedStringResource("Stroke redone", comment: "A short notice over the photo after Redo in Retouch."))
        } else {
            model.adjust.redo()
            toast(LocalizedStringResource("Adjustment redone", comment: "A short notice over the photo after Redo in Adjust."))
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
