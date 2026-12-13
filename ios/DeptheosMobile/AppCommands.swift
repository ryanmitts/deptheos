import SwiftUI
import UIKit
@preconcurrency import DeptheosEngine

/// The menu bar and keyboard shortcuts (the iPad's, and the Command-hold
/// list), with the desktop app's keys.
struct AppCommands: Commands {
    let model: AppModel

    var body: some Commands {
        CommandGroup(replacing: .newItem) {
            Button(LocalizedStringResource("New Stack", comment: "Menu item: starts a new, empty stack.")) {
                Task { await model.startNewStack() }
            }
            .keyboardShortcut("n")
            .disabled(model.engine == nil || model.busy || model.showCamera)
            Button(CameraView.takeBurst) {
                model.present(.camera)
            }
            .keyboardShortcut("n", modifiers: [.command, .shift])
            .disabled(model.held || model.showCamera)
        }
        CommandMenu(LocalizedStringResource("Stack", comment: "Menu bar: the menu of what is done with the stack on screen.")) {
            Button(LocalizedStringResource("Stack", comment: "The Stack button: makes a render from the working version.")) {
                // The live map over the photo, the progress in the Stack tab.
                Task { await model.stack() }
            }
            .keyboardShortcut(.return)
            .disabled(!onStacking || !model.canStack)
            revertItem
            Button(RenderInfoView.title) {
                if let id = model.result?.renderID { model.present(.renderInfo(id)) }
            }
            .keyboardShortcut("i")
            // As the title menu and More: a narrow window pushes it onto
            // the sources, which Retouch and Adjust don't show.
            .disabled(!onStacking || model.shownRender == nil || !model.viewing)
            Button(LocalizedStringResource("Export…", comment: "Toolbar button: opens the Export sheet for the result shown.")) {
                model.present(.export)
            }
            .keyboardShortcut("e")
            .disabled(!onStacking || !model.canExport || model.showExport)
            Divider()
            Button(model.adjusting
                   ? LocalizedStringResource("Done Adjusting", comment: "Menu bar item in Adjust: leaves it for the View tab (key A).")
                   : LocalizedStringResource("Adjust", comment: "Menu bar item: opens Adjust on the result (key A).")) {
                model.selectTab(model.adjusting ? nil : .adjust)
            }
            .keyboardShortcut("a", modifiers: [])
            .disabled(!onStacking || typing || !model.tabEnabled(.adjust))
            Button(model.retouching
                   ? LocalizedStringResource("Done Retouching", comment: "Menu bar item in Retouch: leaves it for the View tab (key P).")
                   : LocalizedStringResource("Retouch", comment: "Menu bar item: opens Retouch on the result (key P).")) {
                model.selectTab(model.retouching ? nil : .retouch)
            }
            .keyboardShortcut("p", modifiers: [])
            .disabled(!onStacking || typing || !model.tabEnabled(.retouch))
            Button(AdjustCommands.copy) {
                Task { await model.copyAdjustments() }
            }
            .keyboardShortcut("c", modifiers: [.command, .shift])
            .disabled(!onStacking || model.retouching || model.result == nil)
            Button(AdjustCommands.paste) {
                model.pasteAdjustments()
            }
            .keyboardShortcut("v", modifiers: [.command, .shift])
            .disabled(!onStacking || model.retouching || model.copiedAdjustments == nil || model.busy)
            Divider()
            Button(LocalizedStringResource("Library", comment: "Menu bar item: goes back to the Library from a stack.")) {
                model.leaveWorkspace()
            }
            .keyboardShortcut("l")
            .disabled(!onStacking)
        }
        // In the system's View menu, with the desktop's keys: here, not on
        // the view bar's buttons, which a menu or narrow bar hides.
        CommandGroup(before: .toolbar) {
            viewCommands
        }
    }

    /// Stack ▸ Revert to #3: the change line's Revert. No key: it can lose
    /// work, so it asks first when it would.
    @ViewBuilder
    private var revertItem: some View {
        let showing = model.showing
        Button(ChangeLine.revertTitle(showing.revert?.number ?? showing.shown)) {
            guard let revert = showing.revert else { return }
            if revert.alert == nil {
                Task { await model.revert(to: revert.render) }
            } else {
                model.present(.revert(revert))
            }
        }
        .disabled(!onStacking || showing.revert == nil || model.busy || !model.viewing)
    }

