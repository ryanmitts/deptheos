import PhotosUI
import SwiftUI
@preconcurrency import DeptheosEngine
import UniformTypeIdentifiers

/// Each lifecycle transition, one line.
private let stateLog = AppLog(category: "state")

/// The stack's list: its renders, newest first (`RendersSection`), then
/// its frames (`FramesSection`), a tap showing one. The Frames page in a
/// narrow window, the side bar in a wide one. ADR-163, ADR-178.
struct SourcesSidebar: View {
    @Environment(AppModel.self) private var model
    @Environment(\.phoneLayout) private var phoneLayout
    var host = SourcesHost.sidebar
    /// Where the list opens: at its top, or scrolled to its frames.
    var place = SourcesPlace.top
    /// Shared with the Frames page's bar; else the list's own.
    var commands: FrameCommands?
    /// Rename Stack…, from the title's menu in the Frames page's column.
    var rename: (() -> Void)?
    @State private var ownCommands = FrameCommands()
    @State private var locating = false

    var body: some View {
        ScrollViewReader { proxy in
            list
                .onAppear {
                    if place == .frames { showFrames(proxy, animated: false) }
                }
                .onChange(of: place) { _, place in
                    if place == .frames { showFrames(proxy, animated: true) }
                }
                .onChange(of: model.framesRequest) { showFrames(proxy, animated: true) }
        }
        .modifier(StackingCommands(commands: commands ?? ownCommands, host: host))
        .modifier(ColumnTitle(shown: host == .column || host == .sheet, rename: rename))
        .environment(\.sourcesHost, host)
        // In the Frames page, what would be a sheet over it is pushed:
        // Render Info and Files' questions.
        .navigationDestination(isPresented: pushed(model.renderInfoRender != nil) {
            if let id = model.renderInfo { model.dismiss(.renderInfo(id)) }
        }) {
            if let render = model.renderInfoRender {
                RenderInfoView(render: render)
            }
        }
        .navigationDestination(isPresented: pushed(model.adding.showsSheet) {}) {
            AddFrames()
        }
    }

    private var list: some View {
        List(selection: selectionBinding) {
            RendersSection()
            if !empty {
                FramesSection { locating = true }
            }
        }
        .sourcesListStyle()
        .environment(\.editMode, editMode)
        .overlay {
            if empty {
                ContentUnavailableView {
                    Label(
                        LocalizedStringResource("No Frames", comment: "Frames list empty-state title."),
                        systemImage: "photo.stack")
                } description: {
                    Text(
                        "Take a burst, or add frames from Photos or Files.",
                        comment: "Frames list empty-state text, over its Take Burst, Add from Photos…, Add from Files… and Add Folder… buttons.")
                } actions: {
                    emptyActions
                }
            }
        }
        .safeAreaBar(edge: .bottom) {
            if editing {
                FrameActions()
            } else {
                // What was just deleted, with Undo, where the delete was asked.
                DeletedNoticeBar()
                    .animation(.snappy, value: model.deleteUndo)
            }
        }
        .locateImporter($locating)
    }

    /// No frames, none coming and no render: the empty state's buttons.
    private var empty: Bool {
        model.rows.isEmpty && model.adding.inList == nil && model.stackRenders.isEmpty
    }

    @ViewBuilder
    private var emptyActions: some View {
        let busy = model.held
        let pickers = (commands ?? ownCommands)
        Button(CameraView.takeBurst, systemImage: "camera") { model.present(.camera) }
            .buttonStyle(.glassProminent)
            .disabled(busy)
        Button(FramePickers.addFromPhotos, systemImage: FramePickers.photosSymbol) { pickers.picker = .photos }
            .buttonStyle(.glass)
            .disabled(busy || model.adding.isActive)
        // Frames still being read into the list come first, as in the +
        // menu.
        Button(FramePickers.addFromFiles, systemImage: FramePickers.filesSymbol) { pickers.picker = .images }
            .buttonStyle(.glass)
            .disabled(busy || model.adding.isActive)
        Button(FramePickers.addFolder, systemImage: FramePickers.folderSymbol) { pickers.picker = .folder }
            .buttonStyle(.glass)
            .disabled(busy || model.adding.isActive)
    }

