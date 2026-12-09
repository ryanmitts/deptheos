import SwiftUI
@preconcurrency import DeptheosEngine

/// How `StackPanel` is hosted: inside a resizable native sheet on portrait
/// phones, or inside a trailing non-modal inspector column on wide windows and
/// landscape phones.
enum StackPanelHost {
    case sheet(detent: Binding<PresentationDetent>)
    case inspector(compact: Bool, sidebar: Binding<Bool>?)
}

/// The Stack tool's controls: Method picker, primary slider, a single clean
/// `"N frames ›"` button in the header (plus Add Frames only when empty), the
/// primary `Stack` button, and all Advanced & Alignment settings when expanded
/// to `.large` (sheet) or in the trailing inspector column.
struct StackPanel: View {
    @Environment(AppModel.self) private var model
    let host: StackPanelHost
    let onClose: () -> Void
    @State private var picker: FramePicker?
    /// In a compact landscape column, advanced settings expand on demand.
    @State private var compactSettingsOpen = Automation.flag("StackSettings")

    private var isSheet: Bool {
        if case .sheet = host { true } else { false }
    }

    private var isCompactInspector: Bool {
        if case .inspector(let compact, _) = host { compact } else { false }
    }

    private var sidebar: Binding<Bool>? {
        if case .inspector(_, let sidebar) = host { sidebar } else { nil }
    }

    private var sheetDetent: Binding<PresentationDetent>? {
        if case .sheet(let detent) = host { detent } else { nil }
    }

    private var showsSettings: Bool {
        switch host {
        case .sheet(let detent): detent.wrappedValue == .large
        case .inspector(let compact, _): !compact || compactSettingsOpen
        }
    }

    var body: some View {
        VStack(spacing: 0) {
            header
                .padding(.horizontal, 16)
                .padding(.top, isSheet ? 14 : 12)
                .padding(.bottom, 10)
            if let stacking = model.stacking {
                running(stacking)
                    .padding(.horizontal, 16)
                    .padding(.bottom, 14)
            } else if let run = model.batchRun {
                PausedBatchRow(run: run, spacing: 12)
                    .buttonStyle(.bordered)
                    .padding(.horizontal, 16)
                    .padding(.bottom, 14)
            } else {
                setup
            }
        }
        .framePickers($picker, into: .stackOnScreen)
        .onChange(of: model.stacking != nil) { _, running in
            if running {
                compactSettingsOpen = false
                if let sheetDetent, sheetDetent.wrappedValue == .large {
                    sheetDetent.wrappedValue = Self.compactDetent
                }
            }
        }
    }

    static let compactDetent: PresentationDetent = .height(260)

    // MARK: Header

    private var header: some View {
        HStack(spacing: Kit.gap) {
            Text(WorkspaceTab.stack.label)
                .font(.headline)
                .lineLimit(1)
            framesButton
            Spacer(minLength: 0)
            if model.stacking == nil, model.batchRun == nil {
                Button(action: onClose) {
                    Image(systemName: "xmark")
                        .font(.footnote.weight(.bold))
                        .frame(width: 24, height: 24)
                }
                .buttonStyle(.glass)
                .buttonBorderShape(.circle)
                .controlSize(.small)
                .accessibilityLabel(LocalizedStringResource(
                    "Close Stack", comment: "Button in the Stack sheet and inspector header: closes Stack back to the Viewing Stage."))
                .accessibilityIdentifier("stack-close")
            }
        }
    }

    // MARK: Before a run

    @ViewBuilder
    private var setup: some View {
        @Bindable var settings = model.stackSettings
        VStack(spacing: isCompactInspector ? Kit.gap : Kit.pad) {
            KitTabs(
                tabs: AlgorithmKind.allCases.map { KitTab($0, title: $0.label) },
                selection: $settings.algorithm)
                .disabled(model.held)
                .accessibilityIdentifier("stack-method")
            primarySetting(settings)
                .disabled(model.held)
            actionRow
        }
        .padding(.horizontal, 16)
        .padding(.bottom, showsSettings ? 10 : 14)

        if showsSettings {
            Divider()
                .overlay(Color.white.opacity(0.12))
            StackSettingsList()
                .frame(maxHeight: .infinity)
        }
    }

