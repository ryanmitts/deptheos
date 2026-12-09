import XCTest

/// The website shots that need a tap the launch arguments don't give.
/// `web/scripts/shots/ios.sh` copies this into the UI test target for its build, runs one test at a time
/// with `SHOT_READY` (a file to write once the screen is set) and takes the screenshot itself.
final class ShotsUITests: XCTestCase {
    /// The app as `SHOT_ARGS` (launch arguments split at spaces) leave it, after `SHOT_WAIT` seconds.
    @MainActor
    func testScreen() throws {
        let environment = ProcessInfo.processInfo.environment
        _ = launch((environment["SHOT_ARGS"] ?? "").split(separator: " ").map(String.init))
        sleep(UInt32(environment["SHOT_WAIT"] ?? "") ?? 10)
        ready()
    }

    /// The Frames list's + menu open.
    @MainActor
    func testAdd() throws {
        let app = launch(["-OpenRender", "0", "-ShowPanel", "Frames"])
        let add = app.buttons["Add"].firstMatch
        XCTAssert(add.waitForExistence(timeout: 20), "Add")
        sleep(2)
        add.tap()
        sleep(2)
        ready()
    }

    /// Adjust's Tone group, a few sliders moved.
    @MainActor
    func testAdjust() throws {
        let app = launch(["-OpenRender", "0", "-Adjust", "YES"])
        let tone = app.descendants(matching: .any)["adjust-group-tone"].firstMatch
        XCTAssert(tone.waitForExistence(timeout: 20), "Tone")
        sleep(2)
        if tone.isHittable { tone.tap() }
        sleep(1)
        move(app, "exposure", by: 0.04)
        move(app, "contrast", by: 0.1)
        move(app, "highlights", by: -0.15)
        move(app, "shadows", by: 0.15)
        sleep(3)
        ready()
    }

    /// Crop at 4:5 with the Golden Section guide, straightened a little.
    @MainActor
    func testCrop() throws {
        let app = launch(["-OpenRender", "0", "-Adjust", "YES", "-AdjustCrop", "YES"])
        let shape = app.buttons["4:5"].firstMatch
        XCTAssert(shape.waitForExistence(timeout: 20), "4:5")
        sleep(1)
        shape.tap()
        sleep(1)
        let guide = app.buttons["adjust-crop-guide"].firstMatch
        if guide.waitForExistence(timeout: 5) {
            guide.tap()
            let golden = app.buttons["Golden Section"].firstMatch
            if golden.waitForExistence(timeout: 5) { golden.tap() }
            sleep(1)
        }
        move(app, "angle", by: -0.08)
        sleep(3)
        ready()
    }

    /// A drag along an Adjust slider's track from its middle, `by` a share of its width.
    @MainActor
    private func move(_ app: XCUIApplication, _ slider: String, by share: Double) {
        let element = app.descendants(matching: .any)["adjust-slider-\(slider)"].firstMatch
        guard element.waitForExistence(timeout: 5) else { return XCTFail("slider \(slider)") }
        let from = element.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.75))
        let to = element.coordinate(withNormalizedOffset: CGVector(dx: 0.5 + share, dy: 0.75))
        from.press(forDuration: 0.2, thenDragTo: to)
        sleep(1)
    }

    @MainActor
    private func launch(_ arguments: [String]) -> XCUIApplication {
        // `SHOT_LANDSCAPE=YES`: the device on its side first.
        if ProcessInfo.processInfo.environment["SHOT_LANDSCAPE"] == "YES" {
            XCUIDevice.shared.orientation = .landscapeLeft
        } else {
            XCUIDevice.shared.orientation = .portrait
        }
        let app = XCUIApplication()
        app.launchArguments = arguments
        app.launch()
        // A forced end of an earlier run is reported once.
        let ok = app.alerts.buttons.firstMatch
        if ok.waitForExistence(timeout: 3) { ok.tap() }
        return app
    }

    /// Tells the script to take the screenshot, then holds the screen for it.
    private func ready() {
        if let path = ProcessInfo.processInfo.environment["SHOT_READY"] {
            FileManager.default.createFile(atPath: path, contents: Data())
        }
        sleep(15)
    }
}