    /// The frame shown alone, else the head of the frames.
    private func showFrames(_ proxy: ScrollViewProxy, animated: Bool) {
        let scroll = {
            if model.showsFrameAlone, let file = model.selectedFile {
                proxy.scrollTo(file, anchor: .center)
            } else {
                proxy.scrollTo(FramesSection.headID, anchor: .top)
            }
        }
        if animated { withAnimation { scroll() } } else { scroll() }
    }

    /// Pushed in the page while `shown`; `back` when the way back is taken.
    /// Never at regular width, where these are sheets.
    private func pushed(_ shown: Bool, back: @escaping () -> Void) -> Binding<Bool> {
        Binding(get: { phoneLayout && shown }, set: { if !$0 { back() } })
    }

    private var editing: Bool { model.frameSelecting.isOn }

    private var editMode: Binding<EditMode> {
        Binding(
            get: { editing ? .active : .inactive },
            set: { mode in
                if mode.isEditing != editing { model.setFrameSelecting(mode.isEditing ? .on([]) : .off) }
            })
    }

    private var selectionBinding: Binding<Set<String>> {
        Binding(
            get: { model.frameSelecting.selected },
            set: { if editing { model.setFrameSelecting(.on($0)) } })
    }
}

extension View {
    /// A section head of the stack's list: its words as written, its
    /// buttons tinted.
    func sourcesHead() -> some View {
        textCase(nil)
            .font(.subheadline.weight(.semibold))
    }
}

/// The stack's name over the Frames page's column, with Rename Stack… in
/// its menu when `rename` is given.
private struct ColumnTitle: ViewModifier {
    @Environment(AppModel.self) private var model
    let shown: Bool
    let rename: (() -> Void)?

    func body(content: Content) -> some View {
        if shown {
            if let rename {
                content
                    .navigationTitle(Text(verbatim: model.stackName ?? ""))
                    .toolbarTitleMenu {
                        Button(WorkspaceBar.renameStack, systemImage: "pencil", action: rename)
                            .disabled(!model.canRenameStack)
                    }
            } else {
                content.navigationTitle(Text(verbatim: model.stackName ?? ""))
            }
        } else {
            content.toolbar(removing: .title)
        }
    }
}

/// The + menu's pickers' words and symbols, for the empty list too.
enum FramePickers {
    static let addFromPhotos = LocalizedStringResource(
        "Add from Photos…",
        comment: "Add menu item, and a button of the empty Frames list and of the empty Library (there into a new stack): picks photos from the Photos library.")
    static let addFromFiles = LocalizedStringResource(
        "Add from Files…",
        comment: "Add menu item, and a button of the empty Frames list and of the empty Library (there into a new stack): picks single frames in Files, which are copied into Deptheos.")
    static let addFolder = LocalizedStringResource(
        "Add Folder…",
        comment: "Add menu item, and a button of the empty Frames list and of the empty Library (there into a new stack): picks one folder in Files, whose frames are used where they are.")
    static let photosSymbol = "photo.on.rectangle"
    static let filesSymbol = "doc.on.doc"
    static let folderSymbol = "folder"
}

/// The frame picker that is up, for the stack on screen or (from the empty
/// Library) a new one. Files has a picker each for images and a folder: one
/// taking both only opens a tapped folder and never offers to pick it.
///
/// Lifecycle: none, photos, images or folder. An `Optional` in each view
/// offering them, set by its Add buttons and cleared as the picker closes;
/// shown by `framePickers`.
///
///     none ──Add from Photos…──▶ photos ──picked or dismissed──▶ none
///     none ──Add from Files…───▶ images ──picked or dismissed──▶ none
///     none ──Add Folder…───────▶ folder ──picked or dismissed──▶ none
enum FramePicker: Equatable {
    case photos
    /// Any number, each copied in unless a folder Deptheos reads holds it.
    case images
    /// One folder, used in place.
    case folder

    var name: String {
        switch self {
        case .photos: "photos"
        case .images: "images"
        case .folder: "folder"
        }
    }
}

/// Where what a frame picker picks goes.
enum PickedInto {
    /// The stack on screen.
    case stackOnScreen
    /// As New Stack then the picker (the empty Library).
    case newStack
}

