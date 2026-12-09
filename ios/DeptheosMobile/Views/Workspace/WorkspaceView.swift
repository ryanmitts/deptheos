import SwiftUI
@preconcurrency import DeptheosEngine

/// What the workspace's chrome covers of the photo past the safe area: the
/// bottom dock, active sheet, or floating brush bar (`below`), and any
/// trailing inspector column or landscape rail (`extra`). The photo reads it
/// only through `TiledZoomView.updateChrome`, never as a frame of its own
/// (ADR-169).
struct ChromeDepths: Equatable {
    /// Height over the bottom of the safe area.
    var below: CGFloat = 0
    var extra = UIEdgeInsets.zero
    /// A tap hid every control: the photo fits the whole screen.
    var hidden = false
}

/// The window's shape, which places tools and Sources: resizable native sheets
/// upright on phones/narrow windows, a trailing inspector column on wide
/// windows (`wide`) and sideways phones (`short`), and a leading side bar for
/// Sources on wide windows.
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

/// The single active resizable bottom sheet on portrait phones and narrow
/// windows, so switching between Stack and Sources transitions in place with
/// one UIKit presentation.
///
/// Lifecycle: none, sources, stack or adjust. Derived from `AppModel.panel`,
/// `AppModel.tab` and `WindowShape`; dismissed through `closeSources` or
/// `selectTab(nil)`.
///
///     none ──Sources──▶ sources ──Close, swipe down──▶ none
///     none ──Stack──▶ stack ──Close, swipe down──▶ none
///     stack ──"N frames ›"──▶ sources ──Close──▶ stack
///     none ──Adjust──▶ adjust ──Done, swipe down──▶ none
enum PortraitSheet: Equatable {
    case sources
    case stack
    case adjust
}

