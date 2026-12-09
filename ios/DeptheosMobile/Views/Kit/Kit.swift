import SwiftUI

/// The controls over the photo: one size, one fill and one hierarchy for
/// every button, chip, tab and panel. `Color.accentFill` is a screen's one
/// primary action; a selected chip or toggle gets a neutral raised fill.
enum Kit {
    static let gap: CGFloat = 8
    static let pad: CGFloat = 12
    /// A control's height, a round one's side, and every hit target's least.
    static let control: CGFloat = 44
    static let chip: CGFloat = 34
    static let panelRadius: CGFloat = 22
    /// The widest a panel over the photo grows.
    static let panelWidth: CGFloat = 560
    static let value = Font.subheadline.monospacedDigit()
    static let strong = Font.subheadline.weight(.semibold)
    /// A control at rest, selected, its border selected, and the active tab.
    static let fill = Color.white.opacity(0.10)
    static let selected = Color.white.opacity(0.22)
    static let selectedBorder = Color.white.opacity(0.30)
    static let on = Color.accentColor
    /// The one primary action per screen.
    static let cta = Color.accentFill
}

/// Dims and shrinks a little while pressed; no shrinking with Reduce Motion.
struct KitPress: ButtonStyle {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .opacity(configuration.isPressed ? 0.6 : 1)
            .scaleEffect(configuration.isPressed && !reduceMotion ? 0.96 : 1)
            .animation(reduceMotion ? nil : .snappy(duration: 0.12), value: configuration.isPressed)
    }
}

private struct KitPanel: ViewModifier {
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency

    func body(content: Content) -> some View {
        let shape = RoundedRectangle(cornerRadius: Kit.panelRadius, style: .continuous)
        if reduceTransparency {
            content
                .background(Color.hud, in: shape)
                .overlay(shape.strokeBorder(Color.hudBorder, lineWidth: 1))
        } else {
            content.glassEffect(.regular, in: shape)
        }
    }
}

extension View {
    /// A panel over the photo: glass, or the solid HUD with Reduce
    /// Transparency.
    func kitPanel() -> some View { modifier(KitPanel()) }

    /// A trailing fade, for a row of chips that scrolls sideways.
    func kitScrollFade() -> some View {
        mask {
            HStack(spacing: 0) {
                Color.black
                LinearGradient(colors: [.black, .clear], startPoint: .leading, endPoint: .trailing)
                    .frame(width: 18)
            }
        }
    }
}

/// A round symbol button; `on` gives it the raised fill, or the accent with
/// `accent`.
struct KitIconButton: View {
    let title: UserText
    let symbol: String
    var on = false
    var accent = false
    let action: () -> Void
    @Environment(\.isEnabled) private var enabled

    init(
        _ title: LocalizedStringResource, symbol: String, on: Bool = false, accent: Bool = false,
        action: @escaping () -> Void
    ) {
        self.init(title: .app(title), symbol: symbol, on: on, accent: accent, action: action)
    }

    init(title: UserText, symbol: String, on: Bool = false, accent: Bool = false, action: @escaping () -> Void) {
        self.title = title
        self.symbol = symbol
        self.on = on
        self.accent = accent
        self.action = action
    }

    var body: some View {
        Button(action: action) {
            Image(systemName: symbol)
                .font(.body.weight(.medium))
                .foregroundStyle(on && accent ? Color.white : .primary)
                .frame(width: Kit.control, height: Kit.control)
                .background(on ? (accent ? Kit.on : Kit.selected) : Kit.fill, in: Circle())
                .overlay {
                    if on, !accent { Circle().strokeBorder(Kit.selectedBorder, lineWidth: 1) }
                }
                .contentShape(Circle())
        }
        .buttonStyle(KitPress())
        .opacity(enabled ? 1 : 0.35)
        .accessibilityLabel(Text(title))
        .accessibilityAddTraits(on ? .isSelected : [])
        .accessibilityShowsLargeContentViewer {
            Label { Text(title) } icon: { Image(systemName: symbol) }
        }
    }
}

