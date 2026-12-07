import SwiftUI
@preconcurrency import DeptheosEngine

/// What the workspace's chrome covers of the photo past the safe area: the
/// tray or a low sheet below, the bar above, the side bar or the landscape
/// column beside. The photo reads it only through
/// `TiledZoomView.updateChrome`, never as a frame of its own (ADR-169).
struct ChromeDepths: Equatable {
    var below = Below.row(0)
    var extra = UIEdgeInsets.zero
    /// A tap hid every control: the photo fits the whole screen.
    var hidden = false
}

extension Below {
    /// A row's depth; `nil` for a sheet.
    var row: CGFloat? {
        if case .row(let depth) = self { depth } else { nil }
    }
}

/// The window's shape, which places the tray: at the foot, or a column
/// beside the photo on a phone on its side (`short`); a side bar for the
/// sources in a window wide enough (`wide`).
nonisolated struct WindowShape: Equatable, Sendable {
    var size = CGSize.zero

    var short: Bool { size.width > size.height && size.height < 560 }
    var wide: Bool { size.width >= 900 && !short }
    /// The landscape column: two fifths of the width, within reason, and
    /// wide enough for the crop's row of buttons.
    var columnWidth: CGFloat { min(340, max(316, (size.width * 0.4).rounded())) }
}

/// A fold dividing the controls top to bottom (iOS 27.1), from their
/// leading edge: the room before it and after it, each 8 points clear of
/// it, and the gap across it.
nonisolated struct FoldSplit: Equatable, Sendable {
    var leading: CGFloat
    var gutter: CGFloat
    var trailing: CGFloat
}