    private var actionRow: some View {
        HStack(spacing: Kit.gap) {
            if model.rows.isEmpty {
                addFramesMenu
            } else if isSheet {
                Button {
                    withAnimation(.snappy(duration: 0.25)) {
                        if let sheetDetent {
                            sheetDetent.wrappedValue = sheetDetent.wrappedValue == .large
                                ? Self.compactDetent : .large
                        }
                    }
                } label: {
                    HStack(spacing: 5) {
                        Image(systemName: "slider.horizontal.3")
                            .font(.footnote.weight(.semibold))
                        Text(showsSettings ? Self.lessSettings : Self.moreSettings)
                            .font(Kit.strong)
                            .lineLimit(1)
                    }
                    .padding(.horizontal, 4)
                    .frame(minHeight: Kit.symbolSide)
                }
                .buttonStyle(.glass)
                .buttonBorderShape(.capsule)
                .accessibilityIdentifier("stack-settings")
            } else if isCompactInspector {
                KitIconButton(Self.settingsTitle, symbol: "gearshape", on: compactSettingsOpen) {
                    withAnimation(.snappy(duration: 0.22)) { compactSettingsOpen.toggle() }
                }
                .accessibilityIdentifier("stack-settings")
            }
            Spacer(minLength: 0)
            StackPill().fixedSize()
        }
    }

    static let settingsTitle = LocalizedStringResource(
        "Stack Settings",
        comment: "VoiceOver label of the Stack panel's settings button, which shows the alignment, the RAW decoder and the method's other settings.")
    static let moreSettings = LocalizedStringResource(
        "More Settings",
        comment: "Button in the compact Stack sheet: expands the sheet to show alignment, RAW decoder and advanced settings.")
    static let lessSettings = LocalizedStringResource(
        "Less",
        comment: "Button in the expanded Stack sheet: collapses back to the compact detent.")

    /// The method's one main slider, dotted once changed from the base and
    /// ticked at the render shown's value.
    @ViewBuilder
    private func primarySetting(_ settings: StackSettingsModel) -> some View {
        @Bindable var settings = settings
        let old = OldValues(model.baseRender?.settings, shown: model.shownRender?.settings)
        switch settings.algorithm {
        case .pyramid:
            SettingSlider(
                name: LocalizedStringResource("Smoothness", comment: "Settings: the Pyramid method's slider, a name."),
                value: $settings.smoothness, range: settings.ranges.smoothness,
                old: old.smoothness, tick: old.shown.smoothness)
        case .depth:
            SettingSlider(
                name: LocalizedStringResource("Smoothing", comment: "Settings: the Depth method's main slider, a name."),
                value: $settings.smoothing, range: settings.ranges.smoothing,
                old: old.smoothing, tick: old.shown.smoothing)
        case .wavelet:
            SettingSlider(
                name: LocalizedStringResource("Denoise", comment: "Settings: the Wavelet method's slider, a name."),
                value: $settings.denoise, range: settings.ranges.denoise,
                old: old.denoise, tick: old.shown.denoise)
        }
    }

