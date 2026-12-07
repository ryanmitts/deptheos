# ADR-171: iOS Adjust is a mode beside Retouch, over Stacking, with the sliders under the photo or beside it by the window's shape, and the crop drawn as a window

## Status

Accepted.

## Context

Adjust on iOS drives the engine's adjust session (ADR-153, ADR-138, ADR-139): sliders, a crop with turn and flip (ADR-136), a drag preview over the settled picture, Before held, the histogram and the eyedropper. It runs on an iPhone, where height under the photo is the scarcest room, and on an iPad or foldable whose window aspect can change while Adjust is open. Retouch already takes over Stacking the same way (ADR-163), and the two must never be open together.

The engine hands every picture over straightened, turned and flipped, leaving the crop to the app (ADR-149).

## Decision

- **One mode for what is done to the render shown** (`RenderMode` in `ios/DeptheosMobile/Model/AppModel+Mode.swift`): viewing, retouching or adjusting, each case holding its own state. Only `AppModel` transitions between modes, while `PaintModel` and `AdjustModel` mutate only their active variant. `Panel` stays separate: editing modes are not sheets.
- **Adjust is a screen over Stacking**, like Retouch (`AdjustSessionView`): the photo runs full bleed with Undo, Redo, a More menu (Zoom to Fit, Export, Copy and Paste Adjustments, Reset All) and Done in the system bars.
- **The deck follows the window's shape, not its size class.** In a window taller than wide (an iPhone, an iPad in portrait or a foldable's inner screen in portrait) the deck sits under the photo showing one slider at a time — the headings' chips, the heading's slider chips (a dot on each one moved) and one tick ruler (`ParamSlider`, Straighten's too) — so the photo keeps most of the screen, with the histogram toggled over a corner of the photo. In a wider window it becomes a trailing column beside the photo showing the histogram and every group together, each slider a native track. Size class alone cannot decide this because a foldable's inner portrait screen reports regular width, where a side column would squeeze the photo into a narrow strip. The selected group, slider and tool live above the layout switch so resizing preserves them.
- **The model only displays and forwards.** `AdjustModel` mirrors the session's status and sends user edits; slider ranges, formatted values, crop handle geometry and turn/flip transforms live in the engine (`crates/deptheos_ffi/src/crop.rs`). No slider or crop rule is duplicated in Swift.
- **Sliders commit on release.** While dragging, the thumb follows the finger rather than waiting on the session's status; double-tapping a slider's label resets it, and VoiceOver reads engine-formatted values, types them, and steps one increment per change. Tapping a value types one in an alert, with a keyboard that has a minus and both decimal separators. Adjust ignores the keyboard's safe area, so the photo keeps its size, and an entry still open when the render or Adjust is left changes nothing.
- **The crop is a clipping window over the picture.** `TiledZoomView` zooms a clipping container offset to the crop rectangle whenever the pane displays the result, so both the viewer and Adjust show a cropped render cropped without redrawing pixels; the crop tool shows the whole canvas. Each picture (the settled one, a preview, marks, Before) keeps the angle it was drawn at, and `PaneFraming.partOf` and `offsetOf` say where it lies, so one of an older angle is in its own place (ADR-149). The eyedropper reads the pixel of the picture seen (`storedPixelOn`). A view zoomed in keeps its middle point between canvases of two angles.
- **The crop tool draws directly over the photo** (`CropMarkView`), dimming outside the frame, with the engine's lines for the guide chosen (ADR-136) and corner/side handles; one finger on a handle or inside the crop edits it, one outside turns the picture under it (`CropFrame.rotated`), and two pan and zoom. A drag is one change; the system canceling it puts back its start, and the tool closing ends it. The canvas laid out stays while one lasts. The angle is also a slider's row (`AdjustControl`), typed like any other. Esc closes the tool with the reframe it opened on put back, as one change. Keyboard shortcuts mirror the desktop's for entering/leaving Adjust, undo/redo, copy/paste adjustments, eyedropper, the clipping overlay, and turn/flip.
- **A tap on either of the histogram's clipping lights turns the clipping overlay on or off** (ADR-177), over the photo's corner too, where touches elsewhere on the histogram reach the photo.
- **Before and exit.** Before loads the stored render with its paint from the engine as Adjust opens and after each turn or flip, through `LatestLoad`. Leaving Adjust reloads the render when its reframe changed or the screen is not showing its saved state so the display and depth map reflect the saved reframe.

## Alternatives considered

### Adjust as a sheet

A sheet of sliders over the viewer would reuse `Panel`, but it covers the photo the sliders modify, creates a second sheet beside sources on iPad, and does not enforce mutual exclusion with Retouch.

### Cropping in the engine

Having the engine deliver cropped pixels would force a full redraw on every crop drag and still require the uncropped picture whenever the crop tool is active; a clipping window moves at zero cost.

## Consequences

- A turned render's display and depth map are laid out at their turned dimensions, and a straightened display at its canvas's; the depth map isn't straightened.
- Retouch continues to paint in stored pixels on a turned render, and has no stand-in from a straightened display.
- Compare panes show the result uncropped. A straightened one is drawn again unstraightened for them, and shows alone until that is made.

## Code

- `ios/DeptheosMobile/Model/AppModel+Mode.swift`, `ios/DeptheosMobile/Model/AppModel.swift`.
- `ios/DeptheosMobile/Model/AdjustModel.swift`, `ios/DeptheosMobile/Model/AppModel+Adjust.swift`.
- `ios/DeptheosMobile/Views/Workspace/AdjustToolPanel.swift` (the photo, the panel, Before, the histogram, the keys), `ios/DeptheosMobile/Views/Workspace/WorkspaceView.swift`, `ios/DeptheosMobile/Views/AdjustCropDeck.swift`, `ios/DeptheosMobile/Views/Kit/ParamSlider.swift`, `ios/DeptheosMobile/Views/CropOverlay.swift`, `ios/DeptheosMobile/Views/TiledZoomView.swift`.
- `crates/deptheos_ffi/src/crop.rs`, `crates/deptheos_ffi/src/adjust.rs`, `crates/deptheos_app/src/adjust/session/`.
