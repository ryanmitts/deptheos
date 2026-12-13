# ADR-163: iOS Stacking and Retouch: the sources in one list of renders and frames, one presentation at a time that covers the photo, and Retouch with the source beside the canvas

## Status

Accepted.

## Context

The iOS Stacking screen shows one stack: its photo, its frames and renders, its Stack Settings, and Retouch over a render. It runs on an iPhone, an iPad (whose window may be narrower than a two-column layout) and foldable displays whose outer screen is short with a vertical side bar and whose inner screen is regular width with a fold that can divide it when partly open. Vertical height under the photo is the scarcest space on phones and tablets.

Retouch paints a render back from one of its frames, another render of the stack, or the original (ADR-148). Choosing what to paint from, seeing whether it lines up with the painted result, and finding which frame contributed to a region are its main tasks.

## Decision

### The workspace and the sources

- **One workspace** (ADR-178): the photo full bleed under a slim bar and a floating tray whose tabs are Stack, View, Retouch and Adjust. The workspace is dark locally so the Library beneath keeps the user's theme; showing a render draws no extra overlay (ADR-142).
- **Tap to hide controls, no Focus Mode.** Tapping the photo hides the bar, the tray, the status bar and the home indicator (kept visible under VoiceOver), never while painting, splitting or cropping, or from the Frames page. The desktop's Focus Mode would duplicate it.
- **One list of the stack's renders and frames.** `SourcesSidebar` is a Renders section over a Frames section, the 300-point side bar in a wide window and the Frames page elsewhere, its list over the whole page, reached by the stack button, in the bar after Back or as a circle beside the tabs as a debug setting picks, and by the counts ending the Stack and View panels' strips (ADR-178). Its header identifies external frame storage and offers Copy Frames into Deptheos for in-place folders (ADR-145).
- **One presentation at a time, covering the photo.** Only one modal presentation is up at a time (`Presented`); the sources' sub-flows (Render Info, Files' questions) push inside the Frames page rather than presenting. The topmost presentation owns the error alert. Sheets and the Frames page cover the photo without rescaling it (ADR-178).

### Fold and opening

- **Fold-aware layout.** Reserved regions keep the bar and tray clear of a vertical fold (Back and the name before it, the buttons after it, the tray on its wider side), divide compare panes at the fold, keep the controls clear of inner cameras, and keep an even Library column count. Zoom, scroll position and prompts live above the size-class branch so folding preserves state.
- **One-request stack open.** Opening a stack is one lifecycle request (ADR-143): Stacking fades in over the Library from the in-memory thumbnail so layout does not jump when the full picture lands.

### Retouch

- **One panel.** Retouch's tab holds Brush and Eraser, the source peek, Sharpest Frame, and chips for the source and the brush's settings; the source's chip shows the Paint From rail (ADR-149), and scrubbing it shows the source frame.
- **Source beside the canvas.** `RetouchPhoto` shows Painted, Split, Side by Side or Top and Bottom panes, laid out by the engine's view as on the desktop (ADR-149), or peeks the source in place (the app's own, as the desktop's held key is), synced in zoom and pan while painting stays on the canvas. Depth Map overlays the lit frame map (ADR-149) as pan-only, and Sharpest Frame picks the contributing frame from a tap or two-finger tap.
- **Shared mode and paint session.** Retouch and Adjust are cases of one `RenderMode` in `ios/DeptheosMobile/Model/AppModel+Mode.swift` (ADR-171), preventing both from opening together. Paint source selection, scrubbing and failure states come from `PaintSession` (ADR-148). The canvas opens over the displayed render until tiles are ready, says why with Retry in its panel on failure, and clears/restores the viewer to the result on entry and exit. Done or a tab after changes keeps Retouch on screen until the paint's display comes, as on Android (ADR-148).

## Alternatives considered

### Boxing the photo between bars, or the desktop's Focus Mode

Boxing shrinks the photo to a third of a short upright screen, and Focus Mode duplicates tap-to-hide.

### Stacked sheets, or refitting the photo above a sheet

Stacking sheets covers both the photo and its controls on a phone. Refitting the photo above a low sheet makes it jump on open and close and squeezes a landscape photo into a strip.

### Per-shape Retouch controls or source peek only

Separate control layouts duplicate the UI without letting the user compare source alignment beside the canvas while brushing. Source peek alone shows sharpness at one point, not alignment against surrounding painted pixels.

## Consequences

- Controls over the photo stay inside the safe area and contribute to the viewer's pan margins.
- Views spanning the viewer or Library read `ReservedAreas`, and the sources' flows push inside the Frames page, or onto an open sheet, rather than stacking modals.
- iOS and the desktop diverge on Focus Mode; Retouch and Adjust share `RenderMode` so only one editing mode opens at a time.

## Code

- `ios/DeptheosMobile/Views/Workspace/WorkspaceView.swift` (the shell: bar, Viewing Stage, tool trays, landscape column, side bar, native Sources sheet), `ios/DeptheosMobile/Views/Workspace/WorkspaceBar.swift`, `ios/DeptheosMobile/Views/Workspace/StackButton.swift`, `ios/DeptheosMobile/Views/Workspace/StackPanel.swift`, `ios/DeptheosMobile/Views/Workspace/ViewPanel.swift`, `ios/DeptheosMobile/Views/ViewerView.swift`, `ios/DeptheosMobile/Views/ReservedAreas.swift`, `ios/DeptheosMobile/Views/ContentView.swift`.
- `ios/DeptheosMobile/Views/SourcesSidebar.swift`, `ios/DeptheosMobile/Views/RendersList.swift`, `ios/DeptheosMobile/Views/FramesList.swift`, `ios/DeptheosMobile/Views/InspectorView.swift`, `ios/DeptheosMobile/Model/FileSource.swift`.
- `ios/DeptheosMobile/Model/Panel.swift`, `ios/DeptheosMobile/Model/AppModel+Tabs.swift` (the tabs over `RenderMode` and `ViewingTab`), `ios/DeptheosMobile/Model/AppModel.swift`, `ios/DeptheosMobile/Model/AppModel+Mode.swift`, `ios/DeptheosMobile/Model/AppModel+Opening.swift`, `ios/DeptheosMobile/Model/PaintModel.swift`, `ios/DeptheosMobile/Model/AppModel+Retouch.swift`.
- `ios/DeptheosMobile/Views/Workspace/RetouchPanel.swift`, `ios/DeptheosMobile/Views/RetouchPanes.swift`, `ios/DeptheosMobile/Views/PaintControls.swift`, `ios/DeptheosMobile/Views/PaintCanvas.swift`, `crates/deptheos_ffi/src/paint.rs`.
