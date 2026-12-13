# ADR-148: Paint is a CPU tile canvas with session undo, saved as one SQLite file per render

## Status

Accepted.

## Context

Retouching paints pixels from a source frame or another render into a stacked result to fix halos or recover detail from one focus plane. Results are 16 bits per channel and reach 45 MP or more; RAW stacks stay in linear camera RGB and render through the GPU's DNG pipeline (ADR-130).

Paint is also the only part of the Library written many times a session, in place. Keeping its tiles crash-safe in custom files (manifests, append-only logs, compaction, and sweeps) amounts to building a database by hand.

## Decision

### Canvas, worker, and undo

- **Copy-on-write 128×128 RGB `u16` CPU tiles** sit over the render's original pixels in the result's own color space (linear camera RGB for RAW stacks, stored RGB for standard stacks). Unpainted tiles reference the original at zero extra memory.
- **Strokes composite through an `f32` coverage mask** against a stroke-start snapshot so overlapping dabs never exceed brush opacity and each pixel rounds once to `u16`. Match tone paints the source's detail at the canvas's brightness and color: each touched tile keeps `blur(canvas − source)` of the stroke's start every 4 pixels (sRGB-encoded for a linear stack), from a window padded by the blur's reach so neighboring tiles agree at their seam, and Only where colors match compares the toned source.
- **One paint worker** processes commands in order and owns open documents, the warped source cache, and display updates under one lifecycle enum (ADR-143). All apps drive it through one shared session over a pure state machine.
- **Display updates are tiled**: Retouch shows the canvas and its sources under the render's saved adjustments, uncropped (ADR-135). Each stroke redraws only the display tiles it touched: on the CPU for an unadjusted standard stack, else on the GPU, each tile reading the margin its local tone needs. Local tone's planes are of the whole canvas, made at open; a tile drawn after painting uses them stale, so once the worker has been idle a moment it makes them anew and redraws the whole canvas, canceled by the next command. Turned or flipped renders orient display tiles and sources on hand-off while the canvas and undo stay in stored pixels (ADR-149).
- **Undo and redo swap `Arc` tile snapshots** without copying pixels. Undo lasts for the app session; the painted layer persists with the render.
- **Dynamic memory budgets and shedding**: undo snapshots and painted sources stay in RAM within budgets read live from `deptheos_app::engine::memory::Budget` (fractions of RAM on desktop; fractions of available memory on iOS and Android). Older undo steps spill to disk up to 2 GB per render. When spilling fails, older steps drop to fit RAM, but the newest steps (`KEPT_STEPS`: three on desktop, one on iOS and Android) are never dropped so large renders keep undo within phone memory limits. Under memory pressure (`shed_memory` on both phones), moderate shedding drops unused sources and spilled-in-RAM undo snapshots; critical shedding also drops unspillable older steps past `KEPT_STEPS`.
- **Leaving shows the paint before the viewer does.** The paint machine owns leaving (`PaintSession::leave`). After a stroke, undo, redo or reset since the open, it asks for the painted display while the canvas is still open, draws the Library thumbnail again once, and reports the display when it lands, or after ten seconds on `paint-timers` without it. The phones keep Retouch on screen until then, so the viewer never shows the render without its last strokes. With no change it leaves at once. The desktop closes at once and draws the thumbnail itself when the render's generation moved.
- **Closed renders release tiles once committed** and reload from disk on reopen; unsaved paint is never released. Paint is a layer on a saved render (ADR-142) with `FrameRef` sources (ADR-145), so relinking frames changes no paint. Scrubbing sends one frame at a time with settle/prefetch pacing and skips overtaken presents.

### One SQLite file per render

