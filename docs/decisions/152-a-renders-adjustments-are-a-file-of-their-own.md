# ADR-152: A render's adjustments are a file of their own beside it, naming their process version; Library format 3

## Status

Accepted.

## Context

A render's adjustment sliders and reframe (ADR-136, ADR-137) change repeatedly long after the render is saved. Everything else in a render's folder is written once when stacking finishes (ADR-140): `render.json` is read by every Library listing and maps to `CompletedStack` across the engine, so rewriting it on every slider commit would couple Library listings to interactive editing. Paint, the other mutable layer on a render, already uses its own file (`paint.sqlite`, ADR-148).

Slider values only have meaning under the math that interprets them. If a future release changes a tone curve or fixes a slider's sign, rendering older saved values under the new math would silently alter existing photos without the user asking.

## Decision

- **Each render's adjustments and reframe live in `adjustments.json` inside its folder.** The file holds every slider on its own scale (exposure, white balance, contrast, highlights, shadows, whites, blacks, clarity, texture, sharpening with radius, detail, and masking, vibrance, saturation, vignette amount and midpoint) plus the reframe (stored-pixel crop rectangle, flip, and quarter-turn). Serialization goes through dedicated mirror types (ADR-141) so internal engine types can evolve without changing the on-disk format.
- **No file means neutral with no reframe.** Renders created before Library format 3 have no `adjustments.json`, so upgrading a Library requires moving or rewriting no existing renders.
- **Every saved file records its `process` version**, naming the adjustment math under which it renders. A missing or unknown version is treated as damage. Process version rules follow lightcraft's `docs/process-versions.md` (MIT OR Apache-2.0):
  - Version 1 never changes once shipped. Any change in look — including a bug fix that alters how saved values appear, such as a slider's sign — requires a new process version; only non-visual fixes (such as preventing NaNs or crashes) land in place.
  - Adding a process version bumps the Library schema version so older builds refuse the Library rather than misrender it (ADR-141). A release adds at most one version.
  - A new render inheriting a base render's adjustments inherits its process version so its look stays identical; a neutral render takes the latest version. Copy and Paste never overwrite the target's version. Resetting all adjustments moves to the latest version; resetting a single slider keeps the current version.
- **Damaged or unreadable files are never silently treated as neutral.** Reading distinguishes `Damaged` (wrong schema, missing field, unknown version, out-of-bounds crop) from `Unreachable` (I/O error), matching paint's reader (ADR-148). Exporting a render with unreadable adjustments fails rather than producing an unadjusted image. A damaged file remains until the next write, which sets non-schema files aside (ADR-141) and overwrites matching ones.
- **Writes run atomically on the store thread** (ADR-141, ADR-143), once per finished change (drag end, typed value, crop, reset, paste, undo) and never per drag tick. Per-render write sequence numbers skip queued writes overtaken by newer ones. Non-finite numbers are written as slider defaults.
- **The file moves with its render folder**, including to and from Recently Deleted (ADR-140).
- **Library format 3 introduces this file.** Because all version-1 sliders are present from the start, only future slider additions or new process versions require another format bump. Formats 1 and 2 upgrade to 3 on open by updating the version number.

## Alternatives considered

### Fields in `render.json`

`render.json` is read by every listing and written once; rewriting it on every finished drag would risk losing the render manifest on a failed write.

### A table in `paint.sqlite`

Couples a few numeric fields to paint's database lifecycle (hot-journal rollback, undo spill, WAL management) and forces unretouched renders to create a SQLite database.

### Unversioned values rendered under the latest math

Simpler, but any curve or formula change silently alters every existing render with no way for the photographer to recover the original look.

## Consequences

- An older build refuses a Library once a format-3 build has opened it (ADR-141).
- Changing adjustment math requires a new process version and Library format bump, making visual breaks expensive by design.

## Code

- `crates/deptheos_app/src/library/adjustments.rs`
- `crates/deptheos_app/src/library/adjustments/rules.rs`
- `crates/deptheos_app/src/library/history.rs`
- `crates/deptheos_app/src/frames/sources/mod.rs`
- `crates/deptheos_app/src/fsutil.rs`
- `crates/deptheos_adjust/src/lib.rs`
- `crates/deptheos_adjust/src/slider.rs`
- `crates/deptheos_app/tests/integration/formats.rs`
