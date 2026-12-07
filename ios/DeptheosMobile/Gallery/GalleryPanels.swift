#if DEBUG
import SwiftUI

/// A control that is on while held, with a VoiceOver tap-to-toggle fallback
/// (matching design/README.md).
struct KitHold<Label: View>: View {
    @Binding var pressing: Bool
    let name: String
    @ViewBuilder var label: Label

    var body: some View {
        label
            .foregroundStyle(pressing ? Color.white : .primary)
            .background(pressing ? Kit.selected : Kit.fill, in: Capsule())
            .overlay {
                if pressing { Capsule().strokeBorder(Kit.selectedBorder, lineWidth: 1) }
            }
            .contentShape(Capsule())
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { _ in if !pressing { pressing = true } }
                    .onEnded { _ in pressing = false })
            .accessibilityLabel(T(name))
            .accessibilityAddTraits(.isButton)
            .accessibilityAddTraits(pressing ? .isSelected : [])
            .accessibilityAction { pressing.toggle() }
    }
}

/// The focus rail as the app draws it: a tick per frame as tall as its
/// share of the result, frames left out in a lane underneath, a dot over a
/// frame painted from, and over the depth map its colors.
struct GalleryRail: View {
    @Bindable var space: Workspace
    let label: String
    let value: String
    /// Sets `shownFrame` too: the frame alone in the result's place.
    var alone = false
    var legend = false
    var marks: Set<Int> = []
    var onScrubbing: (Bool) -> Void = { _ in }

    @State private var scrubbing = false
    private let lane: CGFloat = 9

    var body: some View {
        VStack(spacing: 4) {
            HStack {
                T(label).font(Kit.label)
                Spacer()
                T(value).font(Kit.value).foregroundStyle(.secondary)
            }
            GeometryReader { geo in
                Canvas { context, size in draw(&context, size) }
                    .contentShape(Rectangle())
                    .gesture(
                        DragGesture(minimumDistance: 0)
                            .onChanged { touch in
                                if !scrubbing {
                                    scrubbing = true
                                    onScrubbing(true)
                                }
                                let index = min(max(Int(touch.location.x / max(geo.size.width, 1) * 66), 0), 65)
                                if space.partner != index || (alone && space.shownFrame != index) {
                                    space.partner = index
                                    if alone { space.shownFrame = index }
                                }
                            }
                            .onEnded { _ in
                                scrubbing = false
                                onScrubbing(false)
                            })
            }
            .frame(height: 50)
        }
        .sensoryFeedback(.selection, trigger: space.partner)
        .accessibilityElement()
        .accessibilityLabel(T(label))
        .accessibilityValue(T(value))
        .accessibilityAdjustableAction { direction in
            let delta = direction == .increment ? 1 : -1
            let next = min(max(space.partner + delta, 0), 65)
            space.partner = next
            if alone { space.shownFrame = next }
        }
    }

    private func draw(_ context: inout GraphicsContext, _ size: CGSize) {
        let step = size.width / 66, floor = size.height - lane - 3
        let chosen = alone ? space.shownFrame : space.partner
        for index in 0..<66 {
            let x = (CGFloat(index) + 0.5) * step
            let out = space.excluded.contains(index)
            let share = space.shares.indices.contains(index) ? space.shares[index] : 0.3
            let on = chosen == index
            if out {
                let tick = CGRect(x: x - 1, y: size.height - lane + 2, width: 2, height: lane - 2)
                context.fill(Path(roundedRect: tick, cornerRadius: 1), with: .color(.white.opacity(on ? 0.9 : 0.3)))
            } else {
                // Linear share scaling preserves contrast between low- and high-contribution frames.
                let tall = share <= 0.01 ? 3 : 4 + (floor - 10) * share
                let wide: CGFloat = on ? 3.5 : 2
                let tick = CGRect(x: x - wide / 2, y: floor - tall, width: wide, height: tall)
                let color = on ? Color.white : legend ? Workspace.legend(index) : Color.white.opacity(0.55)
                context.fill(Path(roundedRect: tick, cornerRadius: 1), with: .color(color))
            }
            if marks.contains(index) {
                context.fill(Path(ellipseIn: CGRect(x: x - 2, y: 0, width: 4, height: 4)), with: .color(Color.edited))
            }
        }
        if let chosen {
            let x = (CGFloat(chosen) + 0.5) * step
            context.fill(
                Path(roundedRect: CGRect(x: x - 5, y: floor + 1.5, width: 10, height: 2.5), cornerRadius: 1.25),
                with: .color(Kit.on))
        }
    }
}

