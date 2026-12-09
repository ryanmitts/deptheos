import SwiftUI
@preconcurrency import DeptheosEngine

/// Whether a finger paints, on iPad, in Settings ▸ Retouch (Retouch's More
/// menu has its own). It starts as the system's Only Draw with Apple
/// Pencil.
struct OnlyPencilToggle: View {
    @Bindable var paint: PaintModel

    static var offered: Bool { UIDevice.current.userInterfaceIdiom == .pad }

    var body: some View {
        Toggle(
            LocalizedStringResource(
                "Only Pencil paints",
                comment: "Switch in Settings ▸ Retouch (iPad): a finger pans and zooms rather than paints."),
            isOn: $paint.onlyPencilPaints)
    }
}

/// The brush settings' names, and their sliders' values (`ParamValue`).
enum BrushWords {
    static let size = LocalizedStringResource("Size", comment: "Brush slider, a name: the brush's size.")
    static let hardness = LocalizedStringResource("Hardness", comment: "Brush slider, a name: how sharp the brush's edge is.")
    static let opacity = LocalizedStringResource("Opacity", comment: "Brush slider, a name: how much one stroke paints at most.")
    static let flow = LocalizedStringResource("Flow", comment: "Brush slider, a name: how much each dab of a stroke paints.")
    static let within = LocalizedStringResource(
        "Within", comment: "Brush slider, a name, under Only where colors match: how close the colors must be.")
    static let matchTone = LocalizedStringResource(
        "Match tone", comment: "Brush switch: blend the source's detail into the result's brightness and color.")
    static let onlyWhereColorsMatch = LocalizedStringResource(
        "Only where colors match", comment: "Brush switch: paint only where the source's colors are close to the result's.")
}

extension PaintModel {
    /// Size on a log scale: a drag changes it by the same ratio at any size.
    var sizeValue: ParamValue {
        let range = ranges.radius
        var value = ParamValue.linear(
            Binding(get: { Double(log2(self.radius)) }, set: { self.radius = exp2(Float($0)) }),
            in: Double(log2(range.min))...Double(log2(range.max)), step: 0,
            defaultValue: Double(log2(range.defaultValue)), text: String(localized: radiusLabel))
        value.step = 0.25
        // Typed in pixels.
        value.beginTyping = { [self] in
            { text in
                if let typed = ParamValue.number(text) {
                    self.radius = min(max(Float(typed), range.min), range.max)
                }
            }
        }
        return value
    }

    var hardnessValue: ParamValue {
        ParamValue.linear(
            Binding(get: { self.hardness }, set: { self.hardness = $0 }),
            in: ranges.hardness.min...ranges.hardness.max, step: 0.01, defaultValue: ranges.hardness.defaultValue,
            text: hardness.formatted(.number.precision(.fractionLength(2))))
    }

    var opacityValue: ParamValue {
        percentValue(Binding(get: { self.opacity }, set: { self.opacity = $0 }), ranges.opacity)
    }

    var flowValue: ParamValue {
        percentValue(Binding(get: { self.flow }, set: { self.flow = $0 }), ranges.flow)
    }

    var toleranceValue: ParamValue {
        percentValue(Binding(get: { self.tolerance }, set: { self.tolerance = $0 }), ranges.tolerance)
    }

    private func percentValue(_ binding: Binding<Float>, _ range: BrushRange) -> ParamValue {
        ParamValue.linear(
            binding, in: range.min...range.max, step: 0.01, defaultValue: range.defaultValue,
            text: Self.percent(binding.wrappedValue), parse: ParamValue.percent)
    }

    /// "40%", in the user's locale.
    static func percent(_ value: Float) -> String {
        value.formatted(.percent.precision(.fractionLength(0)))
    }
}
