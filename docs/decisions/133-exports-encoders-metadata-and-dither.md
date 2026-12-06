# ADR-133: Exports are encoded by Rust crates with metadata we write ourselves: the reference frame's allowlisted tags, nothing that identifies the owner, source files by name, and an ordered dither at 8 bits

## Status

Accepted.

## Context

A finished stack exports as JPEG, PNG, TIFF or DNG. DNGs are written by the Adobe DNG SDK from the reference frame's metadata (ADR-130, ADR-131). For JPEG, PNG and TIFF, the standard Rust encoders (`image`, `png`, `tiff`) write no EXIF or XMP, `image`'s JPEG encoder is single-threaded, and `tiff` writes uncompressed by default.

Exports and Libraries are copied, shared and uploaded, so private metadata about the camera's owner, location or local directory paths must not travel with them.

A stack stays 16 bits per channel until saved. Plain rounding to 8 bits turns smooth gradients (out-of-focus backgrounds, skies) into visible bands that downstream editors stretch further, while the display path must keep plain rounding so pixel-exact comparisons remain stable.

## Decision

### Encoders

- **JPEG:** `image`'s encoder runs in parallel over horizontal bands of whole 8×8 MCU rows joined with restart markers, producing output bit-identical to a single-threaded encode.
- **PNG:** encoded through the `png` crate.
- **TIFF:** encoded through the `tiff` crate using horizontal differencing and parallel ~1 MiB strips, compressed with ZIP/Deflate (default), LZW or uncompressed. Outputs exceeding classic TIFF's 4 GB limit are refused.
- Every export writes atomically (ADR-141).

### Metadata written

- **Embedded:** EXIF (JPEG APP1, PNG `eXIf`, TIFF IFD tags), an XMP packet (JPEG APP1, PNG `iTXt`, TIFF tag 700) and the ICC profile (JPEG APP2, PNG `iCCP`, TIFF tag 34675; ADR-132).
- **Copied from the reference frame by allowlist:** camera make and model, `Artist`, `Copyright`, and exposure, capture-time, focal-length and lens tags, read from the first stacked frame (skipping any left-out leading frame).
- **DNG exports** overlay the same allowlisted tags onto the source metadata while keeping LibRaw's normalized `UniqueCameraModel` for profile matching. A render's adjusted white balance writes as `AsShotNeutral`, and its reframe writes as `DefaultUserCrop` and `Orientation` so raw editors can display and undo it without altering stored pixels (ADR-136, ADR-137). A DNG isn't straightened: at an angle the user crop is the box around the tilted one. Other formats are resampled before their 8-bit dither.
- **Never written in any format:** per-frame focus distance, maker notes, GPS coordinates, `CameraOwnerName`, `BodySerialNumber` and `LensSerialNumber`. Standard exports copy only the allowlist, and neither the DNG nor LibRaw bridge carries GPS or serial numbers, so neither exported DNGs nor the Library's `color.dng` (ADR-130) contain them.
- **Added for the stack:** `Software` and `xmp:CreatorTool`, modification date, `Orientation = 1`, color space tags, an EXIF `UserComment` summarizing the stack, and XMP `xmpMM:Ingredients` listing source files by basename only (never directory paths), plus `deptheos:Method`, `deptheos:FrameCount` and `deptheos:ReferenceFrame`. The XMP packet is capped at 60,000 bytes to fit one JPEG APP1 segment, truncating ingredients with `deptheos:IngredientsTruncated="True"` if needed.

### Exporting with saved adjustments

Exporting a Library render draws it under its saved adjustments (ADR-135, ADR-152), read on the store thread after any pending writes so an export made while Adjust is open includes the latest edit. An unreadable adjustments file fails the export explicitly rather than silently exporting unadjusted. Unsaved results, batch outputs and aligned frames export without adjustments.

Output color space and bit-depth rules are shared across desktop, iOS and Android (ADR-135, ADR-150): each app's export sheet checks whether the render is adjusted off the UI thread as it opens and offers the matching depths. A camera RAW render's JPEG, PNG or TIFF offers sRGB, Display P3, Adobe RGB and ProPhoto RGB (16 bits only) whether adjusted or not, since every RAW draw goes through the color render (ADR-130); a standard stack keeps its own profile, and a DNG stays linear.

### 8-bit saves are dithered

- **Ordered Bayer dither:** Every 8-bit save adds an integer offset in (−½, ½) LSB from the standard 8×8 Bayer matrix before flooring to 8 bits.
- **Deterministic and neutral:** The offset depends only on pixel position and is shared across all three channels, so exports are byte-for-byte reproducible across machines and neutral grays stay neutral.
- **Exact codes preserved:** A 16-bit value already on an 8-bit code (including black and white) outputs that exact code, so an 8-bit source re-exported at 8 bits is unchanged.
- **Scope:** Applies only to 8-bit exports (JPEG, 8-bit PNG/TIFF, and 8-bit sequence frames). 16-bit exports, DNGs and movie encoders stay at 16 bits; display images and thumbnails keep plain rounding.

## Alternatives considered

- **Linking `libjpeg-turbo` or `mozjpeg`:** Parallel MCU-row encoding with restart markers in Rust makes JPEG export fast without adding another native dependency.
- **Including directory paths or serial numbers in metadata:** Omitting paths, owner name, serial numbers and GPS keeps private data out of shared exports while preserving photographer-set `Artist` and `Copyright`.
- **Blue-noise dither:** Avoids Bayer's 8-pixel period, but requires a precomputed tile and spectrum tests; at ±½ LSB the Bayer pattern is invisible in normal viewing and easy to swap later.
- **Error diffusion (Floyd–Steinberg):** Serial across pixels, preventing parallel row quantization, and propagates local changes across the entire image.
- **Random noise:** Adds more visible grain for the same amplitude and requires a fixed seed for determinism without improving on ordered dither.
- **Plain rounding for 8-bit exports:** Leaves visible banding in smooth gradients, especially in JPEG.

## Consequences

- Photo managers read camera, lens, exposure, capture date, ICC profile and stacking ingredients across JPEG, PNG, TIFF and DNG exports, while private fields stay stripped.
- Tags outside the allowlist are never copied; adding one requires updating the allowlist and, for DNGs, the DNG tag bridge.
- Smooth gradients export without banding while remaining byte-for-byte reproducible; JPEG sizes on smooth areas may grow slightly from the dither's high-frequency detail.
- Because 8-bit exports are dithered while the display rounds, pixel comparisons between display and 8-bit export must account for the dither.

## Code

- `crates/deptheos_core/src/io/jpeg.rs`
- `crates/deptheos_core/src/io/tiff.rs`
- `crates/deptheos_core/src/io/save.rs`
- `crates/deptheos_core/src/io/metadata.rs`
- `crates/deptheos_app/src/library/export_tags.rs`
- `crates/deptheos_app/src/frames/capture.rs`
- `crates/deptheos_dng/src/lib.rs`
- `crates/deptheos_dng/native/dng_c_api.cpp`
- `crates/deptheos_dng/native/dng_bridge.h`
- `crates/deptheos_dng/native/dng_write.cpp`
- `crates/deptheos_gpui/src/export_dialog.rs`
- `ios/DeptheosMobile/Views/ExportSheet.swift`
- `android/app/src/main/kotlin/com/deptheos/app/ui/ExportSheet.kt`
- `android/app/src/main/kotlin/com/deptheos/app/model/AppModelExport.kt`