/// A capsule with words; `prominent` is the screen's one primary action.
struct KitPill: View {
    let title: UserText
    var symbol: String?
    var prominent = false
    let action: () -> Void
    @Environment(\.isEnabled) private var enabled

    init(
        _ title: LocalizedStringResource, symbol: String? = nil, prominent: Bool = false,
        action: @escaping () -> Void
    ) {
        self.title = .app(title)
        self.symbol = symbol
        self.prominent = prominent
        self.action = action
    }

    var body: some View {
        Button(action: action) {
            HStack(spacing: 6) {
                if let symbol { Image(systemName: symbol).font(.footnote.weight(.semibold)) }
                Text(title).font(Kit.strong).lineLimit(1)
            }
            .foregroundStyle(prominent ? Color.white : .primary)
            .padding(.horizontal, 16)
            .frame(height: Kit.control)
            .background(prominent ? Kit.cta : Kit.fill, in: Capsule())
            .contentShape(Capsule())
        }
        .buttonStyle(KitPress())
        .opacity(enabled ? 1 : 0.35)
    }
}

/// One choice in a row of them: a name, its value, and a dot once what it
/// stands for is changed. A 34 pt capsule in a 44 pt tall target.
struct KitChip: View {
    let title: UserText
    var value: String?
    var on = false
    var edited = false
    let action: () -> Void
    @Environment(\.isEnabled) private var enabled

    init(
        _ title: LocalizedStringResource, value: String? = nil, on: Bool = false, edited: Bool = false,
        action: @escaping () -> Void
    ) {
        self.init(title: .app(title), value: value, on: on, edited: edited, action: action)
    }

    /// `title` as the engine words it.
    init(verbatim title: String, value: String? = nil, on: Bool = false, edited: Bool = false, action: @escaping () -> Void) {
        self.init(title: .verbatim(title), value: value, on: on, edited: edited, action: action)
    }

    init(title: UserText, value: String?, on: Bool, edited: Bool, action: @escaping () -> Void) {
        self.title = title
        self.value = value
        self.on = on
        self.edited = edited
        self.action = action
    }

    var body: some View {
        Button(action: action) {
            HStack(spacing: 5) {
                Text(title).font(Kit.strong)
                if let value {
                    Text(verbatim: value).font(Kit.value).foregroundStyle(on ? Color.white.opacity(0.85) : .secondary)
                }
                if edited {
                    Circle().fill(on ? Color.white : Color.edited).frame(width: 5, height: 5)
                }
            }
            .lineLimit(1)
            .foregroundStyle(on ? Color.white : .primary)
            .padding(.horizontal, 12)
            .frame(height: Kit.chip)
            .background(on ? Kit.selected : Kit.fill, in: Capsule())
            .overlay {
                if on { Capsule().strokeBorder(Kit.selectedBorder, lineWidth: 1) }
            }
            .frame(minHeight: Kit.control)
            .contentShape(Rectangle())
        }
        .buttonStyle(KitPress())
        .opacity(enabled ? 1 : 0.35)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(title))
        .accessibilityValue(spokenValue)
        .accessibilityAddTraits(on ? [.isButton, .isSelected] : .isButton)
    }

    private var spokenValue: Text {
        switch (value, edited) {
        case (let value?, true): Text(verbatim: value + ", ") + Text(EditedDot.changed)
        case (let value?, false): Text(verbatim: value)
        case (nil, true): Text(EditedDot.changed)
        case (nil, false): Text(verbatim: "")
        }
    }
}

struct KitTab<ID: Hashable>: Identifiable {
    let id: ID
    let title: UserText
    var symbol: String?
    var enabled = true