// MARK: - Stack

/// What a stack is made from and how: the frames as a strip, the method,
/// its one slider, and Stack. In place of the Frames and Stack Settings sheets.
struct GalleryStackPanel: View {
    @Bindable var space: Workspace
    let finish: () -> Void

    @Environment(\.kitShort) private var short
    @Environment(\.kitRoomy) private var roomy

    /// The side bar has the frames, so the strip is away.
    private var beside: Bool { roomy && space.sidebarOpen }

    var body: some View {
        VStack(spacing: short ? Kit.gap : Kit.pad) {
            if case let .stacking(done) = space.run {
                HStack(spacing: Kit.pad) {
                    VStack(alignment: .leading, spacing: 6) {
                        T("Stacking · frame \(Int(done * 66)) of 66").font(Kit.value)
                        ProgressView(value: done).tint(Kit.on)
                    }
                    KitPill(title: "Cancel") { space.run = space.renders.isEmpty ? .setup : .stacked }
                }
            } else {
                KitTabs(tabs: Workspace.methods.map { KitTab(id: $0, title: $0) }, selection: $space.method)
                ParamSlider(
                    label: Workspace.smoothness.name, value: space.setting(Workspace.smoothness),
                    range: Workspace.smoothness.range, reset: Workspace.smoothness.reset,
                    format: Workspace.smoothness.text, look: space.look)
                if !beside {
                    HStack(spacing: 6) {
                        GalleryAddMenu()
                        strip
                    }
                }
                HStack(spacing: 6) {
                    VStack(alignment: .leading, spacing: 1) {
                        T("\(66 - space.excluded.count) of 66").font(Kit.value)
                        T(beside ? "frames included" : "Hold a frame for more")
                            .font(.caption2).foregroundStyle(.secondary)
                    }
                    .lineLimit(1)
                    Spacer(minLength: 0)
                    actions
                }
            }
        }
        .sheet(isPresented: $space.listOpen) { FrameList(space: space) }
    }

    /// The frames by name (a sheet, or the side bar where there is room), the rest, and Stack.
    @ViewBuilder private var actions: some View {
        KitIconButton(
            symbol: roomy ? "sidebar.left" : "list.bullet", name: "All Frames", on: roomy && space.sidebarOpen
        ) {
            if roomy { space.sidebarOpen.toggle() } else { space.listOpen = true }
        }
        more
        KitPill(title: space.stacked ? "Stack Again" : "Stack", prominent: true) { stack() }
    }

    /// What the Frames sheet's overflow menu holds today.
    private var more: some View {
        Menu {
            Section {
                Button { space.excluded = [] } label: { T("Include All") }
                Button { space.excluded = Set(0..<66) } label: { T("Exclude All") }
                Button { space.excluded = Set((0..<66).filter { $0 % 2 == 1 }) } label: { T("Keep Every 2nd") }
            }
            Section {
                Button {} label: { T("Sort by Name") }
                Button {} label: { T("Sort by Date") }
                Button(role: .destructive) {} label: { T("Remove All Frames") }
            }
        } label: {
            Image(systemName: "ellipsis")
                .font(.body.weight(.medium))
                .frame(width: Kit.control, height: Kit.control)
                .background(Kit.fill, in: Circle())
        }
        .foregroundStyle(.primary)
        .accessibilityLabel(T("More"))
    }

