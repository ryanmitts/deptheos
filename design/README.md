# Deptheos design language

The brand's colors, corners and type live in one file, `tokens.json`. The desktop, iOS and Android apps' colors are generated from it, so they stay in step. The website sets its own (below).

## Rules

- **The photo is the loudest thing on screen.** Chrome stays quiet: cool grays, one accent, no decoration.
- **One accent, for actions only.** The blue from the app icon marks what you can click, what is selected, and what has focus. It is not used for decoration or headings.
- **The photo backdrop is neutral.** Surfaces may lean slightly cool, but the area behind a photo (`viewer`) is a plain dark gray in both modes, so colors read true.
- **Chrome over the photo is one recipe.** What the app draws over a photo (tile pills, the viewer's tags, Retouch's chips, the drop targets, the Library's preview) is the `hud` fill, edge and text, the same in light and dark mode, with the theme's corner and one shadow (`overlay_surface` in the desktop's `look.rs`). A floating bar or card built from the kit's controls (the view bar, the progress card) has the same edge, corner and shadow on the theme's surface, because the kit draws its controls in the theme's colors.
- **Status colors mean status.** Green is done, amber needs a look, red is an error. They are not used elsewhere.
- **System fonts in the apps.** SF on Apple platforms, Segoe UI on Windows. Numbers that line up use the system font's tabular digits (the `tnum` feature), not a monospace font. The website sets its own type (below).
- **Two corner sizes.** 6 px for most things, 8 px for dialogs and cards. Small details (inline code, labels on photos) may go down to 4 px.
- **A quiet website.** Real photos and measured numbers are the visuals. Links are underlined. No stock gradients; the one place a gradient belongs is a depth map, where it shows data (and the app icon's own fill, in the logo).
- **The phones stay native, but for what sits over the photo.** The Library, Settings, sheets, dialogs, lists and menus use the system's controls; only the accent is ours. The controls over a stack's photo are the mobile kit (below), the same on both phones. In dark mode iOS gets a deeper blue (`ios-dark`) than the other platforms, because iOS puts white labels on the tint.
- **Readable everywhere.** Text is at least 4.5:1 against what it sits on, and control edges (inputs, checkboxes, off switches) at least 3:1, in both modes.

## The website's own layer

The website does not read `tokens.json`. Its palette, type and spacing are in `web/src/site/site-tokens.css`, a hand-written file that only the website reads, so nothing there reaches the apps:

- **Palette.** The same cool grays and the app icon's blue (`#1f57a3` in light), tuned for long reading: a background a shade off the panels, body text a step softer than headings (`--body`), a stronger line for table heads (`--line-strong`), an accent hover and tint. Dark mode keeps the photo backdrop neutral.
- **Type.** IBM Plex Sans for text and IBM Plex Mono for data (captions in camera-data form, labels, numbers, figure readouts), both OFL and self-hosted from `@fontsource`, with the system stack as fallback. A scale of about 1.25 on 17 px.
- **Spacing and corners.** A 4 px spacing scale, a 680 px text column, a 1200 px page; cards and figures use 10 px corners.
- **The logo.** The app icon's glyph on its blue tile, from `DeptheosAppIcon.icon` (see `web/README.md`).

Change an app value in `tokens.json` and a website value in `site-tokens.css`. A change to the brand itself (the accent) goes in both.

## Changing a value

1. Edit `design/tokens.json`.
2. Run `node script/tokens.mjs` (`just tokens`).
3. Commit the token file and the generated files together. `node script/tokens.mjs --check` fails if they differ.

A color is `#rrggbb`, or `#rrggbbaa` where it is see-through (the chrome over the photo, and colors the desktop paints itself). The generator refuses a `viewer` or `hud*` token that differs between light and dark; `node --test script/` runs its tests.

## Generated files

| File | Platform | What it holds |
|---|---|---|
| `ios/DeptheosMobile/Assets.xcassets/AccentColor.colorset` | iOS | The tint, light and dark. Set as the app's global accent in the Xcode project. |
| `ios/DeptheosMobile/Assets.xcassets/Viewer.colorset` | iOS | The photo backdrop, `Color.viewer` in Swift. |
| `ios/DeptheosMobile/Assets.xcassets/AccentFill.colorset` | iOS | The one primary button fill (`Stack`, `Done`), `Color.accentFill` in Swift. |
| `ios/DeptheosMobile/Assets.xcassets/Edited.colorset` | iOS | The dot that marks something edited, `Color.edited` in Swift. |
| `ios/DeptheosMobile/Assets.xcassets/Hud*.colorset` | iOS | Chrome over the photo (`Color.hud`, `Color.hudBorder`, `Color.hudText`). |
| `crates/deptheos_gpui/themes/deptheos.json` | Desktop | gpui-kit light and dark themes, loaded at startup. The generator maps each token to gpui-kit's keys. |
| `crates/deptheos_gpui/src/brand.rs` | Desktop | Colors the app paints itself (viewer backdrop, marks and chrome over the photo). |
| `android/app/src/main/kotlin/com/deptheos/app/ui/Brand.kt` | Android | The photo backdrop (`ViewerBackground`) and chrome over the photo (`HudBackground`, `HudBorder`, `HudText`) and the edited dot (`Edited`); the rest of its chrome takes the system's dynamic colors. |

## Tokens

| Token | Used for |
|---|---|
| `background` | Page and window |
| `surface` | Panels, cards, popovers, desktop sidebar |
| `surface-sunken` | Inputs, inline code, segmented control tracks, recessed panels |
| `surface-raised` | Raised active controls on sunken tracks, such as a selected segment |
| `surface-hover` / `surface-active` | Hover / pressed on neutral controls |
| `text` / `text-muted` | Body text / captions and labels |
| `text-segment` | Labels of a segmented control's unselected segments |
| `line` | Borders and dividers |
| `control-border` | Edges of inputs, checkboxes and off switches |
| `accent` / `on-accent` | Actions, links, selection, focus / text on accent fills |
| `accent-fill` / `on-accent-fill` | The one primary button per screen: Stack in Stacking and the phones' Stack panel, Done in the desktop's Retouch, Photos in the phones' Export, the welcome's Add Frames… on an empty Library (the Library's title bar has none) / its text |
| `edited` | The dot that marks something edited |
| `success` / `warning` / `danger` | Status |
| `viewer` | Photo backdrop |
| `hud` / `hud-border` / `hud-text` | Chrome over the photo: its translucent fill, its edge, its text. The same in both modes |

Name new tokens by what they are for, not by their color, so a value can change without touching the code that uses it.

## The mobile workspace kit

A stack opens in one workspace on both phones (ADR-178): the photo full bleed, a transparent native bar over it (no dark scrim), a centered Focus Rail pill above a symmetrical bottom action bar (`Sources`, `Stack · Retouch · Adjust`, `View`), and non-modal sheets or trailing inspector columns for the active tool. What sits over the photo comes from one kit (`ios/DeptheosMobile/Views/Kit/`, `android/app/src/main/kotlin/com/deptheos/app/ui/kit/`):

- **Surfaces**: iOS uses native Liquid Glass (`GlassEffectContainer`, `.buttonStyle(.glass)`, `.glassEffect(.regular.interactive())`), falling back to `hud` with Reduce Transparency; Android uses Material 3 Expressive floating toolbars and solid `hud` surfaces with a 1 dp `hud-border` edge.
- **Controls**: a round icon button, a pill, a chip (a name, its value, and an `edited` dot once changed), action bar buttons, and a hold control (on while held; a tap toggles it under VoiceOver or TalkBack). Each has at least a 44-point (48 dp) target, even where it draws smaller.
- **One accent fill a screen.** `accent-fill` (iOS) or the theme's `primary` (Android) is for the screen's one primary action: Stack in the Stack panel, Done in Retouch, Photos in Export. A chosen chip or toggle is a neutral raised fill with a thin light edge, never the accent fill.
- **Sources (renders over frames in one list)**: A native resizable bottom sheet on portrait phones (`.sheet` with `.medium` and `.large` detents + interactive background on iOS; `NonModalSheet` on Android), a full-height trailing column on landscape phones, and a 300-wide leading side bar on wide iPad/tablet windows (toggled by the top bar's `sidebar.leading` button).
- **Sliders** (`ParamSlider`): Horizontal tracks for Stack, Brush, Export quality, and Adjust, with muted opponent-color gradient tracks only for White Balance (`Temperature` and `Tint`, centered at 0.50 with the detent tick at neutral) and plain neutral tracks with directional active fills for all other sliders; Crop Straighten keeps the tick ruler. A double tap on the name resets; a tap on the value types one.

## Segmented controls

gpui-kit draws the selected segment of its segmented control in the window background color, which in dark mode is darker than the track. The desktop draws its own (`Segmented` in `crates/deptheos_gpui/src/form.rs`) for the workspace mode switcher, Method, the RAW + JPEG pairs choice, Brush / Eraser and the Export sheet's format: the selected segment is `surface-raised` with a small shadow on a `surface-sunken` track, in both modes, with `text` on it and `text-segment` on the others.

## Icons: one glyph per control on every app

The desktop draws Lucide icons through gpui-kit (`IconName`); iOS draws SF Symbols; Android draws vector drawables in `android/app/src/main/res/drawable/`. No set has the others' glyphs, so each control is given the glyphs that look most alike, and the apps read as one. **A new control picks the glyphs that look alike, and this table is updated with it.** A desktop icon outside gpui-kit's default set is added to `ExtraIcons` in `crates/deptheos_gpui/src/main.rs` before it can be drawn; one of the app's own, drawn in `design/icons/` on Lucide's grid, is an `AppIcon` in the same file. "—" means that app has no such control, or shows it as words only.

| Control | iOS (SF Symbol) | Desktop (`IconName`) | Android (`R.drawable`) | Notes |
|---|---|---|---|---|
| Stack (the command), and "a stack" | `square.3.layers.3d` | `Layers` | `ic_layers` | The command and a stack only: a render has its own glyph. |
| A render (tiles, the Renders list's rows, the view bar's home control and its menu's items, other menu items that list renders, Compare With's renders, the Library's count, No Result Yet) | `square.3.layers.3d.top.filled` | `Render` (`design/icons/render.svg`, an `AppIcon`) | `ic_layers` | The Stack glyph with its top layer filled; never on a sentence that already names the render. Tinted as the text beside it, never the accent. |
| Methods (Pyramid, Depth, Wavelet) | — | — | — | No glyphs, by decision: the Method picker and the summaries are words. |
| Stack Settings (the iPhone's button) | `design/icons/stack-settings.svg` (a custom glyph) | — | `ic_tune` (More Settings in the Stack panel) | The desktop's settings are the inspector, always there. |
| Frames (the iPhone's button) | `photo.on.rectangle.angled` | `Images` | `ic_photo_library` | The desktop's is Retouch's Paint From: Frames, in the view bar and its menu. |
| The two columns: Frames, inspector | `sidebar.leading`, `sidebar.trailing` | `PanelLeft`, `PanelRight` | — | |
| Retouch | `paintbrush.pointed` | `Brush` | `ic_brush` | |
| Adjust | `slider.horizontal.3` | `SlidersHorizontal` | `ic_adjust` | The workspace's tab; iOS's brush settings share its glyph. |
| View (the workspace's menu button) | `viewfinder` at rest; active lens glyph while on | — | `ic_view_options` at rest; active lens glyph while on | Opens the Compare, Contribution and Depth Map menu; adopts the active lens glyph while on. |
| Export | `square.and.arrow.up` | `Share` | `ic_upload` | |
| Compare, and Split | `square.split.2x1` | `SquareSplitHorizontal` | `ic_view_split` | Compare turns on the layout used last; Split is the layout. On iOS the view menu's button shows the symbol of what is on (the layout on screen, else Depth Map's, else Contribution's), lit, and Compare's, unlit, while nothing is; the desktop's Compare keeps Split's. |
| A menu beside a control (the desktop's Compare layouts and zoom presets, iOS Retouch's home control and layout), or in a control's own label where a tap opens it (iOS's home control with other renders) | `chevron.down` | `ChevronDown` | `ic_expand_more` | The body of a split button acts; the chevron opens its menu. On iOS each part has its own glass. |
| Compare With (iOS's view menu) | — | — | — | A submenu of words: the frame on the rail, then the renders with their glyph. |
| Side by Side | `rectangle.split.2x1` | `Columns2` | `ic_view_side_by_side` | |
| Top and Bottom | `rectangle.split.1x2` | `Rows2` | `ic_view_top_bottom` | Also a Retouch layout on iOS; the desktop's Retouch has none. |
| Flicker | `circle.dotted.and.circle` | `Blend` | `ic_view_flicker` | Two overlapping shapes, unlike Flip's arrows. |
| iOS's Flip, the desktop's Swap | `arrow.left.arrow.right` | `ArrowLeftRight` | `ic_swap_horiz` | The same glyph for two actions: Flip switches Flicker's image; Swap opens the compared render and compares with the one that was open. |
| Result (the Painted button in Retouch), and Compare's Off (the first item of iOS's view menu) | `square` | `Square` | `ic_view_result` | |
| Depth Map | `mountain.2` | `Mountain` | `ic_depth_map` | A button in the desktop's view bar and iOS Retouch's deck; an item of iOS Stacking's view menu, whose button takes the symbol while it is on (ADR-149). |
| Contribution | `circle.dashed.inset.filled` | `Highlighter` | `ic_contribution` | The same places as Depth Map, on only while a frame is on screen. |
| The focus rail | — | — | — | No glyph: ticks drawn in the muted text color, the frame on screen in the accent, frames left out in the warning color, and the `edited` dot over frames painted from. |
| Focus Mode | — | `PanelBottom` | — | The desktop's only: iOS hides its controls with a tap or Hide Controls. |
| Zoom In, Zoom Out | — (pinch; Zoom to Fit is words, except in Retouch's toolbar, at every width: `arrow.up.left.and.down.right.magnifyingglass`) | `Plus`, `Minus` | — (pinch; Zoom to Fit in More: `ic_fit_screen`) | |
| Previous frame, next frame | — | — | — | No arrows on either app: the focus rail, ← and → step the frames (ADR-149, ADR-163). |
| Back to the Library | `chevron.backward` | `ChevronLeft`, with the word "Library" | `ic_arrow_back` | On iOS the symbol alone, in the bar's cancellation placement; its title is for the overflow menu, VoiceOver and the pointer. |
| Back (the Frames page) | `chevron.backward` | — | `ic_arrow_back` | At the leading end of the Frames page's bar: back to the workspace as it was (ADR-178). |
| The stack's renders and frames (iOS's stack button) | `rectangle.stack` | — | — | A round button after the bar's Back (Bar), or a circle beside the tabs showing the render shown and a count (Dock), as a debug setting picks; drawn selected while a wide window's side bar shows (ADR-178). |
| Close (an iOS sheet) | the system's (`Button(role: .close)`) | — | `ic_close` | In the sheet's cancellation placement, as every sheet's. |
| Undo, Redo | `arrow.uturn.backward`, `arrow.uturn.forward` | `Undo2`, `Redo2` | `ic_undo`, `ic_redo` | |
| Revert | `arrow.counterclockwise` | — | `ic_restore` | Not Undo's glyph. The desktop's Revert is a menu item. |
| Rename | `pencil` | — | `ic_edit` | A menu item on the desktop. |
| Star, Unstar | `star`, `star.slash`; a starred tile shows `star.fill` | `Star`; `StarFill` when starred | `ic_star_border`, `ic_star` | Desktop shows a corner Star badge on starred Library tiles and a Star toggle in the workspace bar. |
| Delete | `trash` | — | `ic_delete` | A menu item on the desktop. |
| Add | `plus` | `Plus` | `ic_add` | |
| Camera (Take Burst) | `camera` | — | `ic_camera` | The desktop has no camera; its RAW settings page uses `Camera`. |
| A frame left out of the stack | `exclamationmark.triangle.fill` | `TriangleAlert` | `ic_warning` | In the warning color. iOS's badge uses it for a place that isn't connected ("T7 SSD Not Connected"). |
| Where the frames are (iOS's Frames head) | `externaldrive`, `server.rack`, `icloud` | — | `ic_sd_card`, `ic_folder` | A drive, a server, iCloud Drive. The desktop reads frames where they are and names no place. |
| Copy Frames into Deptheos | `square.and.arrow.down.on.square` | — | — | In the badge's menu, or the Frames list's commands. |
| Locate… | `folder` | — | `ic_folder` | Words on the desktop. |
| Open (a Library stack) | `arrow.up.forward.square` | `ArrowRight` | `ic_open_in_new` | |
| More (an overflow menu) | — (the bar's own overflow menu; before iOS 27 the Frames list's commands are a `checklist` menu) | `Ellipsis` | `ic_more` | On iOS the ellipsis is the system's alone: the app adds to the bar's overflow menu (`ToolbarOverflowMenu`) or names a menu by its domain. |
| Settings (the app's) | `gearshape` | — | `ic_settings` | iOS: the Library's button that opens Settings. The desktop's is Settings… in the app menu (⌘,), as words. |
| Brush settings (Retouch's toolbar at compact width) | `slider.horizontal.3` | — | — | The desktop's brush is in the inspector, as on the iPad. |
| Show the source (Retouch) | `eye`, `eye.fill` while shown | `Eye` | `ic_visibility_outline`, `ic_visibility` while shown | Tap or hold in the Retouch bar; desktop also holds `\`. |
| Sharpest Frame (Retouch) | `eyedropper` | `Crosshair` | `ic_colorize` | Desktop also supports ⌥-click. |
| Brush, Eraser (iOS Retouch's deck at compact width) | `paintbrush.pointed`, `eraser` | — | `ic_brush`, `ic_eraser` | The brush shares Retouch's glyph. The desktop's are words in the inspector's segmented control. |
