# ADR-114: An open render keeps its full-size source, a reduced copy and the local tone's planes, for one generation of its pixels, within a stated budget; large passes reuse textures from a pool

## Status

Accepted.

## Context

Adjust redraws one render many times a second while a slider moves. Uploading the stored pixels, building the local tone's planes and allocating fresh output textures on every draw is prohibitive: at 45 megapixels the upload alone is 363 MB, the planes read the whole frame's log brightness, and allocating fresh 360 MB textures per pass costs about as much as the pass itself.

Keeping GPU resources between draws requires a rule for invalidation and a bound on memory. On Apple silicon, iOS and Android, GPU memory and app memory share one pool; on phones, available memory is read live rather than capped by a fixed number (ADR-111, ADR-164).

## Decision

### What an open render keeps

While Adjust is open on a render, `GpuCopies` keeps these resources for one generation of the stored picture with its paint:

- **The full-size source:** stored pixels with paint, uploaded as `Rgba16Unorm` (or `Rgba32Float` for a table-based profile linearized on the CPU; ADR-135).
- **The reduced copy:** long side at most 4,096 px, `Rgba16Float`, linear. Each texel averages the display-referred values of the source area it covers (weighting edge texels by coverage) and converts back to linear (ADR-138), so drag previews match the viewer's brightness without ringing. Standard-stack codes decode through their transfer curves first. The reduced copy is never saved, and exports and thumbnails never read it.
- **The fit preview's copies (ADR-138):** the reduced copy at display size, plus whole-frame local-tone values on a grid and at that size.
- **The local tone's planes (ADR-137):** small GPU textures of the whole frame (`LocalPlanes`), about 23 MB at 45 MP with every slider, most of it the coarse median. They are cached alongside a key holding which planes are needed and every parameter log brightness depends on (white balance, camera matrix and hue-saturation table, baseline exposure, and standard-stack decode). Dragging exposure, the tone curve or a local slider's amount reuses the planes; changing white balance rebuilds them. The key shares the decode or hue-saturation table with the constants, so comparing keys doesn't copy it.
- **What a standard stack's profile makes (under 1 MB, CPU):** its matrices and its decode table of every 16-bit code. Every draw's constants of one profile share them (`Input::shared`) for as long as any hold them. `GpuCopies` holds some constants, so they are made once an open.
- **The render's tables on the GPU (about 1 MB):** the buffers of the decode table, the camera's tables and the tone curves last drawn with (`KeptTables`). A draw uploads only those that changed. A draw from the reduced copy has no decode table, unless its output is in the stack's own profile, which it encodes through that table.

### Generations

A render's generation numbers its stored picture plus paint. Paint increments it on every commit, undo, redo and reset. Copies belong to one generation and are rebuilt only when the generation advances. Generation numbers are unique for the process lifetime so reloading a paint document cannot collide with an old one.

### The texture pool

Large per-pass textures—redraw outputs, per-strip log brightness, the local tone's passes and values—come from a pool on `GpuContext`. A texture is reused only at its exact size, format and usage, because draw bounds derive from texture dimensions. A texture dropped while its thread has an encoder open (`GpuContext::encoder`) waits in a per-thread list until the last open one is submitted or dropped, so recorded commands can still read it; with none open it returns to the pool immediately, since submitted commands run before any later user's. The pool retains at most 768 MB on desktop and 256 MB on phones (iOS and Android), freeing oldest entries first, and a memory shed empties it.

### The budget

`RenderMemory` tallies an open render's GPU footprint and logs it at debug when copies are built. At 45 MP (8256 × 5504) on `Rgba16Unorm`:

| On the GPU | MB |
|---|---|
| Full-size source | 363 |
| Reduced copy (4096 × 2731) | 89 |
| Fit preview copies (2048 × 1365) | 89 |
| One full redraw's output | 363 |
| A redraw's strips with local tone, and the region values kept beside them | 338 |
| **At its height** | **1,244** |

