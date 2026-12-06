#if DEBUG
import CoreGraphics
import Foundation
import UIKit
@preconcurrency import DeptheosEngine

private let probeLog = AppLog(category: "probe")

extension AppModel {
    /// The memory probe the launch environment names, logged.
    func probeLocalTone() async {
        let environment = ProcessInfo.processInfo.environment
        guard let draw = environment["DEPTHEOS_PROBE_LOCAL_TONE"] else { return }
        let band = environment["DEPTHEOS_PROBE_BAND"].flatMap { UInt32($0) } ?? 512
        let line = await ask { engine, request in
            try await engine.probeLocalTone(
                draw: draw, width: 8192, height: 5464, band: band, request: request)
        }
        probeLog.info("\(line ?? "local tone probe failed", privacy: .public)")
    }

    /// Adjust's tick probe the launch environment names, logged.
    func probeAdjustTick() async {
        guard let kind = ProcessInfo.processInfo.environment["DEPTHEOS_PROBE_ADJUST_TICK"] else { return }
        let region = kind.hasPrefix("region")
        let local = kind.hasSuffix("local")
        let screen = UIScreen.main.nativeBounds.size
        let (sw, sh) = (UInt32(max(screen.width, screen.height)), UInt32(min(screen.width, screen.height)))
        guard let probe = await ask({ engine, request in
            try await engine.probeAdjustTicks(width: 8192, height: 5460, local: local, request: request)
        }) else {
            probeLog.error("adjust tick probe: the copies weren't made")
            return
        }
        let lines = try? await Blocking.run { () -> String in
            var draw: [Double] = [], copy: [Double] = [], image: [Double] = [], shown: [Double] = []
            var total: [Double] = [], inPlace: [Double] = [], size = ""
            for step in 1...40 {
                let start = DispatchTime.now()
                let tick = try probe.tick(step: UInt32(step), screenWidth: sw, screenHeight: sh, region: region)
                let drawn = DispatchTime.now()
                let pixels = DisplayImage(width: tick.width, height: tick.height, pixels: probe.pixels(), space: .srgb)
                let copied = DispatchTime.now()
                guard let cgImage = pixels.makeCGImage() else { continue }
                let made = DispatchTime.now()
                // Drawn once, as the layer's first display copies it.
                let context = CGContext(
                    data: nil, width: cgImage.width, height: cgImage.height, bitsPerComponent: 8,
                    bytesPerRow: 0, space: CGColorSpace(name: CGColorSpace.sRGB)!,
                    bitmapInfo: CGImageAlphaInfo.noneSkipFirst.rawValue | CGBitmapInfo.byteOrder32Little.rawValue)
                context?.draw(cgImage, in: CGRect(x: 0, y: 0, width: cgImage.width, height: cgImage.height))
                let end = DispatchTime.now()
                // The same pixels read where the engine holds them.
                let address = probe.pixelsAddress()
                let bytes = Int(tick.width * tick.height * 4)
                if address != 0, let pointer = UnsafeRawPointer(bitPattern: UInt(address)),
                   let provider = CGDataProvider(dataInfo: nil, data: pointer, size: bytes, releaseData: { _, _, _ in }),
                   let held = CGImage(
                       width: Int(tick.width), height: Int(tick.height), bitsPerComponent: 8, bitsPerPixel: 32,
                       bytesPerRow: Int(tick.width) * 4, space: CGColorSpace(name: CGColorSpace.sRGB)!,
                       bitmapInfo: CGBitmapInfo(rawValue: CGImageAlphaInfo.noneSkipFirst.rawValue
                           | CGBitmapInfo.byteOrder32Little.rawValue),
                       provider: provider, decode: nil, shouldInterpolate: true, intent: .defaultIntent) {
                    context?.draw(held, in: CGRect(x: 0, y: 0, width: held.width, height: held.height))
                }
                let placed = DispatchTime.now()
                let ms = { (a: DispatchTime, b: DispatchTime) in Double(b.uptimeNanoseconds - a.uptimeNanoseconds) / 1e6 }
                draw.append(ms(start, drawn)); copy.append(ms(drawn, copied))
                image.append(ms(copied, made)); shown.append(ms(made, end)); total.append(ms(start, end))
                inPlace.append(ms(start, drawn) + ms(end, placed))
                size = "\(tick.width)x\(tick.height)"
            }
            let settles = try (1...3).map { try probe.settle(step: UInt32(40 + $0)) }
            func stats(_ v: [Double]) -> String {
                let s = v.dropFirst(5).sorted()
                guard !s.isEmpty else { return "?" }
                let at = { (q: Double) in s[Int((Double(s.count - 1) * q).rounded())] }
                return String(format: "%.1f / %.1f", at(0.5), at(0.95))
            }
            return "adjust tick probe, \(kind), \(size) on a \(sw)x\(sh) screen, median / p95 ms: "
                + "draw \(stats(draw)), copy into Swift \(stats(copy)), CGImage \(stats(image)), "
                + "drawn \(stats(shown)), total \(stats(total)); read in place, total \(stats(inPlace)); "
                + settles.joined(separator: "; ")
        }
        probeLog.info("\(lines ?? "adjust tick probe failed", privacy: .public)")
    }
}
#endif
