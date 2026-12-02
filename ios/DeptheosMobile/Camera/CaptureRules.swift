@preconcurrency import DeptheosEngine
import Foundation

// The camera's rates and space, from the engine's capture rules, which
// Android shares.

extension PhotoFormat {
    var capture: CaptureFormat {
        switch self {
        case .heic: .heic
        case .raw: .raw
        }
    }
}

extension PhotoResolution {
    var capture: CaptureResolution {
        switch self {
        case .twelve: .twelve
        case .fortyEight: .largest
        }
    }
}

extension CameraView {
    /// The most frames a second a sweep takes while it is stacked as it is
    /// shot: slower to stack, a hand-held sweep moves too far between
    /// frames for them to align.
    static func liveRate(_ format: PhotoFormat, _ resolution: PhotoResolution) -> Int {
        Int(captureLiveRate(format: format.capture, resolution: resolution.capture))
    }

    /// The Burst Rate menu's rates under `live`, or `live` alone when it is
    /// under them all.
    static func offeredRates(live: Int?) -> [Int] {
        captureOfferedRates(live: live.map(UInt32.init)).map(Int.init)
    }

    /// The rate chosen (0 for as fast as it can) held to `live`; `nil` is
    /// as fast as the camera can.
    static func sweepRate(chosen: Int, live: Int?) -> Int? {
        captureSweepRate(chosen: UInt32(max(chosen, 0)), live: live.map(UInt32.init)).map(Int.init)
    }

    /// The room a bracket of `frames` needs, with the reserve a burst leaves.
    static func bracketBytes(_ frames: Int, _ format: PhotoFormat, _ resolution: PhotoResolution) -> Int64 {
        Int64(captureBracketBytes(frames: UInt32(frames), format: format.capture, resolution: resolution.capture))
    }
}

extension CameraController {
    /// Once a written frame leaves less, the burst is cut short
    /// (`OutOfSpace`), with room to stack it.
    nonisolated static let spaceReserve = Int64(captureSpaceReserve())
}