    private var strip: some View {
        ScrollView(.horizontal) {
            LazyHStack(spacing: 3) {
                ForEach(0..<66, id: \.self) { index in
                    let out = space.excluded.contains(index)
                    Button {
                        space.show(index)
                    } label: {
                        Group {
                            if space.thumbs.indices.contains(index) {
                                Image(uiImage: space.thumbs[index]).resizable().scaledToFill()
                            } else {
                                Color.white.opacity(0.08)
                            }
                        }
                        .frame(width: 44, height: 44)
                        .clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))
                        .opacity(out ? 0.25 : 1)
                        .overlay {
                            if out { Image(systemName: "eye.slash").font(.caption).foregroundStyle(.white) }
                        }
                        .overlay {
                            if space.shownFrame == index {
                                RoundedRectangle(cornerRadius: 6, style: .continuous).strokeBorder(Kit.on, lineWidth: 2.5)
                            }
                        }
                    }
                    .buttonStyle(KitPress())
                    .contextMenu {
                        Button { space.toggle(index) } label: {
                            Label { T(out ? "Include" : "Exclude") } icon: { Image(systemName: out ? "eye" : "eye.slash") }
                        }
                        Button { space.excluded.formUnion(0..<index) } label: { T("Exclude Frames Before") }
                        Button { space.excluded.formUnion((index + 1)..<66) } label: { T("Exclude Frames After") }
                        Button(role: .destructive) {} label: { T("Remove") }
                    }
                    .accessibilityLabel(T("Frame \(index + 1)"))
                }
            }
        }
        .scrollIndicators(.hidden)
        .frame(height: 44)
        .clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))
    }

    private func stack() {
        space.shownFrame = nil
        space.run = .stacking(0)
        Task {
            for step in 1...30 {
                try? await Task.sleep(for: .milliseconds(50))
                guard case .stacking = space.run else { return }
                space.run = .stacking(Double(step) / 30)
            }
            finish()
            // Re-stacking starts unpainted while keeping adjustments (matching production).
            space.edit.strokes = []
            space.retouchUndone = []
            space.retouchRedone = []
            space.tool = .view
        }
    }
}

/// Where a stack starts: its own button, wherever the frames are listed.
/// Uses a plain system label inside `.toolbar` so the bar doesn't double-wrap a capsule.
struct GalleryAddMenu: View {
    var toolbar = false

    var body: some View {
        Menu {
            Button {} label: { Label { T("Photos") } icon: { Image(systemName: "photo.on.rectangle") } }
            Button {} label: { Label { T("Files") } icon: { Image(systemName: "folder") } }
            Button {} label: { Label { T("Take a Burst") } icon: { Image(systemName: "camera") } }
        } label: {
            if toolbar {
                Label { T("Add") } icon: { Image(systemName: "plus") }
            } else {
                HStack(spacing: 4) {
                    Image(systemName: "plus").font(.subheadline.weight(.bold))
                    T("Add").font(Kit.strong)
                }
                .padding(.horizontal, 13)
                .frame(height: Kit.control)
                .background(Kit.on.opacity(0.22), in: Capsule())
                .overlay { Capsule().strokeBorder(Kit.on.opacity(0.6), lineWidth: 1) }
            }
        }
        .foregroundStyle(.primary)
        .accessibilityLabel(T("Add Frames"))
    }
}

/// Every frame by name, for the work a strip is too small for.
private struct FrameRows: View {
    @Bindable var space: Workspace
    var clear = false

    var body: some View {
        List(0..<66, id: \.self) { index in
            let out = space.excluded.contains(index)
            HStack(spacing: 12) {
                T("\(index + 1)").font(Kit.value).foregroundStyle(.secondary)
                    .frame(width: 26, alignment: .trailing)
                if space.thumbs.indices.contains(index) {
                    Image(uiImage: space.thumbs[index]).resizable().scaledToFill()
                        .frame(width: 36, height: 36)
                        .clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))
                }
                T(Workspace.name(index)).font(Kit.label).lineLimit(1)
                Spacer()
                Button { space.toggle(index) } label: {
                    Image(systemName: out ? "eye.slash" : "eye")
                        .frame(width: Kit.control, height: Kit.control)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.borderless)
                .accessibilityLabel(T(out ? "Include Frame \(index + 1)" : "Exclude Frame \(index + 1)"))
            }
            .opacity(out ? 0.5 : 1)
            .contentShape(Rectangle())
            .onTapGesture { space.show(index) }
            .listRowBackground(
                space.shownFrame == index
                    ? Kit.on.opacity(0.25) : clear ? Color.clear : Color(.secondarySystemGroupedBackground))
        }
        .listStyle(.plain)
        .scrollContentBackground(clear ? .hidden : .automatic)
    }
}