    /// Single clean `"N frames ›"` link in the Stack header.
    private var framesButton: some View {
        Button {
            if let sidebar {
                withAnimation(.snappy(duration: 0.25)) { sidebar.wrappedValue.toggle() }
            } else {
                model.showSources(.frames)
            }
        } label: {
            HStack(spacing: 4) {
                if model.showing.changeLine != nil {
                    EditedDot().accessibilityHidden(true)
                }
                Text(model.stackedFrames)
                    .font(.footnote.weight(.medium).monospacedDigit())
                    .lineLimit(1)
                Image(systemName: "chevron.forward")
                    .font(.caption2.weight(.bold))
                    .foregroundStyle(.secondary)
            }
            .foregroundStyle(.secondary)
            .padding(.horizontal, 8)
            .padding(.vertical, 4)
            .background(Kit.fill, in: Capsule())
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("all-frames")
        .help(LocalizedStringResource(
            "Show all frames and renders",
            comment: "Pointer tooltip of the frame count in the Stack panel."))
    }

    // MARK: Empty-stack Add Frames CTA

    private var addFramesMenu: some View {
        Menu {
            Button(CameraView.takeBurst, systemImage: "camera") { model.present(.camera) }
            Button(FramePickers.addFromPhotos, systemImage: FramePickers.photosSymbol) { picker = .photos }
                .disabled(model.adding.isActive)
            Button(FramePickers.addFromFiles, systemImage: FramePickers.filesSymbol) { picker = .images }
                .disabled(model.adding.isActive)
            Button(FramePickers.addFolder, systemImage: FramePickers.folderSymbol) { picker = .folder }
                .disabled(model.adding.isActive)
        } label: {
            HStack(spacing: 5) {
                Image(systemName: "plus")
                    .font(.footnote.weight(.semibold))
                Text(LocalizedStringResource(
                    "Add Frames",
                    comment: "Button in the Stack sheet when the stack has no frames: opens the add menu."))
                    .font(Kit.strong)
                    .lineLimit(1)
            }
            .padding(.horizontal, 6)
            .frame(minHeight: Kit.symbolSide)
        }
        .buttonStyle(.glass)
        .buttonBorderShape(.capsule)
        .disabled(model.held)
        .accessibilityIdentifier("add-frames")
    }

    // MARK: While a run

    /// Under a running stack's progress.
    static let background = LocalizedStringResource(
        "The stack goes on in the background while iOS allows it. Where iOS doesn't, leaving the app stops the stack.",
        comment: "Under a running stack's progress in the Stack panel.")

    @ViewBuilder
    private func running(_ stacking: StackingState) -> some View {
        VStack(spacing: Kit.pad) {
            let key = model.showsFrameAlone ? nil : stacking.railKey
            if let key, !key.colors.isEmpty {
                RunningRail(colors: key.colors, taken: key.taken)
                    .kitGlassCapsule(interactive: false)
            }
            StackProgressRow(stacking: stacking, spacing: 12)
                .buttonStyle(.bordered)
                .controlSize(.large)
            Text(Self.background)
                .font(.caption2)
                .foregroundStyle(.secondary)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
    }
}

/// Stack, or Stack Again once the stack has a render: the screen's one
/// primary action. Off only when the app can't stack, with why for
/// VoiceOver and the pointer.
struct StackPill: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        KitPill(model.stackRenders.isEmpty ? Self.stack : Self.again, prominent: true) {
            Task { await model.stack() }
        }
        .disabled(!model.canStack)
        .accessibilityIdentifier("stack")
        .accessibilityHint(model.canStack ? Text(verbatim: "") : Text(hint))
        .help(model.canStack
              ? Text(LocalizedStringResource(
                "Make a render from the working version", comment: "Pointer tooltip of the Stack button."))
              : Text(hint))
    }

    static let stack = LocalizedStringResource(
        "Stack", comment: "The Stack button: makes a render from the working version.")
    static let again = LocalizedStringResource(
        "Stack Again", comment: "The Stack button once the stack has a render: makes another from the working version.")

    private var hint: UserText {
        model.stackHint ?? .verbatim("")
    }
}

/// The Stack panel's settings list: the working version against the render
/// shown with Revert, and every setting beyond the method and its main slider
/// (`SettingsSection`).
struct StackSettingsList: View {
    var body: some View {
        ScrollViewReader { proxy in
            List {
                StackStatusSection()
                SettingsSection()
                #if DEBUG
                Color.clear.frame(height: 1).id("end").listRowBackground(Color.clear)
                    .listRowSeparator(.hidden)
                #endif
            }
            // `-ScrollSettings YES` scrolls the settings to their end.
            .automation(Automation.flag("ScrollSettings"), after: .seconds(4)) {
                withAnimation { proxy.scrollTo("end", anchor: .bottom) }
            }
        }
        .listStyle(.insetGrouped)
        .scrollContentBackground(.hidden)
        .environment(\.defaultMinListRowHeight, 40)
        .contentMargins(.top, 0, for: .scrollContent)
    }
}
