# ADR-150: Preferences all apps offer are defined once in deptheos_app; each front end keeps its own storage

## Status

Accepted.

## Context

Several preferences mean the same across desktop, iOS, and Android: how an export is written (JPEG quality, TIFF compression), how it is named (the file name pattern), and how far Grid search looks (its four search limits and exposure compensation). Defined separately in each app, they would carry separate defaults, ranges, and wording that drift apart, which the terms rules forbid for anything the apps share (ADR-161).

Each front end stores settings in its platform's native store: desktop in one JSON file written on the store thread as it changes (ADR-143), iOS in `UserDefaults`, and Android in DataStore. Existing desktop `preferences.json` files must keep loading unchanged.

## Decision

- **Definitions are shared in `deptheos_app::preferences`.** `ExportPreferences` (`file_name_pattern`, `jpeg_quality`, `sixteen_bit`, `tiff_compression`, `space`) and `AlignmentPreferences` (`grid_horizontal_pct`, `grid_vertical_pct`, `grid_rotation_deg`, `grid_magnification_pct`, `exposure_compensation`) hold the fields and their defaults; `sanitized()` clamps stored values into valid ranges (turning non-numeric values into clamped zero); and `Preference` provides each setting's label, help text, and numeric range from `deptheos_app.ftl` through `Words` (ADR-161). How those preferences reach the engine is shared as well: `AlignmentPreferences::apply` configures Grid search, `ExportPreferences::save_options` configures export, and `export::file_stem` formats output names from the pattern.
- **16-bit output and export color space are remembered sheet choices, not Settings entries.** `sixteen_bit` and `space` (kept as `export_space` for adjusted camera RAW renders) have no `Preference` metadata; each records the last choice made in Export (and in desktop's Batch dialog for bit depth) under its existing key so older stored preferences load unchanged on every platform.
- **The Crop tool's guide is a remembered choice too.** `CropPreferences` holds it (ADR-136), with no `Preference` metadata, under the desktop's `crop_guide` and the phones' `CropGuide`. Each stores `Guide::key`, and an unknown key reads as thirds.
- **Storage stays with each front end.** Desktop flattens the structs into its own `Preferences` (`#[serde(flatten)]`), preserving all `preferences.json` keys and values. The phones store values natively — iOS in `UserDefaults` and Android in DataStore under the same keys — and pass the shared structs across UniFFI (`uniffi::remote`) on every stack and export call, clamping loaded values through `sanitized_preferences` so corrupt or out-of-range values never reach the engine.
- **Platform-specific settings stay outside the shared structs:** theme, GPU selection, DNG Converter setup, read-ahead memory, update checks, and camera profile (which applies only to the desktop-only camera-profile RAW decoder that neither phone ships). Remembered export formats stay per app (the phones remember one per stack kind), and the remembered export folder stays desktop-only. Faster stacking (ADR-116) is in the shared structs though only the phones offer it, so the two phones name and apply it alike; the desktop sets its read-ahead apart. Reverse-order alignment checking is not a preference at all: every app and the CLI always run it when aligning.
- **Preferences never mark a stack edited.** Alignment preferences are recorded with each render's options for reproducibility, but stack comparison ignores them (ADR-142): they are app defaults, not per-stack edits.

## Alternatives considered

### One shared preferences file

Reading one engine-managed file across all apps would put desktop-only GPU, theme, and converter settings into a shared format and bypass each phone platform's native settings storage and backup behavior.

### Duplicate definitions in iOS and Android

Cheapest initially, but guarantees drift across defaults, clamping ranges, and help wording that ADR-161 exists to prevent.

### Move alignment preferences into per-stack settings

Making Grid search limits per-stack would mark every working stack edited whenever a user adjusts a global preference. Preferences are defaults for new work; stack settings are choices for one stack.

## Consequences

- Any preference offered across all apps is added once in `deptheos_app::preferences` with its Fluent message, range, and UniFFI remote record field; desktop-only settings stay in `crates/deptheos_gpui/src/prefs.rs`.
- Desktop's Settings window reads the shared labels and ranges directly.
- Renaming a key in the shared structs resets that preference for existing desktop users, as any stored key rename does (ADR-141).
- The phone bridge's stack and export calls require explicit preferences rather than providing hidden default overloads.

## Code

- `crates/deptheos_app/src/preferences.rs`
- `crates/deptheos_app/src/library/export.rs`
- `crates/deptheos_app/i18n/en-US/deptheos_app.ftl`
- `crates/deptheos_gpui/src/prefs.rs`
- `crates/deptheos_gpui/src/prefs_window.rs`
- `crates/deptheos_ffi/src/preferences.rs`
- `crates/deptheos_ffi/src/engine.rs`
- `ios/DeptheosMobile/Model/AppPreferences.swift`
- `ios/DeptheosMobile/Views/SettingsSheet.swift`
- `android/app/src/main/kotlin/com/deptheos/app/settings/AppPreferences.kt`
- `android/app/src/main/kotlin/com/deptheos/app/settings/PreferencePages.kt`
