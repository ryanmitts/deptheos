# ADR-140: The Library is a store of immutable renders in the app's data folder, one app's at a time, and a delete goes to Recently Deleted

## Status

Accepted.

## Context

Photographers stack the same bracket several times with different methods, settings or excluded frames to compare results. Each render must reopen quickly with its 16-bit result, frame map, alignment and color metadata so comparing, painting and exporting work later. At 45 MP, uncompressed 16-bit RGB and its maps take hundreds of megabytes per render.

Library files update by read-modify-write, and opening a Library sweeps leftover crash files. Two concurrent writers would overwrite each other's edits, and one's sweep could delete the other's save in progress.

Immediate deletion requires confirmation dialogs users click through without enabling undo. Relying on the OS trash fails on volumes without one (network shares, exFAT cards, mobile containers) and makes deletion depend on Library location.

## Decision

### Where and how renders are kept

- **Immutable render folders** live in the Library folder (platform local app data, or the desktop's chosen folder) under `Renders/<uuidv7>/`:
  - `result.jxl` and `frame_map.jxl`: lossless 16-bit JPEG XL at effort 1 (RGB result and gray frame map for Contribution, paint alignment, depth map and frame shares, ADR-149), via vendored libjxl in `deptheos_dng`.
  - `thumb.jpg`: sRGB Library thumbnail drawn under the render's adjustments and reframe, rewritten asynchronously when Retouch or Adjust modifies the render. Newer rewrites supersede pending ones; memory-constrained rewrites keep the old thumbnail; each app then reloads its cached copy (ADR-144).
  - Color metadata: a 16×16 `color.dng` for linear stacks (ADR-130) or `profile.icc` for non-sRGB standard stacks (ADR-132).
  - `paint.sqlite` (with session undo spill, ADR-148) and `adjustments.json` once set (ADR-152), mutable independently of the render's pixels.
  - `render.json`: manifest written last.
- **Crash-safe assembly.** Renders build under `Renders/<id>.partial` with `render.json` written last, then rename into place. Next open sweeps any `.partial` folder.
- **No saved depth-map image.** Every app derives the depth map from the frame map on demand (ADR-149), saving ~7 MB and an encode/decode per render.
- **Source folders stay read-only.** Only explicit user exports write outside the Library (ADR-142); frames reference roots and relative paths (ADR-145).

### One app at a time

- **Exclusive OS file lock.** Opening a Library locks `library.lock` for the life of the open Library. Second openers and volumes without locking are refused.
- **Owner identification.** After acquiring the lock and validating the Library format (ADR-141), the holder writes `library-owner.json` (machine name and app version) so refused openers can report who holds it. It is read only while locked.
- **Single-render read-only access.** The CLI's redraw command reads one render folder without the Library lock (ADR-103), writing only SQLite sidecars when reading paint.
- **Maintenance runs under the lock.** Sweeping `.partial` folders, temporaries and old undo spills runs as the sole writer.
- **Disconnected drives and synced folders are refused.** Custom Libraries do not create missing parents (reporting disconnected drives clearly). Synced cloud folders (iCloud Drive, File Provider storage, Dropbox, OneDrive, Google Drive) are refused by path because background syncing breaks locking and corrupts concurrent writes.
- **No app runs without its Library.** Desktop opens the Library before its main window and shows a recovery window on failure. Both iOS and Android refuse to start `Engine::new` without the Library and report whether GPU or Library startup failed. The CLI never opens a Library (ADR-103).

### Recently Deleted

- **Deletes rename into `Deleted/<id>/`.** Deleting renders, failed batch stacks or whole stacks moves them into a mirrored layout with a `deleted.json` record written first under `<id>.partial` and renamed into place before moves. In-Library renames are instant and identical across every volume and desktop, iOS and Android.
- **One record per affected stack, restored whole.** Deleting a stack moves its renders, failures and stack file; deleting individual renders keeps the stack. Multi-stack deletes create one record per stack and undo restores all of them, merging stack files with any later edits.
- **Immediate Undo, minimal prompts.** Normal deletes never prompt; every app shows an Undo notice and a Recently Deleted view with Restore and Empty. Only Empty Recently Deleted and Delete Library confirm.
- **30-day retention.** Library open expires records older than 30 days under the lock and forgets unused stacks. Retained records keep their referenced roots alive and render numbers claimed so restores never collide or lose frames.

## Alternatives considered

### `.deptheos` folder beside source photos

SD cards and shares can be read-only; photo managers and sync tools ingest sidecar files; mobile folder grants are not reliably writable; multi-folder stacks lack a single parent.

### TIFF or PNG instead of JPEG XL

At 44 MP on Apple M5, lossless JPEG XL (effort 1) encodes in 0.06 s and decodes in 0.17 s at 46% of raw size, versus 0.40 s and 75% for 16-bit PNG. Parallel JPEG XL opens a 36 MP render in ~280 ms versus ~1.1 s for deflate TIFF/PNG on Windows.

### Grace-period sweep without a lock

Protects an in-progress save from sweeping, but concurrent writers still overwrite each other's metadata.

### Confirmation dialogs or OS trash

Confirmations are clicked through without undo, and OS trash is absent on shares, cards and mobile containers.

## Consequences

- Renders reopen with exact settings, geometry and pixels, and stay viewable and exportable when source frames are offline.
- Deleted renders count toward Library disk use for 30 days until expired or emptied.
- Tests relaunching on one Library must close the prior instance and wait for its lock to release.

## Code

- `crates/deptheos_app/src/library/history.rs`
- `crates/deptheos_app/src/library/history/lock.rs`
- `crates/deptheos_app/src/library/history/synced.rs`
- `crates/deptheos_app/src/library/history/deleted.rs`
- `crates/deptheos_app/src/library/history/words.rs`
- `crates/deptheos_app/src/library/render_file.rs`
- `crates/deptheos_app/src/library/render_folder.rs`
- `crates/deptheos_app/src/library/adjustments.rs`
- `crates/deptheos_app/src/library/stacks.rs`
- `crates/deptheos_app/src/library/thumbnails/rewrite.rs`
- `crates/deptheos_app/src/words/explain.rs`
- `crates/deptheos_app/src/frames/sources/mod.rs`
- `crates/deptheos_dng/native/jxl_c_api.cpp`
- `crates/deptheos_gpui/src/start.rs`
- `crates/deptheos_gpui/src/renders/library_deleted.rs`
- `crates/deptheos_gpui/src/renders/queue.rs`
- `crates/deptheos_gpui/src/app.rs`
- `crates/deptheos_ffi/src/engine.rs`
- `ios/DeptheosMobile/Model/AppModel+Deleted.swift`
- `ios/DeptheosMobile/Views/RecentlyDeletedView.swift`
- `android/app/src/main/kotlin/com/deptheos/app/model/AppModelDeleted.kt`
- `android/app/src/main/kotlin/com/deptheos/app/ui/RecentlyDeletedScreen.kt`
