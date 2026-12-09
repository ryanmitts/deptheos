import SwiftUI
@preconcurrency import DeptheosEngine

/// The Stack tab's panel: the method and its main setting, the frames as a
/// strip with Add and their count, which opens the Frames page (or the side
/// bar), the rest of the settings under a disclosure
/// (`StackSettingsList`), and Stack. While a stack runs, its progress and
/// the live map's key, with Cancel until it saves.
struct StackPanel: View {
    @Environment(AppModel.self) private var model
    /// A phone on its side: the panel is a column's, tighter.
    let compact: Bool
    /// A wide window, whose side bar lists the frames: the strip's count
    /// shows or hides it.
    let sidebar: Binding<Bool>?
    @State private var picker: FramePicker?
    /// The settings beyond the method's main one, open under the panel
    /// (`-StackSettings YES` at launch).
    @State private var settingsOpen = Automation.flag("StackSettings")

    var body: some View {
        VStack(spacing: compact ? Kit.gap : Kit.pad) {
            if let stacking = model.stacking {
                running(stacking)
            } else if let run = model.batchRun {
                PausedBatchRow(run: run, spacing: 12)
                    .buttonStyle(.bordered)
            } else {
                setup
            }
        }
        .framePickers($picker, into: .stackOnScreen)
        .onChange(of: model.stacking != nil) { _, running in
            if running { settingsOpen = false }
        }
    }

    // MARK: Before a run

    @ViewBuilder
    private var setup: some View {
        @Bindable var settings = model.stackSettings
        KitTabs(
            tabs: AlgorithmKind.allCases.map { KitTab($0, title: $0.label) },
            selection: $settings.algorithm)
            .disabled(model.held)
            .accessibilityIdentifier("stack-method")
        primarySetting(settings)
            .disabled(model.held)
        // Add, frames link, settings gear, and Stack on one row where they
        // fit, else Stack on the line beneath.
        ViewThatFits(in: .horizontal) {
            HStack(spacing: Kit.gap) {
                addMenu
                framesButton.fixedSize()
                Spacer(minLength: 0)
                frameButtons
                StackPill().fixedSize()
            }
            VStack(alignment: .trailing, spacing: Kit.gap) {
                HStack(spacing: Kit.gap) {
                    addMenu
                    framesButton
                    Spacer(minLength: 0)
                    frameButtons
                }
                StackPill().fixedSize()
            }
        }
        if settingsOpen {
            StackSettingsList()
                .frame(height: compact ? 260 : 300)
                .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
                .transition(.opacity)
        }
    }

    /// The settings' button.
    @ViewBuilder
    private var frameButtons: some View {
        KitIconButton(Self.settingsTitle, symbol: "gearshape", on: settingsOpen) {
            withAnimation(.snappy(duration: 0.22)) { settingsOpen.toggle() }
        }
        .accessibilityValue(settingsOpen ? Self.shown : Self.hidden)
        .accessibilityIdentifier("stack-settings")
        .help(LocalizedStringResource(
            "Show or hide the alignment, the RAW decoder and the method's other settings",
            comment: "Pointer tooltip of the Stack panel's settings button."))
    }

    static let settingsTitle = LocalizedStringResource(
        "Stack Settings",
        comment: "VoiceOver label of the Stack panel's settings button, which shows the alignment, the RAW decoder and the method's other settings under the panel.")
    private static let shown = LocalizedStringResource("Shown", comment: "VoiceOver value of the Stack panel's settings button while its settings show.")
    private static let hidden = LocalizedStringResource("Hidden", comment: "VoiceOver value of the Stack panel's settings button while its settings are hidden.")

    private var sidebarShown: Bool { sidebar?.wrappedValue == true }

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

    /// "62 of 66 frames ›": opens Sources scrolled to Frames (or toggles
    /// the wide-window side bar).
    private var framesButton: some View {
        Button {
            if let sidebar {
                withAnimation(.snappy(duration: 0.25)) { sidebar.wrappedValue.toggle() }
            } else {
                model.showSources(.frames)
            }
        } label: {
            VStack(alignment: .leading, spacing: 1) {
                HStack(spacing: 4) {
                    Text(model.stackedFrames)
                        .font(Kit.value)
                    Image(systemName: "chevron.forward")
                        .font(.caption2.weight(.bold))
                        .foregroundStyle(.secondary)
                }
                if let hint = model.stackHint {
                    Text(hint)
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                } else if model.showing.changeLine != nil {
                    HStack(spacing: 4) {
                        EditedDot().accessibilityHidden(true)
                        Text(AppModel.editedLabel)
                    }
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                }
            }
            .foregroundStyle(.primary)
            .lineLimit(2)
            .frame(minHeight: Kit.control)
            .contentShape(Rectangle())
        }
        .buttonStyle(KitPress())
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("all-frames")
        .help(LocalizedStringResource(
            "Show all frames and renders",
            comment: "Pointer tooltip of the frame count in the Stack panel."))
    }

    // MARK: Add

    private var addMenu: some View {
        Menu {
            Button(CameraView.takeBurst, systemImage: "camera") { model.present(.camera) }
            Button(FramePickers.addFromPhotos, systemImage: FramePickers.photosSymbol) { picker = .photos }
                .disabled(model.adding.isActive)
            Button(FramePickers.addFromFiles, systemImage: FramePickers.filesSymbol) { picker = .images }
                .disabled(model.adding.isActive)
            Button(FramePickers.addFolder, systemImage: FramePickers.folderSymbol) { picker = .folder }
                .disabled(model.adding.isActive)
        } label: {
            Image(systemName: "plus")
                .font(.body.weight(.semibold))
                .foregroundStyle(.primary)
                .frame(width: Kit.control, height: Kit.control)
                .background(Kit.selected, in: Circle())
                .overlay(Circle().strokeBorder(Kit.selectedBorder, lineWidth: 1))
                .contentShape(Circle())
        }
        .tint(.primary)
        .disabled(model.held)
        .accessibilityLabel(LocalizedStringResource(
            "Add Frames", comment: "VoiceOver label of the Stack panel's + menu: Take a Burst, Add from Photos…, Add from Files…, Add Folder…."))
        .accessibilityIdentifier("add-frames")
    }

    // MARK: While a run

    /// Under a running stack's progress.
    static let background = LocalizedStringResource(
        "The stack goes on in the background while iOS allows it. Where iOS doesn't, leaving the app stops the stack.",
        comment: "Under a running stack's progress in the Stack panel.")

    @ViewBuilder
    private func running(_ stacking: StackingState) -> some View {
        // The live map's key, unless a frame is shown alone.
        let key = model.showsFrameAlone ? nil : stacking.railKey
        if let key, !key.colors.isEmpty {
            RunningRail(colors: key.colors, taken: key.taken)
                .background(Kit.fill, in: Capsule())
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

/// The Stack panel's disclosure: the working version against the render
/// shown with Revert, and every setting but the method and its main slider
/// (`SettingsSection`), in a short list of its own.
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
