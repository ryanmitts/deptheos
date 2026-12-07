import SwiftUI
@preconcurrency import DeptheosEngine

/// Adjust's Crop tool: the crop's shape, angle, turn, flip and reset; the
/// crop itself is dragged on the photo, and a drag outside it turns the
/// photo too. Each change is one undoable step, the engine's
/// (`reframeTurned`, `reframeFlipped`, `CropFrame`).
struct AdjustCropDeck: View {
    @Environment(AppModel.self) private var model
    @Binding var aspect: CropAspect
    /// The Custom Ratio alert is up, over `typed`.
    @State private var typing = false
    @State private var typed = ""

    private var adjust: AdjustModel { model.adjust }

    var body: some View {
        let whole = Reframe(angle: 0, crop: nil, flip: .none, turn: .none)
        let reframe = adjust.value?.reframe() ?? whole
        VStack(spacing: 10) {
            ScrollView(.horizontal) {
                HStack(spacing: 6) {
                    ForEach(cropAspects(), id: \.self) { choice in
                        // A ratio shows the way it is turned now.
                        let turned = aspect == cropAspectTurned(aspect: choice)
                        KitChip(title: .app(Self.name(turned ? aspect : choice)), value: nil, on: aspect == choice || turned, edited: false) {
                            pick(choice, reframe: reframe)
                        }
                    }
                    customButton
                    if cropAspectSwaps(aspect: aspect) {
                        KitIconButton(
                            LocalizedStringResource("Swap Width and Height", comment: "Adjust's Crop tool: turns the crop's shape, 4:5 to 5:4."),
                            symbol: "arrow.left.arrow.right"
                        ) { pick(cropAspectTurned(aspect: aspect), reframe: reframe) }
                            .keyboardShortcut("x", modifiers: [])
                            .disabled(model.editingText)
                    }
                }
                .padding(.trailing, 12)
            }
            .scrollIndicators(.hidden)
            .kitScrollFade()
            if let angle = adjust.panel?.angle, let value = adjust.value {
                AdjustSliderRow(control: .angle(angle), value: value, style: .ruler)
            }
            HStack(spacing: 4) {
                button(
                    LocalizedStringResource("Turn Left", comment: "Adjust's Crop tool: a quarter turn counterclockwise."),
                    symbol: "rotate.left", id: "adjust-turn-left"
                ) { turn(right: false, reframe) }
                    .keyboardShortcut("[", modifiers: .command)
                button(
                    LocalizedStringResource("Turn Right", comment: "Adjust's Crop tool: a quarter turn clockwise."),
                    symbol: "rotate.right", id: "adjust-turn-right"
                ) { turn(right: true, reframe) }
                    .keyboardShortcut("]", modifiers: .command)
                button(
                    LocalizedStringResource("Flip Horizontal", comment: "Adjust's Crop tool: mirrors the photo left to right."),
                    symbol: "arrow.left.and.right.righttriangle.left.righttriangle.right", id: "adjust-flip-horizontal"
                ) { change(reframe, to: reframeFlipped(reframe: reframe, vertical: false)) }
                button(
                    LocalizedStringResource("Flip Vertical", comment: "Adjust's Crop tool: mirrors the photo top to bottom."),
                    symbol: "arrow.up.and.down.righttriangle.up.righttriangle.down", id: "adjust-flip-vertical"
                ) { change(reframe, to: reframeFlipped(reframe: reframe, vertical: true)) }
                guideMenu
                Spacer(minLength: 0)
                button(
                    LocalizedStringResource("Reset Crop", comment: "Adjust's Crop tool: the whole photo, unstraightened, unturned and unflipped."),
                    symbol: "arrow.counterclockwise", id: "adjust-reset-crop"
                ) {
                    aspect = .original
                    change(reframe, to: whole)
                }
                .disabled(reframe == whole)
            }
        }
        .alert(
            Text("Custom Ratio", comment: "Title of the alert that takes a typed shape for Adjust's crop."),
            isPresented: $typing
        ) {
            TextField(text: $typed, prompt: Text(verbatim: "2.39:1")) {
                Text("Width:Height", comment: "Custom Ratio alert: what its field takes, as in 2.39:1.")
            }
            .keyboardType(.numbersAndPunctuation)
            Button(LocalizedStringResource("Cancel", comment: "Custom Ratio alert: closes it, the crop as it was."), role: .cancel) {}
            Button(LocalizedStringResource("Set", comment: "Custom Ratio alert: gives the crop the shape typed.")) {
                if let choice = cropAspectParse(text: typed) { pick(choice, reframe: reframe) }
            }
            .disabled(cropAspectParse(text: typed) == nil)
        } message: {
            Text("Type a ratio as width:height, such as 5:7 or 2.39:1, no longer than 20:1.", comment: "Custom Ratio alert: what can be typed.")
        }
    }

