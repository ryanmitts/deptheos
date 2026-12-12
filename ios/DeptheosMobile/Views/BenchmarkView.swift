import SwiftUI
import UIKit
@preconcurrency import DeptheosEngine

nonisolated private let benchLog = AppLog(category: "benchmark")

/// Settings ▸ Benchmark: times Pyramid + ECC on the currently open stack or a
/// bundled sample, reporting median time and MP/s and exporting the JSON record
/// used by `web/measured/benchmarks/`.
struct BenchmarkView: View {
    @Environment(AppModel.self) private var model

    @State private var source: BenchSource = .sample(.hornet)
    @State private var mode: BenchMode = .quick
    /// Changed only by `setRun`.
    @State private var run = BenchRun.idle

    private var currentStackFrames: [String] {
        model.rows.filter(\.included).map(\.url.path)
    }

    private var hasCurrentStack: Bool {
        currentStackFrames.count >= 2
    }

    private var currentStackLabel: String {
        let name = model.stackName ?? "Current Stack"
        return "\(name) (\(currentStackFrames.count) frames)"
    }

    private var libraryStacks: [LibraryBenchStack] {
        var seen = Set<String>()
        var result: [LibraryBenchStack] = []
        // Newest render per stack first.
        for render in model.history.renders.reversed() {
            if seen.insert(render.stack).inserted {
                let includedCount = zip(render.frames, render.included).filter(\.1).count
                let name = AppModel.named(render.stackName)
                result.append(LibraryBenchStack(
                    stackID: render.stack,
                    renderID: render.id,
                    name: name,
                    frames: includedCount
                ))
            }
        }
        return result
    }

    private var availableSources: [BenchSource] {
        var list: [BenchSource] = []
        var includedIDs = Set<String>()
        if hasCurrentStack {
            list.append(.currentStack)
            includedIDs.insert(model.stackID)
        }
        for stack in libraryStacks where !includedIDs.contains(stack.stackID) && stack.frames >= 2 {
            list.append(.library(stack))
        }
        for sample in SampleStack.offered where sample.bundled != nil {
            list.append(.sample(sample))
        }
        return list
    }

    var body: some View {
        Form {
            Section {
                Picker("Stack", selection: $source) {
                    ForEach(availableSources, id: \.self) { item in
                        Text(sourceTitle(item)).tag(item)
                    }
                }
                .disabled(run.isRunning)

                Picker("Mode", selection: $mode) {
                    ForEach(BenchMode.allCases, id: \.self) { m in
                        Text(m.label).tag(m)
                    }
                }
                .disabled(run.isRunning)
            } header: {
                Text("Configuration")
            } footer: {
                Text("Times Pyramid + ECC end to end (disk read, decode, align, stack, and viewer image). Thorough matches `deptheos bench --live --repeat 5 --cool 30`.")
            }

            Section {
                if case .running(_, let status) = run {
                    HStack(spacing: 12) {
                        ProgressView()
                        Text(status)
                            .foregroundStyle(.secondary)
                    }
                    Button("Cancel", role: .destructive) {
                        cancelBenchmark()
                    }
                } else {
                    Button {
                        startBenchmark()
                    } label: {
                        Label("Run Benchmark", systemImage: "play.fill")
                    }
                    // Not while a stack or batch runs: they would share the GPU.
                    .disabled(model.engine == nil || availableSources.isEmpty || !model.running.isIdle)
                }
            }

            if case .failed(let message) = run {
                Section {
                    Text(message)
                        .foregroundStyle(.red)
                }
            }

            if case .done(let report, let jsonFileURL, let copied) = run {
                Section("Results") {
                    LabeledContent("Median") {
                        Text(String(format: "%.2f s", report.seconds))
                            .monospacedDigit()
                            .fontWeight(.semibold)
                    }
                    LabeledContent("Throughput") {
                        Text(String(format: "%.0f MP/s", report.mpxPerS))
                            .monospacedDigit()
                    }
                    LabeledContent("Per Frame") {
                        Text(String(format: "%.1f ms", report.msPerFrame))
                            .monospacedDigit()
                    }
                    LabeledContent("Range") {
                        Text(String(format: "%.2f–%.2f s", report.fastest, report.slowest))
                            .monospacedDigit()
                    }
                    LabeledContent("Stack") {
                        Text("\(report.frames) × \(report.width)×\(report.height) \(report.format)")
                            .monospacedDigit()
                            .foregroundStyle(.secondary)
                    }
                }

                Section {
                    Button {
                        UIPasteboard.general.string = report.markdown
                        setRun(.done(report, json: jsonFileURL, copied: true))
                    } label: {
                        Label(copied ? "Copied Summary" : "Copy Summary", systemImage: copied ? "checkmark" : "doc.on.doc")
                    }
                    if let jsonFileURL {
                        ShareLink(item: jsonFileURL) {
                            Label("Share JSON…", systemImage: "square.and.arrow.up")
                        }
                    }
                }
            }
        }
        .navigationTitle("Benchmark")
        .navigationBarTitleDisplayMode(.inline)
        .onAppear {
            if hasCurrentStack {
                source = .currentStack
            } else if let first = availableSources.first {
                source = first
            }
        }
        .onDisappear {
            cancelBenchmark()
        }
    }

