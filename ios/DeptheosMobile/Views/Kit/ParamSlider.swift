import SwiftUI
import UIKit

/// Semantic gradient stops along a `ParamSlider`'s horizontal track (0…1).
struct ParamTrackGradient: Equatable {
    struct Stop: Equatable {
        let color: UIColor
        let location: CGFloat
    }

    let stops: [Stop]
}

/// What a `ParamSlider` shows and changes. The track runs from position 0
/// to 1, and the caller maps between position and value: the engine's
/// bend for Adjust's kelvin track, a straight line for a plain setting.
struct ParamValue {
    var current: Double
    var range: ClosedRange<Double>
    /// One VoiceOver increment, and the ruler's finest tick.
    var step: Double
    /// Where the fill starts and the ruler's middle tick holds; nil fills
    /// from the low end.
    var neutral: Double?
    /// The value as shown.
    var text: String
    var isDefault: Bool
    /// Moving it changes nothing now: dimmed.
    var isInert = false
    /// The track position of a value, and the value at a position.
    var position: (Double) -> Double
    var number: (Double) -> Double
    /// A change while editing.
    var set: (Double) -> Void
    /// An edit ends: a drag let go, or a VoiceOver step.
    var commit: () -> Void = {}
    var reset: () -> Void
    /// Opening the typing alert: what Set does with the text, bound to
    /// the request it opened on; nil when typing can't start now.
    var beginTyping: () -> ((String) -> Void)?

    /// A plain setting on a straight track, snapped to `step`, its default
    /// from `defaultValue`, typed as a number (`parse` reads another way).
    static func linear(
        _ binding: Binding<Double>, in range: ClosedRange<Double>, step: Double, defaultValue: Double,
        neutral: Double? = nil, text: String, parse: @escaping (String) -> Double? = ParamValue.number
    ) -> ParamValue {
        let span = max(range.upperBound - range.lowerBound, .ulpOfOne)
        let snap = { (v: Double) -> Double in
            let clamped = min(max(v, range.lowerBound), range.upperBound)
            guard step > 0 else { return clamped }
            let on = range.lowerBound + ((clamped - range.lowerBound) / step).rounded() * step
            return min(max(on, range.lowerBound), range.upperBound)
        }
        let set = { (v: Double) in binding.wrappedValue = snap(v) }
        return ParamValue(
            current: binding.wrappedValue, range: range, step: step, neutral: neutral, text: text,
            isDefault: abs(binding.wrappedValue - defaultValue) < span * 0.0005,
            position: { ($0 - range.lowerBound) / span },
            number: { snap(range.lowerBound + $0 * span) },
            set: set,
            reset: { set(defaultValue) },
            beginTyping: { { text in if let typed = parse(text) { set(typed) } } })
    }

    /// The same, for a `Float` setting.
    static func linear(
        _ binding: Binding<Float>, in range: ClosedRange<Float>, step: Float, defaultValue: Float,
        neutral: Float? = nil, text: String, parse: @escaping (String) -> Double? = ParamValue.number
    ) -> ParamValue {
        linear(
            Binding(get: { Double(binding.wrappedValue) }, set: { binding.wrappedValue = Float($0) }),
            in: Double(range.lowerBound)...Double(range.upperBound), step: Double(step),
            defaultValue: Double(defaultValue), neutral: neutral.map { Double($0) }, text: text, parse: parse)
    }

    /// A typed number, with either decimal separator.
    nonisolated static func number(_ text: String) -> Double? {
        Double(text.trimmingCharacters(in: .whitespaces).replacingOccurrences(of: ",", with: "."))
    }

    /// A typed percent, "40" or "40%", as a fraction.
    nonisolated static func percent(_ text: String) -> Double? {
        number(text.replacingOccurrences(of: "%", with: "")).map { $0 / 100 }
    }
}

/// One setting's control: its name, its value (a tap types one, in an
/// alert), and a native track or a ruler of ticks. A double tap on the
/// name, or the ruler, resets it. VoiceOver reads it as one adjustable
/// element, a step per increment, with Reset and Type Value.
///
/// The ruler moves one to one under the finger and snaps to each tick
/// while dragging; pulled up past a threshold it moves a quarter as fast
/// ("Fine"). Ticks are even in track position, the one nearest neutral
/// exactly neutral, each tick's value the caller's `number(at:)`.
struct ParamSlider: View {
    enum Style { case track, ruler }

