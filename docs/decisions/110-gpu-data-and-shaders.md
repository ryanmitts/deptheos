# ADR-110: The GPU's data is 32-bit float in storage buffers, rounded once to 16 bits, from WGSL modules composed by naga_oil

## Status

Accepted.

## Context

A focus stack sums weighted contributions from tens or hundreds of frames and can output 16-bit linear DNG. The stackers, upload, warp, DNG render and focus maps share shader code: samplers, sRGB transfer curves, focus metric constants, warp matrices and accumulator layouts. Standard WGSL has no `#import` or conditional compilation, and some shaders need alternate texture formats on adapters without optional storage formats (`Rgba16Unorm`, `R8Unorm`).

`wgpu` validates storage texture formats strictly per backend. Read-write storage on `rg` formats does not exist on Metal through `wgpu`; `Rgba16Unorm` storage is write-only and optional; portable WebGPU guarantees read-write storage textures only for `r32float`, which Metal offers only from read-write texture tier 1. The iOS Simulator exposes no read-write storage textures at all.

## Decision

### Shaders

- **Composition.** Pipelines compose WGSL modules with `naga_oil`, evaluate `#ifdef` blocks against the adapter's format support, and pass naga IR straight to `wgpu`.
- **Layout and bindings.** Shared modules imported by name live in `crates/deptheos_core/src/shaders/`; pipeline-specific shaders sit beside their Rust pipeline code. Helpers shared across pipelines carry no bindings so importing a constant never pulls unused bindings into a pipeline.
- **Single uniform declarations.** Uniform structs are laid out with `encase` in Rust and declared once in WGSL; automated mirror checks verify matching fields, order and types.
- **Adreno `var`-array workaround.** Adreno's Vulkan compiler miscompiles assigning a whole array literal to a function `var` inside a branch. Weights are read from a `const` array by index or selected instead; `var` arrays filled element by element in a loop compile reliably.
- **No loop guards.** Shader modules compile with `force_loop_bounding: false`. Naga's infinite-loop guards prevented Metal from optimizing shader loops (doubling depth-stacker GPU time on 46 JPEG frames from 3.33 s to 7.45 s, bit-identical). Every shader loop is a counted `for` bounded by a constant, uniform or texture size.

### Data

- **`f32` everywhere in between.** Every GPU intermediate is 32-bit float (`R32Float`, `Rg32Float`, `Rgba32Float`); no shader uses `f16`.
- **Frames in.** Uploaded bytes unpack through a compute pass into the source texture matching the stack's depth: `Rgba8Unorm` for 8-bit frames, `Rgba16Unorm` for 16-bit frames, or `Rgba32Float` when the adapter lacks 16-bit-norm storage. Stack depth is decided from frame names and headers before any frame decodes so memory planning counts the actual source size (ADR-111); a frame deeper than planned is an error, never narrowed.
- **Staged reads.** On Apple integrated GPUs sharing memory with the CPU, unpack reads staged frames in place (`MAPPABLE_PRIMARY_BUFFERS`). On discrete and non-Apple GPUs, frames copy into a device storage buffer first so shaders never read system memory.
- **Storage buffers for mutable state.** Accumulators are row-major `vec4f` storage buffers at each pyramid level across all three stackers, and scalar maps updated in place (running best focus keys, depth bests and opacity sums) are row-major `f32` storage buffers. No pass reads and writes a storage texture; write-only maps and read-only maps stay textures, and depth finalization writes out of place into already-free textures. Non-zero initial values use a fill kernel since `clear_buffer` writes only zeros.
- **No adapter refused for missing features.** Every stacker runs on any adapter, including the iOS Simulator, up to that device's size and binding limits.
- **Quantized 16-bit pack table.** Output crops the `f32` result and rounds it to `Rgba16Unorm` using a 65,536-entry threshold table built from the CPU's `quantize_u16`, so GPU rounding matches CPU rounding even under fast math. 8-bit output rounds from that result. Adapters without 16-bit-norm storage read back `f32` and round on the CPU with the same function.

## Alternatives considered

### `f16` intermediates or `Rgba16Float` accumulators

Summing depth opacity in `f16` on Apple silicon introduced ~1e-2 error into depth confidence, shifting 17–30% of depth-map pixels with no wall-time or memory gain. `Rgba16Float` accumulators quantize highlights to ~10 bits across tens of frames.

### Read-write storage textures, four-layer `R32Float` textures, or ping-pong textures

Read-write `Rgba32Float` requires tier-2 support and lacks self-read fencing on naga's Metal backend. Four-layer `R32Float` textures require four loads and stores per pixel instead of one `vec4f` access. Read-write `R32Float` excludes Metal devices below tier 1 (including the Simulator). Ping-pong textures double running-best memory (over 300 MB extra at 60 MP) and rewrite every pixel every frame. Maintaining two paths (textures on hardware, buffers on Simulator) would diverge from the golden-tested path (ADR-113).

### Tiling stacks to lift Simulator size limits

The Simulator caps buffers at 256 MiB (~16.7 MP at 16 bytes/px) and textures at 8,192 px. Tiling every stacker for the Simulator alone would complicate production kernels; oversized frames return `GpuError::FrameTooLarge`.

### Driver-side texture rounding

Writing `f32` directly to `Rgba16Unorm` or computing `x * 65535 + 0.5` varies by driver and fast-math FMA fusion, causing adapter-dependent output. A 256 KiB threshold table makes comparisons exact in any math mode.

## Consequences

- Shared helpers go in `shaders/` without bindings; struct member names in shared modules must not end in a digit (a `naga_oil` validation constraint). New uniform structs are added to the WGSL mirror check.
- Shader composition errors panic at pipeline creation because shader sources are compiled into the binary.
- `naga_oil` pins `naga` and thus `wgpu`.
- Accumulators take 16 bytes/px and scalar maps 4 bytes/px with no row padding; frames whose level-0 buffer exceeds the adapter's storage binding limit are refused before allocation.

## Code

- `crates/deptheos_gpu/src/context.rs`
- `crates/deptheos_gpu/src/context/shaders.rs`
- `crates/deptheos_gpu/src/wgsl_mirror.rs`
- `crates/deptheos_core/src/pipelines.rs`
- `crates/deptheos_core/src/transform.rs`
- `crates/deptheos_core/src/accum.rs`
- `crates/deptheos_core/src/scalar.rs`
- `crates/deptheos_core/src/scalar.wgsl`
- `crates/deptheos_core/src/upload.rs`
- `crates/deptheos_core/src/upload.wgsl`
- `crates/deptheos_core/src/pack.rs`
- `crates/deptheos_core/src/pack.wgsl`
- `crates/deptheos_core/src/shaders/accum.wgsl`
- `crates/deptheos_core/src/shaders/laplacian.wgsl`
- `crates/deptheos_core/src/shaders/quantize.wgsl`
- `crates/deptheos_core/src/pyramid/pyramid.wgsl`
- `crates/deptheos_core/src/depth/depth.wgsl`
- `crates/deptheos_core/src/depth/mod.rs`
