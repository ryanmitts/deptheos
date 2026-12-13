# ADR-173: Android is Kotlin and Compose over the UniFFI bridge: one model on the main thread, the engine's calls as suspend functions, frames through the Storage Access Framework

## Status

Accepted.

## Context

The iOS app is a SwiftUI shell over `crates/deptheos_ffi` (ADR-101). Android phones with a Vulkan GPU run the same engine (ADR-100), so the Android app is a native shell over the same bridge obeying the shared rules: one owner per lifecycle, results applied only while current, the engine owning blocking work (ADR-143), and frames kept as a root and relative path (ADR-145).

Android differs from iOS where those rules meet the platform: activities are recreated on rotation, folding and theme changes; Kotlin coroutine cancellation drops a UniFFI Rust future without canceling the underlying work; external storage is exposed only through content URIs rather than file paths; and the OS kills background processes unless held by a foreground service.

## Decision

### Toolkit and build

- **Kotlin and Jetpack Compose** in one Gradle module (`android/app`), `minSdk` 33 (Android 13) and `arm64-v8a` only (Photo Picker, HEIC decoding, per-app media access, `SystemCleaner`).
- **UniFFI Kotlin bindings over JNA** (`crates/deptheos_ffi/uniffi.toml`), with `libdeptheos_ffi.so` linking the NDK's static `libc++` so no shared C++ runtime ships.
- **Gradle builds the engine directly:** `preDebugBuild` runs `android/build-engine.sh` with `PROFILE=dev`, and `preReleaseBuild` and `preCheckBuild` run it with `PROFILE=release`, updating `jniLibs` and `kotlin/uniffi` only when changed (`-Pdeptheos.engine=skip` skips it).
- **Material 3 dynamic colors** for chrome, with the stack's workspace dark locally and its controls over the photo from the shared kit (ADR-160, ADR-178).
- **All Frames opens the Frames page**, in a window without room for the side bar (ADR-178): `Panel.Sources` pushes a page in from the trailing edge in place of the bar and tray, its top app bar holding Back, the Frames | Renders segmented buttons and the frames' Add and More. The list fills the page, and a frame or render tapped goes back to the workspace showing it. Held sideways the page is a full-height column beside the photo, with no tabs. Back and the system Back (predictive, the page following the swipe) return to the workspace as it was left; Render Info and the Add Frames page push inside the page, and Export, the camera and dialogs present over the workspace as usual.

### State and threads

- **One process-wide `AppModel` owned by `Application`** (`DeptheosApp`), so recreated activities attach to the same engine, stack and loads. No Jetpack `ViewModel` or Navigation library.
- **Sealed interfaces per lifecycle** mutated only through `set…` methods and logged at debug, with viewer loads guarded by `LatestLoad` (ADR-143).
- **Suspend functions with explicit cancellation.** Engine calls run as UniFFI suspend functions from the main thread while executing on engine threads. Because coroutine cancellation only drops the Rust future, `Request.ask` cancels the engine's `Request` handle on cancel. Library writes run under `NonCancellable`; observers deliver through conflated `Channel`s on the main thread.
- **App-side blocking work uses `Blocking`**, two small pools with 8 MiB stacks. `script/check-phone-rules.sh android` runs before every build to forbid `GlobalScope`, `Dispatchers.IO`/`Default`, `runBlocking`, sleeps and ad-hoc threads outside `Blocking` and camera peaking.

### Storage and frames

- **App-private Library and logs:** Library and `library.lock` live in `filesDir` (ADR-140); logs live in cache `Logs` (ADR-166).
- **SAF mirrors.** Persisted document tree URIs act as root bookmarks (ADR-145). `Bookmarks.kt` mirrors open trees under `app_Folders` (outside `filesDir`) as an empty stub file per frame (up to 16 open), cleared on launch and rebuilt on demand. The engine lists the stubs, and every read of a frame's bytes, size or dates opens a document descriptor via `FrameFiles.kt` (ADR-174).
- **In-place vs copied frames.** External storage provider folders read in place; cloud providers, single files, Photo Picker selections and `SEND`/`VIEW` intents copy atomically into Imports. Settings ▸ Storage ▸ Folders lists and revokes grants.
- **Exports stage in cache `Exports`**, then write to MediaStore (`Pictures/Deptheos`), a picked document or the share sheet via `FileProvider`, with state on `AppModel`.

### Background work, memory and backup

- **Foreground service (`ContinuedWorkService`)** holds the process during stacks, batches and exports while `AppModel` owns the work. It uses `mediaProcessing` on Android 15+ (falling back to `dataSync`), `dataSync` on Android 14, and no type on Android 13, stopping cleanly on `onTimeout`. Notification permission is asked once per launch; refusal still runs the work.
- **Memory pressure** (`MemoryPressure.kt`) sheds the engine first, then trims off-screen thumbnails and hidden viewer pictures (ADR-164).
- **Backup and transfer** (`data_extraction_rules.xml`): cloud backup keeps only `datastore/` preferences; `device-transfer` includes `datastore/`, `Library/` and `Captures/`, excluding `Library/Deleted/` (ADR-170) and `Library/library.lock`. Imports, `app_Folders` and cache are excluded everywhere.