    init(_ id: ID, title: LocalizedStringResource, symbol: String? = nil, enabled: Bool = true) {
        self.id = id
        self.title = .app(title)
        self.symbol = symbol
        self.enabled = enabled
    }
}

/// One of a few, the choice sliding between them (or none selected when
/// `selection` is `nil`).
struct KitTabs<ID: Hashable>: View {
    let tabs: [KitTab<ID>]
    @Binding var selection: ID?
    /// Every tab as wide as the next, filling the row.
    var equal = true
    /// Only symbols: the titles are VoiceOver's.
    var iconsOnly = false
    /// A chevron on the chosen tab, whose tap folds or opens a panel.
    var collapsible = false
    var collapsed = false
    /// Where every title doesn't fit, only the chosen tab's shows.
    var compactsToFit = false
    /// A tap on the tab already chosen.
    var onReselect: () -> Void = {}
    /// A tap on a tab that is off, so the screen can say why.
    var onBlocked: (ID) -> Void = { _ in }
    @Namespace private var space
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    init(
        tabs: [KitTab<ID>], selection: Binding<ID?>, equal: Bool = true, iconsOnly: Bool = false,
        collapsible: Bool = false, collapsed: Bool = false, compactsToFit: Bool = false,
        onReselect: @escaping () -> Void = {}, onBlocked: @escaping (ID) -> Void = { _ in }
    ) {
        self.tabs = tabs
        self._selection = selection
        self.equal = equal
        self.iconsOnly = iconsOnly
        self.collapsible = collapsible
        self.collapsed = collapsed
        self.compactsToFit = compactsToFit
        self.onReselect = onReselect
        self.onBlocked = onBlocked
    }

    init(
        tabs: [KitTab<ID>], selection: Binding<ID>, equal: Bool = true, iconsOnly: Bool = false,
        collapsible: Bool = false, collapsed: Bool = false, compactsToFit: Bool = false,
        onReselect: @escaping () -> Void = {}, onBlocked: @escaping (ID) -> Void = { _ in }
    ) {
        self.init(
            tabs: tabs,
            selection: Binding<ID?>(get: { selection.wrappedValue }, set: { if let v = $0 { selection.wrappedValue = v } }),
            equal: equal, iconsOnly: iconsOnly, collapsible: collapsible, collapsed: collapsed,
            compactsToFit: compactsToFit, onReselect: onReselect, onBlocked: onBlocked)
    }

    var body: some View {
        if compactsToFit {
            ViewThatFits(in: .horizontal) {
                row(chosenTitleOnly: false)
                row(chosenTitleOnly: true)
            }
        } else {
            row(chosenTitleOnly: false)
        }
    }

    private func row(chosenTitleOnly: Bool) -> some View {
        // Measured at the sum of the tabs' widths, for `ViewThatFits`.
        let layout = equal
            ? AnyLayout(EqualTabsLayout(spacing: 2, idealIsSum: compactsToFit))
            : AnyLayout(HStackLayout(spacing: 2))
        return layout {
            ForEach(tabs) { tab in
                let on = tab.id == selection
                let iconsOnly = iconsOnly || (chosenTitleOnly && !on && tab.symbol != nil)
                Button {
                    if !tab.enabled {
                        onBlocked(tab.id)
                    } else if on {
                        onReselect()
                    } else if reduceMotion {
                        selection = tab.id
                    } else {
                        withAnimation(.snappy(duration: 0.22)) { selection = tab.id }
                    }
                } label: {
                    HStack(spacing: 4) {
                        if let symbol = tab.symbol {
                            Image(systemName: symbol).font(iconsOnly ? .callout.weight(.medium) : .caption.weight(.semibold))
                        }
                        if !iconsOnly {
                            Text(tab.title).font(Kit.strong).lineLimit(1).minimumScaleFactor(0.75)
                        }
                        if on, collapsible {
                            Image(systemName: collapsed ? "chevron.up" : "chevron.down")
                                .font(.system(size: 9, weight: .bold))
                                .foregroundStyle(Color.white.opacity(0.8))
                                .accessibilityHidden(true)
                        }
                    }
                    .padding(.horizontal, equal ? 4 : (iconsOnly ? 8 : 12))
                    .frame(maxWidth: equal ? .infinity : nil, minHeight: Kit.control - 8)
                    .frame(minWidth: iconsOnly ? Kit.control - 8 : nil)
                    .foregroundStyle(on ? Color.white : .primary)
                    .background {
                        if on {
                            if reduceMotion {
                                Capsule().fill(Kit.on)
                            } else {
                                Capsule().fill(Kit.on).matchedGeometryEffect(id: "on", in: space)
                            }
                        }
                    }
                    // The row's edge is the tab's too: a 44 pt target.
                    .padding(.vertical, 4)
                    .contentShape(Rectangle())
                }
                .buttonStyle(KitPress())
                .opacity(tab.enabled ? 1 : 0.35)
                .accessibilityLabel(Text(tab.title))
                .accessibilityAddTraits(on ? .isSelected : [])
                .help(Text(tab.title))
            }
        }
        .padding(.horizontal, 4)
        .background(Kit.fill, in: Capsule())
        .sensoryFeedback(.selection, trigger: selection)
    }
}

