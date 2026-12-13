# ADR-132: Every decoder of standard images hands over the same thing, and one input stage turns it into a frame in the stack's color space

## Status

Accepted.

## Context

Standard images (JPEG, PNG, TIFF; HEIC on iOS and Android; WebP on Android) reach the stackers through the engine's own decoders, iOS's ImageIO decoder and Android's `BitmapFactory`. A phone's CPU and GPU share one pool (ADR-111), so what a decode holds at its peak has to be known before a stack starts. If each front end decided color, alpha, depth and orientation on its own, apps would disagree on what a frame is, stacks could size from headers that disagree with decoded pixels, wide gamut would clip inconsistently, and linear inputs would stack as gamma-encoded (which ADR-130 avoids for RAW). Pre-aligned transparent borders must also not be stacked as image. Per W3C PNG Third Edition, `cICP` outranks `iCCP`, `sRGB`, `cHRM` and `gAMA`.

## Decision

### One handover and one input stage

Every decoder across every app opens a file once and produces one `Decoded` value: a header (stored dimensions, bit depth, pixel layout with alpha and premultiplication built in, color tag, and EXIF or HEIF container orientation) plus interleaved samples in stored order. Reading header and pixels from the same open ensures buffers match the exact decoded state.

Two shared entry points turn a decoded image into a `Frame` (8- or 16-bit RGB, optional ICC profile with `None` for sRGB, valid data area, and load notes), targeting either the frame's own space (previews, thumbnails, single-file CLI operations) or a stack's space (the first readable frame's):

- **Header planning** computes upright dimensions and output depth from headers alone and refuses unstackable formats before decoding pixels.
- **Frame conversion** guarantees output matches the planned header (returning an error on mismatch) and runs five steps in order:
  1. **Orientation, once.** Standard decoders never rotate pixels; orientation applies here, using container transforms (`irot`/`imir`) for HEIF rather than potentially stale EXIF.
  2. **Alpha.** Binary alpha (fully opaque or transparent, allowing at most a 2 px antialiased edge) sets the data area to the largest inscribed opaque rectangle, joined into the aligner's common area and edge-filled outward so neither aligner nor pyramid sees a hard step. Partial alpha composites over white with a note.
  3. **Linear transfer.** Identity-curve frames (linear ICC, `cICP` transfer 8, `gAMA` 1.0, or untagged float) encode to the extended sRGB curve at 16 bits keeping their primaries, clipping outside 0–1 once at quantization with a note.
  4. **Gray.** Gray frames expand to equal RGB under an RGB profile carrying their gray tone curve; all-gray stacks preserve values and embed that profile, while gray frames in RGB stacks convert in step 5.
  5. **Color space.** Frames matching the stack's space pass untouched at stored depth; others convert at 16 bits (relative colorimetric), noting out-of-gamut clipping.

**Refused from headers before decode:** CMYK (JPEG and TIFF), Lab, unsupported TIFF layouts (palette, subsampled non-JPEG YCbCr, signed samples, extra channels) and HDR transfers (PQ or HLG in HEIF, PNG `cICP` or ICC `cicp`).

### Color library and platform decoders

- **`moxcms`** handles all conversions: extended-range parametric matrix-shaper transforms, gray-to-RGB profiles, `cICP` profile synthesis and 16-bit display sRGB conversion.
- **The engine's own decoders, on every platform,** decode JPEG (`image` with segment parsing for ICC/EXIF and truncation), PNG (`png` respecting chunk precedence) and TIFF (`tiff`, including planar RGB, 32-bit float/int gray and YCbCr), capped at 4 GiB per decode. What one holds at its peak is counted from the file's header (`io::decode_bytes`): the decoder's working memory, the samples as stored and the frame made from them, which `crates/deptheos_core/tests/decode_memory.rs` checks against what a decode allocates. The same pixels reach the stackers on the desktop and both phones.
- **The host's decoder takes only what the engine has none for**, by file extension: HEIC on iOS, HEIC and WebP on Android. It reads no other kind of image under those names. The desktop decodes neither. Its pixels reach the input stage as the host wrote them, a bitmap's unused fourth sample and half floats included, so the bridge holds no second frame-sized copy.
- **iOS** opens each such frame once via `CGImageSource`, draws unrotated into its own color space (or Display P3) with premultiplied alpha, decodes iPhone HEICs to SDR without gain maps, and refuses HDR before drawing.
- **Android** decodes them via `BitmapFactory`, reads container headers for ICC, `nclx` and orientation, outputs unrotated 8-bit or half-float premultiplied pixels, and refuses HDR.
- **The engine picks a host frame's profile**: Android hands over the space it decoded into as data (its colorants adapted to D50 by the platform's Bradford adaptation, and its parametric curve) with the file's own profile, and `HostSpace` (`crates/deptheos_core/src/io/profile.rs`) keeps that profile where it describes the space, leaves 8-bit sRGB untagged, makes one otherwise and refuses an HDR transfer in it. The engine adapts nothing further.
- **RAW bypasses this stage.** Apple's RAW decoder outputs upright 16-bit Display P3 directly; LibRaw and the DNG SDK keep their linear camera RGB path (ADR-130, ADR-131).