/// A render's picture, starred and ringed when shown.
struct GalleryRenderThumb: View {
    let space: Workspace
    let width: CGFloat
    let height: CGFloat
    let starred: Bool
    let on: Bool

    var body: some View {
        Group {
            if let result = space.result {
                Image(uiImage: result).resizable().scaledToFill()
            } else {
                Color.white.opacity(0.08)
            }
        }
        .frame(width: width, height: height)
        .clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))
        .overlay(alignment: .topTrailing) {
            if starred {
                Image(systemName: "star.fill").font(.caption2).foregroundStyle(.yellow)
                    .padding(3).shadow(color: .black, radius: 1)
            }
        }
        .overlay {
            if on { RoundedRectangle(cornerRadius: 6, style: .continuous).strokeBorder(Kit.on, lineWidth: 2.5) }
        }
    }
}

/// The stack's renders by name, newest first, each with its method and settings.
private struct RenderRows: View {
    @Bindable var space: Workspace
    var clear = false

    var body: some View {
        List(Array(space.renders.indices.reversed()), id: \.self) { index in
            let starred = space.starred.contains(index)
            HStack(spacing: 12) {
                GalleryRenderThumb(space: space, width: 54, height: 36, starred: false, on: false)
                VStack(alignment: .leading, spacing: 2) {
                    T(space.renders[index] + (starred ? " ★" : "")).font(Kit.label)
                    T(space.renderLines.indices.contains(index) ? space.renderLines[index] : "")
                        .font(.caption).foregroundStyle(.secondary)
                }
                Spacer()
                Button {
                    if starred { space.starred.remove(index) } else { space.starred.insert(index) }
                } label: {
                    Image(systemName: starred ? "star.fill" : "star")
                        .frame(width: Kit.control, height: Kit.control)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.borderless)
                .accessibilityLabel(T(starred ? "Unstar \(space.renders[index])" : "Star \(space.renders[index])"))
            }
            .contentShape(Rectangle())
            .onTapGesture {
                space.render = index
                space.shownFrame = nil
            }
            .listRowBackground(
                space.render == index
                    ? Kit.on.opacity(0.25) : clear ? Color.clear : Color(.secondarySystemGroupedBackground))
        }
        .listStyle(.plain)
        .scrollContentBackground(clear ? .hidden : .automatic)
    }
}

/// Frames | Renders, at the head of the stack's sources.
private struct SourcesSwitch: View {
    @Bindable var space: Workspace

    var body: some View {
        KitTabs(
            tabs: Workspace.Sources.allCases.map { KitTab(id: $0, title: $0.rawValue) }, selection: $space.sources)
    }
}

/// The rows in a sheet: a phone, a folding one open included.
private struct FrameList: View {
    @Bindable var space: Workspace

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                SourcesSwitch(space: space).padding(.horizontal, Kit.pad).padding(.bottom, Kit.gap)
                if space.sources == .frames { FrameRows(space: space) } else { RenderRows(space: space) }
            }
            .navigationTitle(T(space.sources.rawValue))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) { GalleryAddMenu(toolbar: true) }
                ToolbarItem(placement: .confirmationAction) {
                    Button { space.listOpen = false } label: { T("Done") }
                }
            }
        }
        .presentationDetents([.medium, .large])
    }
}

/// The rows in a side bar: a window with room for one, an iPad's.
struct FrameSidebar: View {
    @Bindable var space: Workspace

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                VStack(alignment: .leading, spacing: 1) {
                    T("Hornet").font(.headline)
                    T("\(66 - space.excluded.count) of 66 frames · \(space.renders.count) renders")
                        .font(.caption).foregroundStyle(.secondary)
                }
                Spacer()
                GalleryAddMenu()
            }
            .padding(Kit.pad)
            SourcesSwitch(space: space).padding(.horizontal, Kit.pad).padding(.bottom, Kit.gap)
            if space.sources == .frames {
                FrameRows(space: space, clear: true)
            } else {
                RenderRows(space: space, clear: true)
            }
        }
        .background(Color.hud.ignoresSafeArea())
    }
}

