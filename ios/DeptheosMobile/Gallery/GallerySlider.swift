#if DEBUG
import SwiftUI

/// Three candidates for the one slider every screen would share.
enum SliderLook: String, CaseIterable, Identifiable {
    /// A thin track and a small thumb, a row each.
    case thin
    /// The row is the slider: name and value inside a bar that fills.
    case bar
    /// One at a time: a ruler that moves under a needle.
    case ruler

    var id: Self { self }
    var title: String {
        switch self {
        case .thin: "Thin track"
        case .bar: "Bar"
        case .ruler: "Ruler"
        }
    }
}

/// A number set by dragging anywhere on its row. The drag is relative, so
/// a touch never jumps the value; dragging with the finger pulled away
/// from the row moves it a fifth as fast. It holds at `neutral` with a
/// tap of haptic, and a double tap puts back `reset`.
struct ParamSlider: View {
    let label: String
    @Binding var value: Double
    let range: ClosedRange<Double>
    /// Where the fill starts and the value holds; nil fills from the low end.
    var neutral: Double? = nil
    var reset: Double
    var format: (Double) -> String
    var look: SliderLook = .thin
    var onEditing: (Bool) -> Void = { _ in }

    private struct Drag {
        /// Where the finger has it, before holding at neutral.
        var raw: Double
        var lastX: CGFloat
        var fine: Bool
    }

    @State private var drag: Drag?
    @State private var holds = 0
    @State private var resets = 0

    private var span: Double { range.upperBound - range.lowerBound }
    private var origin: Double { neutral ?? range.lowerBound }
    private var isDefault: Bool { value == reset }
    private func fraction(_ v: Double) -> CGFloat { CGFloat((v - range.lowerBound) / span) }

    var body: some View {
        Group {
            switch look {
            case .thin: thin
            case .bar: bar
            case .ruler: ruler
            }
        }
        .overlay {
            GeometryReader { geo in
                Color.clear
                    .contentShape(Rectangle())
                    .onTapGesture(count: 2) {
                        onEditing(true)
                        value = reset
                        resets += 1
                        onEditing(false)
                    }
                    .gesture(dragging(width: look == .ruler ? Self.rulerSpan : geo.size.width))
            }
        }
        .sensoryFeedback(.impact(weight: .light), trigger: holds)
        .sensoryFeedback(.impact(weight: .medium), trigger: resets)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(T(label))
        .accessibilityValue(T(format(value)))
        .accessibilityAdjustableAction { direction in
            let step = span / 20 * (direction == .increment ? 1 : -1)
            value = min(max(value + step, range.lowerBound), range.upperBound)
        }
    }

    private func dragging(width: CGFloat) -> some Gesture {
        DragGesture(minimumDistance: 3)
            .onChanged { touch in
                var now = drag ?? Drag(raw: value, lastX: touch.startLocation.x, fine: false)
                if drag == nil { onEditing(true) }
                now.fine = abs(touch.location.y - touch.startLocation.y) > 56
                // The ruler moves with the finger, so its value runs the other way.
                let way: Double = look == .ruler ? -1 : 1
                let moved = Double((touch.location.x - now.lastX) / max(width, 1)) * span
                now.lastX = touch.location.x
                now.raw = min(max(now.raw + way * moved * (now.fine ? 0.2 : 1), range.lowerBound), range.upperBound)
                drag = now
                var next = now.raw
                if let neutral, abs(next - neutral) < span * 0.012 { next = neutral }
                if next != value {
                    if next == neutral { holds += 1 }
                    value = next
                }
            }
            .onEnded { _ in
                drag = nil
                onEditing(false)
            }
    }

    private var words: some View {
        HStack(spacing: 6) {
            T(label).font(Kit.label)
            Spacer(minLength: 4)
            if drag?.fine == true {
                T("Fine").font(.caption2.weight(.semibold)).foregroundStyle(Kit.on)
            }
            T(format(value)).font(Kit.value).foregroundStyle(isDefault ? .secondary : .primary)
        }
        .lineLimit(1)
    }

    // MARK: Thin track

    private var thin: some View {
        VStack(spacing: 4) {
            words
            GeometryReader { geo in
                let side: CGFloat = drag == nil ? 16 : 22
                let room = geo.size.width - 16
                let x = 8 + fraction(value) * room
                let start = 8 + fraction(origin) * room
                ZStack(alignment: .leading) {
                    Capsule().fill(Color.white.opacity(0.18)).frame(height: 3).padding(.horizontal, 8)
                    Capsule().fill(Kit.on).frame(width: abs(x - start), height: 3).offset(x: min(x, start))
                    if neutral != nil {
                        Capsule().fill(Color.white.opacity(0.5)).frame(width: 2, height: 9).offset(x: start - 1)
                    }
                    Circle().fill(Color.white)
                        .frame(width: side, height: side)
                        .shadow(color: .black.opacity(0.35), radius: 2, y: 1)
                        .offset(x: x - side / 2)
                }
                .frame(maxHeight: .infinity)
                .animation(.snappy(duration: 0.15), value: drag == nil)
            }
            .frame(height: 22)
        }
    }

    // MARK: Bar

    private var bar: some View {
        GeometryReader { geo in
            let x = fraction(value) * geo.size.width
            let start = fraction(origin) * geo.size.width
            ZStack(alignment: .leading) {
                Color.white.opacity(0.07)
                Rectangle().fill(Kit.on.opacity(drag == nil ? 0.38 : 0.55))
                    .frame(width: abs(x - start)).offset(x: min(x, start))
                if neutral != nil {
                    Rectangle().fill(Color.white.opacity(0.25)).frame(width: 1).offset(x: start)
                }
                Rectangle().fill(Color.white).frame(width: 2).offset(x: min(max(x - 1, 0), geo.size.width - 2))
                words.padding(.horizontal, 12)
            }
        }
        .frame(height: 38)
        .clipShape(RoundedRectangle(cornerRadius: 11, style: .continuous))
    }

    // MARK: Ruler

    /// The points of drag that cross the whole range.
    private static let rulerSpan: CGFloat = 360
    private static let ticks = 40

    private var ruler: some View {
        VStack(spacing: 6) {
            words
            Canvas { context, size in
                let gap = Self.rulerSpan / CGFloat(Self.ticks)
                let middle = size.width / 2
                let at = fraction(value) * Self.rulerSpan
                for tick in 0...Self.ticks {
                    let x = middle + CGFloat(tick) * gap - at
                    guard x > -2, x < size.width + 2 else { continue }
                    let isOrigin = abs(CGFloat(tick) / CGFloat(Self.ticks) - fraction(origin)) < 0.001
                    let tall = tick % 5 == 0 || isOrigin
                    let height: CGFloat = isOrigin ? 18 : (tall ? 13 : 8)
                    let rect = CGRect(x: x - 0.75, y: (size.height - height) / 2, width: 1.5, height: height)
                    let fade = 1 - min(abs(x - middle) / (size.width / 2), 1)
                    context.fill(
                        Path(roundedRect: rect, cornerRadius: 0.75),
                        with: .color(isOrigin ? Kit.on : Color.white.opacity(0.15 + 0.5 * fade)))
                }
                let needle = CGRect(x: middle - 1, y: 0, width: 2, height: size.height)
                context.fill(Path(roundedRect: needle, cornerRadius: 1), with: .color(.white))
            }
            .frame(height: 30)
        }
    }
}
#endif
