# ADR-111: Stackers take frames one at a time, a stack's memory is planned before its first decode, and GPU failures are errors

## Status

Accepted.

## Context

A focus stack can hold tens to hundreds of high-resolution frames (46 CR3 frames take ~12 GB decoded on the host and ~32 GB as `rgba32f`), which never fit in RAM or VRAM at once. Pyramid needs each frame once; Depth (which finishes its depth map before blending) and Wavelet (which reassigns color after merging coefficients) need every frame twice.

Large stacks can also exceed the memory of discrete GPUs, phones (iOS and Android) and software renderers. D3D12 and Vulkan drivers page overcommitted GPU memory or report running out, while iOS and Android terminate apps that exceed available memory. `wgpu`'s default error handler panics on validation or out-of-memory errors, and suppressing an error leaves invalid GPU objects behind.

## Decision

### Frames, one at a time

- **Streaming stackers.** Pyramid, Depth and Wavelet each accept one uploaded frame per call and keep only running GPU state. Each owns its own state enum with no shared trait; `deptheos_app` dispatches across them with `match`.
- **The session reads frames, not the stacker.** `StackingSession` decodes frames ahead on prefetch threads, runs alignment preparation alongside staging copies, and feeds aligned frames to the stacker on its own thread. Two-pass methods decode the original files again in pass 2 by accumulation index, reusing pass 1's transforms.
- **One frame ledger.** `FrameLedger` assigns every frame an index in pass 1 whether stacked or left out (ADR-121), and pass 2 refuses duplicates and waits until every stacked frame has been supplied once.
- **Read-ahead by source type and byte budget.** DNGs (and converted RAWs) read 1 frame ahead because the DNG SDK is already multi-threaded; camera RAW scales with hardware threads up to 4; standard images read as many frames as a byte budget allows (configured in Settings on desktop). A phone decodes one frame at a time (ADR-116). The frame being waited for decodes beside those ahead. Because read-ahead affects speed only—never pixels—a tight memory budget shrinks it for the whole run, down to one decode at a time: the next frame starts once the last is handed over, so it still overlaps the GPU's work.

### Memory, planned before the first decode

- **One memory policy.** Limits, reserves, headroom floors and stack budgets live in `deptheos_app::engine::memory`; `GpuContext::memory_budget` reports only Metal's working set (none on D3D12, Vulkan or the iOS Simulator).
- **Upfront estimate.** Before allocating, the session estimates GPU stacker state (a verified per-pixel factor per stacker plus source size and, for Pyramid and Depth, the ring their warped base is held in (ADR-115), staying at or slightly above Metal's measured peak), in-flight frame buffers, and uploader staging. Finalization drops decodes and frees the accumulators in stages; where its peak is above accumulation's, the estimate is finalization's own factor.
- **Shared memory on phones (iOS and Android).** Both phones share one CPU+GPU pool. Available memory is read live—`os_proc_available_memory` on iOS, `MemAvailable` from `/proc/meminfo` on Android—minus a reserve, and the estimate adds in-flight CPU decodes, each at its decoder's peak (`io::decode_bytes`), and alignment preparations. The engine's own decoders of JPEG, PNG and TIFF are counted from each file's header, which `crates/deptheos_core/tests/decode_memory.rs` checks against what a decode allocates; the DNG SDK, LibRaw and the host's decoders at a measured figure. Where no limit exists (the Simulator), only size and binding limits apply.
- **Desktop limits.** A desktop stack is never refused for memory: running out is an error the session reports. On macOS, Metal's working set is a paging threshold, so CPU memory is not subtracted, and a stack that doesn't fit it beside one decode runs anyway, reading one frame at a time. On D3D12 and Vulkan nothing guards an allocation: `wgpu`'s budget guard stays off. On Vulkan it checks every heap an allocation could land on, so a small heap that fills (an NVIDIA GPU's 256 MB mappable heap, by the staging buffers) refuses every later allocation on a GPU with gigabytes free, and on system RAM (WARP, an integrated GPU) the reported budget can fall far below what is free.
- **Planned once, watched live on phones.** Under a limit the engine first sheds what is cheap to remake (paint's other sources, pooled textures), so the budget is what the stack can have. After a blocking poll, the session reads the budget once before the first decode, settles frame depth (ADR-110), sizes read-ahead from the first frame's header, and returns `GpuError::OverBudget` only if the stack cannot fit beside one frame; size and binding limits fail upfront with `GpuError::FrameTooLarge`. On iOS and Android, headroom is also polled before each frame, stopping cleanly with `GpuError::LowMemory` before the system ends the app (ADR-116).

### Failures

- **Recorded and checked errors.** Each `GpuContext` records the first error per thread and device loss across all threads; `GpuContext::check` returns it once, isolating faults across contexts and threads. The session checks after allocation, after every frame and pass, and before readback.
- **Device loss and queue fills.** Device loss fails all checks with `GpuError::DeviceLost` (checked before leaving a frame out so a lost GPU is never misreported as bad frames). Buffers fill via the queue rather than `create_buffer_init`, and staging failures return `Result`.
- **Keep the device until exit.** The engine cleans up temporary frames on quit and leaves the `wgpu` device for OS teardown to avoid a teardown abort in Mesa's Venus driver on Linux VMs.

## Alternatives considered

### Caching pass-1 frames in RAM or on disk

Hundreds of frames do not fit in RAM, and re-decoding original files measured faster than writing and re-reading uncompressed temporary TIFFs.

### A shared stacker trait or per-level memory tally

The stackers have different pass counts and state machines, making separate enums with shared helpers simpler. Every GPU allocation but the warped base's ring (ADR-115) scales with pixel count, so one verified per-pixel factor is as accurate as a per-level sum.

### Fixed read-ahead counts or refusing stacks that exceed the default window

Fixed counts held ~4.8 GB at the start of RAW stacks. Shrinking read-ahead down to one decode at a time lets large stacks finish instead of refusing them.

### Panicking on GPU errors or replaying on a new device

`wgpu`'s default handler and `create_buffer_init` panic where the session can report an error cleanly. Retrying automatically on unstable hardware hides failures; the user can retry explicitly.

## Consequences

- Two-pass methods decode every frame twice, requiring pass 2 to find the same unchanged files.
- Every stacker preserves `FrameLedger`'s indexing so left-out frames keep stable plane numbers.
- Each pass decodes originals once, warping at full frame size and cropping at integer offsets with no second resampling.
- New GPU paths call `GpuContext::check` where failures must stop work, and new stacker resources must be reflected in `gpu_bytes` and verified against Metal's peak.

## Code

- `crates/deptheos_app/src/runs/session.rs`
- `crates/deptheos_app/src/runs/session/reading.rs`
- `crates/deptheos_app/src/runs/stacker.rs`
- `crates/deptheos_app/src/engine/memory.rs`
- `crates/deptheos_app/src/engine.rs`
- `crates/deptheos_core/src/ledger.rs`
- `crates/deptheos_core/src/pack.rs`
- `crates/deptheos_core/tests/gpu_memory.rs`
- `crates/deptheos_gpu/src/context.rs`
- `crates/deptheos_gpu/src/context/memory.rs`
- `crates/deptheos_gpu/src/context/adapter.rs`
