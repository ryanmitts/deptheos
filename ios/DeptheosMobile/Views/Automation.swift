import CoreGraphics
import ImageIO
@preconcurrency import DeptheosEngine
import SwiftUI

private let automationLog = AppLog(category: "automation")

/// Launch arguments that drive the app for simulator tests and screenshots
/// (`-OpenRender 0`, `-Tool stack`). Debug builds only.
enum Automation {
    /// `-<name> YES`.
    static func flag(_ name: String) -> Bool {
        #if DEBUG
        UserDefaults.standard.bool(forKey: name)
        #else
        false
        #endif
    }

    /// `-<name> <text>`.
    static func string(_ name: String) -> String? {
        #if DEBUG
        UserDefaults.standard.string(forKey: name)
        #else
        nil
        #endif
    }

    /// `-<name> <n>`.
    static func integer(_ name: String) -> Int? {
        #if DEBUG
        UserDefaults.standard.object(forKey: name) != nil
            ? UserDefaults.standard.integer(forKey: name) : nil
        #else
        nil
        #endif
    }

    /// The launch's script, run once the engine has started. Nothing in a
    /// release build.
    static func run(_ model: AppModel) async {
        #if DEBUG
        // `-CrashOnPurpose <kind>` (panic, thread-panic, abort or fault):
        // as Settings ▸ Diagnostics ▸ Crash on Purpose (docs/crash-testing.md).
        if let name = Automation.string("CrashOnPurpose") {
            let kinds: [String: CrashKind] = [
                "panic": .panic, "thread-panic": .threadPanic, "abort": .abort, "fault": .fault,
            ]
            if let kind = kinds[name] {
                try? await Task.sleep(for: .seconds(1))
                crashOnPurpose(kind: kind)
            }
        }
        // `-OpenRender <n>`: open the nth render, newest first.
        if let index = Automation.integer("OpenRender"),
           model.history.renders.indices.contains(index) {
            model.setViewingStack(false)
            model.setScreen(.stacking)
            automationLog.debug("automation: opening render \(index)")
            await model.open(model.history.renders.reversed()[index])
            automationLog.debug("automation: render \(index) opened")
        }
        // `-DumpShown <path>`: the result's picture as handed to the screen,
        // written as a PNG with its own color space, for checking the
        // screen's colors (a Simulator screenshot is always sRGB).
        if let path = Automation.string("DumpShown"), let image = model.result?.display {
            let url = URL(fileURLWithPath: path) as CFURL
            if let file = CGImageDestinationCreateWithURL(url, "public.png" as CFString, 1, nil) {
                CGImageDestinationAddImage(file, image, nil)
                let written = CGImageDestinationFinalize(file)
                automationLog.debug("automation: shown picture written: \(written ? "yes" : "no")")
            }
        }
        // `-Retouch YES`: retouch the result (`-RetouchAfter n` seconds
        // later, on a result already shown).
        if Automation.flag("Retouch") {
            if let wait = Automation.integer("RetouchAfter") {
                try? await Task.sleep(for: .seconds(wait))
            }
            model.startPainting()
        }
        // `-Adjust YES`: adjust the result. `-AdjustCrop YES` then opens Crop
        // (`workspaceAutomation`).
        if Automation.flag("Adjust") {
            automationLog.debug("automation: Adjust")
            model.startAdjusting()
        }
        // `-ShowLibrary YES`: back to the Library.
        if Automation.flag("ShowLibrary") {
            model.setScreen(.library)
        }
        // `-ViewDepthMap YES`: the depth map.
        if Automation.flag("ViewDepthMap") { model.toggleDepthMap() }
        // `-LightMap <n>`: then frame n (from 0) lit on the map.
        if let index = Automation.integer("LightMap") {
            let frames = model.railFrames
            if frames.indices.contains(index) { model.scrub(to: frames[index].path) }
        }
        // `-Benchmark hornet,pcb1,pcb1-cr3`: each folder of Documents timed
        // as Settings ▸ Benchmark times a stack, named for the folder up to
        // its first "-" (`script/ios-bench.sh`).
        if let folders = Automation.string("Benchmark") {
            await benchmark(model, folders: folders.split(separator: ",").map(String.init))
        }
        // `-StackAfter n`: Stack n seconds after the rest.
        if let wait = Automation.integer("StackAfter") {
            try? await Task.sleep(for: .seconds(wait))
            await model.stack()
        }
        #endif
    }
}