/// The workspace on one stack (ADR-163): the photo full bleed, a slim bar
/// over its top, and a tray at its foot whose tabs are the tools: Stack,
/// View, Retouch and Adjust (`WorkspaceTab`). The tray floats, centered
/// and at most 560 points wide; on a phone on its side it becomes a column
/// beside the photo, which then runs the full height. A wide window adds
/// the sources as a side bar; a narrow one shows them as the All Frames
/// sheet (`Panel`). Nothing here sizes the photo: the chrome's measured
/// depths reach it as insets (`ChromeDepths`).
struct WorkspaceView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.accessibilityVoiceOverEnabled) private var voiceOver
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.layoutDirection) private var layoutDirection
    @State private var shape: WindowShape
    @State private var safeArea = EdgeInsets()
    @State private var barDepth: CGFloat = 0
    @State private var trayDepth: CGFloat = 0
    /// The fold and inner camera where they cross the controls (iOS 27.1).
    @State private var reserved = ReservedAreas()
    /// In a wide window.
    @State private var sidebarShown = true
    @State private var sidebarTab = SourcesTab.frames
    /// By id.
    @State private var renaming: String?
    @State private var name = ""
    @State private var retouchChip = RetouchChip.source
    @State private var previewingBrush = false
    @State private var adjustChoice = AdjustChoice()
    @AppStorage("adjustHistogramShown") private var histogramShown = false
    /// A rail being scrubbed: its loupe names the frame.
    @State private var scrub: RailScrub?

    /// Built for a window `size`, so it doesn't slide in with the wrong
    /// shape.
    init(size: CGSize) {
        _shape = State(initialValue: WindowShape(size: size))
    }

    private var motion: Animation? { reduceMotion ? nil : .snappy(duration: 0.28) }
    private var hidden: Bool { model.panel.hidesControls }
    private var rtl: Bool { layoutDirection == .rightToLeft }
    /// The sources beside the photo: a wide window, while viewing.
    private var sidebarOn: Bool { shape.wide && sidebarShown && model.viewing && !hidden }

    var body: some View {
        ZStack {
            Color.viewer.ignoresSafeArea()
            photo
            Color.clear
                .overlay { chrome }
                .coordinateSpace(.named(Self.space))
                .background {
                    Color.clear
                        .measure("workspace safe area", for: EdgeInsets.self) { [space = Self.space, rtl] in
                            Self.readSafeArea($0, space: space, rtl: rtl)
                        } action: { safeArea = $0 }
                        .ignoresSafeArea(.container, edges: .all)
                }
        }
        // A typed value's keyboard covers the tray: nothing moves.
        .ignoresSafeArea(.keyboard)
        .measure("workspace shape", for: WindowShape.self) { WindowShape(size: $0.size) } action: { new in
            if new.short != shape.short || new.wide != shape.wide {
                workspaceLog.debug("shape: short \(String(new.short), privacy: .public), wide \(String(new.wide), privacy: .public)")
            }
            shape = new
        }
        .measure("workspace reserved areas", for: ReservedAreas.self) { ReservedAreas.read($0) } action: { reserved = $0 }
        // Dark in either mode, like the photo's backdrop; each sheet asks
        // for dark itself.
        .environment(\.colorScheme, .dark)
        .environment(\.viewerTap, tapAction)
        .environment(\.phoneLayout, !shape.wide)
        .animation(motion, value: model.tab)
        .animation(motion, value: model.panel)
        .animation(motion, value: sidebarOn)
        .animation(motion, value: shape.short)
        .onPreferenceChange(RailScrubbing.self) { value in
            withAnimation(.easeOut(duration: 0.15)) { scrubbed(value) }
        }
        // VoiceOver needs the controls to find.
        .onChange(of: voiceOver, initial: true) { _, on in
            if on { model.showControls() }
        }
        .background { keys }
        .modifier(WorkspacePresentations(shape: shape, sidebarShown: $sidebarShown, sidebarTab: $sidebarTab))
        .renameStackAlert($renaming, name: $name)
        // Each change is kept, and Edited follows it.
        .onChange(of: model.settings) {
            model.settingsChanged()
        }
        .workspaceAutomation(model, wide: shape.wide, sidebarTab: $sidebarTab)
    }

    private static let space = "workspace"

    nonisolated private static func readSafeArea(_ proxy: GeometryProxy, space: String, rtl: Bool) -> EdgeInsets {
        guard let inner = proxy.bounds(of: .named(space)) else { return EdgeInsets() }
        let left = max(inner.minX, 0)
        let right = max(proxy.size.width - inner.maxX, 0)
        return EdgeInsets(
            top: max(inner.minY, 0), leading: rtl ? right : left,
            bottom: max(proxy.size.height - inner.maxY, 0), trailing: rtl ? left : right
        ).rounded
    }

    // MARK: The photo

    /// The tool's photo, full bleed under the chrome.
    @ViewBuilder
    private var photo: some View {
        switch model.mode {
        case .viewing:
            ViewerView(chrome: depths, phone: !shape.wide, sidebarShown: sidebarOn)
        case .retouching:
            RetouchPhoto(
                below: depths.below, extraChromeInsets: depths.extra, previewingBrush: previewingBrush,
                chrome: edges, labelInsets: safeArea, showsLabels: scrub == nil)
                .scrollEdgeEffectHidden(true, for: .all)
                .ignoresSafeArea(.container, edges: .all)
                .environment(\.automationLoupe, Automation.flag("RailLoupe"))
        case .adjusting:
            AdjustPhoto(chrome: depths)
                .scrollEdgeEffectHidden(true, for: .all)
                .ignoresSafeArea(.container, edges: .all)
        }
    }

    /// The bar above; the tray, a low sheet or nothing below; the side bar
    /// or the column beside.
    private var depths: ChromeDepths {
        guard !hidden else { return ChromeDepths(hidden: true) }
        // Crop's handles stay clear of the screen's edges and their swipes.
        let margin: CGFloat = cropping ? Self.cropMargin : 0
        let side: CGFloat = (sidebarOn ? Self.sidebarWidth : 0) + margin
        let column: CGFloat = (shape.short ? shape.columnWidth + Kit.gap + occluded.trailing : 0) + margin
        let extra = UIEdgeInsets(
            top: shape.short ? shortTop : barDepth, left: rtl ? column : side, bottom: 0, right: rtl ? side : column)
        let below: Below
        if !shape.wide, !shape.short, model.panel.height == .low, shape.size.height > 0 {
            below = .sheet(depth: (shape.size.height + safeArea.top + safeArea.bottom) / 2)
        } else {
            below = .row(shape.short ? 0 : trayDepth)
        }
        return ChromeDepths(below: below, extra: extra)
    }

    /// Crop is open in Adjust.
    private var cropping: Bool { model.adjusting && model.adjustView?.tool.isCrop == true }

    /// How far Crop's photo stays in from each side.
    private static let cropMargin: CGFloat = 24

    /// On its side the photo may run the full height, under the bar: it
    /// moves below the bar as far as the height it doesn't fill allows.
    private var shortTop: CGFloat {
        guard let size = (model.resultPicture ?? model.sourcePreview?.pane)?.size,
              size.width > 0, size.height > 0
        else { return 0 }
        // The window's size is within the safe area.
        let width = shape.size.width - shape.columnWidth - Kit.gap - (cropping ? 2 * Self.cropMargin : 0)
        let height = shape.size.height
        guard width > 0, height > 0 else { return 0 }
        let fitted = min(height, width * size.height / size.width)
        return min(barDepth, max(height - fitted, 0))
    }

    /// The safe area with the chrome over it, for the labels and Split's
    /// divider.
    private var edges: UIEdgeInsets {
        let extra = depths.extra
        return UIEdgeInsets(
            top: safeArea.top + extra.top, left: (rtl ? safeArea.trailing : safeArea.leading) + extra.left,
            bottom: safeArea.bottom + (depths.below.row ?? 0),
            right: (rtl ? safeArea.leading : safeArea.trailing) + extra.right)
    }

    /// A tap on the photo hides or shows the controls, but not while
    /// painting, in a Split or Crop, or under VoiceOver.
    private var tapAction: ViewerTapAction? {
        guard !voiceOver else { return nil }
        let hides: Bool = switch model.mode {
        case .viewing: !(model.comparing && model.compareState?.layout.kind == .split)
        case .adjusting: (model.adjustView?.tool ?? .sliders) == .sliders
        case .retouching: false
        }
        guard hides || hidden else { return nil }
        return ViewerTapAction {
            withAnimation(.easeInOut(duration: 0.2)) { model.toggleControls(voiceOver: voiceOver) }
        }
    }

    // MARK: The chrome

    @ViewBuilder
    private var chrome: some View {
        if !hidden {
            ZStack(alignment: .top) {
                VStack(spacing: 0) {
                    bar
                    tags
                    Spacer(minLength: 0)
                    VStack(spacing: 0) {
                        notices
                            .padding(.horizontal, 16)
                            .padding(.bottom, Kit.gap)
                        if !shape.short {
                            tray
                                .measure("workspace tray", for: CGFloat.self) { $0.size.height } action: {
                                    trayDepth = $0 + Kit.gap
                                }
                        }
                    }
                    // One side of a fold, the wider.
                    .frame(width: traySide?.width)
                    .frame(maxWidth: .infinity, alignment: traySide?.alignment ?? .center)
                }
                .padding(.leading, sidebarOn ? Self.sidebarWidth : 0)
                .padding(.trailing, shape.short ? shape.columnWidth + Kit.gap : 0)
                .padding(.leading, occluded.leading)
                .padding(.trailing, occluded.trailing)
                if shape.short {
                    HStack(spacing: 0) {
                        Spacer(minLength: 0)
                        column
                    }
                }
                if sidebarOn {
                    HStack(spacing: 0) {
                        sidebar
                        Spacer(minLength: 0)
                    }
                    .transition(.move(edge: .leading))
                }
            }
            .transition(.opacity)
        }
    }

    // MARK: The bar

    private var bar: some View {
        WorkspaceBar(
            wide: shape.wide,
            fold: barFold,
            rename: {
                name = model.stackName ?? ""
                renaming = model.stackID
            },
            toast: say,
            histogramShown: $histogramShown)
            .padding(.top, occluded.top)
            .background(alignment: .top) {
                // A scrim under the bar, so it reads over a light photo.
                LinearGradient(colors: [.black.opacity(0.55), .clear], startPoint: .top, endPoint: .bottom)
                    .padding(.bottom, -24)
                    .ignoresSafeArea(.container, edges: .top)
                    .allowsHitTesting(false)
            }
            .measure("workspace bar", for: CGFloat.self) { $0.size.height } action: { barDepth = $0 }
    }

    /// Over the photo's top under the bar, by tool: Retouch's state and
    /// Adjust's histogram and Before.
    @ViewBuilder
    private var tags: some View {
        switch model.mode {
        case .viewing:
            EmptyView()
        case .retouching:
            RetouchTags()
                .padding(.horizontal, 16)
                .padding(.top, Kit.gap)
        case .adjusting:
            HStack(alignment: .top) {
                let tool = model.adjustView?.tool ?? .sliders
                if histogramShown, !tool.isCrop, model.adjustView?.before != true,
                   let histogram = model.adjust.histogram {
                    AdjustHistogramView(histogram: histogram)
                        .frame(width: 132, height: 48)
                }
                Spacer(minLength: 0)
                // On a phone on its side it would cover Crop's corner.
                if !(shape.short && cropping) {
                    AdjustBeforeButton()
                        .disabled(model.adjust.status?.phase != .ready)
                }
            }
            .padding(.horizontal, 12)
            .padding(.top, Kit.gap)
        }
    }

    /// Frames just added, that nothing painted can be saved, and the
    /// notice, which a tap hides.
    private var notices: some View {
        VStack(spacing: Kit.gap) {
            if model.viewing, model.offersForAdded, model.stacking == nil, model.batchRun == nil {
                AddedBanner()
                    .padding(.horizontal, 14)
                    .padding(.vertical, 10)
                    .frame(maxWidth: 420)
                    .kitPanel()
            }
            if model.retouching, let unsaveable = model.paint.unsaveable {
                Label {
                    Text(verbatim: unsaveable)
                } icon: {
                    Image(systemName: "exclamationmark.triangle.fill").foregroundStyle(.yellow)
                }
                .font(.footnote)
                .padding(.horizontal, 14)
                .padding(.vertical, 10)
                .frame(maxWidth: 420)
                .kitPanel()
            }
            if let notice = model.notice {
                Text(notice)
                    .font(.footnote)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 10)
                    .frame(maxWidth: 420)
                    .kitPanel()
                    .onTapGesture { model.notice = nil }
                    .accessibilityAddTraits(.isButton)
                    .accessibilityHint(LocalizedStringResource(
                        "Hides this notice", comment: "VoiceOver hint of the notice over the photo: a tap hides it."))
                    .transition(.opacity)
            }
        }
    }

    /// A short line over the photo, said by VoiceOver.
    private func say(_ text: LocalizedStringResource) {
        model.showBriefNotice(.app(text))
        if voiceOver {
            AccessibilityNotification.Announcement(String(localized: text)).post()
        }
    }

    // MARK: The tray

    /// At the foot: the tool's panel, unless folded, over the tabs.
    private var tray: some View {
        VStack(spacing: Kit.gap) {
            if model.panel != .folded {
                VStack(spacing: 0) {
                    grabber
                    panel(compact: false)
                        .padding(.horizontal, Kit.pad)
                        .padding(.bottom, Kit.pad)
                }
                .frame(maxWidth: Kit.panelWidth)
                .kitPanel()
                .gesture(
                    DragGesture(minimumDistance: 16).onEnded { value in
                        if value.translation.height > 30, abs(value.translation.width) < value.translation.height {
                            model.setPanel(.folded)
                        }
                    })
                .transition(.move(edge: .bottom).combined(with: .opacity))
            }
            tabs(collapsible: true)
                .frame(maxWidth: Kit.panelWidth)
        }
        .padding(.horizontal, Kit.gap)
        .padding(.bottom, 4 + occluded.bottom)
        .frame(maxWidth: .infinity)
    }

    /// A tap folds the panel.
    private var grabber: some View {
        Button {
            model.toggleTray()
        } label: {
            Capsule()
                .fill(Color.white.opacity(0.3))
                .frame(width: 36, height: 5)
                .frame(maxWidth: .infinity, minHeight: 20)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(LocalizedStringResource(
            "Fold Panel", comment: "VoiceOver label of the grabber over the workspace's panel: folds it, the tabs left."))
    }

    /// On a phone on its side: the panel scrolls above the tabs, beside
    /// the photo.
    private var column: some View {
        VStack(spacing: Kit.gap) {
            Spacer(minLength: 0)
            // As tall as it needs, scrolling past the column's height.
            ViewThatFits(in: .vertical) {
                panel(compact: true)
                    .padding(Kit.pad)
                ScrollView {
                    panel(compact: true)
                        .padding(Kit.pad)
                }
                .scrollIndicators(.hidden)
            }
            .frame(maxWidth: .infinity)
            .kitPanel()
            tabs(collapsible: false)
        }
        .frame(width: shape.columnWidth)
        .padding(.vertical, 6)
        .padding(.trailing, Kit.gap)
        .transition(.move(edge: .trailing).combined(with: .opacity))
    }

    /// In the landscape column, symbols only: the titles don't fit.
    private func tabs(collapsible: Bool) -> some View {
        KitTabs(
            tabs: WorkspaceTab.allCases.map {
                KitTab($0, title: $0.label, symbol: $0.symbol, enabled: model.tabEnabled($0))
            },
            selection: Binding(get: { model.tab }, set: { model.selectTab($0) }),
            iconsOnly: !collapsible,
            collapsible: collapsible,
            collapsed: model.panel == .folded,
            onReselect: { if collapsible { model.toggleTray() } },
            onBlocked: { tab in
                if let why = model.whyTabOff(tab), case .app(let text) = why { say(text) }
            })
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("workspace-tabs")
    }

    @ViewBuilder
    private func panel(compact: Bool) -> some View {
        switch model.tab {
        case .stack:
            StackPanel(compact: compact, sidebar: shape.wide ? $sidebarShown : nil)
        case .view:
            ViewPanel(compact: compact)
        case .retouch:
            RetouchPanel(chip: $retouchChip, previewBrush: { previewingBrush = $0 })
        case .adjust:
            AdjustToolPanel(choice: $adjustChoice)
        }
    }

    // MARK: The side bar

    static let sidebarWidth: CGFloat = 300

    private var sidebar: some View {
        NavigationStack {
            SourcesSidebar(tab: $sidebarTab)
        }
        .barsNeverMinimize()
        .frame(width: Self.sidebarWidth)
        .background(Color(.secondarySystemBackground).ignoresSafeArea())
        .overlay(alignment: rtl ? .leading : .trailing) {
            Rectangle().fill(Color.white.opacity(0.12)).frame(width: 1).ignoresSafeArea()
        }
    }

    // MARK: Keys and scrubbing

    @ViewBuilder
    private var keys: some View {
        switch model.mode {
        case .viewing: EmptyView()
        case .retouching: RetouchKeys()
        case .adjusting: AdjustKeys()
        }
    }

    /// A rail scrubbed: its loupe names the frame, so the labels go; on
    /// Retouch's Source rail, the source shows while it is, and the eye
    /// goes off after only if the scrub turned it on, on the same render.
    private func scrubbed(_ value: Bool) {
        if value {
            guard scrub == nil else { return }
            var peeked: String?
            if model.retouching, !model.paint.peeking, let id = model.paint.renderID {
                model.paint.setPeeking(true)
                peeked = id
            }
            workspaceLog.debug("scrub: none → scrubbing, source shown \(peeked == nil ? "no" : "yes", privacy: .public)")
            scrub = RailScrub(peeked: peeked)
        } else if let ended = scrub {
            if let id = ended.peeked, model.retouching, model.paint.renderID == id, model.paint.peeking {
                model.paint.setPeeking(false)
            }
            workspaceLog.debug("scrub: scrubbing → none")
            scrub = nil
        }
    }

    /// A vertical fold across the bar and tray (iOS 27.1), measured from
    /// where they start: past the side bar and the inner camera.
    private var fold: FoldSplit? {
        guard let fold = reserved.verticalFold(minGutter: 0) else { return nil }
        let start = (sidebarOn ? Self.sidebarWidth : 0) + occluded.leading
        let end = reserved.size.width - occluded.trailing - (shape.short ? shape.columnWidth + Kit.gap : 0)
        let leading = fold.leading - start - 8
        let gutter = fold.gutter + 16
        let trailing = end - start - leading - gutter
        guard leading > 0, trailing > 0 else { return nil }
        return FoldSplit(leading: leading, gutter: gutter, trailing: trailing)
    }

    /// The bar splits at a fold where Back and the name fit before it and
    /// the buttons after it.
    private var barFold: FoldSplit? {
        guard let fold, fold.leading >= 160, fold.trailing >= 230 else { return nil }
        return fold
    }

    /// The tray and the notices on the wider side of a fold, if it holds
    /// them.
    private var traySide: (width: CGFloat, alignment: Alignment)? {
        guard let fold, max(fold.leading, fold.trailing) >= 300 else { return nil }
        return fold.trailing > fold.leading ? (fold.trailing, .trailing) : (fold.leading, .leading)
    }

    /// How far the controls move in from each edge to clear the inner
    /// camera (iOS 27.1).
    private var occluded: EdgeInsets {
        let depth = reserved.occludedInsets(within: 64)
        return EdgeInsets(
            top: max(depth.top - 8, 0), leading: max(depth.leading - 12, 0),
            bottom: max(depth.bottom - 8, 0), trailing: max(depth.trailing - 12, 0))
    }
}