extension View {
    /// Shown while `picker` names one, its picks added `into` a stack.
    func framePickers(_ picker: Binding<FramePicker?>, into: PickedInto) -> some View {
        modifier(FramePickerSheets(picker: picker, into: into))
    }
}

/// Photos' picker and Files' for `framePickers`.
private struct FramePickerSheets: ViewModifier {
    @Environment(AppModel.self) private var model
    @Binding var picker: FramePicker?
    let into: PickedInto
    @State private var photos: [PhotosPickerItem] = []

    func body(content: Content) -> some View {
        content
            .onChange(of: picker) { _, now in
                stateLog.debug("frame picker: \(now?.name ?? "none", privacy: .public)")
            }
            .photosPicker(
                isPresented: shown { $0 == .photos }, selection: $photos, matching: .images,
                preferredItemEncoding: .current)
            .onChange(of: photos) { _, picked in
                guard !picked.isEmpty else { return }
                photos = []
                add { await model.addPhotos(picked) }
            }
            .fileImporter(
                isPresented: shown { $0 != .photos },
                allowedContentTypes: picker == .folder ? [.folder] : [.image],
                allowsMultipleSelection: picker != .folder
            ) { picked in
                switch picked {
                case .success(let urls):
                    add { await model.addPicked(urls.map(Picked.init(fromFiles:))) }
                case .failure(let error): model.report(error)
                }
            }
    }

    /// Dismissed, none is.
    private func shown(_ up: @escaping (FramePicker) -> Bool) -> Binding<Bool> {
        Binding(
            get: { picker.map(up) ?? false },
            set: { if !$0, picker.map(up) == true { picker = nil } })
    }

    private func add(_ adding: @escaping @MainActor () async -> Void) {
        switch into {
        case .stackOnScreen: Task { await adding() }
        case .newStack: Task { await model.addToNewStack { await adding() } }
        }
    }
}

/// The frame commands' pickers and questions, shared by the list and the
/// bar that offers them: the side bar's or the Frames page's.
@Observable
final class FrameCommands {
    var picker: FramePicker?
    var confirmClear = false
    var askingNth = false
}

/// The frame commands in the side bar's, the sheet's or the landscape
/// column's bar: Close in the sheet, Back in the column, Take Burst (side
/// bar), Add, and the rest in the overflow menu, with their pickers and
/// dialogs.
private struct StackingCommands: ViewModifier {
    @Environment(AppModel.self) private var model
    @Environment(\.phoneLayout) private var phoneLayout
    @Bindable var commands: FrameCommands
    let host: SourcesHost

    func body(content: Content) -> some View {
        content
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if host == .sheet {
                ToolbarItem(placement: .cancellationAction) {
                    Button(role: .close) { model.pageBack() }
                        .disabled(model.sourcesHeld)
                        .accessibilityIdentifier("sources-close")
                }
            } else if host == .column {
                ToolbarItem(placement: .topBarLeading) {
                    Button(
                        LocalizedStringResource(
                            "Back",
                            comment: "Button at the leading end of the landscape Sources column's bar: back to the workspace, or out of selecting frames first."),
                        systemImage: "chevron.backward"
                    ) { model.pageBack() }
                        .disabled(model.sourcesHeld)
                        .accessibilityIdentifier("sources-close")
                }
            }
            ToolbarItemGroup(placement: .primaryAction) {
                if !phoneLayout {
                    Button(CameraView.takeBurst, systemImage: "camera") { model.present(.camera) }
                        .disabled(model.held)
                }
                FrameAddMenu(commands: commands)
            }
            // The bar's own overflow menu; before iOS 27, a menu of the
            // list's commands.
            if #available(iOS 27.0, *) {
                ToolbarOverflowMenu { FrameMoreItems(commands: commands) }
            } else {
                ToolbarItem(placement: .primaryAction) {
                    FrameMoreMenu(commands: commands)
                }
            }
        }
        // In a narrow window the photo, with a batch's progress, is under
        // the page: the bar keeps it in view and closes the page.
        .safeAreaBar(edge: .bottom) {
            if phoneLayout, let run = model.batchRun {
                BatchProgressBar(run: run, stacking: model.stacking) {
                    model.closeSources()
                }
            }
        }
        .framePickers($commands.picker, into: .stackOnScreen)
        .keepEveryNthAlert($commands.askingNth, files: [])
        // In the side bar; the Frames page pushes it.
        .sheet(isPresented: .constant(model.adding.showsSheet && !phoneLayout)) {
            // Dark as the workspace is: a sheet is a presentation of its own.
            AddSheet()
                .preferredColorScheme(.dark)
                .errorAlert()
        }
        .confirmationDialog(
            Text("Remove all frames?", comment: "Title of the dialog after Remove All Frames, for a stack never stacked."),
            isPresented: $commands.confirmClear, titleVisibility: .visible
        ) {
            Button(LocalizedStringResource(
                "Remove All", comment: "Destructive button of the Remove all frames? dialog."), role: .destructive) { model.clearList() }
        } message: {
            Text(
                "These frames were never stacked, so the list can't be brought back. The files stay where they are.",
                comment: "Text of the Remove all frames? dialog.")
        }
    }
}

