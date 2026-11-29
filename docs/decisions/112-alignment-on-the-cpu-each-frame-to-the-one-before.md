# ADR-112: Alignment runs on the CPU, in SIMD Rust on a bounded pool, with two aligners that each align a frame to the one before

## Status

Accepted.

## Context

Deptheos aligns frames on every platform (macOS, Windows, Linux, iOS and Android). Focus breathing changes magnification from frame to frame, and a rail or handheld stack adds shift and rotation. No single alignment model fits every stack: affine correlation struggles on low-texture or exposure-shifted frames, while a similarity search cannot represent the shear or anisotropic scale of a deep scene with rail parallax. ECC is iterative, and each Gauss-Newton iteration ends in a 6×6 linear solve over image-wide sums.

## Decision

### Two aligners, chained

`deptheos_aligner::Aligner` owns the sequence and runs one of two methods chosen by `AlignMode`:

- **ECC (default):** a coarse-to-fine full affine alignment by Gauss-Newton steps over the pixels both frames cover.
- **Grid:** a coarse-to-fine pattern search for a similarity transform (shift, rotation, uniform magnification) over uniform samples from the center of a half-size grayscale image, with a brightness ratio as a by-product.

Both align each frame to the previous good frame and multiply the steps, so frame 0 is the reference and a failed frame changes nothing. A **reverse check** restarts alignment with the frames reversed when the second frame is magnified past a small deadband relative to the first, so the most magnified frame sets the output and nothing is scaled down. It is always on: no app or CLI option turns it off, and no setting stores it.

A frame that fails to align is left out (ADR-121) rather than chained through, so later frames never inherit a bad step. ECC rejects on low correlation, insufficient overlap, or an implausible step; Grid rejects when its best match scores too close to unrelated images, and withholds judgment when the previous frame is featureless. Exact thresholds and search parameters live in the algorithm docs and code.

### The crop

With Crop enabled, the result is cut to the rectangle every aligned frame covers so no edge shows an empty border. It crops only while that rectangle keeps at least a quarter of the frame; below that, the result stays uncropped with a notice that edges may smear. A render replayed from recorded geometry keeps its recorded crop (ADR-147).

### On the CPU

`crates/deptheos_aligner` is CPU-only, with no `wgpu` dependency.

- **Parallelism and SIMD.** Row work runs on `rayon`; inner loops (warp interior, gray/resize, blur, Keys cubic pass, grid scoring) use `rten-simd` with runtime dispatch (SSE2, AVX2, AVX-512 on x86; NEON on ARM). Each ECC iteration is one fused pass per row block with `f32` lane sums and an `f64` merge and solve.
- **Caller-owned threads.** The crate creates no global pool. `StackingSession` builds a bounded pool (a third of hardware threads, clamped to 2–8) for alignment preparation on prefetch threads and alignment steps on the session thread. This shares one CPU budget with decoding (ADR-143): decoders get the remaining cores divided across the read-ahead window.
- **Minimal dependencies.** A separable blur and an internal `Plane` keep the crate small; `nalgebra` carries transforms.
- **Cross-ISA determinism.** Loops vectorize across pixels, samples or candidates without reassociating sums. ECC's fused multiply-add (`mul_add`) can differ in the last bits across ISAs but is deterministic on one machine; Grid uses `libm` trig functions so its transforms are bit-identical on every platform.

## Alternatives considered

### One aligner only

ECC fits full affine warps with no user parameters, while Grid handles exposure shifts (with optional exposure compensation) and configurable search limits for large handheld jumps.

### Aligning every frame against frame 0

In a deep stack, distant frames share almost no in-focus detail. Chaining adjacent frames and masking ECC statistics to the shared overlap cut 46-frame loop-closure corner drift from 35.9 px to 0.63 px.

### Gradient-weighted grid samples

Weighting samples by squared gradient worsened 46-frame loop closure (10.9 px worst corner vs. 5.9 px uniform).

### ECC or gray/downscale preparation on the GPU

ECC needs a GPU-to-CPU readback every iteration for the 6×6 solve—cheap on unified memory, expensive on discrete GPUs. On the CPU, preparation overlaps decoding and each step (4.6–6.3 ms at 45 MP) overlaps GPU stacking. Moving gray/downscale to the GPU saved only 0.1–0.2 s on a 46-frame 45 MP stack, not worth extra staging and readback buffers.

### Rayon's global pool or plain scalar loops

Rayon's global pool let prefetch workers oversubscribe all cores and starve decoders; a bounded pool aligns just as fast while keeping decoding fed. Plain loops stay where auto-vectorization wins (gradients), while explicit `rten-simd` cuts ECC sums from 51 ms to 17.7 ms on Apple silicon.

### Cropping regardless of covered area

One large handheld jump would reduce the output to a sliver; leaving it uncropped with a notice preserves the picture.

## Consequences

- Chaining accumulates small errors along the stack; loop-closure tests hold drift within bounds.
- Grid alignment cannot express shear or anisotropic scale.
- Alignment competes with decoding for cores and memory bandwidth, so its pool and the read-ahead window are tuned together (ADR-111).
- SIMD changes preserve scalar evaluation order to keep results consistent across ISAs.
- Pre-aligned frames with binary alpha pass their largest opaque rectangle as a data area (ADR-132), so transparent borders crop like moved frames.

## Code

- `crates/deptheos_aligner/src/lib.rs`
- `crates/deptheos_aligner/src/ecc/`
- `crates/deptheos_aligner/src/grid/`
- `crates/deptheos_app/src/runs/session.rs`
- `docs/algorithms/ecc.md`
- `docs/algorithms/grid-search.md`