private let workspaceLog = AppLog(category: "workspace")

/// A rail's scrub, while it lasts: the render whose source it showed in
/// Retouch, if it turned the eye on.
///
/// Lifecycle: none, or scrubbing. Held in `WorkspaceView.scrub`; changed
/// only by `scrubbed`, from the rails' `RailScrubbing`.
///
///     none ──a rail scrubbed──▶ scrubbing ──let go──▶ none
private struct RailScrub: Equatable {
    var peeked: String?
}

/// Over the top of Retouch's photo: the canvas opening, Sharpest Frame's
/// hint, the source shown, the depth map with its way back, or Only Pencil
/// paints with its way off.
private struct RetouchTags: View {
    @Environment(AppModel.self) private var model

    private var paint: PaintModel { model.paint }

    var body: some View {
        HStack {
            if case .opening? = paint.canvasState {
                PhotoLabel(text: .app(RetouchPanel.openingLabel)).allowsHitTesting(false)
            } else if paint.touch == .picksFrame {
                PhotoLabel(text: .app(RetouchPanel.pickHint)).allowsHitTesting(false)
            } else if paint.peeking {
                PhotoLabel(text: .app(peekLabel)).allowsHitTesting(false)
            } else if paint.showsDepthMap {
                DepthMapLabel(
                    text: model.depthMapLabel(lit: paint.shownLitMap?.file),
                    help: LocalizedStringResource(
                        "Back to the painted result", comment: "Pointer tooltip of the Depth Map label at the top of the photo in Retouch."),
                    close: { paint.toggleDepthMap() })
            } else if OnlyPencilToggle.offered, paint.onlyPencilPaints {
                pencilOnly
            }
            Spacer().allowsHitTesting(false)
        }
    }

