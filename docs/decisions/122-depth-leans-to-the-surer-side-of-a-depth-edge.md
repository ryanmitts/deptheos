# ADR-122: Depth's coarse blend levels lean to the surer side of a depth edge, behind a switch that is on by default

## Status

Accepted.

## Context

Depth blends its frames in a Laplacian pyramid (`docs/algorithms/depth-map.md`). Each level takes each pixel's frames from a depth, and the coarse levels read a depth pyramid built once per stack: every level a 2×2 mean of the one below. On smooth depth this matches blending each frame's weight down the pyramid, at a fraction of the cost.

At a depth edge it doesn't. Beside a subject in front of a plain background, the subject's depths are sure and the background's are close to noise: a featureless area has no sharpest frame, so its picks scatter over the far frames. The 2×2 mean averages the two sides as equals, and the coarse levels land on frames between them, where neither is sharp. Those frames hold the subject spread out, so the coarse levels lay a soft halo over the background along the subject's outline. A per-level look at real stacks (a hornet on a plain green background, a spider on a dark one) traced the halos to levels 3 and up.

Not every halo is of this kind. Where the background beside a subject holds light from other parts of the subject, out of focus, that light is in the subject's own frames too, and no choice of frames at the coarse levels removes it. That is left to Retouch.

## Decision

The depth pyramid's 2×2 mean is weighted by pass 1's confidence to the 8th power, carried up as a weight pyramid of its own. Across an edge between a sure side and an unsure one, the coarse depth stays near the sure side's. Where confidence is even it is the plain mean, so smooth areas, most of a picture, are unchanged. The pyramid is still built once per stack: pass 2's time and peak memory are unchanged.

It is a Depth setting, `confidence_edges`, shown on every front end as the switch "Confidence-weighted depth edges" and on the command line as `--no-confidence-edges`. It is on by default. Like every stack setting it is saved with each render; a render file written before the setting existed reads it as off, as that render was made, so redoing it gives the same picture.

The power 8 was chosen on the two stacks above: lower powers let a mostly unsure 2×2 still outvote the sure side, and higher ones changed little more.

## Alternatives considered

### Blend each frame's weight down the pyramid at every level

This is the textbook form of the blend. It mixes frames from both sides of an edge at the coarse levels and brightened both test stacks along their edges, better on one and worse on the other by eye, at a third more pass 2 time. The same weight pyramid on levels 4 and up only looked almost the same, at a few percent more time.

### Snap the coarse depth to one side where a 2×2 spans a cliff

Choosing the majority side of a 2×2 that spans more than a few frames moved almost nothing: an edge rarely splits a 2×2 unevenly enough at the levels that matter.

### The near side, or the far side, always wins

Taking the nearest or farthest depth at the coarse levels moved the halo a lot, in opposite directions on the two stacks, and needs to know which way the stack runs. Confidence needs neither.

### Make it the only behavior

The switch costs one saved value. It keeps older renders reproducible, and it gives a way back on a stack where the leaning looks worse.

## Consequences

- New Depth stacks have fewer halos where a subject meets a plain background. Where the halo comes from light already in the subject's frames, it stays.
- A Depth stack's result differs from earlier versions' at such edges, and its golden references were pinned again; the switch off reproduces the earlier result (ADR-113).
- The render file gains one Depth field, read off when missing.

## Code

- `crates/deptheos_core/src/depth/blend.rs`
- `crates/deptheos_core/src/depth/depth.wgsl`
- `crates/deptheos_app/src/library/render_file.rs`
- `crates/deptheos_gpui/src/params.rs`
- `ios/DeptheosMobile/Views/InspectorView.swift`
- `android/app/src/main/kotlin/com/deptheos/app/ui/StackSettings.kt`
- `crates/deptheos_cli/src/args.rs`
- `docs/algorithms/depth-map.md`
