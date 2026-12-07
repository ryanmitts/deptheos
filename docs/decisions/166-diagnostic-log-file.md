# ADR-166: Every front end logs through tracing; the desktop and phone apps also keep a file per launch that users send with bug reports

## Status

Accepted.

## Context

Deptheos runs across macOS, Windows, Linux, iOS and Android on a wide variety of GPUs and drivers. When a user hits a bug, logs written only to `stderr`, `os.Logger` or logcat are not available to attach to a bug report. At the same time, Deptheos makes no background telemetry or crash-reporting network requests.

## Decision

`deptheos_logs::install` (`crates/deptheos_logs/src/lib.rs`) initializes `tracing` for the desktop and phone apps, writing to both `stderr` and a per-launch log file in the platform's log directory (`~/Library/Logs/Deptheos`, `%LOCALAPPDATA%\Deptheos\logs`, `$XDG_STATE_HOME/Deptheos`, `Library/Caches/Logs` on iOS, and the cache's `Logs` on Android), rolled over at 10 MiB and pruned to the newest 10 files. The CLI initializes `tracing` on `stderr` only, controlled by `--quiet`, `--verbose`, and `RUST_LOG`. The file, the bundle and the crash handling are their own crate, which the two apps depend on and `deptheos_app` and the CLI don't, so the CLI builds without the zip and backtrace crates.

- **Header and panic hook:** Each launch log opens with a header recording the app version, build, OS, hardware model, CPU count, RAM, and locale, followed by the GPU adapter and driver logged by `GpuContext`. A panic hook writes the panic message and backtrace into the log file, with each frame's address in the app's loaded images and their load addresses (`crates/deptheos_logs/src/images.rs`), since release builds keep their line tables only in the dSYMs and PDBs archived per release, before delegating to the default hook so the OS crash reporter still runs.
- **Default level `info`, session-only Verbose Logging:** `info` and above are written by default. Enabling Verbose Logging turns on `debug` for Deptheos crates (which logs all lifecycle enum transitions; ADR-143) for the current session only, resetting on quit so verbose logging is never left on accidentally.
- **No notice at the next launch:** No app records whether the last launch quit cleanly or prompts about it on the next launch. A crash leaves the log's panic, the OS crash report and, on Windows, the minidump, all of which Save Diagnostics… gathers; Help ▸ Report a Problem… on the desktop opens the bug form (`.github/ISSUE_TEMPLATE/bug.yml`). GPU device loss stays a fault notice.
- **Crashes on purpose:** `crates/deptheos_logs/src/on_purpose.rs` triggers each kind of crash the logging captures (a panic on the UI thread or a thread of its own, `abort()`, a bad access) so each path can be verified by hand: on the desktop when launched with `DEPTHEOS_CRASH` set (`just crash <kind>`), on iOS from Settings ▸ Diagnostics ▸ Crash on Purpose in Debug and TestFlight builds, and on Android from the same place in debug builds.
- **User-initiated diagnostic bundle:** Save Diagnostics… on the desktop (which also includes Deptheos's crash reports from the last 30 days: on macOS its `.ips` reports, on Windows the three newest minidumps of at most 256 MB in `%LOCALAPPDATA%\Deptheos\crashes`, written by an unhandled-exception filter calling `MiniDumpWriteDump` from a dedicated thread and passing the exception on) and Send Diagnostics… on the phones bundle the logs into a `.zip` file that the user can inspect. On the desktop it is emailed to the support address, never attached to a public issue, since crash reports reveal machine details; fault notices and the bug form say so.
- **Privacy rules:** The home folder is rewritten to `~` in log files and bundles however it is spelled, a Linux card mount drops the account name, and crash report machine ids are blanked while the build UUIDs needed for symbolication remain (`crates/deptheos_logs/src/redact.rs`). Paths and file names are logged at `info` so a log sent without Verbose Logging still shows what was read. On iOS a Swift string reaches the file only when marked `privacy: .public`; on Android a Kotlin segment marked `private(…)` is written `<private>` in the file and in full only to logcat. Photo metadata (GPS coordinates, camera and lens serial numbers, owner names) is never logged at any level.

## Alternatives considered

### Automatic crash-reporting or telemetry services

Deptheos sends no telemetry or background crash reports; users choose when to export and share a diagnostic zip.

### Windows Error Reporting's LocalDumps for the minidumps

It would write dumps without custom code, but Windows reads that setting only from `HKEY_LOCAL_MACHINE`, which the per-user installer cannot write.

## Consequences

- All `info`, `warn`, and `error` log lines appear in user diagnostic bundles and must be informative and free of personal metadata; lifecycle transitions are logged at `debug`.

## Code

- `crates/deptheos_logs/src/lib.rs`, `crates/deptheos_logs/src/bundle.rs`, `crates/deptheos_logs/src/redact.rs`, `crates/deptheos_logs/src/images.rs`.
- `crates/deptheos_logs/src/dumps.rs`, `crates/deptheos_logs/src/on_purpose.rs`, `.github/ISSUE_TEMPLATE/bug.yml`.
- `crates/deptheos_cli/src/main.rs`, `crates/deptheos_gpui/src/app/diagnostics.rs`.
- `ios/DeptheosMobile/Model/AppLog.swift`.
- `android/app/src/main/kotlin/com/deptheos/app/engine/AppLog.kt`, `android/app/src/main/kotlin/com/deptheos/app/settings/DiagnosticsPage.kt`.
