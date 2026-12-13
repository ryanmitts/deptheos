# ADR-149: The viewer: one view reducer for all apps, a focus rail, the depth map as the frame map, and Contribution as one light

## Status

Accepted.

## Context

Judging a stack means moving through 30 to 150 frames to find the sharp one at a spot, comparing it or another render with the result, and seeing where each frame contributed. A frame-picker menu slows inspection and does not fit beside Stack on a phone.

Only a frame map answers which frame supplied each pixel — what the apps call the depth map (ADR-161) — and every render already stores a 16-bit frame map (ADR-140). Dimming uncontributed pixels on a frame and lighting a frame on the depth map show one fact; colored tints obscure the pixels being judged. Duplicating view transitions across desktop, iOS, and Android causes edge-case drift, and keeping load status in view state lets late loads alter the active view.

## Decision

### One view reducer

- **One pure reducer in the engine** (`deptheos_app::view::View`) owns view state on the UI thread for all apps: desktop drives it directly, while iOS and Android drive it through UniFFI. It holds only IDs and modes (result alone, single frame, comparison, depth map with light, Retouch, Adjust), never pixels, timers, or load status.
- **Load status lives beside the view** in each app, reading the view to decide what to fetch. Late loads never alter view state; lit-map loads carry a token so stale failures are ignored.
- **Shared rules**: over a zero-share frame, Contribution stays selected (disabled) and resumes on the next contributing frame; a failed lit-map load turns off the light and keeps the whole map shown; selecting the currently compared render swaps sides so neither image jumps.

### The view bar and focus rail

- **Three parts left to right**: the render home control, the focus rail, and the lenses (Compare, Contribution, Depth Map). Desktop uses direct lens buttons; iOS and Android group them into one view menu whose icon highlights the active mode.
- **One tick per frame** in stack order, scaled to each frame's share of the result (uniform without a frame map). Scrubbing follows the active mode: showing the frame, comparing, lighting on the map, or painting from it in Retouch.
- **Pixel-snapped, lossless rendering**: ticks snap to whole pixels; where frames outnumber pixels, each column takes its tallest frame (never an average). Left-out frames sit in an amber lane so they never hide sharp neighbors.
- **Shares are counted on demand from the frame map** off the UI thread (~3 ms at 45 MP) rather than stored. The rail omits include/exclude controls and quality judgments (ADR-121): a short tick may still be the only sharp frame for a small detail.
- **Loads never queue**: each app keeps only the newest requested frame, showing overtaken loads newer than what is on screen. During stacking, the rail acts as a read-only progress legend.

### Depth map and Contribution

- **Every method's depth map is its frame map**, rendered on demand in a plasma palette from first accumulated frame to last (nothing extra is saved, ADR-140). Half-size levels pick a pixel rather than averaging, because averaging two frame indices names an unrelated frame.
- **Live stacking shows the forming frame map** for every method, eliminating separate focus-preview buffers (~180 MB at 45 MP).
- **The rail is the map's key**: ticks take legend colors only while the depth map is visible, and hovering or tapping the map highlights or lights that pixel's frame.
- **Contribution is one light across two canvases**: uncontributed pixels dim to gray on both the frame (its own pixels, no tint) and the depth map (its legend color) through one blend ramp. Toggling Depth Map carries the lit frame between them. Contribution over a frame is disabled in Retouch so source pixels stay clear.

### Retouch, Adjust, and reframing