    private func sourceTitle(_ item: BenchSource) -> String {
        switch item {
        case .currentStack:
            return currentStackLabel
        case .library(let stack):
            return "\(stack.name) (\(stack.frames) frames)"
        case .sample(.hornet):
            return "Sample: Hornet (66 frames · 11 MP)"
        case .sample(.circuitBoard):
            return "Sample: Circuit Board (200 frames · 11 MP)"
        }
    }

    private func startBenchmark() {
        guard let engine = model.engine, model.running.isIdle, !run.isRunning else { return }
        let req = Request()
        setRun(.running(req, status: "Preparing frames…"))
        let selectedSource = source
        let currentName = model.stackName ?? "stack"
        let currentPaths = currentStackFrames
        let machine = currentMachineInfo()
        let repeats = mode.repeats
        let coolSecs = mode.coolSecs

        let observer = BenchProgressBridge { update in
            Task { @MainActor in
                let status = switch update {
                case .warmup:
                    "Warming up GPU shaders…"
                case let .cooldown(round, totalRounds, secondsLeft):
                    "Cooling down before run \(round) of \(totalRounds) (\(secondsLeft) s)…"
                case let .running(round, totalRounds, frame, frames):
                    "Run \(round) of \(totalRounds) · Frame \(frame) of \(frames)"
                }
                setStatus(status, of: req)
            }
        }

        Task {
            do {
                let resolved: (name: String, paths: [String])
                switch selectedSource {
                case .currentStack:
                    resolved = (currentName, currentPaths)
                case .library(let stack):
                    let working = try await engine.workingOfRender(request: req, id: stack.renderID)
                    let paths = listRows(list: working.list).filter(\.included).map(\.url.path)
                    resolved = (stack.name, paths)
                case .sample(let sample):
                    guard let dir = sample.bundled,
                          let urls = try? await Blocking.run(.interactive, {
                              try FileManager.default.contentsOfDirectory(
                                at: dir, includingPropertiesForKeys: nil, options: [.skipsHiddenFiles])
                          })
                    else {
                        end(req, .failed("Bundled sample frames could not be found."))
                        return
                    }
                    let sorted = urls
                        .filter { ["jpg", "jpeg", "png", "tif", "tiff", "dng"].contains($0.pathExtension.lowercased()) }
                        .sorted { $0.lastPathComponent.localizedStandardCompare($1.lastPathComponent) == .orderedAscending }
                        .map(\.path)
                    resolved = (sample.name, sorted)
                }

                guard resolved.paths.count >= 2 else {
                    end(req, .failed("Need at least 2 frames to run a benchmark."))
                    return
                }

                setStatus("Warming up GPU shaders…", of: req)
                let summary = try await engine.runBenchmark(
                    name: resolved.name,
                    paths: resolved.paths,
                    repeats: repeats,
                    coolSecs: coolSecs,
                    machine: machine,
                    request: req,
                    observer: observer
                )
                end(req, .done(summary, json: writeTempJSON(summary), copied: false))
            } catch EngineError.Canceled {
                end(req, .idle)
            } catch {
                end(req, .failed(error.localizedDescription))
            }
        }
    }

    private func cancelBenchmark() {
        guard case .running(let req, _) = run else { return }
        req.cancel()
        setRun(.idle)
    }

    /// Run `req` ending as `outcome`, unless it was canceled.
    private func end(_ req: Request, _ outcome: BenchRun) {
        guard case .running(let current, _) = run, current === req else { return }
        setRun(outcome)
    }