    let title: UserText
    let value: ParamValue
    var style = Style.track
    /// A dot after the name: changed from what it's compared with.
    var changed = false
    /// A mark on the track at this value, such as the render shown's.
    var mark: Double?
    var help: UserText?
    /// Optional semantic gradient behind the horizontal track (Adjust sliders).
    var trackGradient: ParamTrackGradient?
    /// A change closes the typing alert: another render's value isn't
    /// this one's to set.
    var typingScope: AnyHashable?
    /// A drag or a VoiceOver step begins (true) and ends (false).
    var onEditing: (Bool) -> Void = { _ in }

    init(
        _ title: LocalizedStringResource, value: ParamValue, style: Style = .track, changed: Bool = false,
        mark: Double? = nil, trackGradient: ParamTrackGradient? = nil, onEditing: @escaping (Bool) -> Void = { _ in }
    ) {
        self.title = .app(title)
        self.value = value
        self.style = style
        self.changed = changed
        self.mark = mark
        self.trackGradient = trackGradient
        self.onEditing = onEditing
    }

    /// `title` and `help` as the engine words them.
    init(
        verbatim title: String, value: ParamValue, style: Style = .track, help: String? = nil,
        trackGradient: ParamTrackGradient? = nil, typingScope: AnyHashable? = nil,
        onEditing: @escaping (Bool) -> Void = { _ in }
    ) {
        self.title = .verbatim(title)
        self.value = value
        self.style = style
        self.help = help.map(UserText.verbatim)
        self.trackGradient = trackGradient
        self.typingScope = typingScope
        self.onEditing = onEditing
    }

    /// The track's position under the finger, so the thumb doesn't wait on
    /// the value's owner.
    @State private var trackDrag: Double?
    @State private var ruler: RulerDrag?
    @State private var typing: Typing?
    @State private var typed = ""
    // Haptic triggers.
    @State private var ticks = 0
    @State private var holds = 0
    @State private var edges = 0
    @State private var resets = 0
    @State private var fineToggles = 0

    private struct Typing {
        let apply: (String) -> Void
    }