    /// Takes a typed ratio; shows it while it is the crop's.
    private var customButton: some View {
        let sides = isCustom ? cropAspectSides(aspect: aspect) : nil
        let title: UserText = sides.map { .verbatim("\($0.width):\($0.height)") }
            ?? .app(LocalizedStringResource("Custom…", comment: "Adjust's Crop tool: opens an alert that takes a typed shape, such as 2.39:1."))
        return KitChip(title: title, value: nil, on: isCustom, edited: false) {
            typed = cropAspectSides(aspect: aspect).map { "\($0.width):\($0.height)" } ?? ""
            typing = true
        }
        .accessibilityIdentifier("adjust-aspect-custom")
    }

    private var isCustom: Bool {
        if case .custom = aspect { true } else { false }
    }

    /// The lines drawn over the crop, remembered.
    private var guideMenu: some View {
        @Bindable var preferences = model.preferences
        return Menu {
            Picker(
                LocalizedStringResource("Guide", comment: "Adjust's Crop tool: the menu of the lines drawn over the crop, such as Thirds."),
                selection: $preferences.crop.guide
            ) {
                ForEach(cropGuides(), id: \.self) { guide in
                    Text(verbatim: AppWords.words.cropGuideLabel(guide: guide)).tag(guide)
                }
            }
        } label: {
            Image(systemName: "grid")
                .font(.body.weight(.medium))
                .frame(width: Kit.control, height: Kit.control)
                .background(Kit.fill, in: Circle())
                .contentShape(Circle())
        }
        .buttonStyle(KitPress())
        .accessibilityLabel(LocalizedStringResource("Guide", comment: "Adjust's Crop tool: the menu of the lines drawn over the crop, such as Thirds."))
        .accessibilityIdentifier("adjust-crop-guide")
    }

    /// "Original", "Free", "4:5".
    static func name(_ aspect: CropAspect) -> LocalizedStringResource {
        if let sides = cropAspectSides(aspect: aspect) {
            return LocalizedStringResource(
                "\(sides.width):\(sides.height)",
                comment: "Adjust's Crop tool: a crop shape. The placeholders are its sides, as in 4:5.")
        }
        return aspect == .free
            ? LocalizedStringResource("Free", comment: "Adjust's Crop tool: the crop takes any shape.")
            : LocalizedStringResource("Original", comment: "Adjust's Crop tool: the crop keeps the photo's own shape.")
    }

    private func button(
        _ title: LocalizedStringResource, symbol: String, id: String, action: @escaping () -> Void
    ) -> some View {
        KitIconButton(title, symbol: symbol, action: action)
            .help(title)
            .accessibilityIdentifier(id)
    }

    /// A quarter turn as shown, the shape turned with the picture.
    private func turn(right: Bool, _ reframe: Reframe) {
        aspect = cropAspectTurned(aspect: aspect)
        change(reframe, to: reframeTurned(reframe: reframe, right: right))
    }

    /// The crop the largest of `choice`'s shape inside the one now.
    private func pick(_ choice: CropAspect, reframe: Reframe) {
        aspect = choice
        guard let stack = model.result?.stack else { return }
        let stored = stack.storedSize
        let frame = CropFrame(width: stored.width, height: stored.height, reframe: reframe)
        change(reframe, to: frame.reframed(area: frame.shaped(area: frame.area(), aspect: choice)))
    }

    private func change(_ reframe: Reframe, to next: Reframe) {
        guard next != reframe else { return }
        adjust.setReframe(next)
        adjust.commit()
    }
}
