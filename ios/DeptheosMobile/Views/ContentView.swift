import SwiftUI
@preconcurrency import DeptheosEngine

/// The app's two screens (`AppScreen`): the Library, home, and the
/// workspace over it while a stack is open. The Library stays under, so it
/// is as left.
struct ContentView: View {
    @Environment(AppModel.self) private var model
    /// So the workspace is built for it from its first frame, not
    /// corrected while sliding in.
    @State private var size = CGSize.zero
    /// As it was when the Library was last on screen.
    @State private var libraryLocked = false

    private var photoOnly: Bool {
        model.screen == .stacking && model.panel.hidesControls
    }

    var body: some View {
        @Bindable var model = model
        ZStack {
            LibraryView()
                .accessibilityHidden(model.screen == .stacking)
                // Covered, or opening a tap, it takes no touches. What it
                // grays out is kept while covered: nothing dims on the tap
                // that opens a stack, nor redraws while the workspace slides
                // over.
                .allowsHitTesting(model.screen == .library && !model.busy)
                .environment(\.libraryLocked, libraryLocked)
                .onChange(of: model.screen == .library ? model.libraryHeld : nil, initial: true) {
                    _, held in
                    if let held { libraryLocked = held }
                }
            if model.screen == .stacking {
                WorkspaceView(size: size)
                    // It fades, never slides (ADR-163).
                    .transition(.opacity)
                    .zIndex(1)
            }
        }
        // The screen's colors, which pictures are drawn in.
        .background { ScreenGamutReader() }
        // The workspace's tap on the photo hides the status bar and home
        // indicator too. Set here: from inside the workspace, beside the
        // Library's navigation, the system never read it.
        .statusBarHidden(photoOnly)
        .persistentSystemOverlays(photoOnly ? .hidden : .automatic)
        .measure("window size", for: CGSize.self) { $0.size } action: { size = $0 }
        .animation(.snappy(duration: 0.3), value: model.screen)
        .fullScreenCover(isPresented: Binding(
            get: { model.showCamera }, set: { if !$0 { model.dismiss(.camera) } })
        ) {
            CameraView()
                .errorAlert()
        }
        // `-OpenCamera YES`: the camera at launch (after `-ShowPanel`, so
        // over a sheet as Take Burst there).
        .automation(Automation.flag("OpenCamera"), after: .seconds(3)) {
            model.present(.camera)
        }
        .errorAlert()
    }
}

extension EnvironmentValues {
    /// The Library's commands grayed out (`AppModel.libraryHeld`), as when
    /// it was last on screen. Read in place of `AppModel.busy` so a change
    /// under the workspace redraws nothing; a tile opening only blocks touches,
    /// so nothing dims on the tap.
    @Entry var libraryLocked = false
}
