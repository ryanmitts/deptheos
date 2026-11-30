# ADR-177: Clipping is shown on the photo by the pixels the clipping lights count: painted into a drag's previews, and a layer of its own over the settled picture

## Status

Accepted.

## Context

The histogram's lights (ADR-138) say that something clips, not where. Adjust also shows it on the photo: a clipping overlay, and a view of only what clips while a slider that moves an end is dragged.

The marks must agree with the lights. The lights count an sRGB draw of the full-size picture, whatever the screen's colors (ADR-172), and a single clipped pixel lights them. The marks must also stay out of everything but Adjust's own view: the settled picture becomes the viewer's picture when Adjust closes. And an open render has about 10 MB to spare at 45 megapixels (ADR-114), while one more full-size picture is 182 MB.

## Decision

### One threshold

`clip.wgsl` has one function, `ends`, that says whether a pixel of the 8-bit sRGB draw has a channel at 0 or at 255. The count behind the lights and the marks both call it. The marks come back as four bits a pixel: each channel at the end asked for, or one bit per end. On a Display P3 screen they come from the sRGB draw that is counted, never from the colors shown.

### One value for what is shown

`ClipView` is off, the overlay, or only what clips at one end, with the state it goes back to. The adjust machine (ADR-153) owns it and the apps read it from its status.

- **The overlay** marks highlights in opaque red and shadows in opaque blue. A pixel that clips at both ends is red. It is turned on and off by J or a click or tap on either light. It stays as set across renders until the app quits, is off at launch, and is never saved.
- **Only what clips** shows while Option (Alt on Windows and Linux) is held in a drag, on the desktop. Exposure and Whites show each channel at 255 in its own color on black. Blacks shows white, each channel at 0 taken out of it. `Slider::clip_end` says which sliders have it. It ends with the key, the drag, a commit, undo or redo, or when the copies go. Phones have no gesture for it.

Neither is a change: nothing is written and there is nothing to undo. A tick drawn for a view of only what clips that has since started or ended isn't shown.

### Painted into previews, a layer over the settled picture

- **A flat picture is painted.** A drag's tick and the view settled on screen (ADR-138) are Adjust's own and go with it, so the overlay is painted into them, and a view of only what clips replaces their pixels. They take no more memory, and the apps show them as any other.
- **The settled picture is never painted.** Its marks are a transparent flat picture over it, in the same colors and from the same slot. It comes with the settled picture, so the two change together, or alone when the overlay is turned on with nothing moving or the view moves. A preview takes it off.
- **The layer is made for the view.** The full-size marks are kept packed, 22.7 MB at 45 megapixels. The part in view is reduced by keeping a mark wherever any pixel under a screen pixel clips, so one clipped pixel still shows at fit. The layer is made on the pool, and one made for an earlier view is dropped. It is turned and flipped as a preview is.
- **Turned on at rest**, the overlay first shows the marks of the view's own small draw, then the full-size ones.

Before never has marks over it, and each app drops them as Adjust closes, goes away or sheds memory. The engine sends them again once its copies are back.

### Memory

The kept marks go before any draw of a preview, a full picture or new marks, and when the copies are freed, so they are never held beside a redraw's strips. `RenderMemory` counts the larger of the two. The marks are read back from the GPU in bands.

## Alternatives considered

### Marks computed by each app

Each app holds 8-bit pixels already. But on a Display P3 screen those aren't the pixels counted, reduced pictures average a lone clipped pixel away, and the rule would be written three times.

### The marks painted into the settled picture

It needs no layer. But the settled picture is the viewer's after Adjust, so a clean one would have to be drawn on leaving and on each toggle, at the cost of a full redraw.

### A layer over previews too

One way to show marks everywhere. But it needs a second buffer for every tick, outside the memory budget, and the two could show from different ticks.

### A full-size layer

It would need no new layer as the view moves. At 45 megapixels it is 182 MB, and reducing it on screen averages small marks away.

## Consequences

- A tick with the overlay on reads the marks back as well as the picture: at 45 megapixels on a desktop GPU, about 2 ms more, or about 4 ms on a Display P3 screen, where the sRGB draw is a second one.
- At fit, a preview's marks come from its reduced draw, so a lone clipped pixel can appear only once the drag settles. As a render opens, its lights are counted on a small draw, so a mark can show while its light is off.
- A painted preview stays up if the copies fail to come back, until Try Again works.
- An app that shows the settled picture's layer must respect its alpha: iOS makes a premultiplied image and Android sets a pooled bitmap's `hasAlpha` (ADR-139).

## Code

- `crates/deptheos_render/src/dng_render/clip.rs`, `crates/deptheos_render/src/dng_render/clip.wgsl`
- `crates/deptheos_app/src/adjust/marks.rs`, `crates/deptheos_app/src/adjust/copies.rs`
- `crates/deptheos_app/src/adjust/machine.rs`, `crates/deptheos_app/src/adjust/session.rs`
- `crates/deptheos_app/src/adjust/sliders.rs`
- `crates/deptheos_ffi/src/adjust.rs`
- `crates/deptheos_gpui/src/adjust.rs`, `crates/deptheos_gpui/src/viewer/adjusted.rs`
- `ios/DeptheosMobile/Model/AdjustModel.swift`
- `android/app/src/main/kotlin/com/deptheos/app/model/AdjustModel.kt`