    var body: some View {
        Group {
            switch style {
            case .track: trackRow
            case .ruler: rulerRow
            }
        }
        .opacity(value.isInert ? 0.5 : 1)
        .help(help.map { Text($0) } ?? Text(verbatim: ""))
        .sensoryFeedback(.selection, trigger: ticks)
        .sensoryFeedback(.impact(weight: .medium), trigger: holds)
        .sensoryFeedback(.impact(flexibility: .rigid, intensity: 0.7), trigger: edges)
        .sensoryFeedback(.impact(weight: .medium), trigger: resets)
        .sensoryFeedback(.selection, trigger: fineToggles)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(title))
        .accessibilityValue(spokenValue)
        .accessibilityHint(help.map { Text($0) } ?? Text(verbatim: ""))
        .accessibilityAdjustableAction { direction in
            let step = direction == .increment ? value.step : -value.step
            onEditing(true)
            value.set(min(max(value.current + step, value.range.lowerBound), value.range.upperBound))
            value.commit()
            onEditing(false)
        }
        .accessibilityAction(named: LocalizedStringResource("Reset", comment: "VoiceOver action on a slider: back to its start.")) {
            reset()
        }
        .accessibilityAction(named: LocalizedStringResource("Type Value", comment: "VoiceOver action on a slider: types its value.")) {
            startTyping()
        }
        .alert(
            Text(title),
            isPresented: Binding(get: { typing != nil }, set: { if !$0 { typing = nil } }),
            presenting: typing
        ) { typing in
            // Empty, the value shown behind it. The decimal pad has no minus.
            TextField(value.text, text: $typed)
                .keyboardType(.numbersAndPunctuation)
                .autocorrectionDisabled()
            Button(LocalizedStringResource("Set", comment: "In the alert that types a slider's value: sets it.")) {
                typing.apply(typed)
            }
            Button(
                LocalizedStringResource("Cancel", comment: "In the alert that types a slider's value: closes it, and nothing changes."),
                role: .cancel) {}
        }
        .onChange(of: typingScope) { typing = nil }
    }

    private var spokenValue: Text {
        changed ? Text(verbatim: value.text + ", ") + Text(EditedDot.changed) : Text(verbatim: value.text)
    }

    private func startTyping() {
        guard let apply = value.beginTyping() else { return }
        typed = ""
        typing = Typing(apply: apply)
    }

    private func reset() {
        value.reset()
        resets += 1
    }

    private var header: some View {
        HStack(spacing: 6) {
            Text(title)
                .onTapGesture(count: 2, perform: reset)
            if changed { EditedDot() }
            Spacer(minLength: 4)
            if ruler?.fine == true {
                Text(LocalizedStringResource("Fine", comment: "Beside a ruler slider's value while it is pulled up: it moves a quarter as fast."))
                    .font(.caption2.weight(.semibold))
                    .foregroundStyle(Kit.on)
            }
            Button(action: startTyping) {
                Text(verbatim: value.text)
                    .monospacedDigit()
                    .foregroundStyle(value.isDefault ? .secondary : .primary)
                    // A finger's room, the row as tall as its text.
                    .padding(.vertical, 12)
                    .padding(.leading, 24)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .padding(.vertical, -12)
        }
        .lineLimit(1)
    }

    // MARK: Track

    private var trackRow: some View {
        let position = Binding<Double>(
            get: { trackDrag ?? value.position(value.current) },
            set: { p in
                trackDrag = p
                value.set(value.number(p))
            })
        let editing = { (on: Bool) in
            onEditing(on)
            if !on {
                trackDrag = nil
                value.commit()
            }
        }
        return VStack(spacing: 2) {
            header
            Group {
                if let trackGradient {
                    ColoredSliderTrack(
                        position: position,
                        neutralPosition: value.neutral.map { value.position($0) },
                        gradient: trackGradient,
                        onEditingChanged: editing,
                        onCrossNeutral: { holds += 1 })
                        .frame(height: 32)
                } else if let neutral = value.neutral {
                    Slider(
                        value: position, in: 0...1, neutralValue: value.position(neutral),
                        label: { Text(title) }, onEditingChanged: editing)
                } else {
                    Slider(value: position, in: 0...1, label: { Text(title) }, onEditingChanged: editing)
                }
            }
            .overlay(alignment: .leading) {
                if let mark, abs(mark - value.current) > value.step / 2 {
                    GeometryReader { geometry in
                        // Not the edited color: it marks another value.
                        Rectangle()
                            .fill(.secondary)
                            .frame(width: 2, height: 10)
                            // The track runs between the thumb's centers.
                            .position(
                                x: 14 + (geometry.size.width - 28) * value.position(mark),
                                y: geometry.size.height / 2)
                    }
                    .allowsHitTesting(false)
                }
            }
        }
    }

    // MARK: Ruler

    /// Points between ticks.
    private static let tickGap: CGFloat = 7
    /// The pull up that turns fine dragging on, and where it turns off.
    private static let fineOn: CGFloat = 56
    private static let fineOff: CGFloat = 42

    private struct RulerDrag {
        /// Where the finger has the ruler, in ticks, before snapping.
        var raw: Double
        var lastX: CGFloat
        var tick: Int
        var fine: Bool
    }

    /// The ruler's ticks: even in position, the finest a multiple of
    /// `step`, no more than about 200.
    private var tickCount: Int {
        let steps = (value.range.upperBound - value.range.lowerBound) / max(value.step, .ulpOfOne)
        for every in [1.0, 2, 5, 10, 20, 50, 100, 200, 500, 1000] where steps / every <= 200 {
            return max(Int((steps / every).rounded()), 1)
        }
        return 200
    }

    /// The tick that holds neutral exactly, if any.
    private var neutralTick: Int? {
        value.neutral.map { Int((value.position($0) * Double(tickCount)).rounded()) }
    }

    private func tickValue(_ tick: Int) -> Double {
        if tick == neutralTick, let neutral = value.neutral { return neutral }
        return value.number(Double(tick) / Double(tickCount))
    }

    /// Where the needle sits, in ticks.
    private var needle: Double {
        if let ruler { return Double(ruler.tick) }
        if let neutral = value.neutral, value.current == neutral, let neutralTick { return Double(neutralTick) }
        return value.position(value.current) * Double(tickCount)
    }

    private var rulerRow: some View {
        VStack(spacing: 6) {
            header
            Canvas { context, size in
                let gap = Self.tickGap
                let middle = size.width / 2
                let at = CGFloat(needle) * gap
                let half = Int((middle / gap).rounded(.up)) + 1
                let center = Int(needle.rounded())
                let origin = neutralTick ?? 0
                for tick in max(0, center - half)...min(tickCount, center + half) {
                    let x = middle + CGFloat(tick) * gap - at
                    let isOrigin = tick == origin
                    let isMajor = (tick - origin) % 10 == 0
                    let height: CGFloat = isOrigin ? 20 : (isMajor ? 14 : 8)
                    let rect = CGRect(x: x - 0.75, y: (size.height - height) / 2, width: 1.5, height: height)
                    let fade = 1 - min(abs(x - middle) / middle, 1)
                    context.fill(
                        Path(roundedRect: rect, cornerRadius: 0.75),
                        with: .color(isOrigin ? Kit.on : Color.white.opacity((isMajor ? 0.28 : 0.16) + 0.55 * fade)))
                }
                let line = CGRect(x: middle - 1, y: 0, width: 2, height: size.height)
                context.fill(Path(roundedRect: line, cornerRadius: 1), with: .color(.white))
            }
            .frame(height: 36)
            .contentShape(Rectangle())
            .onTapGesture(count: 2, perform: reset)
            .gesture(rulerDrag)
        }
    }

    private var rulerDrag: some Gesture {
        DragGesture(minimumDistance: 3)
            .onChanged { touch in
                let count = tickCount
                var now = ruler ?? {
                    let start = needle
                    return RulerDrag(raw: start, lastX: touch.startLocation.x, tick: Int(start.rounded()), fine: false)
                }()
                if ruler == nil { onEditing(true) }
                let pulled = abs(touch.location.y - touch.startLocation.y)
                let wasFine = now.fine
                if !now.fine, pulled > Self.fineOn {
                    now.fine = true
                } else if now.fine, pulled < Self.fineOff {
                    now.fine = false
                }
                if now.fine != wasFine { fineToggles += 1 }
                let moved = -Double((touch.location.x - now.lastX) / Self.tickGap) * (now.fine ? 0.25 : 1)
                now.lastX = touch.location.x
                now.raw = min(max(now.raw + moved, 0), Double(count))
                let next = Int(now.raw.rounded())
                if next != now.tick {
                    if next == neutralTick {
                        holds += 1
                    } else if next == 0 || next == count {
                        edges += 1
                    } else {
                        ticks += 1
                    }
                    now.tick = next
                    value.set(tickValue(next))
                }
                ruler = now
            }
            .onEnded { _ in
                ruler = nil
                value.commit()
                onEditing(false)
            }
    }
}