    @ViewBuilder
    private var viewCommands: some View {
        // Retouch's layouts are its own menu's.
        let compare = retouching ? nil : model.compareState
        checked(CompareLayout.resultLabel, on: !retouching && model.viewState.isResultAlone) {
            model.showResultAlone()
        }
        .keyboardShortcut("1", modifiers: [])
        .disabled(!canView || typing)
        ForEach(CompareLayout.Kind.allCases, id: \.self) { layout in
            // Flicker chosen again flips, as on the desktop.
            checked(layout.label, on: compare?.layout.kind == layout) {
                model.setLayout(layout)
            }
            .keyboardShortcut(layout.key, modifiers: [])
            .disabled(!canCompare || typing)
        }
        checked(ViewWords.compareLabel, on: compare != nil) {
            model.toggleCompare()
        }
        .disabled(!canCompare)
        Divider()
        // In Retouch, over the canvas, lit for the frame painted from.
        let paint = model.paint
        checked(ViewWords.depthMap, on: retouching ? paint.showsDepthMap : model.showsDepthMap) {
            if retouching { paint.toggleDepthMap() } else { model.toggleDepthMap() }
        }
        .keyboardShortcut("m", modifiers: [])
        .disabled(!(canView || retouching) || model.result?.map == nil || typing)
        // Not in Retouch, whose source shows the frame painted from as is.
        checked(ViewWords.contributionLabel, on: !retouching && model.contributionChosen) {
            model.toggleContribution()
        }
        .keyboardShortcut("c", modifiers: [])
        .disabled(retouching || !model.canShowContribution || !onStacking || typing)
        Divider()
        Button(ViewWords.zoomToFit) {
            model.fitRequest += 1
        }
        .keyboardShortcut("f", modifiers: [])
        .disabled(!onStacking || typing)
        // A title that changes, as the system's Show/Hide Toolbar. No key:
        // Tab moves the keyboard's focus.
        Button(model.panel.hidesControls ? Self.showControls : Self.hideControls) {
            withAnimation(.easeInOut(duration: 0.2)) {
                model.toggleControls(voiceOver: UIAccessibility.isVoiceOverRunning)
            }
        }
        .disabled(!onStacking || !model.viewing || model.panel.showsSources || UIAccessibility.isVoiceOverRunning)
        Divider()
        Button(Self.stepTitle(-1, renders: model.stepsRenders)) {
            Task { await model.retouching ? model.stepPaintSource(by: -1) : model.step(by: -1) }
        }
        .keyboardShortcut(.leftArrow, modifiers: [])
        .disabled(!canStep || typing)
        Button(Self.stepTitle(1, renders: model.stepsRenders)) {
            Task { await model.retouching ? model.stepPaintSource(by: 1) : model.step(by: 1) }
        }
        .keyboardShortcut(.rightArrow, modifiers: [])
        .disabled(!canStep || typing)
    }

    /// By frame, or by render while one is compared with.
    static func stepTitle(_ step: Int, renders: Bool) -> LocalizedStringResource {
        switch (step < 0, renders) {
        case (true, false):
            LocalizedStringResource("Previous Frame", comment: "Menu bar View item: the frame before (key ←).")
        case (false, false):
            LocalizedStringResource("Next Frame", comment: "Menu bar View item: the next frame (key →).")
        case (true, true):
            LocalizedStringResource(
                "Previous Render",
                comment: "Menu bar View item while comparing with a render: the render before in the Renders list (key ←).")
        case (false, true):
            LocalizedStringResource(
                "Next Render",
                comment: "Menu bar View item while comparing with a render: the next render in the Renders list (key →).")
        }
    }

    static let hideControls = LocalizedStringResource(
        "Hide Controls",
        comment: "Menu bar View item: hides every control over the photo. A tap on the photo also hides them and shows them again.")
    static let showControls = LocalizedStringResource(
        "Show Controls",
        comment: "Menu bar View item while the controls over the photo are hidden: shows them again.")

    /// A menu item checked while it is on.
    private func checked(
        _ title: LocalizedStringResource, on: Bool, action: @escaping () -> Void
    ) -> some View {
        Toggle(title, isOn: Binding(get: { on }, set: { _ in action() }))
    }

    private var canView: Bool {
        onStacking && model.viewing && model.stacking == nil && model.result?.display != nil
    }

    private var retouching: Bool {
        onStacking && model.retouching
    }

    /// With a frame to compare it with.
    private var canCompare: Bool {
        canView && model.compareFrame != nil
    }

    /// In Retouch the arrows step what the brush paints from.
    private var canStep: Bool {
        onStacking && !model.rows.isEmpty
    }

    /// A key without a modifier is typing.
    private var typing: Bool { model.editingText }

    /// With nothing over it.
    private var onStacking: Bool {
        model.screen == .stacking && !model.showCamera && !model.showExport
    }
}
