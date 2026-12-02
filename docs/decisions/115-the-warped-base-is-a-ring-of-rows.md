# ADR-115: The Pyramid and Depth stackers hold their warped base as a ring of rows, and make the result in finalize

## Status

Accepted.

## Context

Pyramid and Depth warp every frame once, at full size, into a 32-bit float image that their level-0 passes read (ADR-110): the frame's base. Held whole it takes 17 bytes a pixel with Metal's padding, 770 MB at 45 MP, the largest single allocation of a stack and one that phones, where the GPU's memory is the app's, can least afford (ADR-111).

The passes that read the base are local. Pyramid's downsample and level-0 focus and Depth's downsample and level-0 blend each read a few rows around the row they write. Nothing reads the whole base at once, except that the same texture was also where the collapse wrote level 0, so it became the stack's result.

## Decision

### A ring of 512 rows

- **The base is a ring.** Its texture holds `RING_ROWS` = 512 rows, a power of two, and row `y` of the image is at row `y & 511`. Passes that read it take the image's height and the mask as a uniform (`deptheos::bands`).
- **A frame is stacked in steps.** Each step warps the next rows over the oldest, then runs every pass that depends on them as far as its inputs reach, in whole workgroups. Every pixel is warped once and every row of every pass is dispatched once a frame, which the accumulators need because they update in place.
- **Each stacker has its schedule.** Pyramid's level-0 focus reads a prior from level 1's focus, which reads levels 1 and 2, so it runs 80 rows behind the warp and reads 3 rows above; a step is 96 rows short of the ring. Depth's blend is at most 32 rows behind; a step is 32 rows short. A test for each simulates its schedule over about 1,200 frame heights and fails on any read of a row the ring no longer holds or has not yet been given.
- **Small stacks keep the base whole.** A frame of 512 rows or fewer, a Pyramid of two levels and a Depth pyramid of one level are warped at once, through the same passes with a mask of all ones.

### The result is made in finalize

- **Pyramid** collapses down to level 1, frees everything the last step doesn't read, writes level 0 into a new result texture, then makes the frame map.
- **Depth** collapses down to level 1, collapses level 0 in place in its accumulator, where each pixel reads and writes only its own entry, frees level 1 and copies the accumulator into the result. Writing level 0 straight into a new texture would have held both at once and made finalize the peak of an 8-bit stack.
- **A snapshot's collapse is a texture of its own.** A run that takes snapshots says so, and the planner adds what a snapshot holds to its need: that texture, the rgba16 copy packed from it and the readback's staging (`PyramidStacker::snapshot_bytes`).
- **A late failure loses the stack.** Once finalize has freed the accumulators, a GPU failure leaves the stacker failed, not accumulating.

### The estimate

A stack's GPU need is a per-pixel factor for what scales with the frame (36 bytes for Pyramid, 30 for Depth), the ring, which scales with the width alone, and the source; or finalize's own factor (39 and 35 bytes a pixel) where that is larger. The memory test samples Metal's allocations while stacking, inside finalize and through a snapshot, and holds the estimate above each.

### What it costs

At 8192×5464 on an Apple laptop GPU the stacking peak fell by 654 MB for both stackers at both depths, and a frame took 4 to 6% longer (Pyramid 25.4 to 26.8 ms, Depth's blend 10.9 to 11.5 ms). Rings of 256 to 2,048 rows timed within noise of each other. The result, frame map, live maps and snapshots are bit for bit what the whole base gave.

## Alternatives considered

### Warping as each pass reads

With no stored base, each level-0 pass would warp the pixels it loads: about three warps a pixel instead of one. The warp is about a quarter of a Pyramid frame's time, so this was estimated at half again a frame's time and was not built.

### A 16-bit float base

Half the size, but the warped, exposure-corrected values are not exact in 16-bit float, and every intermediate stays 32-bit float (ADR-110).

### The ring only for stacks that would not fit

Two paths, one of them run only on large stacks on small devices, would leave the path that matters most the least tested (ADR-113). Every stack whose frame is taller than the ring takes the same path.

### Collapsing level 0 in place in Pyramid too

Pyramid's finalize peak is below its stacking peak without it, so it writes level 0 to the result directly and keeps one copy fewer.

## Consequences

- A 45 MP frame is warped in 14 passes (Pyramid) or 12 (Depth) instead of one. Each pass has a cost of its own, which a phone's GPU may charge more for than the measured one did.
- `RING_ROWS` stays a power of two, large enough for the schedules' lag and reach; a change to it, or to how far a level-0 pass reads, is checked by the schedule tests.
- A run that takes snapshots saves nothing: its collapse texture is as large as the base was.
- The estimate is no longer one factor a pixel. A new resource is counted in the factor, the ring's bytes or finalize's factor, whichever it belongs to (ADR-111).
- `crates/deptheos_core/tests/warp_bands.rs` holds the ignored tests that hash every output, time a frame and sample the peaks, for checking a change to the ring against the build before it.

## Code

- `crates/deptheos_core/src/bands.rs`
- `crates/deptheos_core/src/shaders/bands.wgsl`
- `crates/deptheos_core/src/pyramid/mod.rs`
- `crates/deptheos_core/src/pyramid/pyramid.wgsl`
- `crates/deptheos_core/src/depth/blend.rs`
- `crates/deptheos_core/src/depth/depth.wgsl`
- `crates/deptheos_app/src/runs/session/reading.rs`
- `crates/deptheos_core/tests/gpu_memory.rs`
- `crates/deptheos_core/tests/warp_bands.rs`