/// Native `UISlider` with a semantic gradient track and neutral detent tick,
/// keeping the system Liquid Glass thumb and ScrollView gesture cooperation.
private struct ColoredSliderTrack: UIViewRepresentable {
    @Binding var position: Double
    let neutralPosition: Double?
    let gradient: ParamTrackGradient
    let onEditingChanged: (Bool) -> Void
    let onCrossNeutral: () -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(self)
    }

    func makeUIView(context: Context) -> ColoredUISlider {
        let slider = ColoredUISlider()
        slider.minimumValue = 0
        slider.maximumValue = 1
        slider.isContinuous = true
        slider.value = Float(min(max(position, 0), 1))
        slider.apply(gradient: gradient, neutral: neutralPosition)
        slider.addTarget(context.coordinator, action: #selector(Coordinator.changed(_:)), for: .valueChanged)
        slider.addTarget(context.coordinator, action: #selector(Coordinator.began(_:)), for: .touchDown)
        slider.addTarget(
            context.coordinator, action: #selector(Coordinator.ended(_:)),
            for: [.touchUpInside, .touchUpOutside, .touchCancel])
        return slider
    }

    func updateUIView(_ slider: ColoredUISlider, context: Context) {
        context.coordinator.parent = self
        slider.apply(gradient: gradient, neutral: neutralPosition)
        let target = Float(min(max(position, 0), 1))
        if !context.coordinator.dragging, abs(slider.value - target) > 0.0005 {
            slider.value = target
        }
    }

    final class Coordinator: NSObject {
        var parent: ColoredSliderTrack
        var dragging = false
        private var lastValue: Double = 0

        init(_ parent: ColoredSliderTrack) {
            self.parent = parent
            self.lastValue = parent.position
        }

        @objc func began(_ slider: UISlider) {
            dragging = true
            lastValue = Double(slider.value)
            parent.onEditingChanged(true)
        }

        @objc func changed(_ slider: UISlider) {
            var next = Double(slider.value)
            if let neutral = parent.neutralPosition {
                let crossed = (lastValue < neutral && next >= neutral)
                    || (lastValue > neutral && next <= neutral)
                if abs(next - neutral) < 0.012 {
                    next = neutral
                    slider.value = Float(neutral)
                }
                if crossed {
                    parent.onCrossNeutral()
                }
            }
            lastValue = next
            parent.position = next
        }

        @objc func ended(_ slider: UISlider) {
            guard dragging else { return }
            dragging = false
            parent.onEditingChanged(false)
        }
    }
}

private final class ColoredUISlider: UISlider {
    private let gradientLayer = CAGradientLayer()
    private let neutralTick = CALayer()
    private var lastGradient: ParamTrackGradient?
    private var neutralPosition: Double?

    private static let clearTrackImage: UIImage = {
        UIGraphicsImageRenderer(size: CGSize(width: 1, height: 1)).image { _ in }
    }()

    override init(frame: CGRect) {
        super.init(frame: frame)
        setMinimumTrackImage(Self.clearTrackImage, for: .normal)
        setMaximumTrackImage(Self.clearTrackImage, for: .normal)
        minimumTrackTintColor = .clear
        maximumTrackTintColor = .clear

        gradientLayer.startPoint = CGPoint(x: 0, y: 0.5)
        gradientLayer.endPoint = CGPoint(x: 1, y: 0.5)
        gradientLayer.cornerRadius = 3
        gradientLayer.masksToBounds = true
        gradientLayer.borderWidth = 0.5
        gradientLayer.borderColor = UIColor.white.withAlphaComponent(0.14).cgColor
        gradientLayer.zPosition = -2
        layer.addSublayer(gradientLayer)

        neutralTick.backgroundColor = UIColor.white.withAlphaComponent(0.72).cgColor
        neutralTick.cornerRadius = 1
        neutralTick.zPosition = -1
        neutralTick.isHidden = true
        layer.addSublayer(neutralTick)
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    func apply(gradient: ParamTrackGradient, neutral: Double?) {
        let gradientChanged = gradient != lastGradient
        let neutralChanged = neutral != neutralPosition
        guard gradientChanged || neutralChanged else { return }
        if gradientChanged {
            lastGradient = gradient
            CATransaction.begin()
            CATransaction.setDisableActions(true)
            gradientLayer.colors = gradient.stops.map { $0.color.cgColor }
            gradientLayer.locations = gradient.stops.map { NSNumber(value: Double($0.location)) }
            CATransaction.commit()
        }
        if neutralChanged {
            neutralPosition = neutral
            neutralTick.isHidden = neutral == nil
            setNeedsLayout()
        }
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        let track = trackRect(forBounds: bounds)
        let height: CGFloat = 6
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        gradientLayer.frame = CGRect(
            x: track.minX, y: track.midY - height / 2,
            width: track.width, height: height)
        if let neutral = neutralPosition {
            let clamped = CGFloat(min(max(neutral, 0), 1))
            let x = track.minX + track.width * clamped
            neutralTick.frame = CGRect(x: x - 1, y: track.midY - 6, width: 2, height: 12)
            neutralTick.isHidden = false
        } else {
            neutralTick.isHidden = true
        }
        CATransaction.commit()
    }
}
