# ADR-145: A frame is a root and a path relative to it, the roots one Library file, so a relink rewrites one entry; both phones read folders in place and copy only where a reference would break

## Status

Accepted.

## Context

Focus stacks contain dozens to hundreds of full-size frames (often 25–100 MB each) re-read for restacking, retouching, reverting and batching. Frames live on local disks, external drives, cards, network shares, cloud providers, and mobile app storage or sandboxed folder grants.

Folders move, drives remount at new paths, and mobile containers relocate across installs. Storing absolute paths in every Library file would force relinks to rewrite the entire Library, risking partial updates on crash and manual patching of live state.

On mobile, copying every folder doubles disk usage for large RAW brackets, while holding every grant open at launch hits iOS's security-scope limit and fails on unmounted drives.

## Decision

### Roots and frame references

- **One roots file (`sources.json`).** Read first, holding the Library format version (ADR-141), and written atomically. Each root has a `RootId` and is:
  - **On a volume:** volume identity (UUID/serial, kind, name; shares by server and share name, never mount point or drive letter), in-volume path, last mount path, and opaque bookmark bytes (iOS security-scoped bookmarks, macOS bookmarks, Android SAF tree URIs).
  - **Inside the Library or app storage** (Imports, Captures, samples): stored relative to app/Library storage so container or Library moves never break references.
  - **Nested inside another root:** stored relative to its parent root with no bookmark of its own, inheriting the parent's grant. Adding a parent absorbs nested roots; splitting a subfolder creates its own root.
- **`FrameRef`:** every Library file stores `(RootId, relative_path, size, fingerprint)`. The relative path keeps exact filesystem spelling; the fingerprint hashes the first and last 64 KiB on add as matching evidence, never a read gate.
- **Exact identity, folded matching.** Identity uses the exact path from the deepest covering root so case-sensitive volumes never collide. Matching (Locate, deduplication, fallback opens) uses Unicode NFC, case-folded keys across volumes with different case rules.
- **Canonical roots only.** Root paths canonicalize once (deduplicated by volume/file ID); relative frame paths stay uncanonicalized so symlinks remain inside their root. Full paths resolve on demand (`Sources::resolve`) and are never stored.

### Finding roots again and relinking

- **Resolution order:** bookmark first (rejecting trash), then volume by ID, then volume name and last path as candidates. Candidates auto-accept only when sampled frames match by name, size and fingerprint; a known mismatched volume ID is never accepted even with matching names (camera cards share names and `DCIM` layouts).
- **Volume grouping.** Locating one root updates the volume's mount point and retries all sibling roots; picking a drive's or share's top folder on mobile restores every root beneath it.
- **Single-entry relink.** Locate, rediscovered moves and Copy into Deptheos each rewrite only `sources.json`. Copy into Deptheos stages all frames, verifies sizes and fingerprints, and flips the root atomically—leaving the original intact on any failure.
- **Reach states:** `There`, `Changed` (different size/fingerprint; still readable with a warning), `Missing` (volume present, file/grant absent or trashed: offers Locate), and `NotConnected` (volume absent). Missing frames are never pruned; unused roots garbage-collect only after reading the whole Library.
- **Bookmark boundary.** Front ends create and resolve bookmarks off the main thread with a timeout (never mounting or prompting during status checks) and return paths; `deptheos_core` stays path-based. After relinking, each app refreshes open state through one entry point without altering paint (ADR-148).

### Phones: in-place folders vs. copies

Both iOS and Android share the same policy:

- **Folders read in place; single picked files copy** into Imports (unless already covered by an existing root), avoiding one grant per frame. Picking many loose files from one folder offers to pick their folder and use them in place.
- **Source location sets the default.** App-owned and local folders add in place without asking. Removable drives default to in place; cloud providers and network shares default to Copy into Deptheos (two-pass stacking reads every frame twice); choices persist per source kind. Photos imports and camera captures always copy; batch folders always read in place.
- **Leased access on demand.** Both phones acquire a `Lease` for needed roots during stacking, batching, Retouch or export and release it afterward:
  - **iOS** resolves security-scoped URLs off the main actor (5 s timeout, LRU cap of 32 open scopes); preflight downloads undownloaded iCloud/provider files via coordinated reads and fails clearly if unreachable.
  - **Android** uses SAF tree URIs mirrored into local paths whose frames open via document descriptors through the shared frame-opening route (ADR-173, ADR-174).
- **In-place roots can be copied in later** from the stack or Settings ▸ Storage ▸ Folders (showing connection status, stack counts, Copy into Deptheos and Locate).

## Alternatives considered

### Absolute paths across every Library file

Relinks touch every manifest, can fail halfway on crash, and must patch live state manually.

### Full-content hashes as frame identity

Reads gigabytes of RAW data on add; hashing 128 KiB from file ends is fast and separates colliding camera filenames.

### Treating size/fingerprint changes as missing

Metadata editors rewrite DNG/TIFF/JPEG in place; marking changed while still reading avoids breaking stacks.

### Copying every folder on mobile, or one working folder

Copying doubles RAW storage and breaks external-SSD batching; one working folder forces manual moves and still requires picking each shoot.

## Consequences

- Adding frames reads 128 KiB per file for fingerprinting, including over shares.
- Unmounted mobile drives/shares reconnect via one pick of their top folder; renders stay viewable and exportable offline.
- Windows relies on volume serials and GUID hints; Linux uses filesystem UUIDs (or FAT/exFAT serials).

## Code

- `crates/deptheos_app/src/frames/sources/mod.rs`
- `crates/deptheos_app/src/frames/sources/change.rs`
- `crates/deptheos_app/src/frames/sources/disk.rs`
- `crates/deptheos_app/src/frames/sources/find.rs`
- `crates/deptheos_app/src/frames/sources/probe.rs`
- `crates/deptheos_app/src/frames/sources/tests.rs`
- `crates/deptheos_app/src/library/history/frames.rs`
- `crates/deptheos_gpui/src/app/list.rs`
- `crates/deptheos_gpui/src/bookmarks.rs`
- `crates/deptheos_gpui/src/renders/queue.rs`
- `crates/deptheos_ffi/src/roots.rs`
- `ios/DeptheosMobile/Model/Bookmarks.swift`
- `ios/DeptheosMobile/Model/AppModel+Files.swift`
- `ios/DeptheosMobile/Model/AppModel+Adding.swift`
- `ios/DeptheosMobile/Model/AppModel+Imports.swift`
- `ios/DeptheosMobile/Model/AppModel+Folders.swift`
- `ios/DeptheosMobile/Model/FileSource.swift`
- `ios/DeptheosMobile/Model/AppFiles.swift`
- `ios/DeptheosMobile/Views/SourcesSidebar.swift`
- `ios/DeptheosMobile/Views/AddSheet.swift`
- `ios/DeptheosMobile/Views/FoldersView.swift`
- `ios/DeptheosMobile/Views/StorageSection.swift`
- `android/app/src/main/kotlin/com/deptheos/app/model/Bookmarks.kt`
- `android/app/src/main/kotlin/com/deptheos/app/model/FileSource.kt`
- `android/app/src/main/kotlin/com/deptheos/app/model/AppFiles.kt`
- `android/app/src/main/kotlin/com/deptheos/app/model/AppModelFiles.kt`
- `android/app/src/main/kotlin/com/deptheos/app/model/AppModelAdding.kt`