/// Vertical icon-only tool rail for landscape phones: sits on the trailing
/// edge so horizontal tool panels get the full height below the top bar.
struct KitVerticalTabs<ID: Hashable>: View {
    let tabs: [KitTab<ID>]
    @Binding var selection: ID?
    var onReselect: () -> Void = {}
    var onBlocked: (ID) -> Void = { _ in }
    @Namespace private var space
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        VStack(spacing: 2) {
            ForEach(tabs) { tab in
                let on = tab.id == selection
                Button {
                    if !tab.enabled {
                        onBlocked(tab.id)
                    } else if on {
                        onReselect()
                    } else if reduceMotion {
                        selection = tab.id
                    } else {
                        withAnimation(.snappy(duration: 0.22)) { selection = tab.id }
                    }
                } label: {
                    Group {
                        if let symbol = tab.symbol {
                            Image(systemName: symbol).font(.callout.weight(.medium))
                        }
                    }
                    .frame(width: Kit.control - 8, height: Kit.control - 4)
                    .foregroundStyle(on ? Color.white : .primary)
                    .background {
                        if on {
                            if reduceMotion {
                                Capsule().fill(Kit.on)
                            } else {
                                Capsule().fill(Kit.on).matchedGeometryEffect(id: "on", in: space)
                            }
                        }
                    }
                    .padding(.horizontal, 4)
                    .contentShape(Rectangle())
                }
                .buttonStyle(KitPress())
                .opacity(tab.enabled ? 1 : 0.35)
                .accessibilityLabel(Text(tab.title))
                .accessibilityAddTraits(on ? .isSelected : [])
                .help(Text(tab.title))
            }
        }
        .padding(.vertical, 4)
        .background(Kit.fill, in: Capsule())
        .sensoryFeedback(.selection, trigger: selection)
    }
}

/// Tabs of equal width, but for any whose content needs more (the chosen
/// one with its chevron), which takes what it needs from the rest.
struct EqualTabsLayout: Layout {
    var spacing: CGFloat
    /// Unconstrained, as wide as the tabs together rather than each as the
    /// widest.
    var idealIsSum = false

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let widths = widths(proposal.width, subviews)
        let height = zip(subviews, widths)
            .map { $0.sizeThatFits(ProposedViewSize(width: $1, height: proposal.height)).height }
            .max() ?? 0
        return CGSize(width: widths.reduce(0, +) + spacing * CGFloat(max(subviews.count - 1, 0)), height: height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        var x = bounds.minX
        for (subview, width) in zip(subviews, widths(bounds.width, subviews)) {
            subview.place(
                at: CGPoint(x: x, y: bounds.midY), anchor: .leading,
                proposal: ProposedViewSize(width: width, height: bounds.height))
            x += width + spacing
        }
    }

