# ADR-178: On both phones a stack opens in one workspace: the photo full bleed under a native bar, a symmetrical Viewing Stage bottom action bar over a centered Focus Rail, and non-modal resizable sheets or trailing inspector columns for tools

## Status

Accepted.

## Context

A stack's screen on the phones did four jobs in four places: Stacking with its deck and the system bars, Stack Settings and the sources as sheets, and Retouch and Adjust as screens over it with their own decks and a Done. Each had its own controls, so the same choice (a chip, a toggle, a slider) looked and behaved differently from one to the next, and moving between them meant finding a different way back each time.

The photo is the work. Height under it is the scarcest room on a phone held upright, a phone on its side has too little height for anything under the photo, an unfolded iPhone Duo moves standard toolbars to a vertical edge in outer and inner-landscape poses, and a tablet or wide window has room for sidebars and trailing inspectors beside the photo without dimming modals. The iOS and Android apps should read as one product while each relies on native platform controls (Liquid Glass, `NavigationStack`/`.toolbar`, native sheets on iOS; Material 3 Expressive floating toolbars, non-modal sheets, predictive back, and fold awareness on Android).

## Decision

### One stage, symmetrical action bar, three tools

- **Viewing is the default stage, not a tab.** Once a stack has a render, it opens on the photo full bleed with a centered interactive **Focus Rail** pill (hidden for single-frame stacks) floating lightly above a symmetrical bottom action bar: a detached leading **Sources** button, a centered 3-tool action pill (**Stack · Retouch · Adjust**), and a detached trailing **View** menu button (`viewfinder` at rest, morphing to the active Compare, Contribution, or Depth Map glyph while on). Before the first render, **Stack** opens automatically; a finished run closes Stack and lands on the Viewing Stage.
- **Action bar, not a tab bar.** Tapping **Stack**, **Retouch**, or **Adjust** opens that tool and hides the outer bottom action bar so vertical photo space is reclaimed and sheets never stack over toolbars. Dismissing the sheet or tapping Done returns cleanly to the Viewing Stage. Retouch and Adjust are `RenderMode` cases; Stack is `viewingStack` while viewing.
- **Retouch and Adjust wait for a result.** Before the first render they are disabled, and a run shows its progress in Stack's panel, with Cancel until the saving phase.
- **A tool opening or failing says so in its panel**, with Retry, rather than leaving the last tool's panel up.

### The layout

- **The photo runs full bleed with the Photomator smart fit rule.** Top and bottom chrome float over the full-bleed photo with no dark header gradient scrim. When the photo is at fit (`isFitted`), opening a sheet or trailing inspector column smoothly refits it into the clear space above or beside the panel; when the user is zoomed in (`!isFitted`), opening a tool or Sources leaves zoom and pan untouched so the panel floats over the canvas (ADR-169).
- **Native top bar**: On iOS, the workspace runs inside a native `NavigationStack` with `.toolbarBackgroundVisibility(.hidden, for: .navigationBar)`, placing Back in `.cancellationAction`, a leading `sidebar.leading` toggle on wide windows, an inline title/subtitle, and trailing `Star`, `Export`, and `ToolbarOverflowMenu` (with `VerticalBarEdgeReader` on iOS 27.1+ so iPhone Duo automatically relocates controls into its vertical edge bar without corner clipping). On Android, floating `HudBackground` buttons sit over the transparent top bar with title legibility shadows.
- **Sources (Renders over Frames in one list)**:
  - **Portrait phone / narrow window:** Native resizable bottom sheet (`.sheet` with `[.medium, .large]` detents + `.presentationBackgroundInteraction(.enabled(upThrough: .medium))` on iOS; `NonModalSheet` on Android). At half height the user can pan/zoom the live photo above the sheet; tapping a render or frame while expanded drops to half height to reveal the photo; pulling up gives full height for bulk frame management.
  - **Landscape phone:** Full-height trailing column beside the photo.
  - **Wide iPad / tablet window** (900 pt on iOS, 840 dp on Android, and not short): Overlaid 300-wide leading side bar while viewing, toggled by the top bar's sidebar button.
- **Stack (resizable sheet / trailing inspector)**:
  - **Portrait phone / narrow window:** Native resizable sheet (`[.height(260), .large]` on iOS; two-detent `NonModalSheet` on Android). Compact height shows Method, main slider, a single `"N frames ›"` link in the header (`Add Frames` CTA only when empty), `"More Settings"`, and primary `Stack`. Pulling the grabber up or tapping `"More Settings"` smoothly expands to full height revealing all Advanced and Alignment settings.
  - **Landscape phone and wide iPad/tablet:** Trailing non-modal inspector column (~320 wide) on the right edge (avoiding dimmed centered iPad page sheets).
- **Adjust (Photomator pattern — resizable sheet / trailing inspector)**:
  - **Portrait phone / narrow window:** Native resizable sheet (`[.fraction(0.42), .large]` + interactive background on iOS; two-detent `NonModalSheet` on Android) with header Undo/Redo/Done, section jump pills (`WB · Tone · Presence · Detail · Vignette · Crop`), and a scrollable list of grouped horizontal **colored track sliders**.
  - **Landscape phone and wide iPad/tablet:** Trailing non-modal inspector column (~320 wide) on the right edge with the same scrollable grouped colored sliders, Undo/Redo, Before hold button, and histogram.
