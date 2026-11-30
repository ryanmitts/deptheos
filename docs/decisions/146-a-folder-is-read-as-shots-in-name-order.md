# ADR-146: A folder is read as shots in name order; capture time only splits it into stacks; the frame list's thumbnails come from embedded previews and stay in memory

## Status

Accepted.

## Context

A memory card or field folder often contains multiple brackets, frequently with both RAW and JPEG files per shot, and adding one can load hundreds of 45 MP files at once.

Plain lexicographic sorting places `frame-100` before `frame-95`. Defaulting to EXIF capture-time order fails on cameras with whole-second timestamps or occasional mis-ordered burst times. Splitting multi-subject folders with a fixed time gap (such as 2 seconds) breaks rail, microscope and flash-recycled brackets whose frames sit 2 to 10 seconds apart.

The Frames list also displays a thumbnail beside every frame. Decoding full RAW sensor data takes 250 ms to 2 s even at half size, and a 45 MP JPEG takes ~130 ms, leaving large brackets blank for minutes.

## Decision

### Shots and ordering

- **RAW + JPEG pairing.** Same-stem RAW and JPEG files in one folder pair into one shot row. Whether RAW or JPEG stacks is a list and batch setting, defaulting to RAW. Extension-based pairing works identically on mobile without LibRaw. Hidden dotfiles (including macOS `._` AppleDouble files) are ignored.
- **Natural name order by default.** Frames sort by folder, then filename with numeric runs compared as numbers (`95` before `100`), keeping brackets spanning `100CANON` and `101CANON` in shooting order. The app never leaves name order automatically.
- **Capture-time order is opt-in.** Available via Sort on every app, the desktop's Batch and `--order time`, and recorded in `render.json`, for tools whose filenames wrap. The phones' Batch uses the list's order when the list is its input, else name order. Every app sorts off its UI thread, dropping a sort that is no longer current (ADR-143), and Stack waits for it. Reads `DateTimeOriginal` + `SubSecTimeOriginal`, falling back to `DateTimeDigitized` + `SubSecTimeDigitized` from the same IFD; `DateTime` is never used because edits overwrite it.
- **Unambiguous fallback and total tie-breaking.** Capture-time order falls back to name order with a notice if any timestamp is missing, camera models mix, or multiple frames share a second without sub-second precision. Exact timestamp ties order by camera burst shot number only when every frame in the tie group has one; otherwise by filename alone, guaranteeing a strict total order.
- **A list's recorded order is the order its files are in**, on screen and on disk. Only `List::set_order` puts a list in capture-time order, after reading every stacked file. A file that can't be opened or read isn't one without a time: the sort fails, says which file, and leaves the list as it was. A change that would need the disk to keep capture-time order puts the list in name order at once: adding frames, removing part of a folder (a frame without a time may have kept the rest in name order), changing RAW/JPEG with pairs, or a relink that merges or splits folders (also when a kept list is read). A folder relinked or removed whole needs no read. The app notes the order wanted before the change and sorts back into it; a sort that is canceled, fails or is cut short by a quit leaves a list in name order, where the order warning can offer Sort by Capture Time. The phones' sort is a lasting request, so leaving the app doesn't cancel it.
- **Order warnings.** Name order warns and offers Sort by Capture Time only when capture order differs non-trivially from name order. Exact reversals (far-to-near brackets) do not warn because the aligner's reverse check handles either direction (ADR-112). Every app shows `OrderWarning`'s words over the list. iOS doesn't check while a frame is in iCloud and not downloaded, since reading its time would download it. A phone's Batch plan reads times, and so has order notes, only with Auto sort or in capture-time order.

### Splitting folders into stacks

