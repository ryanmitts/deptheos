# ADR-174: Every read of a frame opens it through one route, which Android takes over with a descriptor of the frame's document

## Status

Accepted. Amends ADR-173's Storage: a folder on Android's shared storage is read in place without media access.

## Context

The engine takes paths (ADR-145). Android hands an app a folder as a document tree, so the app mirrors it as a link per frame to a descriptor it holds (`/proc/self/fd/N`, ADR-173). Listing the mirror and sizing a link work. Opening a link opens the shared-storage file again as the app, which shared storage refuses unless the app holds broad photo access (`READ_MEDIA_IMAGES`). Store policy keeps that access for apps whose needs the system pickers can't meet, and a folder's grant is enough here. Without it, every folder on the device was copied into Imports, where iOS reads one in place.

Reading through the descriptor the app already holds works. The readers are many: the engine's JPEG, PNG and TIFF decoders, the capture and thumbnail reads, a frame's fingerprint, LibRaw, the DNG SDK (whose fast read opens the file again on each of its threads), and the app's own decoder and thumbnails.

## Decision

- **One route opens a frame to read**: `deptheos_open::open` (`crates/deptheos_open/src/lib.rs`), `File::open` unless the host installed an `Opener` that claims the path. Its own crate, below `deptheos_raw`, `deptheos_dng` and `deptheos_core`, since all three read frames. The opener is the process's, as the host decoder is (ADR-132).
- **The host hands over a new descriptor for each read**, which the engine owns and closes: its own offset, so two readers of one frame never move each other's. A duplicate of the held descriptor would share one offset, and every reader would need positional reads.
- **The native readers take a descriptor beside the path**: each C entry point that opens a frame takes `fd`, -1 to open the path as before. LibRaw reads through its own file stream on a duplicate (`Processor::open` in `crates/deptheos_raw/native/raw_c_api.cpp`), and the DNG SDK through a `dng_file_stream` on one, its fast read's threads through duplicates with positional reads (`frame_file` in `crates/deptheos_dng/native/dng_bridge_internal.h`). Neither reads a whole RAW into memory.
- **Where no host claims a path, nothing changes**: the desktop and iOS install no opener, and every reader opens the path as it always did.
- **The bridge's `FrameOpener`** (`crates/deptheos_ffi/src/open.rs`), installed by `install_frame_opener` before the engine starts, answers a path with a descriptor, missing, failed, or not its own.
- **On Android, `FrameFiles`** (`android/app/src/main/kotlin/com/deptheos/app/engine/FrameFiles.kt`) maps each mirror stub, by its path and by its folder's resolved path, to its document, and opens it with `openFileDescriptor` for the engine and for the app's own readers. A mirror is checked by reading its first frame this way; a folder that fails is copied.

## Alternatives considered

### Ask for READ_MEDIA_IMAGES

The links would open by path, but a focus-stacking app is not the gallery-type app the access is kept for, and the system's folder grant already reads these files.

### Copy every folder

What Android did: twice the storage for a RAW stack, and a folder edited elsewhere no longer the stack's.

### Read a RAW whole into memory and decode from the buffer

LibRaw and the DNG SDK both read from memory, but a 100 MB frame held whole on each prefetch thread costs more than a stream over a descriptor.

### Pass descriptors through every engine call

The engine's API, its stored paths and its tests would all change for one platform's storage; one route at the open changes the readers alone.

## Consequences

- A new reader of frames must open them through `deptheos_open`, or a folder read in place on Android fails to read in it.
- Each read on Android opens its document again, a call to the storage provider, about a millisecond.
- Writes, the Library's own files and exports still open paths.

## Addendum: a frame's size and dates

- **A frame's size and dates are read beside its open**: `deptheos_open::metadata`, the metadata of the host's descriptor when the host claims the path (the `Opener` it already installed, so the bridge has no call of its own for it), else `std::fs::metadata`.
- **Its readers**: the Library's sizes and fingerprints (`Disk::stat`, `crates/deptheos_app/src/frames/sources/disk.rs`), Auto sort's file date when a frame has no EXIF time (`crates/deptheos_app/src/frames/autosort.rs`), the mosaic DNG cache (`is_mosaic_dng`, `crates/deptheos_core/src/io/load.rs`), the conversion cache's key (`crates/deptheos_app/src/frames/conversions/mod.rs`), and a run's and a benchmark's byte counts.
- **A mirror is empty stubs**: one file per frame, which the engine lists and finds by path, and no descriptor held. `FrameFiles` maps each to its document; a stub no document is mapped to reads as missing. A mirror closing removes only the stubs still mapped to its build.
- A new reader of a frame's size or dates reads them through `deptheos_open::metadata`; whether a frame exists is still asked of its path.

## Code

- `crates/deptheos_open/src/lib.rs`; `crates/deptheos_core/src/io/decoders.rs`; `crates/deptheos_raw/src/lib.rs`, `crates/deptheos_raw/native/raw_c_api.cpp`; `crates/deptheos_dng/src/lib.rs`, `crates/deptheos_dng/src/mosaic.rs`, `crates/deptheos_dng/native/dng_io.cpp`, `crates/deptheos_dng/native/dng_fast_read.cpp`; `crates/deptheos_app/src/frames/capture.rs`, `crates/deptheos_app/src/frames/source_thumbnail.rs`, `crates/deptheos_app/src/frames/sources/disk.rs`; `crates/deptheos_ffi/src/open.rs`.
- Android: `engine/FrameFiles.kt`, `engine/AndroidFrameDecoder.kt`, `engine/FileFacts.kt`, `model/Bookmarks.kt`, `model/FramesModel.kt`.
- Tests: `crates/deptheos_open/src/lib.rs`, `crates/deptheos_core/tests/hosted_open.rs`, `crates/deptheos_app/tests/hosted_dates.rs`.