/// The sources' + menu: Take Burst in a narrow window, then Photos, Files
/// and a folder.
struct FrameAddMenu: View {
    @Environment(AppModel.self) private var model
    @Environment(\.phoneLayout) private var phoneLayout
    let commands: FrameCommands

    var body: some View {
        Menu {
            if phoneLayout {
                Button(CameraView.takeBurst, systemImage: "camera") { model.present(.camera) }
            }
            Button(FramePickers.addFromPhotos, systemImage: FramePickers.photosSymbol) {
                commands.picker = .photos
            }
                .disabled(model.adding.isActive)
            // Frames still being read into the list come first.
            Button(FramePickers.addFromFiles, systemImage: FramePickers.filesSymbol) {
                commands.picker = .images
            }
                .disabled(model.adding.isActive)
            Button(FramePickers.addFolder, systemImage: FramePickers.folderSymbol) {
                commands.picker = .folder
            }
                .disabled(model.adding.isActive)
        } label: {
            Label(
                LocalizedStringResource("Add", comment: "The Frames list's + menu: adds frames from Photos, Files or the camera."),
                systemImage: "plus")
        }
        // Nothing in the list changes while a stack runs or another opens.
        .disabled(model.held)
    }
}

/// `FrameMoreItems` as a menu of its own.
struct FrameMoreMenu: View {
    let commands: FrameCommands

    var body: some View {
        Menu { FrameMoreItems(commands: commands) } label: {
            Label(FrameActions.more, systemImage: "checklist")
        }
    }
}

/// Select, Include All, Exclude All, Keep Every Nth…, the sort order,
/// Remove All Frames, Copy Frames into Deptheos (where the head doesn't
/// offer it), New Stack.
struct FrameMoreItems: View {
    @Environment(AppModel.self) private var model
    let commands: FrameCommands

    /// Nothing in the list changes while a stack runs or another opens.
    private var fixed: Bool { model.held }

