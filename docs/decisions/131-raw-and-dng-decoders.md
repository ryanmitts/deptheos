# ADR-131: Camera RAW decodes with LibRaw, Adobe DNG Converter or, on iOS, Apple's decoder; every DNG is read and written through the Adobe DNG SDK, with LibRaw's demosaic for mosaic DNGs

## Status

Accepted.

## Context

Camera RAW formats (CR3, NEF, ARW, RAF, …) need a decoder, a demosaic and camera color profiles. Users who develop in Adobe's editors expect Adobe's color science; Adobe distributes Adobe DNG Converter and its DCP profiles free for macOS and Windows (not Linux), under terms that prohibit bundling them.

DNG is both an input (camera DNGs, converter output) and the RAW export format (ADR-130). A DNG is either linear (already demosaiced, such as converter `-l` output or Apple ProRAW) or mosaic (cameras that shoot DNG natively, drones, Android phones, iOS Bayer bursts, ADR-162). Accurate DNG I/O requires linearization tables, black/white levels, `OpcodeList2`, `DefaultCrop`, orientation and camera profiles. The Adobe DNG SDK is the reference for reading linear DNGs and writing valid DNGs, though its demosaic is a plain preview demosaic and its stock Stage 1 reader and lossless JPEG decoder are single-threaded.

## Decision

### The decoders

Each render records which `RawBackend` (`LibRaw`, `AdobeDng`, or `Apple`) decoded it so frames, compares and paint sources always decode identically.

- **LibRaw**, compiled into the engine on every platform (ADR-134), decodes to 16-bit linear camera RGB (raw color, unit multipliers, gamma 1.0, no auto-brightening) with PPG demosaic.
- **Adobe DNG Converter**, run externally on macOS and Windows, converts camera RAW to linear DNGs (`-l`) in parallel into a temp cache for the DNG SDK. Uncompressed output is opt-in (faster decode, twice the disk).
- **Apple's decoder (iOS only, `CIRAWFilter`)** renders camera RAW and mosaic DNGs into 16-bit Display P3 (ADR-132), yielding a standard-image stack exporting as TIFF, JPEG or PNG. HEIF always uses Apple's decoder on iOS; JPEG, PNG and TIFF use the engine's own on every platform (ADR-132).
- **Adobe DCP profiles for LibRaw:** LibRaw stacks apply an installed Adobe DCP profile (Adobe Standard by default, Camera Standard, or None) from user and Adobe folders rather than LibRaw's weaker built-in matrices. DNG and converter files carry embedded profiles.

**Defaults:** Desktop defaults to Automatic (Adobe DNG Converter when installed, else LibRaw, with a one-time notice on macOS/Windows). The CLI defaults to LibRaw to avoid external dependencies and temp disk. iOS defaults to Apple's decoder for both imported RAWs and Bayer bursts, with LibRaw selectable in Stack Settings for linear stacking and DNG export. Android uses LibRaw only.

### DNGs

- **The DNG SDK reads every linear DNG on every platform**, taking Stage 2 output: linear, black-subtracted 16-bit camera RGB, cropped to `DefaultCrop`, rotated upright, with `OpcodeList2` applied and dropped from exports.
- **LibRaw demosaics every mosaic DNG, never the SDK.** The SDK reads only metadata and color science; LibRaw supplies the pixels, cropped to `DefaultCrop` before demosaic and rotation, yielding identical pixels across desktop, CLI, iOS and Android under LibRaw.
- **Mosaic vs. linear detection** reads the TIFF header without the SDK and caches by file length and mtime; unreadable headers fall through to the SDK for diagnostics.
- **Unreadable DNGs are left out** with the SDK's error rather than falling back to another decoder's color and crop.
- **Size limit:** DNG reads cap image and default-crop dimensions at 2^29 pixels (~536 MP), refusing larger headers before SDK allocation.
- **`OpcodeList3` (lens warp)** is never applied while stacking and is exported only when output dimensions and orientation still match full Stage 3. The Library's color reference (ADR-130) preserves the list alongside its original crop size.
- **The DNG SDK writes every DNG** from the reference frame's metadata held behind an opaque C++ handle (export tags in ADR-133).

