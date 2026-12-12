# ADR-179: A Bayer RAW frame is demosaiced on the GPU, pixel for pixel as LibRaw would

## Status

Accepted.

## Context

LibRaw decodes a camera RAW frame in two halves: `unpack()`, the camera's own decompression, and `dcraw_process()`, the generic rest (black, gains, demosaic, orientation). Measured on a 45 MP CR3, the second half is most of a decode: 185 ms of 290 on an M5 Max, 360 of 490 on a Galaxy S26 (where LibRaw has no OpenMP or GCD), 535 of 833 on a 16-core Windows machine with five decodes at once. Only a small part of it is the PPG demosaic itself; the rest is single-threaded passes over a 4×16-bit image LibRaw allocates (360 MB at 45 MP) and then copies out as 16-bit RGB (270 MB). A stack decodes every frame at least once, so for RAW stacks this is the critical path while the GPU sits mostly idle.

The stack's frames must keep LibRaw's pixels exactly (ADR-131): every render records its backend so frames, compares and paint sources decode identically, and Retouch paints from frames decoded outside the stack.

## Decision

A frame LibRaw would finish with PPG on a 2×2 Bayer pattern is handed over as its mosaic, and the GPU finishes it, bit for bit as LibRaw does.

- **LibRaw still decides everything.** `dt_raw_decode_bayer` runs LibRaw's own `dcraw_process` with its pixel loops overridden (`copy_bayer`, `scale_colors_loop`, `convert_to_rgb_loop` are LibRaw's virtual hooks; `pre_interpolate`'s green move and PPG are skipped through LibRaw's callbacks). What LibRaw computed is captured: the visible area after any DNG crop, the black it subtracts per pattern color, its gains, the pattern before and after the second green becomes green, and the orientation. Nothing about a camera is re-implemented.
- **Only plain cases take the path.** The frame must be a 2×2 RGB Bayer pattern LibRaw would demosaic with PPG (not VNG), black subtracted as it copies with no 2D black pattern left, no Fuji rotation, square pixels, no green mixing and an identity output curve. Anything else, or any step LibRaw takes that the plan does not model, falls back to LibRaw's own pass, which gives the same pixels.
- **The stack loads it as a mosaic.** `io::load_stack_frame` returns the mosaic for a frame LibRaw or the DNG SDK's mosaic path would decode, and the run stages it with `StagedUpload::mosaic`; `demosaic.wgsl` finishes it as it unpacks into the source texture. Everything else (Retouch, compares, previews, exports) still decodes through LibRaw, to the same pixels.
- **Alignment reads superpixels.** The aligner gets a half-size image of each 2×2 block (red, mean green, blue) and the frame's full size, so the CPU never demosaics. ECC and the grid scale it to the sizes they use; the transforms differ from those of the demosaiced frame by hundredths of a pixel.
- **The GPU's math is LibRaw's.** Black and gain (an `f32` product truncated and clipped), `border_interpolate(3)`, PPG's three passes in integer arithmetic, and `flip_index`. WGSL's integer operations and correctly rounded `f32` multiply match the C++, so the result is the same 16-bit values. `deptheos_raw::reference` runs the same per-pixel model on the CPU; a test holds it equal to LibRaw's decode, and was run against CR3, ORF and DNG frames in every orientation.

## Alternatives considered

- **Parallelize LibRaw's passes on the CPU:** Keeps the 360 MB image and the copy out, and still costs a core per frame on phones.
- **Demosaic on the GPU and read the RGB back:** Keeps every consumer unchanged, but moves 270 MB back per frame and needs more memory than it saves.
- **A different demosaic on the GPU:** Faster to write, but changes every RAW stack's pixels and splits stacked frames from those Retouch paints from.

## Consequences

- A Bayer frame decodes to 90 MB of mosaic instead of 270 MB of RGB, and LibRaw's 360 MB working image is never touched.
- With alignment off, a stack's result is the same as before bit for bit. With it on, results move as much as those hundredths of a pixel move them: about 65 dB for Pyramid and Depth, less for Wavelet, whose per-pixel frame choice flips on small shifts.
- The memory plan still counts LibRaw's full decode, since whether a frame takes the path is known only once it is read; a stack of eligible frames uses less than planned.
- The eligibility checks and the captured values depend on LibRaw's internals; `raw_c_api.cpp` lists what to re-check on a LibRaw update.

## Code

- `crates/deptheos_raw/native/raw_c_api.cpp`
- `crates/deptheos_raw/src/mosaic.rs`
- `crates/deptheos_raw/src/lib.rs`
- `crates/deptheos_core/src/demosaic.wgsl`
- `crates/deptheos_core/src/upload.rs`
- `crates/deptheos_core/src/io/load.rs`
- `crates/deptheos_aligner/src/lib.rs`
- `crates/deptheos_app/src/runs/session.rs`