    var body: some View {
        Button(
            LocalizedStringResource("Select", comment: "Frames list's ••• menu item: starts selecting frames."),
            systemImage: "checkmark.circle"
        ) {
            model.framesRequest += 1
            if !model.frameSelecting.isOn { withAnimation { model.setFrameSelecting(.on([])) } }
        }
        .disabled(fixed || model.rows.isEmpty)
        Button(
            LocalizedStringResource("Include All", comment: "Frames list's ••• menu item: includes every frame."),
            systemImage: "eye"
        ) { model.setAllIncluded(true) }
            .disabled(fixed || model.rows.isEmpty)
        Button(
            LocalizedStringResource("Exclude All", comment: "Frames list's ••• menu item: excludes every frame."),
            systemImage: "eye.slash"
        ) { model.setAllIncluded(false) }
            .disabled(fixed || model.rows.isEmpty)
        Button(KeepEveryNthAlert.command, systemImage: "line.3.horizontal.decrease") {
            commands.askingNth = true
        }
        .disabled(fixed || model.includedRows.count < 2)
        Divider()
        Picker(
            LocalizedStringResource(
                "Sort", comment: "Frames list's ••• menu: the choice between Sort by Name and Sort by Capture Time."),
            selection: Binding(get: { model.frameOrder }, set: { model.sortFrames(by: $0) })
        ) {
            Text("Sort by Name", comment: "Frames list's ••• menu item: puts each folder's frames in order of name.")
                .tag(FrameOrder.name)
            Text(FramesSection.sortByCaptureTime).tag(FrameOrder.captureTime)
        }
        .pickerStyle(.inline)
        .disabled(fixed)
        Divider()
        // A stack with a render gets its frames back with Revert, so only
        // one never stacked asks.
        Button(
            LocalizedStringResource("Remove All Frames", comment: "Frames list's ••• menu item: empties the list."),
            systemImage: "xmark.circle", role: .destructive
        ) {
            if model.baseRender == nil { commands.confirmClear = true } else { model.clearList() }
        }
        .disabled(fixed || model.rows.isEmpty)
        // Frames used in place, copied in after all; where the head names
        // their place, its badge offers this.
        if !model.outsideFolders.isEmpty, model.framesPlace == nil {
            Button(StorageBadge.copyIn, systemImage: StorageBadge.copyInSymbol) {
                Task { await model.copyFramesIn(model.outsideFolders) }
            }
            .disabled(fixed)
        }
        Divider()
        Button(
            LocalizedStringResource("New Stack", comment: "Menu item: starts a new, empty stack."),
            systemImage: "plus.app"
        ) {
            Task { await model.newStack() }
        }
        .disabled(model.busy)
    }
}

// MARK: Where the frames are

/// Beside the included count: where the frames are read from on a drive,
/// server or iCloud Drive ("On T7 SSD"), with Copy Frames into Deptheos; or
/// "T7 SSD Not Connected" with Locate…. Nothing for frames on the device
/// (ADR-145).
struct StorageBadge: View {
    static let copyIn = LocalizedStringResource(
        "Copy Frames into Deptheos",
        comment: "Menu item (the Frames head's place, or the Frames list's other commands): copies the frames used where they are in Files into the app.")
    static let copyInSymbol = "square.and.arrow.down.on.square"

    @Environment(AppModel.self) private var model
    @State private var locating = false

    var body: some View {
        Group {
            if let away = model.offlinePlace, !model.missing.isEmpty {
                Menu {
                    Section(away.connectInList(model.missing.count)) {
                        Button(FramesSection.locate, systemImage: "folder") { locating = true }
                            .disabled(model.held)
                    }
                } label: {
                    Label {
                        Text(away.notConnected)
                    } icon: {
                        Image(systemName: "exclamationmark.triangle.fill")
                            .foregroundStyle(.orange)
                    }
                }
            } else if let place = model.framesPlace {
                Menu {
                    if !model.outsideFolders.isEmpty {
                        Button(Self.copyIn, systemImage: Self.copyInSymbol) {
                            Task { await model.copyFramesIn(model.outsideFolders) }
                        }
                        .disabled(model.held || model.adding.isActive)
                    }
                } label: {
                    Label(place.onLine, systemImage: place.symbol)
                }
                .menuIndicator(.hidden)
            }
        }
        // A capsule, so it reads as a place rather than a command.
        .font(.footnote.weight(.medium))
        .labelStyle(.titleAndIcon)
        .lineLimit(1)
        .truncationMode(.middle)
        .buttonStyle(.bordered)
        .buttonBorderShape(.capsule)
        .controlSize(.small)
        .tint(.secondary)
        .foregroundStyle(.primary)
        .locateImporter($locating)
    }
}

// MARK: Locate

extension View {
    /// Locate…: while `shown`, the folder picker for where the first missing
    /// frame's folder moved.
    func locateImporter(_ shown: Binding<Bool>) -> some View {
        modifier(LocateImporter(shown: shown))
    }
}

private struct LocateImporter: ViewModifier {
    @Environment(AppModel.self) private var model
    @Binding var shown: Bool

    func body(content: Content) -> some View {
        content.fileImporter(isPresented: $shown, allowedContentTypes: [.folder]) { picked in
            switch picked {
            case .success(let url):
                if let old = model.firstMissingFolder {
                    Task { await model.relocate(old: old, to: Picked(fromFiles: url)) }
                }
            case .failure(let error): model.report(error)
            }
        }
    }
}
