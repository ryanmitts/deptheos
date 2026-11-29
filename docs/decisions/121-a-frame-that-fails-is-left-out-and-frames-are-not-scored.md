# ADR-121: A frame that fails is left out, a few at most; a stack shows where each frame went, not a score for it

## Status

Accepted.

## Context

In a real focus bracket, one frame can be corrupt, bumped, blank or too featureless to align. Failing the whole stack on it wastes the rest of the bracket, while stacking it unaligned ruins the result. A frame of another pixel size is different: the user has almost certainly mixed in a rotated photo or a file from another shoot.

After stacking, the apps can show information about frames in several ways: where each frame contributed to the result, how much detail it supplied, and—before stacking—where each frame is sharp (focus peaking). Each costs GPU work and screen space, and some invite the wrong action.

## Decision

### A frame that cannot be read, aligned or uploaded is left out

`StackingSession` leaves out any frame that fails to read, convert, align or upload. A frame fails to align when ECC rejects it or when Grid search's best match scores worse than half of what two unrelated images score.

- The left-out frame keeps its accumulation index and its depth plane as an empty slot. In a Depth stack, neighboring frames blend across the gap.
- The first frame that stacks becomes the reference; a left-out first frame makes the next frame 0. A rejected frame never becomes the alignment target for the next frame, which aligns to the last good frame instead. When the previous frame is itself featureless, Grid search withholds judgment and keeps the frame.
- At most one in ten frames may be left out, clamped between 1 and 3, and at least two frames must stack (one in a one-frame stack). Beyond that, the stack stops with `TooManyLeftOut`, naming the first left-out frame and its reason, because the inputs are likely not one bracket.
- The render records each left-out frame and its reason. Reopening it excludes those frames with a notice, without marking the working version Edited.
- A stack replayed from recorded geometry leaves out the same frames (ADR-147).
- Cancellation or a lost GPU never leaves a frame out; both stop the stack immediately, with device loss reported as `GpuError::DeviceLost` (ADR-111).

### Frames that do not belong stop the stack

- A frame with different pixel dimensions from the reference stops the stack with an error naming the file.
- A frame in another color space converts into the first frame's color space (ADR-132).
- An unstackable frame (CMYK, Lab, HDR, or an unsupported TIFF layout) stops the stack at planning, before any frame decodes, naming the file.

### A stack shows where each frame went, not a score for it

The apps provide **Contribution** and the **depth map** (on desktop via `C` and `M` in the View menu), both read from the stack's frame map. The depth map is an overlay toggle over the result rather than a separate view, because it is an occasional diagnostic (ADR-149). Contribution is exact for Depth and Wavelet, and an estimate from the record level for Pyramid.

The engine computes and stores no per-frame sharpness score. The focus rail's tick heights (ADR-149) show each frame's share of the result counted from the frame map on demand and never stored, on a navigation control with no include, exclude or trim action.

The desktop app has no focus peaking. Focus peaking exists only in the phone cameras (iOS and Android; ADR-162, ADR-173), where it guides a burst as it is shot.

## Alternatives considered

### Fail the stack on any bad frame

Too brittle on long brackets, where a single corrupt or bumped frame would discard the entire run.

### Leave out any number of frames with a notice

In interactive apps a notice alerts the user, but a batch or CLI run saves silently; a stack missing a fifth of its frames has focus gaps that make the saved render unusable. The cap stops such runs with an error instead.

### Leave out frames of another pixel size

A size mismatch almost always indicates a rotated frame or a photo from another shoot or crop mode, which the user should fix rather than have silently skipped.

### Grid alignment that never fails

Grid search always returns a best candidate, even on blank or unrelated frames. Accepting it chains a large bogus transform onto all later frames and collapses auto-crop to a sliver. Real pairs score at most 0.23 of an unrelated pair even 25 frames apart, whereas blank, noise and mirrored frames score 0.69–1.0.

### Per-frame score bars beside the frame list

Score bars show the bell curve of any focus sweep and tempt users into unchecking a frame that is the only sharp source for a small detail. Computing them also cost a readback, a CPU pass and extra per-frame maps. Contribution directly answers where each frame went.

### Focus peaking on the desktop

Contribution already shows which frames built the finished stack, and pre-stack peaking does not match Depth's pooled blur focus metric (ADR-120).

## Consequences

- Every stacker, Contribution, depth feathering and mean divisor accounts for empty slots through `FrameLedger` and `SecondPass`.
- Batch and CLI runs with many bad frames fail cleanly rather than saving renders with missing focus bands.
- Finished stackers store only the result, its map and its frame map—no extra detail-score maps.

## Code

- `crates/deptheos_app/src/runs/session.rs`
- `crates/deptheos_app/src/runs/session/stack.rs`
- `crates/deptheos_app/src/runs/stacker.rs`
- `crates/deptheos_app/src/library/stacks.rs`
- `crates/deptheos_core/src/ledger.rs`
- `crates/deptheos_core/src/error.rs`
- `crates/deptheos_core/src/contribution.rs`
- `crates/deptheos_aligner/src/grid/mod.rs`
- `crates/deptheos_aligner/src/grid/score.rs`
- `crates/deptheos_gpui/src/app/actions.rs`
- `android/app/src/main/kotlin/com/deptheos/app/camera/FocusPeaking.kt`
