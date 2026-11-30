# ADR-141: One persistence layer: the Library's one format checked as it opens, atomic replacing writes, damaged files set aside or replaced, fixtures for every format

## Status

Accepted.

## Context

Deptheos persists render manifests (`render.json`), render adjustments (`adjustments.json`, ADR-152), the working version on screen (`list.json`), per-stack files (`Stacks/<id>.json`), failed batch stacks (`Failed/<id>.json`), frame roots (`sources.json`, ADR-145), retouching (`paint.sqlite`, ADR-148) and preferences. Ad hoc error handling per file loses or corrupts user data:

- Treating an unreadable `list.json` as empty overwrites it on the next edit.
- Treating a transient I/O error (unmounted drive, undownloaded cloud file) as damaged paint sets retouching aside and loses it.
- An older build that sets aside or overwrites a newer build's files destroys state after a downgrade or on a shared Library; reading only part of a newer Library leaves a mixed state behind.

## Decision

`crates/deptheos_app/src/fsutil.rs` is the single persistence layer for all Library files.

- **One Library format, checked on open.** The Library's format is the schema version of `sources.json`, checked once as the Library opens. Any format change to any Library file bumps it (alongside the individual file's schema if its reader changes). Upgrades are one-way: the first build of a new format migrates every file and then writes the new schema, and every later build opens any earlier Library.
- **Newer Libraries are refused whole and untouched.** If `sources.json` carries a newer schema, opening fails immediately after taking `library.lock` and before creating folders or writing `library-owner.json`. Every build stamps its app version into `sources.json` on open so the refusal can name which version last used the Library.
- **Per-file schemas and tolerant readers.** Each Library file carries its own schema version (`user_version` in SQLite for paint, ADR-148) and is read and edited through the shared `Versioned` helpers. Readers ignore unknown fields. Once a Library passes the format check, any file inside it with an unexpected schema is treated as damaged rather than preserved per file.
- **Atomic replacing writes.** Every write goes through `deptheos_core::io::write_replacing`: write to a sibling temporary file, sync (`F_FULLFSYNC` on Apple platforms, falling back to `fsync` where filesystems like smbfs, exFAT or NFS refuse it; any other error fails the write), replace atomically (`ReplaceFileW` on Windows with retries for antivirus and indexer locks, preserving permissions, symlinks and extended attributes), and sync the parent directory. Render folders are assembled under `<id>.partial` and renamed into place (ADR-140).
- **Damaged files.** A damaged render or failed stack is skipped and left untouched. A damaged `list.json` is logged and replaced on the next write because the on-screen working version can be rebuilt from renders. Damaged stack files, paint, adjustments and preferences are set aside beside themselves as `<stem>.unreadable-<id>.<ext>` before a replacement is written so user data is not silently discarded; Delete Library finds renders, failed stacks and stack files by their ids, so it deletes those it can't read too, with the set-aside files; its question counts them. Files that aren't the Library's stay.
- **Unreadable is never treated as damaged or absent.** Paint is set aside only when structurally damaged; a transient I/O error leaves `paint.sqlite` untouched and reports it as unreachable. Unreadable paint or adjustments are never treated as empty: exports fail rather than silently dropping retouching or adjustments, and viewers warn when showing a render without them (ADR-148, ADR-152).
- **Backup copy for `sources.json`.** Every write to `sources.json` also writes `sources.previous.json`. If `sources.json` is damaged, it is set aside and the Library recovers from the previous copy, skipping any render whose root is absent from that copy; if neither file reads, opening fails.
- **Checked-in format fixtures.** `crates/deptheos_app/tests/fixtures/` holds fixtures for each file schema, whole Libraries from earlier formats (which must open and upgrade cleanly), a newer-format Library (which must be refused untouched), and damaged or unknown-value Libraries. Integration tests read them through the real readers so an unmigrated format change fails immediately.
- **Preferences have no schema number.** Desktop `preferences.json` fields all carry defaults, unknown keys are ignored, and unparseable files are set aside. Stored enum keys, iOS `@AppStorage` values and Android DataStore keys stay fixed when their UI labels change (ADR-150).

## Alternatives considered

### Ad hoc readers that set newer files aside

Moving a newer build's files to `.unreadable-*` hid them from the newer build when it opened the Library again.

### Leaving newer files in place one by one

Each file type would need its own downgrade rule, and the older build would still write files it understood beside newer ones it skipped, leaving a mixed Library. Checking one Library version on open keeps an older build from touching anything.

## Consequences

- `render.json` serializes through dedicated mirror types rather than the engine's internal structs, so refactors cannot accidentally change the on-disk format. Leaf enums use explicit serde spellings shared across every file.
- Changing any stored field's name, presence or meaning requires bumping its schema and `SOURCES_SCHEMA`, adding an upgrade path in `fsutil.rs`, and adding a fixture.
- Renaming a key in desktop `preferences.json`, iOS `@AppStorage` or Android DataStore resets that preference for existing users (ADR-150).

## Code

- `crates/deptheos_app/src/fsutil.rs`
- `crates/deptheos_app/src/library/render_file.rs`
- `crates/deptheos_app/src/library/adjustments.rs`
- `crates/deptheos_app/src/library/stacks.rs`
- `crates/deptheos_app/src/paint/store.rs`
- `crates/deptheos_app/src/frames/sources/mod.rs`
- `crates/deptheos_core/src/io/replace.rs`
- `crates/deptheos_app/tests/integration/formats.rs`
- `crates/deptheos_app/tests/fixtures/`
- `android/app/src/main/kotlin/com/deptheos/app/settings/AppPreferences.kt`