### Always built, fast read paths and C boundary

The DNG SDK, XMP toolkit, libjpeg, libjxl and LibRaw compile on macOS, iOS, Android, Windows and Linux (ADR-134).

Custom fast read paths accelerate common DNG layouts with bit-exact fallback to the stock SDK: multi-threaded row-band copies, parallel positional reads with fused black subtraction for uncompressed Stage 1, and a fast lossless JPEG tile decoder. On Windows, passes exceeding three quarters of free cache memory bypass the OS file cache to avoid eviction stalls.

Every C++ entry point uses one exception-catching guard returning error codes. Rust FFI structs are hand-declared (no `bindgen`) with compile-time layout assertions on both sides.

## Alternatives considered

- **Converter output without `-l`, GPU-demosaiced:** Faster conversion, but diverges from Adobe's demosaic.
- **LibRaw for linear DNGs:** Far slower than the DNG SDK on large linear DNGs, and cannot write DNG.
- **Pure-Rust DNG reader/writer:** Risks subtle color and opcode divergence from Adobe's reference.
- **DNG SDK demosaic for mosaic DNGs on iOS:** Visibly softer than LibRaw at 100% and diverges across platforms.
- **Crop LibRaw output after decode:** Wastes a full-frame copy; LibRaw crops before demosaic for free.
- **Mosaic DNGs always through LibRaw on iOS:** Breaks user expectation that Apple's decoder renders all RAWs; linear stacking stays one switch away.
- **Decoder choice for linear DNGs:** Passing linear DNGs through `CIRAWFilter` re-develops data the SDK already reads exactly.

## Consequences

- LibRaw and Adobe DNG Converter crop and demosaic differently, so each render records its backend.
- Canceling a stack kills converter child processes. Unused conversions cap at 8 GB, and two-pass stackers abort if conversions would leave under 1 GB free.
- DCP matching requires exact camera model names; Linux, iOS and Android have no default Adobe DCP folders, falling back to LibRaw's matrices unless DCPs are supplied.
- Mosaic DNGs do not apply `OpcodeList1` or `OpcodeList2` (such as phone/drone gain maps), and X-Trans crop origins round down to 6×6 boundaries.
- The fast reader asserts the vendored SDK version so internal invariants are re-checked on SDK upgrades.

## Code

- `crates/deptheos_raw/native/raw_c_api.cpp`
- `crates/deptheos_core/src/dcp.rs`
- `crates/deptheos_core/src/io/load.rs`
- `crates/deptheos_dng/src/lib.rs`
- `crates/deptheos_dng/src/mosaic.rs`
- `crates/deptheos_dng/native/dng_c_api.cpp`
- `crates/deptheos_dng/native/dng_io.cpp`
- `crates/deptheos_dng/native/dng_write.cpp`
- `crates/deptheos_dng/native/dng_bridge.h`
- `crates/deptheos_dng/native/dng_fast_read.cpp`
- `crates/deptheos_dng/native/dng_lossless_jpeg_fast.cpp`
- `crates/deptheos_dng/native/guard.h`
- `crates/deptheos_app/src/frames/raw_backend.rs`
- `crates/deptheos_app/src/frames/conversions/`
- `crates/deptheos_app/src/runs/session.rs`
- `crates/deptheos_app/src/library/stacks.rs`
- `crates/deptheos_gpui/src/prefs.rs`
- `crates/deptheos_ffi/src/settings.rs`
- `crates/deptheos_ffi/src/list.rs`
- `ios/DeptheosMobile/Engine/AppleFrameDecoder.swift`
- `ios/DeptheosMobile/Model/StackSettingsModel.swift`
- `ios/DeptheosMobile/Views/InspectorView.swift`
- `crates/deptheos_core/tests/host_decoder.rs`
- `crates/deptheos_core/tests/integration/decode.rs`
- `crates/deptheos_dng/src/fast_read_tests.rs`