- **Local-pace auto-splitting.** Auto sort orders shots by capture time and splits where a gap exceeds **both** 2 seconds and 4× the median of up to 5 neighboring gaps on each side, or where the camera model changes. Runs shorter than 5 shots are skipped. Times read from each shot's stacked file, falling back to modification time if EXIF capture time is absent.
- **In-house header reader.** `capture.rs` reads only the 4 KB blocks pointed to by container headers and TIFF/EXIF IFDs (capped at 512 KB, averaging ~16 KB per file) across TIFF, DNG, ORF, RW2, CR3, JPEG, RAF and HEIC, verified against ExifTool.

### Frame list thumbnails

- **Smallest fitting embedded preview first, decode as fallback:**
  - **Desktop RAW/DNG:** LibRaw enumerates embedded previews (including DNG preview IFDs) and reads the smallest preview meeting target size and aspect ratio (~1 ms per DNG, ~2 ms per CR3), falling back to a LibRaw half-size decode or DNG SDK CPU render for lossy JPEG XL DNGs (ADR-130). Adobe DNG Converter never runs for thumbnails.
  - **Desktop JPEG/standard:** reads the EXIF IFD1 thumbnail from the first 1 MB (<1 ms at 45 MP), falling back to scaled libjpeg decoding at the smallest fitting eighth, or full decode for PNG/TIFF. Orientation and color use the standard frame input stage (ADR-132).
- **In memory only.** Desktop loads thumbnails on the pool's background lane (ADR-143) and retains them while in the list; no disk cache is written.
- **iOS** reads thumbnails with ImageIO (embedded preview when large enough and uncropped, else decode) on `Blocking`'s interactive queue, three at a time, skipping undownloaded iCloud files so listing never triggers downloads.
- **Android** decodes thumbnails with `ImageDecoder.decodeBitmap` and `setTargetSampleSize` on `Blocking`'s background lane, opening each frame through `FrameFiles.open` (ADR-174).
- Library tiles use each render's saved `thumb.jpg` (ADR-140), not frame list thumbnails.

## Alternatives considered

### Capture-time order by default

Whole-second timestamps or clock jitter can mis-order adjacent burst frames, degrading stack detail. Natural name order is reliable by default.

### Fixed time gap for auto-splitting

A fixed 2-second threshold cuts rail, microscope and flash-recycled brackets; comparing against the local median gap adapts to both fast bursts and slow rails.

### Existing Rust EXIF crates

Existing crates read entire multi-hundred-megabyte TIFFs (800+ ms/file) or failed on CR3, ORF and DNG. Our IFD reader reads ~16 KB/file across all formats.

### Disk cache for frame list thumbnails

Embedded previews read in 1–2 ms/file, making in-memory loading fast enough without cache invalidation.

## Consequences

- New RAW containers require header/IFD rules in `capture.rs`, verified against ExifTool.
- Embedded previews use the camera's JPEG rendering, so list thumbnails can differ slightly in tone or color from the viewer's DNG render.

## Code

- `crates/deptheos_app/src/frames/folder.rs`
- `crates/deptheos_app/src/frames/names.rs`
- `crates/deptheos_app/src/frames/order.rs`
- `crates/deptheos_app/src/frames/list.rs`
- `ios/DeptheosMobile/Model/AppModel+FrameOrder.swift`
- `android/app/src/main/kotlin/com/deptheos/app/model/AppModelFrameOrder.kt`
- `crates/deptheos_app/src/frames/autosort.rs`
- `crates/deptheos_app/src/frames/capture.rs`
- `crates/deptheos_app/src/frames/source_thumbnail.rs`
- `crates/deptheos_app/src/frames/source_thumbnail/exif.rs`
- `crates/deptheos_gpui/src/thumbs.rs`
- `ios/DeptheosMobile/Engine/EngineBridge.swift`
- `ios/DeptheosMobile/Engine/Blocking.swift`
- `ios/DeptheosMobile/Model/AppModel+Files.swift`
- `android/app/src/main/kotlin/com/deptheos/app/model/FramesModel.kt`
- `android/app/src/main/kotlin/com/deptheos/app/engine/FrameFiles.kt`
