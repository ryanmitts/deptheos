import SwiftUI

extension View {
    /// `-ShowGallery YES`: the design gallery at launch (`-GalleryPage
    /// workspace`, `sliders` or `controls` opens a page). Debug builds only.
    func designGalleryAtLaunch() -> some View {
        #if DEBUG
        modifier(GalleryAtLaunch())
        #else
        self
        #endif
    }
}

#if DEBUG
private struct GalleryAtLaunch: ViewModifier {
    @State private var shown = false

    func body(content: Content) -> some View {
        content
            .fullScreenCover(isPresented: $shown) { DesignGallery() }
            .automation(Automation.flag("ShowGallery"), after: .seconds(2)) { shown = true }
    }
}

/// Settings' way in.
struct DesignGalleryRow: View {
    @State private var shown = false

    var body: some View {
        Button { shown = true } label: {
            Label { T("Design Gallery") } icon: { Image(systemName: "paintpalette") }
        }
        .fullScreenCover(isPresented: $shown) { DesignGallery() }
    }
}

/// Temporary, debug builds only: screens for trying controls and the way
/// they are arranged before any real screen changes. Nothing here reaches
/// the engine or the Library.
struct DesignGallery: View {
    enum Page: String, CaseIterable, Hashable {
        case workspace, sliders, controls

        var title: String {
            switch self {
            case .workspace: "Workspace"
            case .sliders: "Sliders"
            case .controls: "Controls"
            }
        }

        var about: String {
            switch self {
            case .workspace: "One tray for Stack, View, Retouch and Adjust, under the photo or beside it. Rotate to see both."
            case .sliders: "Three candidates for the one slider every screen would share."
            case .controls: "The kit: buttons, pills, chips, tabs and panels, with one look for on."
            }
        }
    }

    @Environment(\.dismiss) private var dismiss
    @State private var path: [Page] = Automation.string("GalleryPage").flatMap(Page.init(rawValue:)).map { [$0] } ?? []

    var body: some View {
        NavigationStack(path: $path) {
            List(Page.allCases, id: \.self) { page in
                NavigationLink(value: page) {
                    VStack(alignment: .leading, spacing: 3) {
                        T(page.title).font(.headline)
                        T(page.about).font(.footnote).foregroundStyle(.secondary)
                    }
                    .padding(.vertical, 4)
                }
            }
            .navigationTitle(T("Design Gallery"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button { dismiss() } label: { T("Close") }
                }
            }
            .navigationDestination(for: Page.self) { page in
                switch page {
                case .workspace: GalleryWorkspace().toolbar(.hidden, for: .navigationBar)
                case .sliders: GallerySliders()
                case .controls: GalleryControls()
                }
            }
        }
        .preferredColorScheme(.dark)
    }
}

/// The three sliders side by side, each with one that fills from the
/// middle and one that fills from its low end.
private struct GallerySliders: View {
    @State private var exposure = 0.0
    @State private var sharpening = 40.0

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            T("Native tracks everywhere, or native tracks for settings with a single ruler for Adjust. Double-tap to reset, or tap the value to type.")
                .font(.footnote).foregroundStyle(.secondary)
            ForEach(SliderLook.allCases) { look in
                VStack(alignment: .leading, spacing: 10) {
                    T(look == .native ? "Native track (settings & Adjust)" : "Ruler (single-active in Adjust & Straighten)")
                        .font(.caption.weight(.semibold)).foregroundStyle(.secondary)
                    ParamSlider(
                        label: "Exposure", value: $exposure, range: -5...5, neutral: 0, reset: 0,
                        format: { String(format: "%@%.2f EV", $0 > 0 ? "+" : "", $0) },
                        look: look, preferRuler: look == .hybrid)
                    ParamSlider(
                        label: "Sharpening", value: $sharpening, range: 0...150, reset: 40,
                        format: { String(format: "%.0f", $0) },
                        look: look, preferRuler: look == .hybrid)
                }
                .padding(Kit.pad)
                .kitPanel()
            }
            Spacer(minLength: 0)
        }
        .padding(Kit.pad)
        .background(Color.viewer.ignoresSafeArea())
        .navigationTitle(T("Sliders"))
        .navigationBarTitleDisplayMode(.inline)
    }
}

private struct GalleryControls: View {
    @State private var tool = "View"
    @State private var method = "Pyramid"
    @State private var eraser = false
    @State private var chip = "Tone"
    @State private var star = false

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                section("Icon buttons: at rest, on, off") {
                    HStack(spacing: Kit.gap) {
                        KitIconButton(symbol: "chevron.backward", name: "Back") {}
                        KitIconButton(symbol: star ? "star.fill" : "star", name: "Star", on: star) { star.toggle() }
                        KitIconButton(symbol: "eye", name: "Eye", on: true) {}
                        KitIconButton(symbol: "square.and.arrow.up", name: "Export") {}.disabled(true)
                    }
                }
                section("Pills: one primary action a screen") {
                    HStack(spacing: Kit.gap) {
                        KitPill(title: "Stack", prominent: true) {}
                        KitPill(title: "Cancel") {}
                        KitPill(title: "Add", symbol: "plus") {}
                        KitPill(title: "Stack", prominent: true) {}.disabled(true)
                    }
                }
                section("Tabs: tools") {
                    KitTabs(
                        tabs: [
                            KitTab(id: "Stack", title: "Stack", symbol: "square.3.layers.3d"),
                            KitTab(id: "View", title: "View", symbol: "square.split.2x1"),
                            KitTab(id: "Retouch", title: "Retouch", symbol: "paintbrush.pointed"),
                            KitTab(id: "Adjust", title: "Adjust", symbol: "slider.horizontal.3", enabled: false),
                        ],
                        selection: $tool)
                }
                section("Tabs: a choice of few") {
                    KitTabs(tabs: ["Pyramid", "Depth", "Wavelet"].map { KitTab(id: $0, title: $0) }, selection: $method)
                    KitTabs(
                        tabs: [
                            KitTab(id: false, title: "Brush", symbol: "paintbrush.pointed"),
                            KitTab(id: true, title: "Eraser", symbol: "eraser"),
                        ],
                        selection: $eraser, equal: false)
                }
                section("Chips: groups, values, and a dot on one changed") {
                    HStack(spacing: 6) {
                        KitChip(title: "Tone", on: chip == "Tone", edited: true) { chip = "Tone" }
                        KitChip(title: "Presence", on: chip == "Presence") { chip = "Presence" }
                        KitChip(title: "Size", value: "30 px", on: chip == "Size") { chip = "Size" }
                    }
                }
                section("Panels: glass, and the hud fill") {
                    T("A tray's panel is as tall as what it holds.").font(Kit.label)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(Kit.pad)
                        .kitPanel()
                    T("The same, solid.").font(Kit.label)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(Kit.pad)
                        .kitPanel()
                        .environment(\.kitSolid, true)
                }
            }
            .padding(Kit.pad)
        }
        .background(Color.viewer.ignoresSafeArea())
        .navigationTitle(T("Controls"))
        .navigationBarTitleDisplayMode(.inline)
    }

    private func section(_ title: String, @ViewBuilder content: () -> some View) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            T(title).font(.caption.weight(.semibold)).foregroundStyle(.secondary)
            content()
        }
    }
}
#endif
