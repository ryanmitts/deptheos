import SwiftUI

/// The viewer's names for what it shows, shared by the View panel, the
/// More menu and the menu bar's View menu, with their symbols.
enum ViewWords {
    static let depthMap = LocalizedStringResource(
        "Depth Map",
        comment: "The depth map view: which frame each area's detail came from. A chip in the View and Retouch panels, a View menu item and the label over the picture.")
    static let contributionLabel = LocalizedStringResource(
        "Contribution",
        comment: "A chip in the View panel and View menu item, with a frame shown or compared with: shows what the result took from that frame as it is, the rest dimmed.")
    static let zoomToFit = LocalizedStringResource(
        "Zoom to Fit", comment: "View menu item and More menu item (key F): fits the picture to the view.")
    static let zoomToFitSymbol = "arrow.up.left.and.down.right.magnifyingglass"
    static let compareLabel = LocalizedStringResource(
        "Compare",
        comment: "View menu item: lays the result out with a frame or another render, in the layout used last; off, the result alone.")
    static let viewLabel = LocalizedStringResource(
        "View",
        comment: "VoiceOver label of the View menu button in the Viewing Stage dock: Result, Compare layouts, Contribution, Depth Map, and Compare With.")
    static let viewSymbol = "viewfinder"
    static let resultLabel = LocalizedStringResource(
        "Result",
        comment: "Pill beside the focus rail while viewing a source frame: returns to the stacked result.")
    static let resultSymbol = "photo"
    static let contributionSymbol = "circle.dashed.inset.filled"
    static let depthMapSymbol = "mountain.2"
    static let flipLabel = LocalizedStringResource(
        "Flip", comment: "Button in the View panel in Flicker: switches between the result and what it is compared with.")
    /// The header of the menu of the stack's renders.
    static let rendersSection = LocalizedStringResource(
        "Renders of This Stack",
        comment: "Header of the menu section listing the stack's other renders, in the title menu and Compare With.")
    static let compareWithLabel = LocalizedStringResource(
        "Compare With",
        comment: "A menu in the View panel: the frame on the rail and the stack's other renders, one of which the result is compared with.")
}