A zoomed-in region preview past half zoom takes 393 MB for its output and values. At an angle it keeps the values a view reads however it turns, and while they move, the last ones too. All of it must fit in what a redraw takes (`RenderMemory::turning`); otherwise it keeps only what it reads now, or none. That row counts 20 bytes a pixel over 2,048 rows of the frame (`strip_share`). With local tone, a full redraw goes by strips of 512 rows, each taking 40 bytes a pixel while it is made: its values, its log brightness and the passes over it (`STRIP_WORK`), 169 MB at 45 MP. The redraw keeps the region values of its own planes for the next tick if they fit in the rest (`kept_by_redraw`), and releases any others first. The table counts no planes, since none are made when copies are built; once made, `RenderMemory` adds them to the GPU's share, 1,267 MB with every slider. Tests check the table's figures against the 1,280 MiB (1,342 MB) 45 MP budget. The texture pool may hold up to its cap beyond that until a shed empties it.

At the same time, the CPU holds the stored pixels, frame map, display levels and the preview's flat pictures, and the clipping overlay's kept marks (22.7 MB at 45 MP, 47 MB for the canvas at 45°, which is what is counted, ADR-177). The local tone holds nothing on the CPU between draws: its planes and a strip's values are GPU memory. On phones (iOS and Android), where CPU and GPU share one pool, Adjust checks live available memory minus the reserve (`engine::memory::limit`, ADR-111) before allocating copies and refuses to open if what it would add does not fit. A straightened display is the larger canvas (ADR-136): `RenderMemory` tallies what two at 45° add, but an open isn't refused for it, since a display that doesn't fit leaves out its full-size level. Under memory pressure the session sheds in two steps (ADR-153): a moderate shed frees preview-sized copies and region values (~150 MB at 45 MP) while keeping the source, reduced copy and planes; a critical shed frees all copies until memory recovers.

## Alternatives considered

- **Upload on every draw.** Simple, but at 45 MP the upload, plane generation and texture allocation cost more than the draw.
- **Average the reduced copy in linear light.** Preserves physical radiance, but the viewer averages display-referred values, causing a visible jump on fine detail when a drag settles (ADR-138).
- **Point-sampled or 8-bit reduced copy.** Point sampling shimmers on fine detail; 8-bit storage bands when exposure lifts shadows.
- **Reuse pooled textures by best fit.** Unsafe because draw shaders derive bounds from texture size; exact match is required.
- **Key local-tone planes on all adjustment constants.** Rebuilds the planes on every exposure tick instead of reusing them.
- **Make a strip's local tone values on the CPU.** Holds a strip's log brightness and values in app memory beside the GPU's, and reading them back and uploading them costs most of a full draw's time.

## Consequences

- Any pixel change outside paint's commit, undo, redo or reset must advance the render's generation, or Adjust displays stale copies.
- Any new parameter that affects log brightness must be added to the planes key.
- Every encoder comes from `GpuContext::encoder` and is submitted through `GpuContext::submit`, which is what holds a dropped pooled texture back from reuse while commands may still read it.

## Code

- `crates/deptheos_gpu/src/context/pool.rs`
- `crates/deptheos_gpu/src/context.rs`
- `crates/deptheos_render/src/dng_render/reduce.rs`
- `crates/deptheos_render/src/dng_render/reduce.wgsl`
- `crates/deptheos_render/src/dng_render/draw.rs`
- `crates/deptheos_render/src/dng_render/values.rs`
- `crates/deptheos_render/src/dng_render/values_common.wgsl`
- `crates/deptheos_render/src/dng_render/values.wgsl`
- `crates/deptheos_render/src/dng_render/median.wgsl`
- `crates/deptheos_render/src/dng_render/mod.rs`
- `crates/deptheos_render/src/dng_render/standard.rs`
- `crates/deptheos_render/src/dng_render/tables.rs`
- `crates/deptheos_app/src/adjust/copies.rs`
- `crates/deptheos_app/src/engine/generation.rs`
- `crates/deptheos_app/src/paint/worker.rs`
- `crates/deptheos_app/src/engine/memory.rs`
- `crates/deptheos_render/tests/integration/reduced.rs`
- `crates/deptheos_render/tests/integration/local_tone.rs`
