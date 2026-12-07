#if DEBUG
import SwiftUI

/// Temporary, debug builds only: the design gallery's control kit, tried
/// here before any real screen takes it. One size, one fill and one visual
/// hierarchy for every control over the photo.
enum Kit {
    static let gap: CGFloat = 8
    static let pad: CGFloat = 12
    /// A control's height, and a round one's side.
    static let control: CGFloat = 44
    static let chip: CGFloat = 34
    static let panelRadius: CGFloat = 22
    static let label = Font.subheadline
    static let value = Font.subheadline.monospacedDigit()
    static let strong = Font.subheadline.weight(.semibold)
    /// A control at rest, a secondary selected state, the active accent, and
    /// the single primary CTA fill per screen.
    static let fill = Color.white.opacity(0.10)
    static let selected = Color.white.opacity(0.22)
    static let selectedBorder = Color.white.opacity(0.30)
    static let on = Color.accentColor
    static let cta = Color.accentFill
}

/// The gallery's words stay out of the string catalog.
func T(_ text: String) -> Text { Text(verbatim: text) }

extension EnvironmentValues {
    /// The gallery's panels in the `hud` fill rather than glass.
    @Entry var kitSolid = false
    /// A window too short for a tall tray (a phone on its side): panels lay
    /// out inside a trailing column beside the photo.
    @Entry var kitShort = false
    /// A window with room for the frames in a side bar (an iPad).
    @Entry var kitRoomy = false
}

/// Dims and shrinks a little while pressed (skips scale with Reduce Motion).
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
    @Environment(\.kitSolid) private var solid
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency

    func body(content: Content) -> some View {
        let shape = RoundedRectangle(cornerRadius: Kit.panelRadius, style: .continuous)
        if solid || reduceTransparency {
            content.background(Color.hud, in: shape).overlay(shape.strokeBorder(Color.hudBorder, lineWidth: 1))
        } else {
            content.glassEffect(.regular, in: shape)
        }
    }
}

extension View {
    /// A tray's panel: what the tool chosen needs, and no taller.
    func kitPanel() -> some View { modifier(KitPanel()) }

    /// A subtle trailing fade mask for horizontally scrolling chip strips.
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

/// A round symbol button; `on` marks it active with a neutral elevated fill
/// (or `accent: true` for primary toggles).
struct KitIconButton: View {
    let symbol: String
    let name: String
    var on = false
    var accent = false
    let action: () -> Void
    @Environment(\.isEnabled) private var enabled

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
        .accessibilityLabel(T(name))
        .accessibilityAddTraits(on ? .isSelected : [])
    }
}

/// A capsule with words; `prominent` is a screen's one primary action.
struct KitPill: View {
    let title: String
    var symbol: String? = nil
    var prominent = false
    let action: () -> Void
    @Environment(\.isEnabled) private var enabled

    var body: some View {
        Button(action: action) {
            HStack(spacing: 6) {
                if let symbol { Image(systemName: symbol).font(.footnote.weight(.semibold)) }
                T(title).font(Kit.strong).lineLimit(1)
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

/// A small choice in a row of them: a name, its value, and a dot when
/// what it stands for was changed. Uses a 44pt vertical hit target while
/// keeping a compact 34pt pill.
struct KitChip: View {
    let title: String
    var value: String? = nil
    var on = false
    var edited = false
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: 5) {
                T(title).font(Kit.strong)
                if let value {
                    T(value).font(Kit.value).foregroundStyle(on ? Color.white.opacity(0.85) : .secondary)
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
        .accessibilityAddTraits(on ? .isSelected : [])
    }
}

struct KitTab<ID: Hashable>: Identifiable {
    let id: ID
    let title: String
    var symbol: String? = nil
    var enabled = true
}

/// One of a few, the choice sliding between them. Tools, methods and
/// Brush or Eraser all use it.
struct KitTabs<ID: Hashable>: View {
    let tabs: [KitTab<ID>]
    @Binding var selection: ID
    /// Every tab as wide as the next, filling the row.
    var equal = true
    /// Shows a chevron on the active tab when re-tapping folds a panel.
    var collapsible = false
    var collapsed = false
    /// A tap on the tab already chosen.
    var onReselect: () -> Void = {}
    /// A tap on a tab that is off, so the screen can say why.
    var onBlocked: (ID) -> Void = { _ in }
    @Namespace private var space
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        HStack(spacing: 2) {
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
                    HStack(spacing: 4) {
                        if let symbol = tab.symbol {
                            Image(systemName: symbol).font(.caption.weight(.semibold))
                        }
                        T(tab.title).font(Kit.strong).lineLimit(1).minimumScaleFactor(0.75)
                        if on, collapsible {
                            Image(systemName: collapsed ? "chevron.up" : "chevron.down")
                                .font(.system(size: 9, weight: .bold))
                                .foregroundStyle(Color.white.opacity(0.8))
                        }
                    }
                    .padding(.horizontal, equal ? 4 : 12)
                    .frame(maxWidth: equal ? .infinity : nil, minHeight: Kit.control - 8)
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
                    .contentShape(Capsule())
                }
                .buttonStyle(KitPress())
                .opacity(tab.enabled ? 1 : 0.35)
                .accessibilityAddTraits(on ? .isSelected : [])
            }
        }
        .padding(4)
        .background(Kit.fill, in: Capsule())
        .sensoryFeedback(.selection, trigger: selection)
    }
}
#endif
