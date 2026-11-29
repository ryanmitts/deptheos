# ADR-164: iOS shows the full image through one tiled view, holds only what is on screen, sheds under pressure, and requires A12 or newer with live memory sizing

## Status

Accepted.

## Context

Checking a stack's sharpness at 100% is what a focus-stacking tool is for. A flat picture capped at 4096 px on its long side shows a 45 MP result at under half its width and a 100 MP one at under a third. Every picture the viewer shows (the result, the depth map, the lit map, a compared frame or render) is built by the engine as a tiled pyramid (`PresentedImage`, 510 px cores with a 1 px gutter), and Retouch's canvas already draws such a pyramid by zoom at full size (ADR-148).

On iOS the app's CPU and GPU memory share one pool, and the system terminates an app that exceeds its limit. Stacking holds several full-size frames and the GPU working set at once (ADR-111). `UIRequiredDeviceCapabilities` has no key for RAM, and the App Store lets a later release relax capabilities but never add them.

## Decision

### One picture, one tiled view

- **One engine picture (`Picture`) and one tiled view (`TiledPictureView`).** Every viewer call returns a `Picture` holding a `PresentedImage`, providing a flat 4096 px base and on-demand tiles copied on the interactive lane. Retouch's tile canvas serves every pane: result, depth and lit maps, single frames, Split/Flicker overlays, compare panes and Retouch's source pane.
- **Base first, tiles past 1:1.** Up to the base's native resolution, only the flat base draws. Finer pyramid levels (at most four levels down to ~1024 px; depth map at half size) fetch tiles off the main thread, newest first, applying a tile only while its picture and level remain current (ADR-143). Missing tiles show the base underneath so nothing flashes blank.
- **Per-pane ownership and fast scrubbing.** Each slot carries its own `Picture` beside its flat image via `LatestLoad`. Scrubbing a frame keeps its fast preview and decodes a full `Picture` only once settled, using stacking's decoders so 100% colors match. Flat images remain for thumbnails, opening stand-ins, live stacking previews and unaligned compare frames.
- **Zoom limits.** Double-tap toggles fit and 100% (one image pixel per physical screen pixel); pinch spans a quarter of fit to 800% or 16× fit, synced across compare panes as image fractions.

### Memory

- **Hold only what is on screen.** The app retains only the active result, one compare side (plus the outgoing one until replaced), one lit map and one selected frame. Saving takes a thumbnail and releases map levels before encoding. Backgrounding drops full-size pictures while keeping flat bases, rebuilding visible pictures on return under saved adjustments and orientation.
- **Off-main-thread memory pressure shedding.** A dispatch source (`ios/DeptheosMobile/Model/MemoryPressure.swift`) listens off the main thread — `script/check-phone-rules.sh` permits a global queue only there, in `Blocking` and in the bookmark resolver — shedding the engine (`shed_memory`) before trimming the app on the main actor. Moderate pressure or backgrounding trims off-screen thumbnails; critical pressure or any shed while stacking also drops off-screen full-size pictures and empties the GPU texture pool.
- **Adjust checks live available memory.** Because open render GPU copies, redraw strips and previews share the app pool (ADR-114), Adjust checks `os_proc_available_memory` (minus reserve) against peak added memory and refuses when it will not fit, matching stack refusal (ADR-111). Every shed and state change logs `phys_footprint` and `os_proc_available_memory`.

What a picture holds (8-bit BGRA, full pyramid ~4/3 of level 0; map at half size ~1/4 of that):

| Stack | Result pyramid | Map pyramid | A compared frame | The stack's own pixels |
|---|---|---|---|---|
| 24 MP | 128 MB | 32 MB | 128 MB | 144 MB |
| 45 MP | 240 MB | 60 MB | 240 MB | 270 MB |
| 61 MP | 325 MB | 81 MB | 325 MB | 366 MB |
| 100 MP | 533 MB | 133 MB | 533 MB | 600 MB |

### The device floor

- **`UIRequiredDeviceCapabilities` requires `arm64` and `iphone-ipad-minimum-performance-a12`** (`ios/DeptheosMobile-Info.plist`), covering devices with an A12 Bionic chip or newer rather than gating installation on `iphone-performance-gaming-tier`.
- **Live memory readings size and gate work.** Rather than restricting installation to 8 GB gaming-tier devices, the app relies on `os_proc_available_memory` to budget stacks (ADR-111) and Adjust sessions (ADR-114) for each device's actual memory, refusing work that will not fit before it starts.

## Alternatives considered

### A bigger flat picture

Raising the flat base to full resolution decodes and uploads the entire image for every pane and scrub — 800 MB for two 100 MP panes in Split or Flicker — and slows stack opening.

### `CATiledLayer`

It fetches tiles on its own threads, fades tiles in over blank regions, chooses power-of-two levels independently of the engine's pyramid, and offers no control over request currency (ADR-143).

### A detail patch or on-demand level-0 tiles

A settled-pan detail patch blurs every time the view moves and must be synchronized across split panes. Rendering level-0 tiles on demand saves the most RAM but adds substantial complexity for RAW development and warped compare frames.

### Gating installation on `iphone-performance-gaming-tier`

Requiring the gaming tier restricts installation to 8 GB iPhones (iPhone 15 Pro and newer) and M-series/A17 Pro iPads, excluding older A12+ devices that can stack smaller camera bursts comfortably. Requiring A12 and sizing work against live `os_proc_available_memory` lets more devices install while still refusing stacks that exceed available memory.

## Consequences

- Retouch and the viewer share one tiled view, so fixes and optimizations apply to both.
- Devices from A12 Bionic upward can install the app; the maximum stack size each device can run is governed by its live available memory rather than a static hardware tier.
- `UIRequiredDeviceCapabilities` can be relaxed in future releases but never tightened after submission.

## Code

- `crates/deptheos_ffi/src/picture.rs`, `crates/deptheos_ffi/src/paint.rs`, `crates/deptheos_ffi/src/settings.rs`, `crates/deptheos_app/src/engine/present.rs`, `crates/deptheos_app/src/engine/memory.rs`.
- `ios/DeptheosMobile/Views/TiledPictureView.swift`, `ios/DeptheosMobile/Views/TiledZoomView.swift`, `ios/DeptheosMobile/Views/PaintCanvas.swift`, `ios/DeptheosMobile/Views/ZoomToFit.swift`, `ios/DeptheosMobile/Model/ViewTypes.swift`, `ios/DeptheosMobile/Model/AppModel+Pictures.swift`, `ios/DeptheosMobile/Model/LatestLoad.swift`, `ios/DeptheosMobile/Model/MemoryPressure.swift`, `ios/DeptheosMobile/Model/AppModel+Lifecycle.swift`.
- `ios/DeptheosMobile-Info.plist`, `script/check-phone-rules.sh`.