- **Each painted render stores `Renders/<id>/paint.sqlite`** containing canvas dimensions, the source table, and zstd-compressed tile blobs (byte-plane left deltas). Unpainted renders create no file.
- **Bundled SQLite 3.51.3 or later** (`rusqlite`), version-checked on Library open, avoids the WAL checkpoint corruption bug in older versions when readers and a writer share a file.
- **Storage settings**: 16 KB pages, incremental auto-vacuum, `application_id` and `user_version` checked on open, `synchronous = FULL`, `fullfsync`, `checkpoint_fullfsync`, and a 5-second busy timeout. Local volumes use WAL; network shares switch on open to `DELETE` journaling with `synchronous = EXTRA`.
- **Reads are read-only transactions**, except a painting open rolls back a hot journal via the writer so an interrupted commit on a share remains recoverable. Corrupt or mismatched files are `Damaged` (refused and set aside on paint open); I/O errors are `Unreachable` and left intact. Unreadable paint is never treated as empty: exports fail, viewers note missing retouching, and unsaveable paint opens memory-only with a persistent notice in all apps.
- **Commits run on the store thread** (ADR-143), one `BEGIN IMMEDIATE` transaction per finished change and on leave, encoding changed tiles from `Arc` snapshots beforehand, skipping overtaken commits, and syncing the render folder on creation. Leaving vacuums free pages above 25% and truncates the WAL before closing.
- **Undo spills to `Renders/<id>/paint-undo.sqlite`** on its own connection (`journal_mode = MEMORY`, `synchronous = OFF`), removed on close or swept at launch (ADR-140).
- **File rules**: SQLite sidecars travel with the file; files are never opened via plain I/O while SQLite holds them; deleting renders closes paint connections first.

## Alternatives considered

- **Full-frame GPU canvas**: needs 350–700 MB of VRAM for a 44 MP render plus readbacks; CPU tiles allocate only where painted.
- **Persistent or command-log undo**: multi-gigabyte undo across restarts grows the Library without bound; stroke replay scales poorly and requires keeping source frames.
- **Custom manifest/logs or per-tile files**: hand-rolled crash safety is error-prone, and per-tile files complicate atomic commits while 16 KB SQLite blobs match or beat separate files.
- **4 KB or 8 KB pages**: 16 KB pages shorten overflow chains and commit 15–20% faster on a fully painted 45 MP render at similar size.
- **Attached or temp-folder undo spill**: attaching blocks undo behind layer commits; a system temp file sits off the Library volume.
- **WAL everywhere**: WAL relies on shared memory (`-shm`) that network filesystems do not guarantee.

## Consequences

- Painting needs no GPU work on standard stacks and only sub-rectangle renders on RAW stacks.
- Restarting clears undo while keeping painted pixels; Reset restores the original result.
- SQLite compiles from source into every app alongside other native libraries (ADR-134).
- On Apple platforms, `F_FULLFSYNC` adds milliseconds per commit on the store thread; network shares add round trips and rely on the Library lock (ADR-140).
- On iOS, the Library lives in Application Support with default protection (not an App Group container), and backgrounding commits and closes Retouch's file within background time.

## Code

- `crates/deptheos_app/src/paint/tile.rs`
- `crates/deptheos_app/src/paint/doc.rs`
- `crates/deptheos_app/src/paint/display.rs`
- `crates/deptheos_app/src/paint/undo.rs`
- `crates/deptheos_app/src/paint/source.rs`
- `crates/deptheos_app/src/paint/worker.rs`
- `crates/deptheos_app/src/paint/session.rs`
- `crates/deptheos_app/src/paint/machine.rs`
- `crates/deptheos_app/src/paint/store.rs`
- `crates/deptheos_app/src/paint/log.rs`
- `crates/deptheos_app/src/engine/memory.rs`
- `crates/deptheos_app/src/library/history.rs`
- `crates/deptheos_app/src/fsutil.rs`
- `crates/deptheos_ffi/src/paint.rs`
- `crates/deptheos_gpui/src/paint.rs`
- `ios/DeptheosMobile/Model/PaintModel.swift`
- `ios/DeptheosMobile/Model/AppModel+Retouch.swift`
- `android/app/src/main/kotlin/com/deptheos/app/model/PaintModel.kt`
- `android/app/src/main/kotlin/com/deptheos/app/model/AppModelRetouch.kt`
