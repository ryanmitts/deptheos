#if DEBUG
import SwiftUI

/// Two candidates for the app's sliders: native iOS tracks everywhere, or
/// native tracks for settings with a single ruler + chips in Adjust & Crop.
enum SliderLook: String, CaseIterable, Identifiable {
    /// Native SwiftUI Slider with neutral-center fill everywhere.
    case native
    /// Native SwiftUI Slider for settings; single Ruler + chips for Adjust & Straighten.
    case hybrid

    var id: Self { self }
    var title: String {
        switch self {
        case .native: "Native track"
        case .hybrid: "Native + Adjust ruler"
        }
    }
}

/// A parameter control that renders either the app's native SwiftUI Slider
/// (double-tap label to reset, tap value to type) or a single tactile ruler
/// (relative drag, upward fine-drag with hysteresis, neutral snap, double-tap
/// reset, tap value to type).
struct ParamSlider: View {
    let label: String
    @Binding var value: Double
    let range: ClosedRange<Double>
    /// Where the fill starts and the value holds; nil fills from the low end.
    var neutral: Double? = nil
    var reset: Double
    var format: (Double) -> String
    var look: SliderLook = .native
    /// True for Adjust & Straighten rows so `.hybrid` renders the ruler there.
    var preferRuler = false
    var onEditing: (Bool) -> Void = { _ in }
    var onReset: (() -> Void)? = nil

    private struct Drag {
        /// Where the finger has it, before holding at neutral.
        var raw: Double
        var lastX: CGFloat
        var lastTick: Int
        var atEdge: Bool
        var fine: Bool
    }

    @State private var drag: Drag?
    @State private var holds = 0
    @State private var ticks = 0
    @State private var edges = 0
    @State private var resets = 0
    @State private var fineToggle = 0
    @State private var typing = false
    @State private var typed = ""

    private var useRuler: Bool { look == .hybrid && preferRuler }
    private var span: Double { range.upperBound - range.lowerBound }
    private var origin: Double { neutral ?? range.lowerBound }
    private var isDefault: Bool { abs(value - reset) < span * 0.0005 }

    /// Distance between adjacent ticks in value units; dragging snaps strictly
    /// to these ticks while manual numeric entry can still set any value.
    private var tickStep: Double {
        if span <= 12 { return 0.05 }
        if span == 90 { return 0.5 }
        return 1.0
    }
    private var tickCount: Int { max(Int((span / tickStep).rounded()), 1) }
    private var originTick: Int { Int(((origin - range.lowerBound) / tickStep).rounded()) }
    private func tickIndex(_ v: Double) -> Int {
        min(max(Int(((v - range.lowerBound) / tickStep).rounded()), 0), tickCount)
    }
    private func tickValue(_ index: Int) -> Double {
        let raw = range.lowerBound + Double(index) * tickStep
        return min(max(raw, range.lowerBound), range.upperBound)
    }

    var body: some View {
        Group {
            if useRuler {
                rulerRow
            } else {
                nativeRow
            }
        }
        .alert(T(label), isPresented: $typing) {
            TextField(text: $typed) { T("Value") }.keyboardType(.numbersAndPunctuation)
            Button(action: applyTyped) { T("Set") }
            Button(role: .cancel) {} label: { T("Cancel") }
        }
        .sensoryFeedback(.selection, trigger: ticks)
        .sensoryFeedback(.impact(weight: .medium), trigger: holds)
        .sensoryFeedback(.impact(flexibility: .rigid, intensity: 0.7), trigger: edges)
        .sensoryFeedback(.impact(weight: .medium), trigger: resets)
        .sensoryFeedback(.selection, trigger: fineToggle)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(T(label))
        .accessibilityValue(T(format(value)))
        .accessibilityAdjustableAction { direction in
            onEditing(true)
            let step = span / 20 * (direction == .increment ? 1 : -1)
            value = min(max(value + step, range.lowerBound), range.upperBound)
            onEditing(false)
        }
        .accessibilityAction(named: T("Reset")) { performReset() }
        .accessibilityAction(named: T("Type Value")) { startTyping() }
    }

    private func startTyping() {
        typed = String(format: "%.2f", value).replacingOccurrences(of: #"(\.?0+)$"#, with: "", options: .regularExpression)
        typing = true
    }

    private func performReset() {
        if let onReset {
            onReset()
        } else {
            onEditing(true)
            value = reset
            onEditing(false)
        }
        resets += 1
    }

    private func applyTyped() {
        let cleaned = typed.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: ",", with: ".")
        guard let parsed = Double(cleaned) else { return }
        onEditing(true)
        value = min(max(parsed, range.lowerBound), range.upperBound)
        onEditing(false)
    }