- **Retouch and Adjust are view modes.** Every app lays Retouch out through the reducer: its canvas alone or compared with the source, and its depth map, which lights the active paint source and where tapping picks that frame; the view remembers the layout Retouch was left in. Showing the source in the canvas's place (a held key or the eye) is each app's. Adjust overlays the flat drag preview on the settled picture and supports holding to view the unadjusted render (ADR-138, ADR-153).
- **Each view draws one pane** (reframed result, the crop tool's whole canvas, uncropped comparison with the crop marked, Retouch canvas uncropped under the saved adjustments, or stored frame/map). Only the result and the crop tool are straightened; the result is a window on the canvas the crop tool shows (`Framing::held`, `Framing::window`). Elsewhere the crop's mark is its four corners, tilted at an angle. As the angle moves, a new canvas lies on the picture held before it with the stored point under the crop's center in place (`Framing::offset_on`), so the view stays and the picture turns under the box. That point is the crop's center as the angle, flip or turn last changed (`Status::pin`, `Framing::pinned`), so moving the crop before the full picture lands doesn't move the picture. Every picture says the angle it was drawn at and is placed by it, not by the value now: after Adjust drops what is marked (ADR-177), the one on screen can be of an older angle. A pointer is over the pixel that picture shows (`Framing::stored_pixel_on`). `Framing::part_of` says which part of such a picture a pane shows, and a phone's zoomed view keeps its middle point between two angles' canvases (`Framing::same_point`). The crop tool keeps the canvas it laid out until a drag ends, so a picture that lands in it moves nothing under the pointer; Before isn't straightened; and a compare of a straightened result shows it drawn again unstraightened (`Engine::compared_result`), and the result alone until that is drawn. Quarter-turns and flips apply on the CPU at hand-off, and straightening on the GPU before it, so panes never rotate per frame; cropping stays in each app. Pointers map back to stored coordinates, and switching cropped/uncropped panes preserves the point under the pointer.

## Alternatives considered

- **Comparison chip with frame menu and arrows**: shifts scope with Compare state and makes stepping through dozens of frames slow.
- **Even ticks or stored shares**: even ticks hide sharp regions; stored shares add schema versioning for data computed in milliseconds.
- **Skipping ticks, scrolling, or widening the rail**: skipping hides frames, scrolling loses whole-stack overview, and widening shifts the frame under the pointer.
- **Hiding or smoothing Pyramid and Wavelet maps**: discards existing data, and majority filtering fabricates uniform regions where the stack blended or speckled.
- **Dropping Contribution or tinting frames**: the half-size colored map cannot judge frame sharpness, and tints vanish against matching brightness.
- **CPU frame lighting or load status in the view**: CPU lighting duplicates aligned frames across display levels; load status in the reducer couples shared logic to per-app loading.

## Consequences

- Pyramid's ticks, map, and Contribution are estimates; Wavelet's are exact and speckled. Hand-off zones appear half-lit, highlighting halos.
- Live stacking starts flat after frame 1 and fills in as later frames win; reversed stacks invert palette order because colors follow accumulation order while the rail follows input order.
- The CLI's `--contributions` output uses the same visual model.

## Code

- `crates/deptheos_app/src/view.rs`
- `crates/deptheos_app/src/view/framing.rs`
- `crates/deptheos_app/src/runs/session/contributions.rs`
- `crates/deptheos_app/src/runs/session/stack.rs`
- `crates/deptheos_app/src/engine/present.rs`
- `crates/deptheos_core/src/map.rs`
- `crates/deptheos_core/src/plane.rs`
- `crates/deptheos_core/src/contribution.rs`
- `crates/deptheos_core/src/wavelet/wavelet.wgsl`
- `crates/deptheos_ffi/src/view.rs`
- `crates/deptheos_ffi/src/result.rs`
- `crates/deptheos_ffi/src/picture.rs`
- `crates/deptheos_gpui/src/viewer/mod.rs`
- `crates/deptheos_gpui/src/viewer/adjusted.rs`
- `crates/deptheos_gpui/src/viewer/draw.rs`
- `crates/deptheos_gpui/src/viewer/framed.rs`
- `crates/deptheos_gpui/src/viewer/input.rs`
- `crates/deptheos_gpui/src/viewer/level.rs`
- `crates/deptheos_gpui/src/viewer/loads.rs`
- `crates/deptheos_gpui/src/viewer/transform.rs`
- `crates/deptheos_gpui/src/app/view_bar.rs`
- `crates/deptheos_gpui/src/app/scrubber.rs`
- `crates/deptheos_gpui/src/app/chrome.rs`
- `crates/deptheos_gpui/src/paint.rs`
- `crates/deptheos_gpui/src/adjust.rs`
- `ios/DeptheosMobile/Views/Workspace/ViewPanel.swift`
- `ios/DeptheosMobile/Views/FocusRail.swift`
- `ios/DeptheosMobile/Views/ViewerView.swift`
- `ios/DeptheosMobile/Model/AppModel+View.swift`
- `ios/DeptheosMobile/Model/LatestLoad.swift`
- `android/app/src/main/kotlin/com/deptheos/app/model/ViewerModel.kt`
- `android/app/src/main/kotlin/com/deptheos/app/model/ViewerTypes.kt`
- `android/app/src/main/kotlin/com/deptheos/app/model/AppModelView.kt`
- `android/app/src/main/kotlin/com/deptheos/app/ui/viewer/ViewerPanes.kt`
- `android/app/src/main/kotlin/com/deptheos/app/ui/viewer/ViewPanel.kt`
- `android/app/src/main/kotlin/com/deptheos/app/ui/viewer/FocusRail.kt`
