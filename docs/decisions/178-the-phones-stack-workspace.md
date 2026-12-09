# ADR-178: On both phones a stack opens in one workspace: the photo full bleed on a lightweight Viewing Stage, a slim bar over it, a native Sources sheet for renders and frames, and a 3-tool dock (Stack, Retouch, Adjust) built from one control kit

## Status

Accepted.

## Context

A stack's screen on the phones did four jobs in four places: Stacking with its deck and the system bars, Stack Settings and the sources as sheets, and Retouch and Adjust as screens over it with their own decks and a Done. Each had its own controls, so the same choice (a chip, a toggle, a slider) looked and behaved differently from one to the next, and moving between them meant finding a different way back each time.

The photo is the work. Height under it is the scarcest room on a phone held upright, a phone on its side has too little height for anything under the photo, and a tablet or an unfolded foldable has room for the frames beside it. The iOS and Android apps should read as one product while each keeps its platform's lists, sheets, dialogs and menus.

## Decision

### One stage, one index, three tools

- **Viewing is the default stage, not a tab.** Once a stack has a render, it opens on the photo full bleed with a lightweight bottom strip (Focus Rail + Compare toggle, no card container) over a 3-tool dock (**Stack | Retouch | Adjust**, none selected). Before the first render, **Stack** opens automatically so the user lands directly on the method, main slider and Stack button; a finished run closes Stack and lands on the Viewing Stage.
- **Three tools, one-tap switching, zero Done traps.** Tapping Stack, Retouch or Adjust opens its compact tray above the 3-tool dock; tapping another tool switches directly; tapping the active tool again, swiping down on its grabber, or pressing Android Back closes it back to the Viewing Stage. Retouch and Adjust are `RenderMode` cases; Stack is `viewingStack` while viewing.
- **Retouch and Adjust wait for a result.** Before the first render they are off, and a tap on one says why. A run shows its progress in Stack's panel, with Cancel until the saving phase.
- **A tool opening or failing says so in its panel**, with Retry, rather than leaving the last tool's panel up.

### The layout

- **The photo runs full bleed and nothing sizes it.** The bar and bottom chrome float over it; their measured depths reach the photo only as its pan and fit insets (ADR-169), so opening, closing or switching a tool never moves the picture.
- **A slim, uncrowded bar**: Back to the Library, a leading side-bar toggle (`sidebar.leading` on iOS) on wide windows only, the stack's plain two-line name over what is shown (no render-list title menu; Rename Stack… and Render Info live in More), Star while viewing, a More menu for the tool's less frequent commands, and Export. Undo and Redo in Retouch and Adjust anchor above the tool tray's leading edge so the top bar never crowds on 375 pt phones and the thumb stays close.
- **The Viewing Stage** floats a slim Focus Rail beside a Compare toggle (no card) above the dock. Tapping Compare (or activating Split, Side by Side, Top and Bottom, Flicker, Contribution or Depth Map) reveals one scrollable row of layout chips right above the rail.
- **A phone on its side** (wider than tall and under 560 high) puts the Viewing Stage strip or active tool panel and dock in a column beside a full-height photo, never a tray over half of it.
- **Renders and frames live in one home (Sources).** On phones, a detached 44 pt/dp round Sources icon button (`photo.on.rectangle.angled` on iOS, `ic_photo_library` on Android—no thumbnail, no shifting badge; counts are spoken via VoiceOver/TalkBack) sits at the leading end of the 3-tool dock. Tapping it (or `66 of 66 frames ›` in Stack, which jumps to Frames) closes any active tool first so a sheet never sits over a tool tray:
  - **Portrait phone:** Opens a native bottom sheet (`.sheet` with `.medium` and `.large` detents + interactive background at `.medium` on iOS 26; `ModalBottomSheet` on Material 3). At half height, tapping a render or frame updates the photo live above the sheet (tapping at `.large` drops to `.medium` on iOS); pulling up gives full height for bulk frame management; swiping down or Back dismisses. Render Info and Add Frames questions push inside the sheet at full height.
  - **Landscape phone:** Opens the same list in a full-height trailing column beside the full-height photo.
  - **Wide window** (900 points on iOS, 840 dp on Android, and not short): Permanent 300-wide leading side bar while viewing, toggled by the top-bar button after Back, hidden in Retouch and Adjust so a frame or render can't be changed under them.
- **The keyboard never changes the shape.** The shape is read from the window, not the area the keyboard leaves, so typing a value never flips the layout or closes its prompt.
- **Export stays a sheet** opened from the bar. It, New Batch, the camera and the dialogs present over the workspace as they do anywhere.
- **Library, Settings, sheets, dialogs and menus stay native.** The kit is for what sits over the photo.

### One control kit

- **One set of controls over the photo on both phones**: a round icon button, a pill, a chip with an edited dot, capsule tabs, a hold control (on while held; a tap toggles it under VoiceOver or TalkBack), and the 22-point panel. One primary action per screen takes the accent fill (Stack in Stack, Photos in Export); a selected chip or toggle takes a neutral raised fill and a thin edge, and the `edited` token marks what was changed. iOS draws panels in glass, falling back to the `hud` fill with Reduce Transparency; Android draws them solid in `hud` with its edge, since a blur over the tiled viewer would cost every frame.
- **One slider, two looks** (`ParamSlider`). Settings (the stack's, the brush's, Export's quality) use the platform's track. Adjust and Crop's Straighten use one tick ruler under chips for the group's sliders: the ticks move with the finger and snap from tick to tick, pulling up drags finer, and a detent is felt at each tick, a firmer one at neutral and another at either end. Both work in the engine's track positions, so a bent track such as kelvin keeps its shape, and a typed value may land between ticks. A double tap on the name resets; a tap on the value types one.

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
- `android/app/src/main/kotlin/com/deptheos/app/ui/kit/`, `android/app/src/main/kotlin/com/deptheos/app/ui/workspace/Workspace.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/workspace/WorkspaceBar.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/workspace/StackPanel.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/viewer/ViewPanel.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/retouch/RetouchPanel.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/adjust/AdjustPanel.kt`.
- `android/app/src/main/kotlin/com/deptheos/app/model/Panel.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/AppModelWorkspace.kt`.
- `design/README.md`, `design/tokens.json`.