    private var pencilOnly: some View {
        Button {
            withAnimation(.snappy) { paint.onlyPencilPaints = false }
        } label: {
            HStack(spacing: 5) {
                Image(systemName: "applepencil")
                    .font(.caption2.weight(.semibold))
                Text("Pencil Only", comment: "Label over Retouch's photo on iPad when Only Pencil paints is on; a tap lets a finger paint too.")
                Image(systemName: "xmark")
                    .font(.caption2.weight(.bold))
                    .foregroundStyle(.secondary)
            }
            .font(.caption.weight(.semibold))
            .lineLimit(1)
            .padding(.horizontal, 10)
            .padding(.vertical, 6)
            .hudPill()
            .padding(10)
            .contentShape(Rectangle())
            .padding(-10)
        }
        .buttonStyle(KitPress())
        .accessibilityLabel(LocalizedStringResource(
            "Only Pencil paints",
            comment: "VoiceOver label of the Pencil Only label in Retouch on iPad."))
        .accessibilityHint(LocalizedStringResource(
            "Tap to also paint with a finger",
            comment: "VoiceOver hint of the Pencil Only label in Retouch on iPad."))
        .help(LocalizedStringResource(
            "Only Apple Pencil paints; tap to also paint with a finger",
            comment: "Pointer tooltip of the Pencil Only label in Retouch on iPad."))
    }