// MARK: - View

/// Which render, starred or not, how it is laid out, and the frames to
/// scrub: alone in Result, as what the result is compared with otherwise.
struct GalleryViewPanel: View {
    @Bindable var space: Workspace

    private var alone: Bool { space.layout == "Result" }

    @Environment(\.kitShort) private var short

    var body: some View {
        VStack(spacing: short ? Kit.gap : Kit.pad) {
            HStack(spacing: Kit.gap) {
                renderStrip
                marks
            }
            layouts
            GalleryRail(
                space: space,
                label: alone ? "Frames" : space.layout == "Depth Map" ? "Depth Map" : "Compare with",
                value: alone && space.shownFrame == nil ? "Result" : "Frame \(space.partner + 1) of 66",
                alone: alone, legend: space.layout == "Depth Map")
        }
    }

    /// The stack's renders, newest first: a tap shows one, a hold has the rest.
    private var renderStrip: some View {
        ScrollView(.horizontal) {
            LazyHStack(spacing: 6) {
                ForEach(Array(space.renders.indices.reversed()), id: \.self) { index in
                    let on = space.render == index, starred = space.starred.contains(index)
                    Button { space.render = index } label: {
                        VStack(spacing: 3) {
                            GalleryRenderThumb(space: space, width: 62, height: 40, starred: starred, on: on)
                            T(space.renders[index]).font(.caption2.weight(on ? .semibold : .regular))
                                .foregroundStyle(on ? .primary : .secondary).lineLimit(1)
                        }
                    }
                    .buttonStyle(KitPress())
                    .contextMenu {
                        Button {
                            if starred { space.starred.remove(index) } else { space.starred.insert(index) }
                        } label: {
                            Label { T(starred ? "Unstar" : "Star") } icon: {
                                Image(systemName: starred ? "star.slash" : "star")
                            }
                        }
                        Button {} label: { Label { T("Compare with This") } icon: { Image(systemName: "square.split.2x1") } }
                        Button {} label: { Label { T("Info") } icon: { Image(systemName: "info.circle") } }
                        Button(role: .destructive) {} label: { Label { T("Delete") } icon: { Image(systemName: "trash") } }
                    }
                    .accessibilityLabel(T(space.renders[index]))
                }
            }
        }
        .scrollIndicators(.hidden)
        .frame(height: 58)
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    @ViewBuilder private var marks: some View {
        if space.layout == "Flicker" {
            KitPill(title: "Flip", symbol: "arrow.left.arrow.right") { space.flipped.toggle() }
        }
        let starred = space.starred.contains(space.render)
        KitIconButton(symbol: starred ? "star.fill" : "star", name: "Star", on: starred) {
            if starred { space.starred.remove(space.render) } else { space.starred.insert(space.render) }
        }
    }

    private var layouts: some View {
        ScrollView(.horizontal) {
            HStack(spacing: 6) {
                ForEach(Workspace.layouts, id: \.self) { layout in
                    KitChip(title: layout, on: space.layout == layout) {
                        space.layout = layout
                        space.shownFrame = nil
                        space.flipped = false
                    }
                }
            }
            .padding(.trailing, 14)
        }
        .scrollIndicators(.hidden)
        .kitScrollFade()
    }
}

// MARK: - Retouch

/// Brush or Eraser, the eye held to see the source, Sharpest Frame, and
/// one slider for whichever of the source and the brush's numbers is chosen.
struct GalleryRetouchPanel: View {
    @Bindable var space: Workspace

    @Environment(\.kitShort) private var short

    var body: some View {
        VStack(spacing: short ? Kit.gap : Kit.pad) {
            HStack(spacing: Kit.gap) {
                tools
                Spacer(minLength: 0)
                looks
            }
            chips
            if let param = Workspace.brush.first(where: { $0.name == space.brushParam }) {
                ParamSlider(
                    label: param.name, value: space.setting(param), range: param.range, reset: param.reset,
                    format: param.text, look: space.look)
            } else {
                GalleryRail(
                    space: space, label: "Paint from", value: "Frame \(space.partner + 1) of 66",
                    marks: Set(space.edit.strokes.filter { !$0.erase }.map(\.source)),
                    onScrubbing: { space.scrubbingSource = $0 })
            }
        }
    }

