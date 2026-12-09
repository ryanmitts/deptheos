import XCTest

/// The workspace's controls hide, the photo zooms, and a tap brings the
/// controls back, with an inner camera faked (`-FakeOcclusion`) at the
/// viewer's top and down either side, as an iPad Pro reports it in
/// landscape, or a fold partly open faked (`-FakeFold`) down its middle.
/// The bar and the tabs keep clear of each. A layout that feeds its own
/// reading never settles, and the test fails to find the app idle
/// (ADR-169). In a window too narrow for a side bar, the strip's frame
/// count and the stack button, in the bar or beside the tabs, open the
/// Frames page, with no sheet or tabs, and the workspace's Back goes to the
/// Library (ADR-178). Run by `just ios-layout`.
final class LayoutTests: XCTestCase {
    override func setUp() {
        continueAfterFailure = false
    }

    @MainActor
    func testControlsComeBackWithoutCamera() throws {
        try hideZoomAndShow(nil)
    }

    @MainActor
    func testControlsComeBackWithCameraAtTop() throws {
        try hideZoomAndShow("FakeOcclusion") { viewer in
            CGRect(x: viewer.midX - 90, y: viewer.minY, width: 180, height: 32)
        }
    }

    @MainActor
    func testControlsComeBackWithCameraDownLeadingSide() throws {
        try hideZoomAndShow("FakeOcclusion") { viewer in
            CGRect(x: viewer.minX, y: viewer.minY - 32, width: 32, height: viewer.height + 64)
        }
    }

    @MainActor
    func testControlsComeBackWithCameraDownTrailingSide() throws {
        try hideZoomAndShow("FakeOcclusion") { viewer in
            CGRect(x: viewer.maxX - 32, y: viewer.minY - 32, width: 32, height: viewer.height + 64)
        }
    }

    @MainActor
    func testControlsClearAFold() throws {
        try hideZoomAndShow("FakeFold") { viewer in
            CGRect(x: viewer.midX - 10, y: viewer.minY, width: 20, height: viewer.height)
        }
    }

    /// The Stack sheet's frame count opens the native Sources sheet; Close
    /// returns to Stack, and closing Stack brings back the Viewing Stage dock.
    @MainActor
    func testAllFramesOpensSourcesSheet() throws {
        let app = launch(["-Tool", "stack"])
        if app.windows.firstMatch.frame.width >= 900 {
            throw XCTSkip("a wide window shows the list as its side bar")
        }
        let allFrames = app.buttons["all-frames"].firstMatch
        XCTAssert(allFrames.waitForExistence(timeout: 30), "the Stack sheet's frame count")
        allFrames.tap()

        let close = try assertSourcesSheet(app)
        close.tap()
        XCTAssert(close.waitForNonExistence(timeout: 5), "Close leaves Sources")
        XCTAssert(allFrames.waitForExistence(timeout: 5), "back to Stack")

        let closeStack = app.buttons["stack-close"].firstMatch
        XCTAssert(closeStack.waitForExistence(timeout: 5), "Stack sheet's Close")
        closeStack.tap()
        let tabs = app.descendants(matching: .any)["workspace-tabs"].firstMatch
        XCTAssert(tabs.waitForExistence(timeout: 5), "the Viewing Stage dock again")
    }

    /// The detached Sources button beside the Viewing Stage dock opens the
    /// native Sources sheet, and Close returns to the Viewing Stage.
    @MainActor
    func testSourcesButtonOpensSourcesSheet() throws {
        let app = launch([])
        let tabs = try narrowWorkspace(app)
        let button = app.buttons["stack-button"].firstMatch
        XCTAssert(button.waitForExistence(timeout: 5), "the Sources button")
        button.tap()

        let close = try assertSourcesSheet(app)
        close.tap()
        XCTAssert(close.waitForNonExistence(timeout: 5), "Close leaves Sources")
        XCTAssert(tabs.waitForExistence(timeout: 5), "the dock again")
    }

    /// The workspace's Back goes to the Library.
    @MainActor
    func testWorkspaceBackShowsTheLibrary() throws {
        let app = launch([])
        let tabs = app.descendants(matching: .any)["workspace-tabs"].firstMatch
        XCTAssert(tabs.waitForExistence(timeout: 30), "the tabs")
        let back = app.buttons["workspace-back"].firstMatch
        XCTAssert(back.waitForExistence(timeout: 5), "the workspace's Back")
        back.tap()
        XCTAssert(app.navigationBars["Library"].waitForExistence(timeout: 5), "the Library")
        XCTAssert(tabs.waitForNonExistence(timeout: 5), "no workspace")
    }

