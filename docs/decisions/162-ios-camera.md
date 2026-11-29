# ADR-162: The iOS camera shoots stacks itself: focus-locked bursts by sweep or bracket, laid out from the screen's shape, with focus peaking of its own

## Status

Accepted.

## Context

A focus bracket needs focus to step through the subject while exposure, white balance, framing, orientation and the physical lens stay fixed. Ordinary camera apps vary exposure and white balance between shots, or switch between the wide and ultra-wide lenses mid-burst.

The camera runs on an iPhone upright and on its side, an iPad, and foldable displays whose inner screen is near-square and can be partly open with a fold across it. A back camera can also face the user, where a mirror preview is expected.

The photographer needs to see where the focal plane is while shooting. Focus peaking marks in-focus detail on the live preview; it must stay quiet where nothing is in focus and line up with whatever the preview shows.

## Decision

### Bursts

- **Two modes.** **Sweep** locks focus at closest focus while the shutter is held and the photographer moves toward the subject. **Bracket** steps the lens from a starting focus across a chosen step size and frame count, waiting for the lens to settle before each shot, with an optional countdown for touch shake.
- **Physical lens and exposure lock.** Exposure, white balance and the first frame's orientation hold for the whole burst after metering settles. The controller binds to one physical back camera (ultra-wide, wide or telephoto), never the virtual multi-camera device, so iOS never switches lenses mid-burst. By default it selects an autofocus ultra-wide that focuses closer than the wide, otherwise the wide.
- **Zero shutter lag is off for brackets and on for sweeps.** Zero shutter lag can return a frame buffered before the lens settled. Dropped bracket steps retry before advancing so frames stay ordered near to far (ADR-146).
- **Bayer RAW over ProRAW.** Where supported, 12 MP Bayer RAW DNG is the default (decoded per ADR-131), alongside 12 MP and 48 MP HEIC. Bayer RAW preserves linear sensor data without per-frame tone mapping, noise reduction or sharpening.
- **Backpressure, room and interruptions.** Bounded in-flight captures prevent `AVCapturePhotoOutput` rejections, sweeps throttle under thermal or battery pressure, and bursts check free space before starting and stop early to leave room to stack. Completed bursts save to `Documents/Captures` and open as a new stack (or stay in Captures while the app is busy). With Live Stack on, the burst is stacked as it is shot (ADR-176). Interrupted bursts with at least two frames offer Stack Them or Discard; a failed burst alerts without tearing down the session. Session, burst and screen lifecycles each follow one enum (ADR-143).

### Layout

- **Derived from screen geometry, never stored.** Layout is computed on every change from screen size, safe area, fold reserved regions and the preview's measured aspect ratio.
- **The picture fits first; controls take the remaining room:** `overlaid` (bars over full-screen viewfinder on upright phones), `below` (fixed-height control band under viewfinder on upright iPads), `beside` (trailing column on landscape screens or near-square inner displays), and `book`/`table` (viewfinder on one side of a fold, controls on the other). Between `below` and `beside`, the larger picture wins; a flat fold splits only when one side keeps most of the maximum picture area.
- **Shared preview and screen-level shutter tracking.** Every layout keeps controls in the same order and moves one preview view rather than recreating it. Shutter touches track at screen level so rotating mid-sweep does not release the shutter.
- **Mirrored preview and peaking, never mirrored photos.** When the back camera faces the user, preview and peaking mirror together while captured frames stay unmirrored.

### Focus peaking

- **Phone cameras only.** Focus peaking runs in the iOS and Android cameras (ADR-173); the desktop has no camera and uses the contribution overlay after stacking (ADR-121).
- **Custom GPU metric, separate from the stacker's.** Implemented in Metal Performance Shaders and Metal kernels with no CPU readback: a guided filter denoises the viewfinder frame, fine one-pixel gradients are compared against coarser multi-pixel slopes, and three color tiers trigger only when clearing both an absolute floor (keeping defocused frames quiet) and a frame-adaptive threshold from mean and spread. Border pixels are excluded to avoid clamp artifacts.

## Alternatives considered

### Apple ProRAW

ProRAW applies multi-frame demosaicing and local tone mapping per shot, which varies across a bracket. Bayer RAW gives the stacker linear sensor measurements in which only focus changes.

### One fixed layout across all screen shapes

Overlaid bars cover the picture on tablets and inner foldable displays; fitting between bars shrinks the viewfinder on upright phones; filling the screen with a crop guide hides half of an upright frame on a square display; splitting controls across both sides straddles the fold.

### Mirroring the photos too, or mirroring only the preview

Mirroring captured frames reverses lettering and asymmetric subjects in the stack and its exports. Mirroring only the preview puts peaking on the opposite side of the edges it marks.

### Using the stacker's focus metric or a Sobel percentile threshold

The stacker's metric uses wide pooling for winner-take-all selection across frames (ADR-120) rather than crisp single-frame edge marks. A Sobel percentile marks high-contrast out-of-focus edges and amplifies sensor noise when nothing is in focus.

## Consequences

- A Bayer RAW frame is about 24 MB at 12 MP and its stack exports as DNG.
- Any new camera control must appear in every layout in the same order.
- Defocused viewfinder frames stay quiet because every peaking tier must clear the absolute floor.

## Code

- `ios/DeptheosMobile/Camera/CameraController.swift`, `ios/DeptheosMobile/Camera/CameraController+Burst.swift`, `ios/DeptheosMobile/Camera/CameraController+Lenses.swift`, `ios/DeptheosMobile/Camera/CameraController+Exposure.swift`, `ios/DeptheosMobile/Camera/CameraController+Setup.swift`, `ios/DeptheosMobile/Camera/CameraController+Interruptions.swift`.
- `ios/DeptheosMobile/Camera/CameraView.swift`, `ios/DeptheosMobile/Camera/CameraBars.swift`, `ios/DeptheosMobile/Camera/CameraShutter.swift`, `ios/DeptheosMobile/Camera/CameraLayout.swift`, `ios/DeptheosMobile/Camera/CameraPreview.swift`.
- `ios/DeptheosMobile/Camera/FocusPeaking.swift`, `ios/DeptheosMobile/Camera/FocusPeakingShader.swift`, `ios/DeptheosMobile/Camera/Peaking.swift`.
- `ios/DeptheosMobile/Model/AppModel+Capture.swift`.
