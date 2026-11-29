# ADR-120: The stackers are tuned by eye on real stacks, keep their own kernels, and treat every edge alike

## Status

Accepted.

## Context

Focus-stacking quality has no single scalar metric. Synthetic benchmarks with a known sharp reference and high-frequency energy measures catch regressions, but sharpness proxies reward sensor grain as if it were detail, and several changes that scored higher looked worse on real stacks.

The three stackers (Pyramid, Depth, Wavelet; ADR-111) each embody design choices that a refactor could easily undo without knowing why: how parameters are evaluated, why their pyramid filter kernels stay separate, how Depth smooths its depth map, and how each treats frame and image boundaries.

## Decision

### Choices are judged by eye on full-size renders of real stacks

Selection and blending are tuned by inspecting full-size renders of real stacks rather than optimizing a numerical score. `script/compare/` supports blind A/B comparisons over candidates (shuffled sides in a flip or split viewer, logging votes before revealing which was which) as a convenience for judging, not a mandatory gate.

Multi-parameter changes are evaluated on held-out stacks spanning different frame counts (including 200-frame brackets) and resolutions, not only the tuning set. A change that blurs the character of a method—making Depth behave like Pyramid, or overfitting defaults to a handful of stacks—is rejected even when it wins on a few examples. The specific tuning constants and default settings live in the algorithm docs and code.

### Each stacker keeps its own pyramid kernel

Pyramid uses Burt and Adelson's 5-tap binomial Gaussian with parity-dependent expansion (`laplacian.wgsl`). Depth uses a Gaussian that drops out-of-bounds taps and renormalizes the rest (`resample.wgsl`). The two share pyramid plumbing—level sizes, `vec4f` storage-buffer accumulator layout and collapse finish—without merging their kernels.

### The depth map is smoothed by a confidence-guided IIR blur on a half-size grid

A winner-take-all depth map is noisy wherever no frame is clearly sharp and must be smoothed without moving confident depths. The map is built and smoothed on a grid at most half the frame size, with its long side capped at 6,000 px. The smoother runs a first-order exponential (IIR) filter forward and backward along rows and then columns, averaging each pair, applied twice. Each pixel's coefficient interpolates between weak and strong smoothing by confidence alone, with no gradient or edge term. Coefficients are quantized so smoothing matches across GPUs, each sweep runs in its own dispatch, and each sweep starts from the input at its own end so both ends of every line are treated symmetrically.

### The wavelet's edges see their own picture

The wavelet transform uses half-sample symmetric boundaries at every edge so a single frame reconstructs identically. The coarsest band uses a two-class sum like Pyramid's coarsest level: per coefficient, the mean of frames whose footprint covers it, or of all frames where none does. Off a frame's footprint, detail-band selection energy is scaled down so frames with real data win.

## Alternatives considered

### Decide by a numerical metric alone

Metrics disagreed with visual quality: a coherent pyramid score halved fine-scale energy (mostly background noise) yet looked worse, and stronger depth smoothing scored higher while only tying visually.

### A thin-structure override in Depth

It won on the stacks its thresholds were tuned on and lost on held-out stacks with ragged patches and blotches, at ~300 MB more GPU memory at 48 MP. Thin crossing structures are what Pyramid is for.

### Combine Depth with Pyramid's finest band

It doubled finest-band noise in out-of-focus regions on a 200-frame stack and added ~600 MB of GPU memory at 45 MP. Depth and Pyramid remain separate methods chosen per stack.

### One kernel for both stackers, or a generic pyramid type

Running Pyramid on `resample.wgsl` lost sharpness and ran slower; running Depth on `laplacian.wgsl` would lose dropped-tap edges and exact alignment between the depth-map pyramid and blend levels. A generic wrapper would add indirection while saving little code.

### Full-resolution edge-aware recursive smoothing

It used more GPU memory, required a wider post-blur, risked Windows TDR watchdogs on long serial sweeps, and over-smoothed across subjects.

### Circular wavelet boundaries or weighting frames without data in the coarsest band

Circular boundaries wrapped the far edge into the left and top edges, picking blurred frames there. Giving empty footprints even a small weight in the coarsest band accumulated across long stacks and pulled the band toward edge smear.

## Consequences

- Each stacker's tuning constants trace back to visual evaluation on held-out real stacks rather than synthetic scores.
- `laplacian.wgsl` and `resample.wgsl` stay intentionally separate.
- An IIR sweep costs the same at any blur radius, and the capped half-size grid keeps serial sweeps within GPU watchdogs (ADR-100).
- Confidence-only smoothing lets confident foreground structures (such as hairs) spread depth slightly into unconfident background, and featureless regions wider than the blur keep patch-wise picks.
- Repeat runs produce deterministic depth maps, and golden tests pin each stacker's output (ADR-113).

## Code

- `crates/deptheos_core/src/pyramid/mod.rs`
- `crates/deptheos_core/src/pyramid/pyramid.wgsl`
- `crates/deptheos_core/src/depth/mod.rs`
- `crates/deptheos_core/src/depth/curves.rs`
- `crates/deptheos_core/src/depth/depth.wgsl`
- `crates/deptheos_core/src/wavelet/wavelet.wgsl`
- `crates/deptheos_core/src/shaders/laplacian.wgsl`
- `crates/deptheos_core/src/shaders/resample.wgsl`
- `crates/deptheos_core/src/accum.rs`
- `script/compare/`
- `docs/algorithms/pyramid.md`
- `docs/algorithms/depth-map.md`
- `docs/algorithms/wavelet.md`