    /// The workspace's tabs, in a window too narrow for a side bar.
    @MainActor
    private func narrowWorkspace(_ app: XCUIApplication) throws -> XCUIElement {
        let tabs = app.descendants(matching: .any)["workspace-tabs"].firstMatch
        XCTAssert(tabs.waitForExistence(timeout: 30), "the tabs")
        if app.windows.firstMatch.frame.width >= 900 {
            throw XCTSkip("a wide window shows the list as its side bar")
        }
        return tabs
    }

    /// The native Sources sheet is up: its Close button.
    @MainActor
    private func assertSourcesSheet(_ app: XCUIApplication) throws -> XCUIElement {
        let close = app.buttons["sources-close"].firstMatch
        XCTAssert(close.waitForExistence(timeout: 5), "Sources sheet's Close")
        return close
    }

    /// `region` places the faked `flag`'s rectangle from the viewer's frame
    /// on screen. The controls may reach 8 points into a camera, past
    /// their own padding, but never across a fold.
    @MainActor
    private func hideZoomAndShow(_ flag: String?, region: ((CGRect) -> CGRect)? = nil) throws {
        var viewer: CGRect?
        var clear: CGRect?
        if let flag, let region {
            // A first launch finds where the viewer is.
            let app = launch([])
            viewer = try photo(in: app).frame
            app.terminate()
            let rect = region(try XCTUnwrap(viewer))
            clear = flag == "FakeFold" ? rect : rect.insetBy(dx: 8, dy: 8)
            _ = launch(["-\(flag)", "\(Int(rect.minX)),\(Int(rect.minY)),\(Int(rect.width)),\(Int(rect.height))"])
        }
        let app = XCUIApplication()
        let tabs = app.descendants(matching: .any)["workspace-tabs"].firstMatch
        XCTAssert(tabs.waitForExistence(timeout: 30), "the tabs")
        let photo = try photo(in: app)
        let tap = photo.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.4))
        if let clear { assertControls(in: app, clearOf: clear) }

        tap.tap()
        XCTAssert(tabs.waitForNonExistence(timeout: 5), "the controls hide")
        photo.pinch(withScale: 3, velocity: 3)
        photo.pinch(withScale: 3, velocity: 3)
        tap.tap()
        XCTAssert(tabs.waitForExistence(timeout: 5), "the controls come back")
        XCTAssertEqual(try self.photo(in: app).frame, viewer ?? photo.frame, "the viewer kept its place")
        if let clear { assertControls(in: app, clearOf: clear) }
    }

    /// The tabs and the bar's Back, title and Export.
    @MainActor
    private func assertControls(in app: XCUIApplication, clearOf region: CGRect) {
        for id in ["workspace-tabs", "workspace-back", "stack-title", "export"] {
            let element = app.descendants(matching: .any)[id].firstMatch
            XCTAssert(element.waitForExistence(timeout: 5), id)
            XCTAssertFalse(element.frame.intersects(region), "\(id) at \(element.frame) clear of \(region)")
        }
    }

    @MainActor
    private func launch(_ arguments: [String]) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments = ["-TrySample", "YES"] + arguments
        app.launch()
        // A forced end of an earlier run is reported once.
        let ok = app.alerts.buttons.firstMatch
        if ok.waitForExistence(timeout: 3) { ok.tap() }
        return app
    }

    /// The photo's scroll view: the largest, which runs under the bar and
    /// the tray, so its center is clear of the tray.
    @MainActor
    private func photo(in app: XCUIApplication) throws -> XCUIElement {
        let tabs = app.descendants(matching: .any)["workspace-tabs"].firstMatch
        XCTAssert(tabs.waitForExistence(timeout: 30), "the tabs")
        let photo = app.scrollViews.allElementsBoundByIndex
            .filter { $0.frame.contains(CGPoint(x: tabs.frame.midX, y: tabs.frame.midY)) }
            .max { $0.frame.width * $0.frame.height < $1.frame.width * $1.frame.height }
        return try XCTUnwrap(photo, "the photo")
    }
}
