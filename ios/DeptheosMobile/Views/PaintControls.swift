import SwiftUI
@preconcurrency import DeptheosEngine

/// Whether a finger paints, on iPad: in Retouch's options menu and
/// Settings ▸ Retouch. It starts as the system's Only Draw with Apple
/// Pencil, so it is shown where painting happens.
struct OnlyPencilToggle: View {
    @Bindable var paint: PaintModel

    static var offered: Bool { UIDevice.current.userInterfaceIdiom == .pad }

    var body: some View {
        Toggle(
            LocalizedStringResource(
                "Only Pencil paints",
                comment: "Switch in Retouch's Brush panel and Settings ▸ Retouch (iPad): a finger pans and zooms rather than paints."),
            isOn: $paint.onlyPencilPaints)
    }

    /// What a finger does, as the switch is set.
    static func footer(_ on: Bool) -> LocalizedStringResource {
        on
            ? LocalizedStringResource(
                "Fingers pan and zoom; touch and hold shows the source. Starts as Only Draw with Apple Pencil in the iPad's Settings.",
                comment: "Retouch's Brush panel (iPad): under Only Pencil paints, on. Only Draw with Apple Pencil is the system setting's name in Settings ▸ Apple Pencil.")
            : LocalizedStringResource(
                "A finger paints too; two fingers pan and zoom.",
                comment: "Retouch's Brush panel (iPad): under Only Pencil paints, off.")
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
