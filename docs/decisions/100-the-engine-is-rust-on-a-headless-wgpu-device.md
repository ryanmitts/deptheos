# ADR-100: The engine is Rust on one headless wgpu device; front ends get CPU pixels

## Status

Accepted.

## Context

Deptheos runs on macOS, Windows, Linux, iOS and Android. Swift and Metal serve only Apple platforms, so the engine needs a cross-platform GPU and systems stack.

Each front end draws with a device of its own: the desktop's GPUI with its native renderer (Metal on macOS, Direct3D on Windows, wgpu on Linux; ADR-101), the iOS app with SwiftUI and Core Graphics, and the Android app with Compose and its bitmaps (ADR-173). None can take a `wgpu::Texture` from the engine.

During a stack, the prefetch decode threads allocate and free several frame-sized buffers per frame (decoded pixels and the aligner's gray levels). The system allocator on Windows returns each to the OS, and the next frame faults it back in zero-filled, page by page.

## Decision

### Rust and wgpu

- The engine is a Rust workspace (`crates/`). Its GPU work is WGSL compute shaders run through `wgpu`, composed with `naga_oil` and handed to `wgpu` as naga IR.
- `deptheos_gpu` is the only crate that creates adapters and devices.
- **FXC on DX12.** Because the engine uses `f32` throughout without `SHADER_F16` (ADR-110), DX12 shaders compile with Windows' built-in FXC rather than bundling DXC, and are tested on Windows hardware before release.
- **Limits are negotiated from the adapter**, never a fixed request, so a device starts on smaller adapters.
- **Bounded dispatch time.** The depth map's grid caps its long side at 6,000 px so serial smoothing sweeps stay inside Windows' two-second GPU watchdog.
- **Adapter selection.** The GPU is selectable: automatic, a named adapter, or the software renderer.

### One headless device, CPU pixels out

- **One headless device, CPU pixels out.** `deptheos_app::Engine` holds one headless GPU context, separate from any UI toolkit's device. Only CPU data crosses back to a front end, so a shell needs no GPU types.
- **At most one readback per result.** Pixels cross once per stack or preview, not per displayed frame; pan and zoom are layout in the front end. An sRGB stack needs no display readback because the CPU already holds its pixels. An adjusted render draws on the GPU, reading back each drag preview and full redraw once from its open copies (ADR-114).
- **CPU display preparation:** 8-bit conversion, display channel order (BGRA for GPUI and Core Graphics, RGBA via `Rgba8Unorm` on Android), depth-map colors, color management to sRGB, and half-size display levels cut into guttered tiles for GPUI's atlas.

### mimalloc in the binaries

`mimalloc` is the global allocator of the two shipped binaries (`deptheos-gui` and `deptheos`) and of the `mimalloc_shed` example. It keeps freed pages to reuse so the next frame's buffers do not fault in again.

## Alternatives considered

### An engine in Swift and Metal

It cannot run on Windows, Linux or Android.

### Another GPU API than wgpu

`wgpu` gives one compute pipeline across Metal (macOS, iOS), Direct3D 12 and Vulkan (Windows, Linux, Android) from one set of WGSL shaders.

### Share the toolkit's device (zero-copy display)

Not possible across GPUI's native renderers, SwiftUI with Core Graphics, and Compose. Sharing a device also ties the engine's `wgpu` version to the toolkit's.

### Build the display levels on the GPU

Blitting and reading back every level, with four queue drains per image, took 65–90 ms for the display and 37–50 ms for the depth map per stack. One readback followed by halving on the CPU is simpler and uses less GPU memory.

### The system allocator

On a 16-core Windows machine stacking 46 × 45 MP JPEGs with Pyramid, `mimalloc` cut wall time from 3.10 s to 2.85 s (about 8%).

### A pool for every CPU buffer

GPU upload staging uses an explicit staging pool (cutting 50–80 ms of staging per frame to 25–35 ms), but CPU allocations inside third-party decoders (`image`, LibRaw, the DNG SDK) and the aligner cannot be pooled from outside. `mimalloc` keeps their pages warm without changing them.

## Consequences

- One engine runs on macOS (Metal), Windows (DX12 or Vulkan), Linux (Vulkan), iOS (Metal) and Android (Vulkan), the phones through `deptheos_ffi` (ADR-101, ADR-173).
- The `wgpu` pin is the engine's to move, since no toolkit shares its device, though `naga_oil` and `wgpu-profiler` move with it, and gpui-kit's `wgpu` (its Linux renderer) should match to keep one copy in the build.
- Unified memory on Apple hardware hides readback and texture-lifetime costs that discrete GPUs expose; GPU paths are measured on discrete GPUs as well.
- The UI's and the engine's GPUs are independent, and each can fall back alone. On a Linux VM with Mesa's Venus driver (which computes but cannot present), the window draws on lavapipe while stacks run on the GPU; a Windows VM with only WARP stacks on the software renderer.
- A full-size result is held in CPU memory as display levels as well as in the render; every new on-screen view of GPU output needs a readback path in `present`.
- `mimalloc` keeps freed pages, so footprint after a stack can stay higher than with the system allocator. The desktop viewer triggers `mi_collect` once it lets go of a picture and atlas drops settle (12–16 ms on the main thread). Any new binary or benchmark meant to match shipped allocation behavior sets `mimalloc` as its global allocator.

## Code

- `Cargo.toml`
- `crates/deptheos_gpu/src/context.rs`
- `crates/deptheos_gpu/src/context/adapter.rs`
- `crates/deptheos_core/src/depth/curves.rs`
- `crates/deptheos_core/src/upload.rs`
- `crates/deptheos_app/src/engine.rs`
- `crates/deptheos_app/src/engine/present.rs`
- `crates/deptheos_gpui/src/images.rs`
- `crates/deptheos_gpui/src/main.rs`
- `crates/deptheos_cli/src/main.rs`
- `crates/deptheos_app/examples/mimalloc_shed.rs`
