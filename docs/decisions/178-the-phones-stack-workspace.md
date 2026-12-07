# ADR-178: On both phones a stack opens in one workspace: the photo full bleed, a slim bar over it, and a floating tray whose tabs are Stack, View, Retouch and Adjust, built from one control kit

## Status

Accepted.

## Context

A stack's screen on the phones did four jobs in four places: Stacking with its deck and the system bars, Stack Settings and the sources as sheets, and Retouch and Adjust as screens over it with their own decks and a Done. Each had its own controls, so the same choice (a chip, a toggle, a slider) looked and behaved differently from one to the next, and moving between them meant finding a different way back each time.

The photo is the work. Height under it is the scarcest room on a phone held upright, a phone on its side has too little height for anything under the photo, and a tablet or an unfolded foldable has room for the frames beside it. The iOS and Android apps should read as one product while each keeps its platform's lists, sheets, dialogs and menus.

## Decision

### One workspace, four tabs

- **A stack opens in one workspace** whose tabs are the tools: Stack (the method, its settings, the frames and Stack), View (the renders, the layouts and the focus rail, ADR-149), Retouch (ADR-163) and Adjust (ADR-171). The tab is not stored on its own: Retouch and Adjust are the render's mode (`RenderMode`), and Stack or View is a small choice kept only while viewing (`ViewingTab`). Choosing a tab enters or leaves a mode through the paths Done used, so whatever leaving did still happens, and Retouch and Adjust can never both be open.
- **View, Retouch and Adjust wait for a result.** Before the first render they are off, and a tap on one says why. A run shows its progress in Stack's panel, with Cancel until the saving phase; a finished run lands on View.
- **A tab opening or failing says so in its panel**, with Retry, rather than leaving the last tool's panel up.

### The layout

- **The photo runs full bleed and nothing sizes it.** The bar and tray float over it; their measured depths reach the photo only as its pan and fit insets (ADR-169), so opening, folding or switching the tray never moves the picture.
- **A slim bar**: Back to the Library, the stack's name with its menu over the render's line, Undo and Redo in Retouch and Adjust only (each scoped to that tool's session, with a short notice that is also announced), a More menu for the tool's less frequent commands, and Export.
- **The tray** is the chosen tool's panel over the tabs, at most 560 points or dp wide and centered. Tapping the chosen tab again, or the grabber, or swiping down folds the panel to the tabs alone.
- **A phone on its side** (wider than tall and under 560 high) puts the panel and tabs in a column beside a full-height photo, never a tray over half of it.
- **A wide window** (900 points on iOS, 840 dp on Android, and not short) adds the frames and renders as a 300-wide side bar while viewing, put away in Retouch and Adjust so a frame or render can't be changed under them; elsewhere the same list is the All Frames sheet.
- **The keyboard never changes the shape.** The shape is read from the window, not the area the keyboard leaves, so typing a value never flips the layout or closes its prompt.
- **Export stays a sheet** opened from the bar, so the tabs never show a tool behind it.
- **Library, Settings, sheets, dialogs and menus stay native.** The kit is for what sits over the photo.

### One control kit

- **One set of controls over the photo on both phones**: a round icon button, a pill, a chip with an edited dot, capsule tabs, a hold control (on while held; a tap toggles it under VoiceOver or TalkBack), and the 22-point panel. One primary action per screen takes the accent fill (Stack in Stack, Photos in Export); a selected chip or toggle takes a neutral raised fill and a thin edge, and the `edited` token marks what was changed. iOS draws panels in glass, falling back to the `hud` fill with Reduce Transparency; Android draws them solid in `hud` with its edge, since a blur over the tiled viewer would cost every frame.
- **One slider, two looks** (`ParamSlider`). Settings (the stack's, the brush's, Export's quality) use the platform's track. Adjust and Crop's Straighten use one tick ruler under chips for the group's sliders: the ticks move with the finger and snap from tick to tick, pulling up drags finer, and a detent is felt at each tick, a firmer one at neutral and another at either end. Both work in the engine's track positions, so a bent track such as kelvin keeps its shape, and a typed value may land between ticks. A double tap on the name resets; a tap on the value types one.

## Alternatives considered

### Keep separate screens for Retouch and Adjust over Stacking

Each would keep its own bars, deck and Done, and moving from Adjust to Retouch would take two exits and an entry. Tabs make each tool one tap away and leave one place to learn.

### A tray under the photo rather than over it

Boxing the photo above the tray makes it jump each time the tray opens, folds or changes height between tools, and shrinks it to a strip on a phone. Floating the tray with the photo fitted inside the chrome's insets keeps the picture still.

### Glass on Android too

Compose has no live blur over a view drawn in tiles without redrawing it each frame; a solid panel reads the same and costs nothing.

### Rulers everywhere, or tracks everywhere

A ruler gives the fine, centered control Adjust needs but is slow for a setting set once; a track is quick to set but coarse at the neutral point that matters in Adjust. Each is used where it fits.

## Consequences

- Every entry point of the old screens has a place in a panel, the bar's More menu, or the sources; `docs/parity.md` names them.
- A control drawn over the photo comes from the kit; a new one is added there for both phones.
- The phones differ from the desktop, which keeps its inspector and view bar (ADR-149).

## Code

- `ios/DeptheosMobile/Views/Kit/Kit.swift`, `ios/DeptheosMobile/Views/Kit/ParamSlider.swift`.
- `ios/DeptheosMobile/Views/Workspace/WorkspaceView.swift`, `ios/DeptheosMobile/Views/Workspace/WorkspaceBar.swift`, `ios/DeptheosMobile/Views/Workspace/StackPanel.swift`, `ios/DeptheosMobile/Views/Workspace/ViewPanel.swift`, `ios/DeptheosMobile/Views/Workspace/RetouchPanel.swift`, `ios/DeptheosMobile/Views/Workspace/AdjustToolPanel.swift`.
- `ios/DeptheosMobile/Model/AppModel+Tabs.swift`, `ios/DeptheosMobile/Model/Panel.swift`, `ios/DeptheosMobile/Model/AppModel+Mode.swift`.
- `android/app/src/main/kotlin/com/deptheos/app/ui/kit/`, `android/app/src/main/kotlin/com/deptheos/app/ui/workspace/Workspace.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/workspace/WorkspaceBar.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/workspace/StackPanel.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/viewer/ViewPanel.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/retouch/RetouchPanel.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/adjust/AdjustPanel.kt`.
- `android/app/src/main/kotlin/com/deptheos/app/model/Panel.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/AppModelWorkspace.kt`.
- `design/README.md`, `design/tokens.json`.