- **Retouch (compact floating brush bar, no grabber pill)**:
  - Because painting uses the full canvas, Retouch stays a compact floating bottom bar (Brush/Eraser, Brush Settings in a native `.popover` on iPad or compact sheet on phones, Source Focus Rail, Eye peek, Sharpest Frame dropper, Undo/Redo, and prominent `Done`) with no misleading grabber pill.
- **The keyboard never changes the shape.** The shape is read from the window, not the area the keyboard leaves, so typing a value never flips the layout or closes its prompt.
- **Export stays a sheet** opened from the bar. It, New Batch, the camera and the dialogs present over the workspace as they do anywhere.
- **Library, Settings, sheets, dialogs and menus stay native.** The kit is for what sits over the photo.

### One control kit

- **Native platform material over the photo**: iOS uses Liquid Glass (`GlassEffectContainer`, `.buttonStyle(.glass)` / `.buttonStyle(.glassProminent)`, and `.glassEffect(.regular.interactive(), in: .capsule)` with touch growth on `FocusRail`), falling back to `hud` under Reduce Transparency. Android uses Material 3 Expressive floating toolbars (`HorizontalFloatingToolbar` / `VerticalFloatingToolbar`) and solid `hud` surfaces with a 1 dp `hud-border` edge, since live blur over a tiled viewer would cost every frame.
- **Opponent-axis White Balance sliders (`ParamSlider`)**: Horizontal tracks for Stack, Brush, Export quality, and Adjust, with muted opponent-color gradient tracks only for White Balance (`Temperature` and `Tint`, centered at 0.50 while the detent tick marks the as-shot neutral) and plain neutral tracks with directional active fills for all other sliders. Crop Straighten keeps the tactile tick ruler. All sliders work in the engine's track positions, double-tap on the label resets, and tapping the value types one.

## Alternatives considered

### Keep separate screens for Retouch and Adjust over Stacking

Each would keep its own bars, deck and Done, and moving from Adjust to Retouch would take two exits and an entry. Tabs make each tool one tap away and leave one place to learn.

### A tray under the photo rather than over it

Boxing the photo above the tray makes it jump each time the tray opens, folds or changes height between tools, and shrinks it to a strip on a phone. Floating the tray with the photo fitted inside the chrome's insets keeps the picture still.

### A fourth View tab with a persistent tray and full-screen Frames page

Making View a fourth tab inside a permanent floating tray ate nearly 40% of the screen just to view a photo, duplicated renders and frames across three places, and forced rejecting a native bottom sheet ("a sheet over a sheet"). Treating Viewing as the lightweight default stage and closing any active tool before opening Sources lets both platforms use a native live-preview bottom sheet with zero double-sheet clutter.

### Glass on Android too

Compose has no live blur over a view drawn in tiles without redrawing it each frame; a solid panel reads the same and costs nothing.

### Rulers everywhere, or tracks everywhere

A ruler gives the fine, centered control Adjust needs but is slow for a setting set once; a track is quick to set but coarse at the neutral point that matters in Adjust. Each is used where it fits.

## Consequences

- Every entry point of the old screens has a place in a panel, the bar's More menu, or the Frames page; `docs/parity.md` names them.
- A control drawn over the photo comes from the kit; a new one is added there for both phones.
- The phones differ from the desktop, which keeps its inspector and view bar (ADR-149).

## Code

- `ios/DeptheosMobile/Views/Kit/Kit.swift`, `ios/DeptheosMobile/Views/Kit/ParamSlider.swift`.
- `ios/DeptheosMobile/Views/Workspace/WorkspaceView.swift`, `ios/DeptheosMobile/Views/Workspace/WorkspaceBar.swift`, `ios/DeptheosMobile/Views/Workspace/StackButton.swift`, `ios/DeptheosMobile/Views/Workspace/StackPanel.swift`, `ios/DeptheosMobile/Views/Workspace/ViewPanel.swift`, `ios/DeptheosMobile/Views/Workspace/RetouchPanel.swift`, `ios/DeptheosMobile/Views/Workspace/AdjustToolPanel.swift`.
- `ios/DeptheosMobile/Model/AppModel+Tabs.swift`, `ios/DeptheosMobile/Model/Panel.swift`, `ios/DeptheosMobile/Model/AppModel+Mode.swift`.
- `android/app/src/main/kotlin/com/deptheos/app/ui/kit/`, `android/app/src/main/kotlin/com/deptheos/app/ui/workspace/Workspace.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/workspace/WorkspaceBar.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/workspace/StackPanel.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/workspace/NonModalSheet.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/WindowFold.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/viewer/ViewPanel.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/retouch/RetouchPanel.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/adjust/AdjustPanel.kt`.
- `android/app/src/main/kotlin/com/deptheos/app/model/Panel.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/AppModelWorkspace.kt`.
- `design/README.md`, `design/tokens.json`.