/// The workspace on one stack (ADR-178): a full-bleed photo under a native
/// transparent `NavigationStack` toolbar (automatically adapting to iPhone
/// Duo's vertical bar), symmetrical Liquid Glass Viewing Stage chrome at the
/// foot (centered Focus Rail over `[Sources] [Stack · Retouch · Adjust] [View]`),
/// and tool-specific chrome that hides the outer bottom bar while active.
struct WorkspaceView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.accessibilityVoiceOverEnabled) private var voiceOver
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.layoutDirection) private var layoutDirection
    @State private var shape: WindowShape
    @State private var safeArea = EdgeInsets()
    /// The navigation bar's foot from the top of the screen: the photo
    /// runs under the bar and can't read it.
    @State private var barBottom: CGFloat = 0
    @State private var trayDepth: CGFloat = 0
    /// Detents for the resizable native portrait sheets.
    @State private var sourcesDetent: PresentationDetent = .medium
    @State private var stackDetent: PresentationDetent = Automation.flag("StackSettings")
        ? .large : StackPanel.compactDetent
    @State private var adjustDetent: PresentationDetent = Self.adjustCompactDetent
    /// The fold and inner camera where they cross the controls (iOS 27.1).
    @State private var reserved = ReservedAreas()
    /// Edge where iPhone Duo places the system vertical bar (iOS 27.1).
    @State private var verticalBarEdge: HorizontalEdge?
    /// In a wide window.
    @State private var sidebarShown = true
    /// By id.
    @State private var renaming: String?
    @State private var name = ""
    @State private var previewingBrush = false
    @State private var adjustChoice = AdjustChoice()
    @AppStorage("adjustHistogramShown") private var histogramShown = false
    /// A rail being scrubbed: its loupe names the frame.
    @State private var scrub: RailScrub?

    static let adjustCompactDetent: PresentationDetent = .fraction(0.42)
    static let sidebarWidth: CGFloat = 300
    /// Trailing vertical icon rail width on a sideways phone.
    private static let railWidth: CGFloat = Kit.control + Kit.gap
    /// How far Crop's photo stays in from each side.
    private static let cropMargin: CGFloat = 24
    private static let space = "workspace"

    /// Built for a window `size`, so it doesn't slide in with the wrong
    /// shape.
    init(size: CGSize) {
        _shape = State(initialValue: WindowShape(size: size))
    }

    private var motion: Animation? { reduceMotion ? nil : .snappy(duration: 0.28) }
    private var hidden: Bool { model.panel.hidesControls }
    private var rtl: Bool { layoutDirection == .rightToLeft }
    /// Leading 300 pt Sources side bar on wide windows while viewing.
    private var sidebarOn: Bool { shape.wide && sidebarShown && model.viewing && !hidden }
    /// Sources list in a trailing column beside the photo on a sideways phone.
    private var pageBesidePhoto: Bool { model.panel.showsSources && shape.short && !hidden }
    /// Whether portrait resizable sheets are used (portrait phone / narrow iPad).
    private var usesPortraitSheets: Bool { !shape.wide && !shape.short }

    /// The active resizable bottom sheet on portrait phones / narrow windows.
    private var portraitSheet: PortraitSheet? {
        guard usesPortraitSheets, !hidden else { return nil }
        if model.panel.showsSources { return .sources }
        switch model.tab {
        case .stack: return .stack
        case .adjust: return .adjust
        case .retouch, nil: return nil
        }
    }

    /// Trailing non-modal inspector column for Stack or Adjust on wide windows
    /// (iPad / Duo inner) and landscape phones.
    private var inspectorColumn: Bool {
        guard !hidden, !pageBesidePhoto, (shape.wide || shape.short) else { return false }
        return model.tab == .stack || model.tab == .adjust
    }

    private var inspectorWidth: CGFloat {
        shape.wide ? Kit.inspectorWidth : shape.columnWidth
    }

    var body: some View {
        HStack(spacing: 0) {
            if sidebarOn {
                sidebar
                    .transition(.move(edge: .leading))
            }
            NavigationStack {
                stage
                    .modifier(WorkspaceToolbar(
                        wide: shape.wide,
                        sidebarButton: shape.wide && model.viewing ? stackButton : nil,
                        hidden: hidden,
                        rename: rename,
                        toast: say,
                        histogramShown: $histogramShown))
                    .modifier(VerticalBarEdgeReader { edge in
                        if edge != verticalBarEdge {
                            workspaceLog.debug("vertical bar edge: \(String(describing: edge), privacy: .public)")
                            verticalBarEdge = edge
                        }
                    })
            }
        }
        .animation(motion, value: sidebarOn)
        // A typed value's keyboard covers the sheet: nothing moves.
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
        .onPreferenceChange(RailScrubbing.self) { value in
            withAnimation(.easeOut(duration: 0.15)) { scrubbed(value) }
        }
        // VoiceOver needs the controls to find.
        .onChange(of: voiceOver, initial: true) { _, on in
            if on { model.showControls() }
        }
        .background { keys }
        .modifier(WorkspacePresentations(
            shape: shape,
            portraitSheet: portraitSheet,
            sidebarShown: $sidebarShown,
            sourcesDetent: $sourcesDetent,
            stackDetent: $stackDetent,
            adjustDetent: $adjustDetent,
            adjustChoice: $adjustChoice,
            histogramShown: histogramShown,
            rename: rename))
        .renameStackAlert($renaming, name: $name)
        // Each change is kept, and Edited follows it.
        .onChange(of: model.settings) {
            model.settingsChanged()
        }
        .workspaceAutomation(model)
    }

    /// The photo full bleed under the transparent native navigation bar, with
    /// chrome overlaid inside the navigation bar's safe area.
    private var stage: some View {
        ZStack {
            Color.viewer.ignoresSafeArea()
            // Never animate `photo` on `model.tab` so switching between Viewing,
            // Retouch and Adjust never crossfades two opaque photos over dark gray.
            photo
                .ignoresSafeArea(.container, edges: .all)
            Color.clear
                .overlay {
                    chrome
                        .animation(motion, value: model.tab)
                        .animation(motion, value: model.panel)
                        .animation(motion, value: shape.short)
                }
                .measure("workspace bar", for: CGFloat.self) { $0.safeAreaInsets.top.rounded() } action: {
                    barBottom = $0
                }
                .coordinateSpace(.named(Self.space))
                .background {
                    Color.clear
                        .measure("workspace safe area", for: EdgeInsets.self) { [space = Self.space, rtl] in
                            Self.readSafeArea($0, space: space, rtl: rtl)
                        } action: { safeArea = $0 }
                        .ignoresSafeArea(.container, edges: .all)
                }
        }
    }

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
            ViewerView(chrome: depths, barBottom: barBottom, phone: !shape.wide, sidebarShown: sidebarOn)
        case .retouching:
            RetouchPhoto(
                below: depths.below, extraChromeInsets: depths.extra, previewingBrush: previewingBrush,
                chrome: edges, labelInsets: safeArea, showsLabels: scrub == nil)
                .scrollEdgeEffectHidden(true, for: .all)
                .environment(\.automationLoupe, Automation.flag("RailLoupe"))
        case .adjusting:
            AdjustPhoto(chrome: depths)
                .scrollEdgeEffectHidden(true, for: .all)
        }
    }

    /// Chrome insets past UIKit's safe area (which already includes the native
    /// navigation bar and any iPhone Duo vertical bar): the bottom dock,
    /// floating Retouch bar, active portrait sheet detent, or trailing column.
    private var depths: ChromeDepths {
        guard !hidden else { return ChromeDepths(hidden: true) }
        if pageBesidePhoto {
            let column = shape.columnWidth + occluded.trailing
            return ChromeDepths(extra: UIEdgeInsets(
                top: 0, left: rtl ? column : 0, bottom: 0, right: rtl ? 0 : column))
        }
        let margin: CGFloat = cropping ? Self.cropMargin : 0
        // The column's own inset from the edge and a gap before the photo.
        let trailing: CGFloat = if inspectorColumn {
            inspectorWidth + Kit.pad + Kit.gap + occluded.trailing + margin
        } else if shape.short && model.tab == nil {
            Self.railWidth + occluded.trailing + margin
        } else {
            margin
        }
        // Export's sheet opens at half height: the photo fits above it.
        let exportBelow: CGFloat = usesPortraitSheets && model.showExport
            ? (shape.size.height * 0.48).rounded() : 0
        let sheetBelow: CGFloat = switch portraitSheet {
        case .stack: 260
        case .adjust: (shape.size.height * 0.42).rounded()
        case .sources: (shape.size.height * 0.48).rounded()
        case nil: inspectorColumn ? 0 : trayDepth
        }
        let below = max(sheetBelow, exportBelow)
        let extra = UIEdgeInsets(
            top: margin, left: rtl ? trailing : margin, bottom: 0, right: rtl ? margin : trailing)
        return ChromeDepths(below: below, extra: extra)
    }

    /// Crop is open in Adjust.
    private var cropping: Bool { model.adjusting && model.adjustView?.tool.isCrop == true }

    /// The safe area with the chrome over it, for the labels and Split's
    /// divider.
    private var edges: UIEdgeInsets {
        let extra = depths.extra
        return UIEdgeInsets(
            top: safeArea.top + extra.top, left: (rtl ? safeArea.trailing : safeArea.leading) + extra.left,
            bottom: safeArea.bottom + depths.below,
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

    /// The workspace's controls, or the landscape Sources column beside the
    /// photo. Upright, Sources/Stack/Adjust present as resizable native sheets.
    @ViewBuilder
    private var chrome: some View {
        if !hidden {
            ZStack(alignment: .top) {
                if !pageBesidePhoto {
                    controls
                        .transition(.opacity)
                }
                if pageBesidePhoto {
                    landscapeSources
                        .transition(.move(edge: .trailing))
                }
            }
            .transition(.opacity)
        }
    }

    private var controls: some View {
        ZStack(alignment: .top) {
            VStack(spacing: 0) {
                tags
                Spacer(minLength: 0)
                VStack(spacing: 0) {
                    notices
                        .padding(.horizontal, 16)
                        .padding(.bottom, Kit.gap)
                    if showsBottomDock {
                        bottomChrome
                            .measure("workspace tray", for: CGFloat.self) { $0.size.height } action: {
                                trayDepth = $0 + Kit.gap
                            }
                    }
                }
                // One side of a fold, the wider.
                .frame(width: traySide?.width)
                .frame(maxWidth: .infinity, alignment: traySide?.alignment ?? .center)
            }
            .padding(.top, occluded.top)
            .padding(.leading, occluded.leading)
            .padding(.trailing, occluded.trailing)
            .onChange(of: showsBottomDock, initial: true) { _, shown in
                if !shown { trayDepth = 0 }
            }

            if inspectorColumn {
                HStack(spacing: 0) {
                    Spacer(minLength: 0)
                    trailingInspector
                }
                .padding(.top, Kit.gap + occluded.top)
                .padding(.bottom, Kit.gap + occluded.bottom)
                .padding(.trailing, Kit.pad + occluded.trailing)
                .transition(.move(edge: .trailing).combined(with: .opacity))
            } else if shape.short && model.tab == nil {
                HStack(alignment: .center, spacing: 0) {
                    Spacer(minLength: 0)
                    landscapeRail
                }
                .padding(.vertical, Kit.gap)
                .padding(.trailing, Kit.gap + occluded.trailing)
                .transition(.move(edge: .trailing).combined(with: .opacity))
            }
        }
    }

    /// Bottom floating chrome shows in the Viewing Stage (centered rail +
    /// dock) and in Retouch (floating Liquid Glass brush bar). Stack and
    /// Adjust hide the outer bottom bar completely.
    private var showsBottomDock: Bool {
        model.tab == nil || model.tab == .retouch
    }

    /// Over the photo's top under the native navigation bar: Retouch's status
    /// tags (and Undo/Redo on phones) and Adjust's floating Histogram & Before
    /// on portrait phones.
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
            if !inspectorColumn {
                HStack(alignment: .top) {
                    let tool = model.adjustView?.tool ?? .sliders
                    if histogramShown, !tool.isCrop, model.adjustView?.before != true,
                       let histogram = model.adjust.histogram {
                        AdjustHistogramView(histogram: histogram)
                            .frame(width: 132, height: 48)
                    }
                    Spacer(minLength: 0)
                    if !cropping {
                        AdjustBeforeButton()
                            .disabled(model.adjust.status?.phase != .ready)
                    }
                }
                .padding(.horizontal, 16)
                .padding(.top, Kit.gap)
            }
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
            notice
        }
    }

    /// The notice, which a tap hides.
    @ViewBuilder
    private var notice: some View {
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

    /// A short line over the photo, said by VoiceOver.
    private func say(_ text: LocalizedStringResource) {
        model.showBriefNotice(.app(text))
        if voiceOver {
            AccessibilityNotification.Announcement(String(localized: text)).post()
        }
    }

    /// Rename Stack…, from the bar's More or the Sources title.
    private func rename() {
        name = model.stackName ?? ""
        renaming = model.stackID
    }

    // MARK: Bottom chrome (Viewing Stage & Retouch)

    @ViewBuilder
    private var bottomChrome: some View {
        VStack(spacing: 10) {
            if model.tab == .retouch {
                RetouchPanel(
                    wide: shape.wide,
                    previewBrush: { previewingBrush = $0 },
                    onClose: { model.selectTab(nil) })
                    .transition(.move(edge: .bottom).combined(with: .opacity))
            } else if model.tab == nil {
                ViewerRailRow()
                    .transition(.opacity)
                if !shape.short {
                    viewingDock
                        .transition(.move(edge: .bottom).combined(with: .opacity))
                }
            }
        }
        .padding(.horizontal, Kit.pad)
        .padding(.trailing, shape.short && model.tab == nil ? Self.railWidth : 0)
        .padding(.bottom, 6 + occluded.bottom)
        .frame(maxWidth: .infinity)
    }

    /// Symmetrical Viewing Stage bottom action bar:
    /// `[ Sources (○) ]   [ Stack · Retouch · Adjust ]   [ View (○) ]`
    private var viewingDock: some View {
        GlassEffectContainer(spacing: 10) {
            HStack(spacing: 10) {
                SourcesDockButton(button: stackButton)
                toolActionPill
                ViewMenuButton()
            }
        }
        .dynamicTypeSize(...DynamicTypeSize.accessibility1)
    }

    /// Center grouped Liquid Glass action pill (`Stack · Retouch · Adjust`).
    private var toolActionPill: some View {
        ViewThatFits(in: .horizontal) {
            toolActionRow(iconsOnly: false)
            toolActionRow(iconsOnly: true)
        }
        .kitGlassCapsule(interactive: true)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("workspace-tabs")
    }

    private func toolActionRow(iconsOnly: Bool) -> some View {
        HStack(spacing: 2) {
            ForEach(WorkspaceTab.allCases, id: \.self) { tab in
                let enabled = model.tabEnabled(tab)
                Button {
                    if enabled {
                        model.selectTab(tab)
                    } else if let why = model.whyTabOff(tab), case .app(let text) = why {
                        say(text)
                    }
                } label: {
                    HStack(spacing: 5) {
                        Image(systemName: tab.symbol)
                            .font(iconsOnly ? .body.weight(.medium) : .footnote.weight(.semibold))
                        if !iconsOnly {
                            Text(tab.label)
                                .font(Kit.strong)
                                .lineLimit(1)
                        }
                    }
                    .foregroundStyle(.primary)
                    .padding(.horizontal, iconsOnly ? 12 : 13)
                    .frame(minHeight: Kit.control)
                    .contentShape(Capsule())
                }
                .buttonStyle(.plain)
                .opacity(enabled ? 1 : 0.38)
                .accessibilityLabel(Text(tab.label))
                .help(Text(tab.label))
            }
        }
        .padding(.horizontal, 4)
    }

    /// Trailing vertical Liquid Glass rail on a sideways phone in the Viewing
    /// Stage: Sources, vertical tool actions, and View menu.
    private var landscapeRail: some View {
        GlassEffectContainer(spacing: Kit.gap) {
            VStack(spacing: Kit.gap) {
                SourcesDockButton(button: stackButton)
                VStack(spacing: 2) {
                    ForEach(WorkspaceTab.allCases, id: \.self) { tab in
                        let enabled = model.tabEnabled(tab)
                        Button {
                            if enabled {
                                model.selectTab(tab)
                            } else if let why = model.whyTabOff(tab), case .app(let text) = why {
                                say(text)
                            }
                        } label: {
                            Image(systemName: tab.symbol)
                                .font(.body.weight(.medium))
                                .foregroundStyle(.primary)
                                .frame(width: Kit.control, height: Kit.control - 4)
                                .contentShape(Capsule())
                        }
                        .buttonStyle(.plain)
                        .opacity(enabled ? 1 : 0.38)
                        .accessibilityLabel(Text(tab.label))
                        .help(Text(tab.label))
                    }
                }
                .padding(.vertical, 4)
                .kitGlassCapsule(interactive: true)
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("workspace-tabs")
                ViewMenuButton()
            }
        }
    }

    // MARK: Trailing inspector column (Wide iPad & Landscape phone)

    @ViewBuilder
    private var trailingInspector: some View {
        Group {
            switch model.tab {
            case .stack:
                StackPanel(
                    host: .inspector(compact: shape.short, sidebar: shape.wide ? $sidebarShown : nil),
                    onClose: { model.selectTab(nil) })
            case .adjust:
                AdjustToolPanel(
                    choice: $adjustChoice,
                    inInspector: true,
                    histogramShown: histogramShown,
                    onClose: { model.selectTab(nil) })
            case .retouch, nil:
                EmptyView()
            }
        }
        .frame(width: inspectorWidth)
        .frame(maxHeight: .infinity, alignment: .top)
        .kitPanel()
    }

    // MARK: The Sources button

    /// Selected while the wide-window side bar or Sources presentation is open.
    private var stackButton: StackButton {
        StackButton(selected: sidebarOn || portraitSheet == .sources || pageBesidePhoto) {
            if sidebarOn {
                sidebarShown = false
            } else if shape.wide {
                sidebarShown = true
                model.showStackList()
            } else {
                model.showStackList()
            }
        }
    }

    // MARK: The leading side bar (Wide iPad / Duo inner)

    private var sidebar: some View {
        NavigationStack {
            SourcesSidebar()
        }
        .barsNeverMinimize()
        .frame(width: Self.sidebarWidth)
        .background(Color(.secondarySystemBackground).ignoresSafeArea())
        .overlay(alignment: rtl ? .leading : .trailing) {
            Rectangle().fill(Color.white.opacity(0.12)).frame(width: 1).ignoresSafeArea()
        }
    }

    // MARK: Landscape Sources column

    /// On a phone on its side: a full-height column beside the photo with
    /// the list's own bar. Render Info and Files' questions push inside it.
    private var landscapeSources: some View {
        HStack(spacing: 0) {
            Spacer(minLength: 0)
            NavigationStack {
                SourcesSidebar(host: .column, place: pagePlace, rename: rename)
            }
            .barsNeverMinimize()
            .frame(width: shape.columnWidth + occluded.trailing)
            .background(Color(.secondarySystemBackground).ignoresSafeArea())
            .overlay(alignment: rtl ? .trailing : .leading) {
                Rectangle().fill(Color.white.opacity(0.12)).frame(width: 1).ignoresSafeArea()
            }
        }
        .overlay(alignment: .bottom) {
            notice
                .padding(.horizontal, 16)
                .padding(.trailing, shape.columnWidth)
                .padding(.bottom, Kit.gap)
        }
    }

    /// Where the Sources list opens, kept in `Panel.sources`.
    private var pagePlace: SourcesPlace {
        if case .sources(let place) = model.panel { place } else { .top }
    }

    // MARK: Keys and scrubbing

    @ViewBuilder
    private var keys: some View {
        switch model.mode {
        case .viewing:
            // Esc closes Sources (sheet or column), or closes the Stack tool.
            if model.panel.showsSources {
                Button("") { model.pageBack() }
                    .keyboardShortcut(.escape, modifiers: [])
            } else if model.tab == .stack {
                Button("") { model.selectTab(nil) }
                    .keyboardShortcut(.escape, modifiers: [])
            }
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

    /// A vertical fold across the bottom chrome (iOS 27.1), measured from
    /// where the stage starts.
    private var fold: FoldSplit? {
        guard let fold = reserved.verticalFold(minGutter: 0) else { return nil }
        let start = (sidebarOn ? Self.sidebarWidth : 0) + occluded.leading
        let end = reserved.size.width - occluded.trailing - (inspectorColumn ? inspectorWidth + Kit.gap : 0)
        let leading = fold.leading - start - 8
        let gutter = fold.gutter + 16
        let trailing = end - start - leading - gutter
        guard leading > 0, trailing > 0 else { return nil }
        return FoldSplit(leading: leading, gutter: gutter, trailing: trailing)
    }

    /// The bottom dock and notices on the wider side of a fold, if it holds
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
            .kitGlassCapsule(interactive: true)
            .padding(10)
            .contentShape(Rectangle())
            .padding(-10)
        }
        .buttonStyle(.plain)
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

/// The workspace's presentations: unified resizable portrait sheet (Sources,
/// Stack, or Adjust), Export, New Batch, Render Info, and Revert confirmation.
private struct WorkspacePresentations: ViewModifier {
    @Environment(AppModel.self) private var model
    let shape: WindowShape
    let portraitSheet: PortraitSheet?
    @Binding var sidebarShown: Bool
    @Binding var sourcesDetent: PresentationDetent
    @Binding var stackDetent: PresentationDetent
    @Binding var adjustDetent: PresentationDetent
    @Binding var adjustChoice: AdjustChoice
    let histogramShown: Bool
    let rename: () -> Void
    /// Kept while the sheet slides away.
    @State private var shownSheet = PortraitSheet.sources

    private var sourcesPlace: SourcesPlace {
        if case .sources(let place) = model.panel { place } else { .top }
    }

    private var activeSheet: PortraitSheet {
        portraitSheet ?? shownSheet
    }

    private var detents: Set<PresentationDetent> {
        switch activeSheet {
        case .sources: [.medium, .large]
        case .stack: [StackPanel.compactDetent, .large]
        case .adjust: [WorkspaceView.adjustCompactDetent, .large]
        }
    }

    private var interactiveUpThrough: PresentationDetent {
        switch activeSheet {
        case .sources: .medium
        case .stack: StackPanel.compactDetent
        case .adjust: WorkspaceView.adjustCompactDetent
        }
    }

    private var currentDetent: Binding<PresentationDetent> {
        switch activeSheet {
        case .sources: $sourcesDetent
        case .stack: $stackDetent
        case .adjust: $adjustDetent
        }
    }

    private var dismissDisabled: Bool {
        switch activeSheet {
        case .sources: model.sourcesHeld
        case .stack: model.stacking != nil || model.batchRun != nil
        case .adjust: false
        }
    }

    func body(content: Content) -> some View {
        content
            .onChange(of: portraitSheet, initial: true) { _, sheet in
                if let sheet { shownSheet = sheet }
            }
            // In a wide window the list is the side bar.
            .onChange(of: model.panel, initial: true) { _, panel in
                if shape.wide, case .sources(let place) = panel {
                    toSidebar(place)
                } else if case .sources = panel {
                    sourcesDetent = (model.adding.showsSheet || model.renderInfo != nil) ? .large : .medium
                }
            }
            .onChange(of: shape.wide) { _, wide in
                guard wide, case .sources(let place) = model.panel else { return }
                toSidebar(place)
            }
            // Render Info in a narrow window is pushed inside Sources.
            .onChange(of: model.renderInfo) { _, id in
                guard !shape.wide, id != nil, model.viewing else { return }
                sourcesDetent = .large
                if !model.panel.showsSources { model.showSources(.top) }
            }
            .onChange(of: model.panel) { _, panel in
                if !shape.wide, let id = model.renderInfo, !panel.showsSources { model.dismiss(.renderInfo(id)) }
            }
            // Frames picked in Files that ask or copy: open Sources at frames
            // at full height so the question has room.
            .onChange(of: model.adding.showsSheet, initial: true) { _, shows in
                guard shows else { return }
                if shape.wide {
                    sidebarShown = true
                } else {
                    sourcesDetent = .large
                    if !model.panel.showsSources { model.showSources(.frames) }
                }
            }
            .onChange(of: model.framesRequest) {
                if shape.wide { sidebarShown = true }
            }
            // Unified resizable native bottom sheet upright on phones and narrow windows.
            .sheet(isPresented: Binding(
                get: { portraitSheet != nil },
                set: { shown in
                    guard !shown else { return }
                    if model.panel.showsSources { model.closeSources() }
                    if model.tab != nil { model.selectTab(nil) }
                })
            ) {
                sheetContent
                    .presentationDetents(detents, selection: currentDetent)
                    .presentationDragIndicator(.visible)
                    .presentationBackgroundInteraction(.enabled(upThrough: interactiveUpThrough))
                    .preferredColorScheme(.dark)
                    .interactiveDismissDisabled(dismissDisabled)
                    .modifier(ModalSheets(active: true))
                    .errorAlert()
            }
            .modifier(ModalSheets(active: portraitSheet == nil))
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

    @ViewBuilder
    private var sheetContent: some View {
        switch activeSheet {
        case .sources:
            NavigationStack {
                SourcesSidebar(host: .sheet, place: sourcesPlace, rename: rename)
            }
            .barsNeverMinimize()
            .environment(\.onSourcesReveal, SourcesRevealAction {
                if sourcesDetent == .large { sourcesDetent = .medium }
            })
        case .stack:
            StackPanel(host: .sheet(detent: $stackDetent), onClose: { model.selectTab(nil) })
        case .adjust:
            AdjustToolPanel(
                choice: $adjustChoice,
                inInspector: false,
                histogramShown: histogramShown,
                onClose: { model.selectTab(nil) })
        }
    }

    /// The side bar shown, at its frames for `place`.
    private func toSidebar(_ place: SourcesPlace) {
        sidebarShown = true
        model.closeSources(force: true)
        if place == .frames { model.framesRequest += 1 }
    }
}

/// Export and Batch modal sheets: hosted on the workspace when no portrait
/// sheet is up, or over the active portrait sheet so tapping Export from the
/// top bar while Stack or Adjust is open presents cleanly.
private struct ModalSheets: ViewModifier {
    @Environment(AppModel.self) private var model
    let active: Bool

    func body(content: Content) -> some View {
        content
            .sheet(isPresented: Binding(
                get: { active && model.showExport },
                set: { if !$0 { model.dismiss(.export) } })
            ) {
                if let result = model.result {
                    ExportSheet(result: result.stack, renderID: result.renderID)
                        .preferredColorScheme(.dark)
                        .errorAlert()
                }
            }
            .sheet(item: Binding(
                get: { active ? model.batchFolder : nil },
                set: { if $0 == nil, let folder = model.batchFolder { model.dismiss(.batch(folder)) } })
            ) { folder in
                BatchSheet(folder: folder.path)
                    .errorAlert()
            }
    }
}