### Metadata and thumbnails

`kamadak-exif` parses EXIF blocks for JPEG, PNG and HEIF (TIFF uses its decoder's IFDs to avoid loading huge files whole), while `capture.rs` reads small header blocks for auto-sort and export tags across all formats. Desktop source thumbnails pass through this same input stage before sRGB conversion.

## Alternatives considered

- **Refuse frames in another color space:** Blocks mixed-session stacks; 16-bit conversion into the first frame's space keeps representable colors and notes clipping.
- **Convert every frame to one wide space (ProPhoto or linear Rec. 2020):** Prevents sRGB stacks from staying 8-bit and bit-identical and tags exports with an unchosen space.
- **Stack linear inputs as floats above 1:** Stackers, 16-bit exports and display assume 0–1 display-referred values.
- **Convert CMYK via a profile:** Guesses an arbitrary press profile and disagrees with 8-bit headers; no camera shoots CMYK.
- **Composite all alpha over white:** Turns pre-aligned transparent borders into white bands stacked as image.
- **Per-app decoder rules:** Causes alpha, gray and gamut behavior to diverge across platforms.
- **The phones' platform decoders for JPEG, PNG and TIFF too:** Each holds several frames at its peak (about six for an 8-bit JPEG on an iPhone), a figure measured by hand per system and format that nothing checks, where the engine's is counted from the header and tested. It also decodes other pixels than the desktop from the same file.
- **Use `kamadak-exif` for export tags too:** Duplicates paths without removing `capture.rs`, still needed for auto-sort.

## Consequences

- Opaque 8-bit sRGB frames skip all steps except orientation, keeping pixels and alignment (ADR-112) bit-identical to a plain decode; stacker golden tests (ADR-113) are unaffected.
- Binary alpha borders are not masked out of stacker footprints for uncropped renders, as changing that alters stacking output (ADR-120).
- An 8-bit frame requiring color conversion stacks at 16 bits, so depth comes from the header rather than the file extension.
- Color-space mismatches convert rather than aborting; dimension mismatches still stop the stack (ADR-121).
- A decoder is chosen by a file's extension, so a HEIC named `.jpg` is not read on a phone, as on the desktop, nor a JPEG named `.heic`.

## Code

- `crates/deptheos_core/src/io/input.rs`
- `crates/deptheos_core/src/io/decoders.rs`
- `crates/deptheos_core/src/io/load.rs`
- `crates/deptheos_core/src/io/profile.rs`
- `crates/deptheos_aligner/src/lib.rs`
- `crates/deptheos_app/src/runs/session.rs`
- `crates/deptheos_app/src/frames/source_thumbnail.rs`
- `crates/deptheos_app/src/frames/capture.rs`
- `crates/deptheos_ffi/src/decode.rs`
- `ios/DeptheosMobile/Engine/AppleFrameDecoder.swift`
- `ios/DeptheosMobile/Engine/BitmapDecode.swift`
- `android/app/src/main/kotlin/com/deptheos/app/engine/AndroidFrameDecoder.kt`
- `android/app/src/main/kotlin/com/deptheos/app/engine/FileFacts.kt`
- `android/app/src/androidTest/kotlin/com/deptheos/app/DecoderTest.kt`
- `crates/deptheos_core/tests/integration/decode.rs`
- `crates/deptheos_core/tests/decode_memory.rs`
- `crates/deptheos_core/tests/integration/alignment.rs`
