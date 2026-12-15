# ADR-101: The front ends are shells over `deptheos_app`: the desktop on GPUI, iOS in SwiftUI and Android in Compose over UniFFI

## Status

Accepted.

## Context

Deptheos has four front ends: the desktop app, the iOS app, the Android app and the command line (ADR-103). When session setup, alignment orchestration, crop, the color model, history grouping, option names and batch state lived in each front end, the copies diverged and caused bugs particular to one platform.

The desktop app needs a native-feeling component set on macOS, Windows and Linux. The mobile apps need native UIs (SwiftUI on iOS and iPadOS, Jetpack Compose on Android) and platform decoders for the formats the engine has no decoder for.

The desktop app rewrites its Library, working list, preferences and window state on disk as they change; two copies running for one user would overwrite each other. macOS enforces one instance per bundle and delivers later opens to it; on Windows and Linux every launch from a shortcut or Open With starts a new process.

## Decision

### One application layer

`crates/deptheos_app` holds everything the front ends share, and each front end is a shell over it:

- **`Engine` (ADR-100):** owns the GPU context, shared pipelines, RAW conversion and its cache, CPU display images, and the threads blocking work runs on (ADR-143). Every stack starts at `Engine::session`: the desktop, iOS, Android, the CLI, sequences and benchmarks.
- **Shared logic:** frames and lists, stacks and history, export and naming, option keys and labels, paint, the viewer's view reducer, preferences, sequences, and user-facing strings (ADR-161).
- **`batch::Machine` (ADR-144):** one pure state machine for batch runs, events in and actions out, with no I/O. The desktop, the CLI's batch and turntable runs, and both phone apps (through `BatchQueue` in `deptheos_ffi`) run the same machine.
- `deptheos_app` carries no UI toolkit types. The CLI depends on `deptheos_app` and (for `bench --profile`) `deptheos_gpu`; `deptheos_ffi` depends on `deptheos_app`, `deptheos_core`, `deptheos_open` and `deptheos_render`.

### The desktop: GPUI and gpui-kit

- The desktop app uses official standalone GPUI (`gpui`) with `gpui-kit` for widgets, lists, menus, notifications and themes. GPUI draws with its native renderer (Metal on macOS, Direct3D on Windows, `wgpu` on Linux); the engine keeps its own headless device (ADR-100). `gpui-kit` enables `runtime_shaders`, so macOS builds need no Xcode Metal toolchain, and its pinned GPUI version bumps together with it.
- Native file dialogs come from `rfd` because GPUI's prompt lacks file-type filters.
- Blocking work runs on the engine's 8 MiB worker threads (ADR-143), never on GPUI's background executor (whose 512 KB GCD stacks on macOS native decoders can overrun).

### iOS and Android over UniFFI

- **iOS (`ios/DeptheosMobile`):** a universal SwiftUI app (floor in ADR-102). `crates/deptheos_ffi` generates Swift bindings via UniFFI proc-macros, packaged as an XCFramework for `ios/DeptheosEngine`.
- **Android (`android/`):** a Kotlin and Jetpack Compose app over the same `deptheos_ffi`, built as a `cdylib` with UniFFI's Kotlin generator (ADR-173).
- **Coarse and `async`:** long calls are `async` (suspend functions in Kotlin), offloading immediately to the engine's threads and awaiting a one-shot channel with no async runtime (ADR-143); quick drawing calls stay synchronous. Cancellable calls take a `Request` handle because UniFFI does not propagate host task cancellation; Library writes take none.
- **Callbacks, decoding and pixel order:** progress and live maps stream through a foreign observer trait; HEIF, and WebP on Android, decode via `FrameDecoder` (ImageIO on iOS, `BitmapFactory` on Android; ADR-132), while JPEG, PNG, TIFF, DNG and RAW stay in the engine unless an iOS stack chooses Apple's decoder (ADR-131). Engine types cross via `#[uniffi::remote]`; display buffers return as 8-bit CPU pixels—BGRA for iOS, RGBA for Android (ADR-100).

### One running desktop app per user

On macOS, AppKit enforces a single instance. On Windows and Linux, the desktop binary claims an OS lock file (`instance.lock`) in its config folder at startup. A later launch hands its command-line paths over loopback TCP as one JSON line authenticated by a `0600` random launch token beside the lock, then exits; the running instance comes to the front and adds those paths through the same channel macOS uses. If the lock or socket fails, the launch fails open and runs alone, guarded by the Library's own lock (ADR-140).

## Alternatives considered

### Per-front-end orchestration

Rejected: copies of session setup diverged in alignment, crop, color handling and DNG Converter sequences.

### A shared run-state struct driven by each shell

Letting shells decide transitions invites state-machine bugs. Keeping transitions in `batch::Machine` makes every one testable without a UI.

### Slint for the desktop

Slint shared the engine's `wgpu` device to draw stacker textures, tying the engine's `wgpu` version to Slint's unstable interop and requiring renderer workarounds. GPUI with `gpui-kit` provides a fuller desktop component set and leaves the engine's `wgpu` version independent.

### Hand-written FFI mirror types

Mirror types drift. Exporting `deptheos_app`'s own types with `#[uniffi::remote]` keeps one definition.

### Platform IPC or refusing a second launch

Named pipes and Unix domain sockets mean two implementations or another crate; loopback TCP is one portable path. Simply refusing a second launch would make Open With silently do nothing while the app is open.

## Consequences

- Fixes in `deptheos_app` apply to all four front ends, and `batch::Machine`'s table tests cover every shell.
- Behavior shared by more than one front end belongs in `deptheos_app`; shells keep presentation and platform work (dialogs, file access, mobile decoding). `batch::Machine` stays free of I/O.
- After a Rust change, `ios/build-xcframework.sh` runs before Xcode builds iOS; `android/app/build.gradle.kts` runs `android/build-engine.sh` directly during Gradle builds.
- The desktop follows Zed's release cadence through snapshot crates, bumping the pinned crates together, and supplements GPUI where needed (such as `applicationShouldTerminate:` on macOS so Dock quits wait for writes in flight).
- Desktop tests run headless through GPUI's harness on the real engine.

## Code

- `Cargo.toml`
- `crates/deptheos_app/src/lib.rs`
- `crates/deptheos_app/src/engine.rs`
- `crates/deptheos_app/src/runs/batch/machine.rs`
- `crates/deptheos_gpui/src/work.rs`
- `crates/deptheos_gpui/src/file_dialog.rs`
- `crates/deptheos_gpui/src/app/quit.rs`
- `crates/deptheos_gpui/src/app/batch_run.rs`
- `crates/deptheos_gpui/src/instance.rs`
- `crates/deptheos_gpui/src/main.rs`
- `crates/deptheos_ffi/Cargo.toml`
- `crates/deptheos_ffi/uniffi.toml`
- `crates/deptheos_ffi/src/request.rs`
- `crates/deptheos_ffi/src/decode.rs`
- `crates/deptheos_ffi/src/result.rs`
- `crates/deptheos_core/src/io/load.rs`
- `ios/build-xcframework.sh`
- `ios/DeptheosEngine/`
- `ios/DeptheosMobile/`
- `android/build-engine.sh`
- `android/app/build.gradle.kts`