    /// What shows in place of the render.
    private var peekLabel: LocalizedStringResource {
        let source = paint.label(of: paint.selection, renders: model.history.renders).string
        return LocalizedStringResource(
            "Source · \(source)",
            comment: "Label over the picture in paint mode while the source is shown. The placeholder is the source, such as 'Frame 23', '#3' or 'Original'.")
    }
}

/// The workspace's sheets: the All Frames sheet in a narrow window (a wide
/// one turns `Panel.sources` into its side bar), Export, New Batch, Render
/// Info (a sheet in a wide window, pushed onto the sources' renders in a
/// narrow one) and Revert's question.
private struct WorkspacePresentations: ViewModifier {
    @Environment(AppModel.self) private var model
    let shape: WindowShape
    @Binding var sidebarShown: Bool
    @Binding var sidebarTab: SourcesTab

    private var sheetUp: Bool { !shape.wide && model.panel.isSheet }

    func body(content: Content) -> some View {
        content
            // In a wide window the sources are the side bar.
            .onChange(of: model.panel, initial: true) { _, panel in
                guard shape.wide, case .sources(let tab, _) = panel else { return }
                sidebarTab = tab
                sidebarShown = true
                model.closeSheet()
            }
            .onChange(of: shape.wide) { _, wide in
                guard wide, case .sources(let tab, _) = model.panel else { return }
                sidebarTab = tab
                sidebarShown = true
                model.closeSheet()
            }
            // Render Info in a narrow window is pushed onto the renders.
            .onChange(of: model.renderInfo) { _, id in
                guard !shape.wide, id != nil, model.viewing else { return }
                if case .sources(.renders, _) = model.panel { return }
                model.showSources(.renders, at: model.panel.height ?? .low)
            }
            .onChange(of: model.panel) { _, panel in
                if !shape.wide, let id = model.renderInfo, !(panel.isSheet) { model.dismiss(.renderInfo(id)) }
            }
            // Frames picked in Files that ask or copy: the frames, with the
            // question there.
            .onChange(of: model.adding.showsSheet, initial: true) { _, shows in
                guard shows else { return }
                if shape.wide {
                    sidebarTab = .frames
                    sidebarShown = true
                } else if case .sources(.frames, _) = model.panel {
                    return
                } else {
                    model.showSources(.frames, at: .tall)
                }
            }
            .onChange(of: model.framesRequest) {
                if shape.wide {
                    sidebarTab = .frames
                    sidebarShown = true
                }
            }
            .sheet(isPresented: Binding(
                get: { sheetUp },
                set: { if !$0 { model.closeSheet() } })
            ) {
                SourcesSheet()
                    .errorAlert()
            }
            // Never over the sources' sheet: Export closes it first.
            .sheet(isPresented: Binding(
                get: { model.showExport && !sheetUp },
                set: { if !$0 { model.dismiss(.export) } })
            ) {
                if let result = model.result {
                    ExportSheet(result: result.stack, renderID: result.renderID)
                        .preferredColorScheme(.dark)
                        .errorAlert()
                }
            }
            .sheet(item: Binding(
                get: { sheetUp ? nil : model.batchFolder },
                set: { if $0 == nil, let folder = model.batchFolder { model.dismiss(.batch(folder)) } })
            ) { folder in
                BatchSheet(folder: folder.path)
                    .errorAlert()
            }
            .sheet(isPresented: model.showsRenderInfo(shape.wide)) {
                RenderInfoSheet()
                    .preferredColorScheme(.dark)
                    .errorAlert()
            }
            // Revert to #n, when it would lose unstacked changes.
            .revertDialog(Binding(
                get: { model.revertAsked },
                set: { if $0 == nil, let asked = model.revertAsked { model.dismiss(.revert(asked)) } }))
    }
}