    private var tools: some View {
        KitTabs(
            tabs: [
                KitTab(id: false, title: "Brush", symbol: "paintbrush.pointed"),
                KitTab(id: true, title: "Eraser", symbol: "eraser"),
            ],
            selection: $space.eraser, equal: false)
    }

    @ViewBuilder private var looks: some View {
        KitHold(pressing: $space.peeking, name: "Show the Source") {
            Image(systemName: space.peeking ? "eye.fill" : "eye").font(.body.weight(.medium))
                .frame(width: Kit.control, height: Kit.control)
        }
        KitIconButton(symbol: "eyedropper", name: "Sharpest Frame", on: space.picking) {
            space.picking.toggle()
        }
    }

    private var chips: some View {
        ScrollView(.horizontal) {
            HStack(spacing: 6) {
                KitChip(title: "Source", value: "Frame \(space.partner + 1)", on: space.brushParam == "Source") {
                    space.brushParam = "Source"
                }
                ForEach(Workspace.brush) { param in
                    KitChip(
                        title: param.name, value: param.text(space.values[param.name] ?? param.reset),
                        on: space.brushParam == param.name
                    ) { space.brushParam = param.name }
                }
            }
            .padding(.trailing, 14)
        }
        .scrollIndicators(.hidden)
        .kitScrollFade()
    }
}

// MARK: - Adjust

/// A group's sliders, the groups as chips with a dot on one changed, and Crop
/// among them. `Before` floats over the photo so `Crop` is never obscured.
struct GalleryAdjustPanel: View {
    @Bindable var space: Workspace
    @State private var draggingParam: String?

    @Environment(\.kitShort) private var short

    private var params: [Param] {
        Workspace.groups.first { $0.name == space.group }?.params ?? []
    }

    var body: some View {
        VStack(spacing: 10) {
            ScrollView(.horizontal) {
                HStack(spacing: 6) {
                    ForEach(Workspace.groups, id: \.name) { group in
                        KitChip(
                            title: group.name, on: !space.cropping && space.group == group.name,
                            edited: space.edited(group.params)
                        ) {
                            space.cropping = false
                            space.group = group.name
                            space.active = group.params[0].name
                        }
                    }
                    KitChip(title: "Crop", on: space.cropping, edited: space.reframed) { space.cropping = true }
                }
                .padding(.trailing, 14)
            }
            .scrollIndicators(.hidden)
            .kitScrollFade()
            .opacity(draggingParam == nil ? 1 : 0.15)
            if space.cropping {
                crop
            } else if space.look == .hybrid {
                ScrollView(.horizontal) {
                    HStack(spacing: 6) {
                        ForEach(params) { param in
                            let current = space.edit.values[param.name] ?? param.reset
                            KitChip(
                                title: param.name, value: param.text(current),
                                on: space.active == param.name,
                                edited: abs(current - param.reset) > (param.range.upperBound - param.range.lowerBound) * 0.0005
                            ) { space.active = param.name }
                        }
                    }
                    .padding(.trailing, 14)
                }
                .scrollIndicators(.hidden)
                .kitScrollFade()
                if let param = params.first(where: { $0.name == space.active }) ?? params.first {
                    slider(param)
                }
            } else {
                ForEach(params) { param in
                    slider(param)
                        .opacity(draggingParam == nil || draggingParam == param.name ? 1 : 0.15)
                }
            }
        }
        .animation(.easeInOut(duration: 0.15), value: draggingParam)
    }

    private func slider(_ param: Param) -> some View {
        ParamSlider(
            label: param.name, value: space.adjusting(param), range: param.range, neutral: param.neutral,
            reset: param.reset, format: param.text, look: space.look, preferRuler: true,
            onEditing: { editing in
                if editing {
                    space.beginAdjust()
                    if space.look == .native { draggingParam = param.name }
                } else if draggingParam == param.name {
                    draggingParam = nil
                }
            },
            onReset: {
                space.beginAdjust()
                space.edit.values[param.name] = param.reset
            })
    }