    private func setStatus(_ status: String, of req: Request) {
        guard case .running(let current, _) = run, current === req else { return }
        setRun(.running(req, status: status))
    }

    /// The one place `run` changes, logged; Auto-Lock stays off while it runs.
    private func setRun(_ new: BenchRun) {
        if run.name != new.name {
            benchLog.debug("benchmark: \(run.name, privacy: .public) → \(new.name, privacy: .public)")
        }
        run = new
        model.keepAwake(.benchmark, new.isRunning)
    }

    private func writeTempJSON(_ summary: BenchSummary) -> URL? {
        let slug: (String) -> String = { s in
            s.lowercased()
                .map { $0.isLetter || $0.isNumber ? String($0) : "-" }
                .joined()
                .trimmingCharacters(in: CharacterSet(charactersIn: "-"))
        }
        let filename = "\(slug(summary.label))-\(slug(summary.stackName))-\(summary.format.lowercased()).json"
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(filename)
        try? summary.json.write(to: url, atomically: true, encoding: .utf8)
        return url
    }

    private func currentMachineInfo() -> BenchMachine {
        let device = UIDevice.current
        let process = ProcessInfo.processInfo
        device.isBatteryMonitoringEnabled = true
        let power: String? = switch device.batteryState {
        case .charging, .full: "AC Power"
        case .unplugged: "Battery Power"
        default: nil
        }
        let powerMode = process.isLowPowerModeEnabled ? "low power" : "automatic"
        let memGB = (Double(process.physicalMemory) / Double(1 << 30) * 10.0).rounded() / 10.0
        let hwModel = hardwareIdentifier()
        let label = device.model
        let os = "\(device.systemName) \(device.systemVersion)"
        return BenchMachine(
            label: label,
            os: os,
            cpu: hwModel,
            threads: UInt32(process.activeProcessorCount),
            memoryGb: memGB,
            power: power,
            powerMode: powerMode
        )
    }

    private func hardwareIdentifier() -> String {
        var sysinfo = utsname()
        uname(&sysinfo)
        return withUnsafePointer(to: &sysinfo.machine) {
            $0.withMemoryRebound(to: CChar.self, capacity: 1) { String(cString: $0) }
        }
    }
}

/// The benchmark page's run.
///
/// Lifecycle: idle, running (its request and the line shown), done (the
/// summary, its JSON file, whether it was copied) or failed (why). Changed
/// only by `BenchmarkView.setRun`.
///
///     idle, done, failed ──Run Benchmark──▶ running
///     running ──its progress──▶ running, the line changed
///     running ──summary──▶ done
///     running ──error──▶ failed
///     running ──Cancel, the page left──▶ idle
///     done ──Copy Summary──▶ done, copied
private enum BenchRun {
    case idle
    case running(Request, status: String)
    case done(BenchSummary, json: URL?, copied: Bool)
    case failed(String)

    var isRunning: Bool {
        if case .running = self { true } else { false }
    }

    /// For the log.
    var name: String {
        switch self {
        case .idle: "idle"
        case .running: "running"
        case .done: "done"
        case .failed: "failed"
        }
    }
}

private struct LibraryBenchStack: Hashable {
    let stackID: String
    let renderID: String
    let name: String
    let frames: Int
}

private enum BenchSource: Hashable {
    case currentStack
    case library(LibraryBenchStack)
    case sample(SampleStack)
}

private enum BenchMode: CaseIterable, Hashable {
    case quick
    case standard
    case thorough

    var repeats: UInt32 {
        switch self {
        case .quick: 3
        case .standard: 3
        case .thorough: 5
        }
    }

    var coolSecs: UInt64 {
        switch self {
        case .quick: 5
        case .standard: 30
        case .thorough: 30
        }
    }

    var label: String {
        switch self {
        case .quick: "Quick (3 runs · 5 s pause)"
        case .standard: "Standard (3 runs · 30 s cooldown)"
        case .thorough: "Thorough (5 runs · 30 s cooldown)"
        }
    }
}

private final class BenchProgressBridge: BenchObserver, @unchecked Sendable {
    private let onUpdate: @Sendable (BenchUpdate) -> Void

    init(_ onUpdate: @escaping @Sendable (BenchUpdate) -> Void) {
        self.onUpdate = onUpdate
    }

    func progress(update: BenchUpdate) {
        onUpdate(update)
    }
}