/// All Frames in a narrow window: the stack's sources (`SourcesSidebar`)
/// with Close, Add and the list's commands; Render Info and the Add Frames
/// questions push onto it. Low, the photo above stays in use.
private struct SourcesSheet: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        NavigationStack {
            SourcesSidebar(tab: tab)
        }
        .environment(\.phoneLayout, true)
        .barsNeverMinimize()
        .presentationDetents([.medium, .large], selection: detent)
        .presentationDragIndicator(.visible)
        .presentationBackgroundInteraction(.enabled(upThrough: .medium))
        .preferredColorScheme(.dark)
        // Frames picked in Files wait on the sheet's answer or copy.
        .interactiveDismissDisabled(model.adding.showsSheet)
        // Solid: a low sheet's glass over the dark backdrop turns its lists
        // muddy gray.
        .presentationBackground(Color(.systemGroupedBackground))
    }

    private var tab: Binding<SourcesTab> {
        Binding(
            get: { if case .sources(let tab, _) = model.panel { tab } else { .frames } },
            set: { model.showSources($0, at: model.panel.height ?? .low) })
    }

    private var detent: Binding<PresentationDetent> {
        Binding(
            get: { model.panel.height == .tall ? .large : .medium },
            set: { model.setPanel(model.panel.at($0 == .large ? .tall : .low)) })
    }
}