    private var crop: some View {
        VStack(spacing: short ? Kit.gap : 10) {
            ScrollView(.horizontal) {
                HStack(spacing: 6) {
                    ForEach(Workspace.aspects, id: \.name) { aspect in
                        KitChip(title: aspect.name, on: space.edit.aspect == aspect.name) {
                            space.beginAdjust()
                            space.edit.aspect = aspect.name
                        }
                    }
                }
                .padding(.trailing, 14)
            }
            .scrollIndicators(.hidden)
            .kitScrollFade()
            straighten
            HStack(spacing: Kit.gap) {
                turns
                Spacer(minLength: 0)
                reset
            }
        }
    }

    private var straighten: some View {
        ParamSlider(
            label: Workspace.straighten.name, value: $space.edit.angle, range: Workspace.straighten.range,
            neutral: 0, reset: 0, format: Workspace.straighten.text, look: space.look, preferRuler: true,
            onEditing: { if $0 { space.beginAdjust() } },
            onReset: {
                space.beginAdjust()
                space.edit.angle = 0
            })
    }

    @ViewBuilder private var turns: some View {
        KitIconButton(symbol: "rotate.left", name: "Turn Left") {
            space.beginAdjust()
            space.edit.turns = (space.edit.turns + 3) % 4
        }
        KitIconButton(symbol: "rotate.right", name: "Turn Right") {
            space.beginAdjust()
            space.edit.turns = (space.edit.turns + 1) % 4
        }
        KitIconButton(
            symbol: "arrow.left.and.right.righttriangle.left.righttriangle.right", name: "Flip",
            on: space.edit.flipped
        ) {
            space.beginAdjust()
            space.edit.flipped.toggle()
        }
    }

    private var reset: some View {
        KitPill(title: "Reset Crop") {
            space.beginAdjust()
            space.edit.turns = 0
            space.edit.flipped = false
            space.edit.angle = 0
            space.edit.aspect = "Original"
        }
        .disabled(!space.reframed)
    }
}

// MARK: - Export

/// Export in its own detented sheet so the workspace's tool tabs never lie
/// about what is open.
struct GalleryExportPanel: View {
    @Bindable var space: Workspace

    var body: some View {
        NavigationStack {
            VStack(spacing: Kit.pad) {
                HStack {
                    T("Format").font(Kit.label).foregroundStyle(.secondary)
                    Spacer()
                    T("4069 × 2724 · sRGB").font(.caption.monospacedDigit()).foregroundStyle(.secondary)
                }
                KitTabs(tabs: Workspace.formats.map { KitTab(id: $0, title: $0) }, selection: $space.format)
                if space.format == "JPEG" {
                    ParamSlider(
                        label: Workspace.quality.name, value: space.setting(Workspace.quality),
                        range: Workspace.quality.range, reset: Workspace.quality.reset,
                        format: Workspace.quality.text, look: space.look)
                } else if space.format != "DNG" {
                    HStack {
                        T("Bit depth").font(Kit.label)
                        Spacer()
                        KitTabs(
                            tabs: ["8-bit", "16-bit"].map { KitTab(id: $0, title: $0) }, selection: $space.depth,
                            equal: false)
                    }
                }
                Spacer(minLength: Kit.gap)
                HStack(spacing: Kit.gap) {
                    KitPill(title: "Photos", symbol: "photo.on.rectangle", prominent: true) { send("Saved to Photos") }
                    Spacer(minLength: 0)
                    KitPill(title: "Share", symbol: "square.and.arrow.up") { send("Shared") }
                    KitPill(title: "Files", symbol: "folder") { send("Saved to Files") }
                }
            }
            .padding(Kit.pad)
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
            .background(Color.viewer.ignoresSafeArea())
            .navigationTitle(T("Export"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button { space.exporting = false } label: { T("Done") }
                }
            }
        }
        .preferredColorScheme(.dark)
    }

    private func send(_ message: String) {
        space.exporting = false
        space.say(message)
    }
}
#endif