    private func widths(_ total: CGFloat?, _ subviews: Subviews) -> [CGFloat] {
        let ideals = subviews.map { $0.sizeThatFits(.unspecified).width }
        guard let total, !subviews.isEmpty else { return idealIsSum ? ideals : ideals.map { _ in ideals.max() ?? 0 } }
        let room = max(total - spacing * CGFloat(subviews.count - 1), 0)
        var wide = Set<Int>()
        while true {
            let left = subviews.indices.filter { !wide.contains($0) }
            guard !left.isEmpty else { break }
            let share = (room - wide.map { ideals[$0] }.reduce(0, +)) / CGFloat(left.count)
            let over = left.filter { ideals[$0] > share }
            if over.isEmpty {
                return ideals.indices.map { wide.contains($0) ? ideals[$0] : share }
            }
            wide.formUnion(over)
        }
        // Nothing fits: each in proportion to what it needs.
        let sum = max(ideals.reduce(0, +), 1)
        return ideals.map { $0 * room / sum }
    }
}

/// Shows something only while held, such as the source or Before. With
/// `latches`, a quick tap leaves it on until the next; VoiceOver's activate
/// always turns it on or off.
struct KitHold: View {
    let title: UserText
    /// A round symbol button; without one, a capsule of `title`.
    var symbol: String?
    /// The symbol while on.
    var onSymbol: String?
    let on: Bool
    var latches = false
    var hint: LocalizedStringResource?
    let set: (Bool) -> Void

    /// Whether it was on when the touch began, and when that was.
    @State private var held: (wasOn: Bool, since: Date)?
    @Environment(\.isEnabled) private var enabled

    init(
        _ title: LocalizedStringResource, symbol: String? = nil, onSymbol: String? = nil, on: Bool,
        latches: Bool = false, hint: LocalizedStringResource? = nil, set: @escaping (Bool) -> Void
    ) {
        self.title = .app(title)
        self.symbol = symbol
        self.onSymbol = onSymbol
        self.on = on
        self.latches = latches
        self.hint = hint
        self.set = set
    }

    var body: some View {
        label
            .opacity(enabled ? 1 : 0.35)
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { _ in
                        guard enabled, held == nil else { return }
                        held = (on, .now)
                        set(true)
                    }
                    .onEnded { _ in
                        guard let start = held else { return }
                        held = nil
                        let tapped = Date.now.timeIntervalSince(start.since) < 0.3
                        set(latches && tapped ? !start.wasOn : (latches ? start.wasOn : false))
                    })
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(Text(title))
            .accessibilityAddTraits(on ? [.isButton, .isSelected] : .isButton)
            .accessibilityHint(hint.map { Text($0) } ?? Text(verbatim: ""))
            .accessibilityAction { set(!on) }
            .accessibilityShowsLargeContentViewer {
                if let symbol {
                    Label { Text(title) } icon: { Image(systemName: symbol) }
                } else {
                    Text(title)
                }
            }
    }

    @ViewBuilder
    private var label: some View {
        if let symbol {
            Image(systemName: on ? onSymbol ?? symbol : symbol)
                .font(.body.weight(.medium))
                .foregroundStyle(on ? Color.white : .primary)
                .frame(width: Kit.control, height: Kit.control)
                .background(on ? Kit.on : Kit.fill, in: Circle())
                .contentShape(Circle())
        } else {
            Text(title)
                .font(Kit.strong)
                .lineLimit(1)
                .foregroundStyle(on ? Color.white : .primary)
                .padding(.horizontal, 14)
                .frame(height: Kit.chip)
                .background(on ? Kit.on : Kit.fill, in: Capsule())
                .frame(minHeight: Kit.control)
                .contentShape(Rectangle())
        }
    }
}