#if DEBUG
extension Automation {
    /// `-Benchmark`'s runs, `-BenchRepeats` (3) each with `-BenchCool`
    /// seconds (30) before it, the device named `-BenchLabel`. Each record
    /// is written to Documents/bench-out as it ends, then DONE: `-BenchRun`
    /// and "ok" or what failed.
    private static func benchmark(_ model: AppModel, folders: [String]) async {
        let documents = URL.documentsDirectory
        let out = documents.appendingPathComponent("bench-out")
        let machine = BenchMachine.current(label: Automation.string("BenchLabel"))
        let repeats = UInt32(Automation.integer("BenchRepeats") ?? 3)
        let cool = UInt64(Automation.integer("BenchCool") ?? 30)
        let observer = BenchProgressBridge { _ in }
        model.keepAwake(.benchmark, true)
        defer { model.keepAwake(.benchmark, false) }
        var outcome = "ok"
        do {
            try await Blocking.run {
                try? FileManager.default.removeItem(at: out)
                try FileManager.default.createDirectory(at: out, withIntermediateDirectories: true)
            }
            guard let engine = model.engine else { throw AutomationError("the engine did not start") }
            for folder in folders {
                let dir = documents.appendingPathComponent(folder)
                let paths = try await Blocking.run {
                    try FileManager.default.contentsOfDirectory(
                        at: dir, includingPropertiesForKeys: nil, options: [.skipsHiddenFiles])
                        .map(\.path)
                        .sorted { $0.localizedStandardCompare($1) == .orderedAscending }
                }
                let name = String(folder.split(separator: "-").first ?? Substring(folder))
                automationLog.debug("automation: benchmark \(folder, privacy: .public), \(paths.count) frames")
                let summary = try await engine.runBenchmark(
                    name: name, paths: paths, repeats: repeats, coolSecs: cool,
                    machine: machine, request: Request(), observer: observer)
                let file = out.appendingPathComponent(summary.fileName)
                try await Blocking.run { try summary.json.write(to: file, atomically: true, encoding: .utf8) }
            }
        } catch {
            outcome = "\(error)"
        }
        automationLog.debug("automation: benchmark done: \(outcome, privacy: .public)")
        let done = out.appendingPathComponent("DONE")
        let line = "\(Automation.string("BenchRun") ?? "-") \(outcome)"
        try? await Blocking.run { try line.write(to: done, atomically: true, encoding: .utf8) }
    }
}

private struct AutomationError: Error, CustomStringConvertible {
    let description: String
    init(_ description: String) { self.description = description }
}
#endif

extension View {
    /// `action`, `delay` after the view appears, if `when` holds then.
    /// Nothing in a release build.
    @ViewBuilder
    func automation(
        _ when: @escaping @autoclosure () -> Bool, after delay: Duration,
        perform action: @escaping @MainActor () -> Void
    ) -> some View {
        #if DEBUG
        task {
            guard when() else { return }
            try? await Task.sleep(for: delay)
            action()
        }
        #else
        self
        #endif
    }
}

extension View {
    /// The workspace's automation once it appears. Nothing in a release
    /// build.
    func workspaceAutomation(_ model: AppModel) -> some View {
        // `-Tool stack`, `view`, `retouch` or `adjust`: that tool (or the
        // Viewing Stage for `view`), once the stack is on screen.
        automation(Automation.string("Tool") != nil, after: .seconds(2)) {
            if let raw = Automation.string("Tool") {
                if raw == "view" {
                    model.selectTab(nil)
                } else if let tab = WorkspaceTab(rawValue: raw) {
                    model.selectTab(tab)
                }
            }
        }
        // In Adjust (`-Tool adjust` or `-Adjust YES`), `-AdjustCrop YES`
        // then opens Crop.
        .automation(Automation.flag("AdjustCrop"), after: .seconds(4)) {
            if model.adjusting { model.openCrop() }
        }
        // `-ShowPanel List` opens Sources at its top, `Frames` at its frames;
        // `Folded` returns to the Viewing Stage.
        .automation(Automation.string("ShowPanel") != nil, after: .seconds(1)) {
            switch Automation.string("ShowPanel") {
            case "List": model.showSources(.top)
            case "Frames": model.showSources(.frames)
            case "Folded": model.selectTab(nil)
            default: break
            }
        }
        // `-ShowExport YES` opens the Export sheet.
        .automation(Automation.flag("ShowExport"), after: .seconds(3)) {
            if model.result != nil { model.present(.export) }
        }
    }
}