### Adjust, camera and checks

- **Adjust** follows ADR-153, ADR-139 and ADR-171: `RenderMode.Adjusting` as a tab of the stack's workspace (ADR-178), window crop in `TiledPicture`, each picture placed by the angle it was drawn at (`PaneLayout`), the crop tool's angle in a slider's row (`AdjustControl`) or turned by one finger outside the crop while two pan and zoom, Back closing the crop tool with the reframe it opened on put back, single-copy preview, the clipping overlay by a tap on the histogram's lights (ADR-177), a slider's value typed in a dialog with the text keyboard (number keyboards may have no minus) while the workspace's shape ignores the keyboard so the photo keeps its size, and `ProcessLifecycleOwner` plus thermal status for away/hot.
- **Camera2 and GLES focus peaking.** Take Burst uses Camera2 so brackets can step `LENS_FOCUS_DISTANCE` per settled shot (unavailable in CameraX) alongside sweeps and `DngCreator` RAW (ADR-162). Focus peaking runs in GLES compute shaders on a dedicated `camera-peaking` thread for per-frame mean/variance reductions. Bursts save to `Captures/` and the preview texture lives on `AppModel`.
- **Tests and notices.** `preReleaseBuild` verifies `licenses/android-libraries.txt` matches the release classpath.

## Alternatives considered

### A cross-platform UI shared with iOS

Shared logic already lives in the Rust engine (ADR-144). Keeping SwiftUI on iOS and Compose on Android lets each app follow native controls, sheets and gestures without maintaining a cross-platform UI layer.

### Jetpack ViewModel and Navigation

A `ViewModel` is scoped to one activity, so multi-window or share-intent launches would create a second model over one engine. A process-owned `AppModel` preserves the single-owner rule (ADR-143).

### Hand-written JNI instead of JNA

Faster per call, but adds a second binding layer to maintain beside UniFFI. Hot per-frame calls can move to a small JNI shim if profiling warrants it.

### Copying every frame into app storage

Simpler, but doubles storage use for large brackets and gives up in-place reading from SD cards (ADR-145).

## Consequences

- Android and iOS share engine rules while keeping platform-specific UI, SAF file access and decoding (`AndroidFrameDecoder`).
- Rust changes rebuild the native library and bindings on the next Gradle build.
- Content URIs never reach the engine; every frame is addressed as a path and opened through the platform hook (ADR-174).

## Code

- `android/app/build.gradle.kts`, `android/build-engine.sh`, `script/check-phone-rules.sh`, `crates/deptheos_ffi/uniffi.toml`.
- `android/app/src/main/kotlin/com/deptheos/app/DeptheosApp.kt`, `android/app/src/main/kotlin/com/deptheos/app/MainActivity.kt`.
- `android/app/src/main/kotlin/com/deptheos/app/model/AppModel.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/Panel.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/LatestLoad.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/AppModelOpening.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/Running.kt`.
- `android/app/src/main/kotlin/com/deptheos/app/ui/workspace/Workspace.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/workspace/WorkspaceBar.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/workspace/StackPanel.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/AppModelWorkspace.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/Sources.kt`.
- `android/app/src/main/kotlin/com/deptheos/app/model/LibraryModel.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/HistoryModel.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/AppModelDeleted.kt`.
- `android/app/src/main/kotlin/com/deptheos/app/engine/Requests.kt`, `android/app/src/main/kotlin/com/deptheos/app/engine/Blocking.kt`, `android/app/src/main/kotlin/com/deptheos/app/engine/AppLog.kt`, `android/app/src/main/kotlin/com/deptheos/app/engine/FrameFiles.kt`.
- `android/app/src/main/kotlin/com/deptheos/app/model/ContinuedWork.kt`, `android/app/src/main/kotlin/com/deptheos/app/ContinuedWorkService.kt`, `android/app/src/main/kotlin/com/deptheos/app/engine/MemoryPressure.kt`, `android/app/src/main/res/xml/data_extraction_rules.xml`.
- `android/app/src/main/kotlin/com/deptheos/app/camera/CameraController.kt`, `android/app/src/main/kotlin/com/deptheos/app/camera/CameraBurst.kt`, `android/app/src/main/kotlin/com/deptheos/app/camera/FocusPeaking.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/AppModelCamera.kt`.
- `android/app/src/main/kotlin/com/deptheos/app/model/AdjustModel.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/AppModelAdjust.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/adjust/AdjustPanel.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/viewer/TiledPicture.kt`.
- `android/app/src/main/kotlin/com/deptheos/app/model/Bookmarks.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/FileSource.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/AppFiles.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/AppModelAdding.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/AppModelFiles.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/FramesModel.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/AddFrames.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/FramesList.kt`, `android/app/src/main/kotlin/com/deptheos/app/settings/FoldersPage.kt`.