    // MARK: Native SwiftUI track (matches AdjustSliderRow)

    private var nativeRow: some View {
        VStack(spacing: 2) {
            header
            if let neutral {
                Slider(
                    value: $value, in: range, neutralValue: neutral,
                    label: { T(label) },
                    onEditingChanged: { onEditing($0) })
                .accessibilityHidden(true)
            } else {
                Slider(
                    value: $value, in: range,
                    label: { T(label) },
                    onEditingChanged: { onEditing($0) })
                .accessibilityHidden(true)
            }
        }
    }

    private var header: some View {
        HStack(spacing: 6) {
            T(label)
                .font(Kit.label)
                .onTapGesture(count: 2) { performReset() }
            Spacer(minLength: 4)
            if drag?.fine == true {
                T("Fine").font(.caption2.weight(.semibold)).foregroundStyle(Kit.on)
            }
            Button(action: startTyping) {
                T(format(value))
                    .font(Kit.value)
                    .foregroundStyle(isDefault ? .secondary : .primary)
                    .padding(.vertical, 8)
                    .padding(.leading, 20)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .padding(.vertical, -8)
        }
        .lineLimit(1)
    }

    // MARK: Ruler (single-active control for Adjust & Straighten)

    /// Points between adjacent ticks on the ruler.
    private static let tickGap: CGFloat = 7

    private var rulerRow: some View {
        VStack(spacing: 6) {
            header
            Canvas { context, size in
                let gap = Self.tickGap
                let middle = size.width / 2
                let at = CGFloat((value - range.lowerBound) / tickStep) * gap
                let centerTick = Int((at / gap).rounded())
                let visibleHalf = Int((size.width / 2 / gap).rounded(.up)) + 1
                let low = max(0, centerTick - visibleHalf)
                let high = min(tickCount, centerTick + visibleHalf)
                let originIdx = originTick
                for tick in low...high {
                    let x = middle + CGFloat(tick) * gap - at
                    let isOrigin = tick == originIdx
                    let isMajor = (tick - originIdx) % 10 == 0
                    let height: CGFloat = isOrigin ? 20 : (isMajor ? 14 : 8)
                    let rect = CGRect(x: x - 0.75, y: (size.height - height) / 2, width: 1.5, height: height)
                    let fade = 1 - min(abs(x - middle) / (size.width / 2), 1)
                    context.fill(
                        Path(roundedRect: rect, cornerRadius: 0.75),
                        with: .color(isOrigin ? Kit.on : Color.white.opacity((isMajor ? 0.28 : 0.16) + 0.55 * fade)))
                }
                let needle = CGRect(x: middle - 1, y: 0, width: 2, height: size.height)
                context.fill(Path(roundedRect: needle, cornerRadius: 1), with: .color(.white))
            }
            .frame(height: 36)
            .contentShape(Rectangle())
            .onTapGesture(count: 2) { performReset() }
            .gesture(rulerDrag)
        }
    }

    private var rulerDrag: some Gesture {
        DragGesture(minimumDistance: 3)
            .onChanged { touch in
                var now = drag ?? Drag(
                    raw: value, lastX: touch.startLocation.x, lastTick: tickIndex(value),
                    atEdge: value == range.lowerBound || value == range.upperBound, fine: false)
                if drag == nil { onEditing(true) }
                let vertical = abs(touch.location.y - touch.startLocation.y)
                let wasFine = now.fine
                if !now.fine, vertical > 56 {
                    now.fine = true
                } else if now.fine, vertical < 42 {
                    now.fine = false
                }
                if now.fine != wasFine { fineToggle += 1 }
                // The ruler moves 1:1 under the finger and snaps strictly to ticks.
                let movedTicks = -Double((touch.location.x - now.lastX) / Self.tickGap)
                now.lastX = touch.location.x
                now.raw = min(max(now.raw + movedTicks * tickStep * (now.fine ? 0.25 : 1), range.lowerBound), range.upperBound)
                let nextTick = tickIndex(now.raw)
                let next = tickValue(nextTick)
                let nextEdge = nextTick == 0 || nextTick == tickCount
                if nextTick != now.lastTick || next != value {
                    if neutral != nil, nextTick == originTick {
                        holds += 1
                    } else if nextEdge && !now.atEdge {
                        edges += 1
                    } else if nextTick != now.lastTick {
                        ticks += 1
                    }
                    value = next
                }
                now.lastTick = nextTick
                now.atEdge = nextEdge
                drag = now
            }
            .onEnded { _ in
                drag = nil
                onEditing(false)
            }
    }
}
#endif
