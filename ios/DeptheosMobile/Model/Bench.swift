import UIKit
@preconcurrency import DeptheosEngine

extension BenchMachine {
    /// This device as a benchmark record names it, as `label` when given.
    @MainActor static func current(label: String? = nil) -> BenchMachine {
        let device = UIDevice.current
        let process = ProcessInfo.processInfo
        device.isBatteryMonitoringEnabled = true
        let power: String? = switch device.batteryState {
        case .charging, .full: "AC Power"
        case .unplugged: "Battery Power"
        default: nil
        }
        var sysinfo = utsname()
        uname(&sysinfo)
        let hardware = withUnsafePointer(to: &sysinfo.machine) {
            $0.withMemoryRebound(to: CChar.self, capacity: 1) { String(cString: $0) }
        }
        return BenchMachine(
            label: label ?? device.model,
            os: "\(device.systemName) \(device.systemVersion)",
            cpu: hardware,
            threads: UInt32(process.activeProcessorCount),
            memoryGb: (Double(process.physicalMemory) / Double(1 << 30) * 10).rounded() / 10,
            power: power,
            powerMode: process.isLowPowerModeEnabled ? "low power" : "automatic"
        )
    }
}

extension BenchSummary {
    /// `<machine>-<stack>-<format>.json`, as in `web/measured/benchmarks/`.
    var fileName: String {
        let slug: (String) -> String = { s in
            s.lowercased()
                .map { $0.isLetter || $0.isNumber ? String($0) : "-" }
                .joined()
                .trimmingCharacters(in: CharacterSet(charactersIn: "-"))
        }
        return "\(slug(label))-\(slug(stackName))-\(format.lowercased()).json"
    }
}

/// A benchmark's progress, handed to `onUpdate`.
final class BenchProgressBridge: BenchObserver, @unchecked Sendable {
    private let onUpdate: @Sendable (BenchUpdate) -> Void

    init(_ onUpdate: @escaping @Sendable (BenchUpdate) -> Void) {
        self.onUpdate = onUpdate
    }

    func progress(update: BenchUpdate) {
        onUpdate(update)
    }
}
