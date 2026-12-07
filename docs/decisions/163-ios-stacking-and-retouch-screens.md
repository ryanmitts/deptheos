# ADR-163: iOS Stacking and Retouch: the photo full bleed under the system's bars, the sources behind one Frames | Renders switch, one sheet at a time that covers the photo, and Retouch's one deck with the source beside the canvas

## Status

Accepted.

## Context

The iOS Stacking screen shows one stack: its photo, its frames and renders, its Stack Settings, and Retouch over a render. It runs on an iPhone, an iPad (whose window may be narrower than a two-column layout) and foldable displays whose outer screen is short with a vertical side bar and whose inner screen is regular width with a fold that can divide it when partly open. Vertical height under the photo is the scarcest space on phones and tablets.

Retouch paints a render back from one of its frames, another render of the stack, or the original (ADR-148). Choosing what to paint from, seeing whether it lines up with the painted result, and finding which frame contributed to a region are its main tasks.

## Decision

### The photo and the system's bars

- **Full-bleed photo under system bars.** The photo runs under the navigation bar, viewer deck (ADR-149) and any side bar, stopping at a sidebar column only at regular width. Controls stay inside the safe area and zoomed photos drag clear of them. The system navigation bar and title menu hold the stack name and active render state; showing a render draws no extra overlay (ADR-142). Stacking uses dark chrome locally so the Library beneath keeps the user's theme.
- **Tap to hide controls, no Focus Mode or renders strip.** Tapping the photo toggles chrome, status bar and home indicator (kept visible under VoiceOver). iOS intentionally omits desktop's Focus Mode and bottom renders strip: vertical room is tight, renders live beside frames, and tap-to-hide already gives the photo the whole screen.

### Sources, sheets and columns

- **One Frames | Renders source view.** `SourcesSidebar` serves the regular-width split-view column, compact Frames sheet and Retouch source column. Its header identifies external frame storage and offers Copy Frames into Deptheos for in-place folders (ADR-145).
- **One sheet presentation at compact width.** At regular width, sources live in a split-view column and Stack Settings in a popover. At compact width, all bar-button sheets share one presentation (`Panel`), swapping content at the same height without dismiss-and-present animation. Crossing between compact and regular width carries open sources between sheet and column.
- **No stacked compact sheets, and sheets cover the photo.** Only one compact modal presentation is active at a time (`Presented`); sub-flows push onto the open sheet while Export and camera dismiss it first. The topmost presentation owns the error alert. Sheets cover the photo and deck without rescaling; at low height the photo stays interactive and notices sit above the sheet.

### Stack, fold and opening

- **One Stack placement per shape.** Stack sits at the end of the viewer deck (or the vertical side bar on a short outer display, or trailing a vertical fold), and in the Stack Settings sheet bar.
- **Fold-aware layout.** Reserved regions split the deck and Stack across a vertical fold, divide compare panes at the fold, avoid inner cameras, and keep an even Library column count. Zoom, scroll position and prompts live above the size-class branch so folding preserves state.
- **One-request stack open.** Opening a stack is one lifecycle request (ADR-143): Stacking fades in over the Library from the in-memory thumbnail so layout does not jump when the full picture lands.

### Retouch

- **One deck matching Stacking's slots.** `RetouchDeck` replaces Stacking's deck on every shape, joining a Paint From menu directly to the focus rail (ADR-149) beside the view menu, source peek, Sharpest Frame and Brush/Eraser.
- **Source beside the canvas.** `RetouchPhoto` shows Painted, Split, Side by Side or Top and Bottom panes (or peeks the source in place), synced in zoom and pan while painting stays on the canvas. Depth Map overlays the lit frame map (ADR-149) as pan-only, and Sharpest Frame picks the contributing frame from a tap or two-finger tap.
- **Shared mode and paint session.** Retouch and Adjust are cases of one `RenderMode` in `ios/DeptheosMobile/Model/AppModel+Mode.swift` (ADR-171), preventing both from opening together. Paint source selection, scrubbing and failure states come from `PaintSession` (ADR-148). The canvas opens over the displayed render until tiles are ready, shows an inline retry card on failure, and clears/restores the viewer to the result on entry and exit.

## Alternatives considered

### Boxing the photo between bars, or matching desktop's Focus Mode and renders strip

Boxing shrinks the photo to a third of a short upright screen. A bottom renders strip spends the scarcest vertical room, and Focus Mode duplicates tap-to-hide.

### Separate sheets or refitting the photo above a low sheet

Independent sheets animate down and up when switching, and stacking sheets covers both the photo and bars on compact screens. Refitting the photo above a low sheet makes the photo jump on open/close and squeezes landscape photos into a strip.

### Per-shape Retouch controls or source peek only

Separate control layouts duplicate the UI without letting the user compare source alignment beside the canvas while brushing. Source peek alone shows sharpness at one point, not alignment against surrounding painted pixels.

## Consequences

- Controls over the photo stay inside the safe area and contribute to viewer pan margins; overlays meant to stay visible with a low sheet position themselves above it.
- Views spanning the viewer or Library read `ReservedAreas`, and compact flows push onto the open sheet rather than stacking modals.
- iOS and desktop intentionally diverge on renders placement and Focus Mode; Retouch and Adjust share `RenderMode` so only one editing mode opens at a time.

## Code

- `ios/DeptheosMobile/Views/Workspace/WorkspaceView.swift` (the shell: bar, tray, landscape column, side bar, sheets), `ios/DeptheosMobile/Views/Workspace/WorkspaceBar.swift`, `ios/DeptheosMobile/Views/Workspace/StackPanel.swift`, `ios/DeptheosMobile/Views/Workspace/ViewPanel.swift`, `ios/DeptheosMobile/Views/ViewerView.swift`, `ios/DeptheosMobile/Views/ReservedAreas.swift`, `ios/DeptheosMobile/Views/ContentView.swift`.
- `ios/DeptheosMobile/Views/SourcesSidebar.swift`, `ios/DeptheosMobile/Views/RendersList.swift`, `ios/DeptheosMobile/Views/FramesList.swift`, `ios/DeptheosMobile/Views/InspectorView.swift`, `ios/DeptheosMobile/Model/FileSource.swift`.
- `ios/DeptheosMobile/Model/Panel.swift`, `ios/DeptheosMobile/Model/AppModel+Tabs.swift` (the tabs over `RenderMode` and `ViewingTab`), `ios/DeptheosMobile/Model/AppModel.swift`, `ios/DeptheosMobile/Model/AppModel+Mode.swift`, `ios/DeptheosMobile/Model/AppModel+Opening.swift`, `ios/DeptheosMobile/Model/PaintModel.swift`, `ios/DeptheosMobile/Model/AppModel+Retouch.swift`.
- `ios/DeptheosMobile/Views/Workspace/RetouchPanel.swift`, `ios/DeptheosMobile/Views/RetouchPanes.swift`, `ios/DeptheosMobile/Views/PaintControls.swift`, `ios/DeptheosMobile/Views/PaintCanvas.swift`, `crates/deptheos_ffi/src/paint.rs`.
