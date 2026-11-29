# ADR-173: Android is Kotlin and Compose over the UniFFI bridge: one model on the main thread, the engine's calls as suspend functions, frames through the Storage Access Framework

## Status

Accepted.

## Context

The iOS app is a SwiftUI shell over `crates/deptheos_ffi` (ADR-101). Android phones with a Vulkan GPU run the same engine (ADR-100), so an Android app needs a native interface over the same bridge, with the rules both apps keep: one owner per lifecycle, results applied only while current, the engine owning every blocking thread (ADR-143), and frames kept as a root and a relative path (ADR-145).

Android differs from iOS where those rules touch the platform. An activity is torn down and made again on rotation, folding and theme changes; Kotlin coroutines cancel by unwinding, where UniFFI's Kotlin side only drops the Rust future; apps see storage outside their own folder only through content URIs, which the engine, taking paths, can't open; and the system ends a process in the background unless a foreground service holds it.

## Decision

### The toolkit and the build

- **Kotlin and Jetpack Compose**, one Gradle module in `android/app`, minSdk 33 (Android 13), arm64-v8a only. API 33 gives the system Photo Picker, HEIC decoding, per-app media access and `SystemCleaner` for the bindings.
- **The bridge is UniFFI's Kotlin generator over JNA**, from the same proc-macros as Swift (`crates/deptheos_ffi/uniffi.toml`). `libdeptheos_ffi.so` links the NDK's static libc++, so it ships no shared C++ runtime. The APK carries four native libraries: the engine's from `jniLibs`, JNA's `libjnidispatch.so`, and two that AndroidX brings, `libandroidx.graphics.path.so` (Compose's graphics) and `libdatastore_shared_counter.so` (DataStore).
- **Gradle builds the engine first**: the app's `preBuild` runs `just android-engine` (`android/build-engine.sh`), which writes the library into `jniLibs` and the bindings into `kotlin/uniffi`, replacing them only when they changed. `-Pdeptheos.engine=skip` builds the app alone.
- **Material 3 in the system's colors** for the chrome; Stacking is dark in its own views, as on iOS (ADR-163).

### State: one model, on the main thread

- **One `AppModel` per process**, made by the `Application` (`DeptheosApp`) and started there, so an activity made again finds the engine, a stack running and every load where they were. No Jetpack `ViewModel` and no Navigation library: their scopes are an activity's, and the screens are few.
- **Each lifecycle is one sealed interface** (`EngineState`, `Screen`, `Presented`, `Panel`, `Running`, `SampleCopy`, `Opening`, `DeleteUndo`, the photo's `Latest`), held in Compose state the model alone writes, through one `set…` method each that logs the transition at debug. Data that belongs to one state lives in its variant. These are iOS's `EngineState`, `AppScreen`, `Panel`, `Running` and `Opening` (ADR-163) under the same names where they mean the same.
- **A load applies only while current.** Every viewer load goes through a `LatestLoad`, as iOS's: the state holds the request in flight (`Latest.Loading`, by its ticket); the load checks as it starts and as it lands that the state still awaits that ticket before changing anything, and an overtaken render load is canceled.

### Threads

- **Every engine call is the bridge's suspend function**, called from the main thread's scope; the engine hands the work to its own threads at once and the coroutine resumes on the main thread. Nothing in the app blocks the main thread.
- **Cancel is explicit**, as on iOS: UniFFI's Kotlin side frees the Rust future when a coroutine is canceled, which drops the wait but not the work. `Request.ask` (`engine/Requests.kt`) wraps each call and cancels its `Request` when the coroutine is canceled, so a load left behind, a composable leaving or the model canceling a job stops the engine's work.
- **A Library write is never canceled.** Writes run under `NonCancellable` and take no `Request`; a stack's run is `Request.lasting`.
- **Observers deliver through one conflated `Channel` each**, read on the main thread (`StackNews`): progress and the live map keep the newest only, and the run's end is its call's return.
- **The app's own blocking work goes through `Blocking`** (`engine/Blocking.kt`): two small pools, interactive and background, of threads with the engine's 8 MiB stack. No `GlobalScope`, no `Dispatchers.IO` and no thread of the app's own outside it, but the camera's focus peaking (below), whose GL context can't move between threads.

### Storage

- **The Library, Imports and the log are in the app's own storage**: the Library under `filesDir`, the log file under the cache's `Logs` (ADR-166). The engine takes `library.lock` there as on every platform (ADR-140).
- **Frames outside the app come through the Storage Access Framework.** A folder is opened as a document tree whose permission is persisted; its tree URI is the root's bookmark, the app's own opaque bytes (ADR-145).
  - **The engine reads a folder in place through a mirror** (`model/Bookmarks.kt`): a folder under the app's `app_Folders` directory, named for the tree, holding a symbolic link per frame to the `/proc/self/fd` path of a file descriptor the app holds open. The mirror's path is the root the engine keeps, and it is the same at every launch, so a bookmark resolves back to it (`find_again`). It sits outside `filesDir`, so the engine keeps the root's bookmark rather than taking it for the app's own storage. Links left from the last run are cleared before the engine starts, and a mirror is built again when a stack's frames are read; at most 16 are open at once.
  - **A link is listed and sized by its path but read through its document** (ADR-174): shared storage refuses the link opened again by path, so every read of a frame, the engine's and the app's own, opens a descriptor of its document (`engine/FrameFiles.kt`). The app asks for no media access.
  - **In place only from the device's own storage and a removable card or drive**, the external storage provider's authority, the volume telling the device from the card (`model/FileSource.kt`), as iOS reads a folder in place (ADR-145). A folder from any other provider (a cloud drive), a single file picked, and a folder whose first frame can't be read through its document are copied into Imports, each copy written as a `.part` folder and renamed when whole.
  - **Settings ▸ Storage ▸ Folders** lists the folders granted and the stacks using them; Forget Folder gives the grant back, and those stacks' frames show as missing until the folder is located again.
- **Images shared to Deptheos or opened with it** (`SEND`, `SEND_MULTIPLE` and `VIEW` for `image/*`) are copied into Imports and become a new stack, as the Photo Picker's are.
- **Photos come through the Photo Picker** and are copied in, as iOS copies from the Photos library.
- **An export is written into the cache's `Exports`, then handed on**: into MediaStore's Pictures/Deptheos (pending while copied, no permission asked), into a document the system's picker creates, or to the share sheet through the app's FileProvider. The Export sheet's state is the model's (`model/AppModelExport.kt`), so a write outlasts its activity; a file shared stays until the next launch empties `Exports`, since its target may read it after the share sheet returns.

### Work that outlasts the screen, memory and backup

- **A stack, a batch or an export keeps the process alive through a foreground service** (`ContinuedWorkService`), started and ended by `ContinuedWork` (`model/ContinuedWork.kt`) as the model's state says long work runs (`AppModel.longWork`). The model stays the owner of the work: the service holds none, its ongoing notification shows the work's title, progress line and bar, and its Cancel stops the work as Cancel in the app does. Its type is `mediaProcessing` on Android 15 and later, the type for long work on media the person started; `dataSync` (its "local file processing") on Android 14, which has no `mediaProcessing`; none on Android 13. A system that strips `mediaProcessing` hands it on as no type and refuses the start; the service then asks for `dataSync`. `shortService` ends after about 3 minutes, too short for a large stack, and `specialUse` is for work no type covers. Both types allow 6 hours in 24 on Android 15 and later; when the system ends the service (`onTimeout`), the work stops with the sentence iOS shows when its background time runs out, in Android's name, and the service stops at once, as the system asks. A start the system refuses leaves the work running without the service.
- **Notifications are asked for at the first long work of a launch**, as the system's question, never again in that launch; refused, the work runs the same with no notification shown.
- **Memory pressure** (`engine/MemoryPressure.kt`) sheds the engine first (`shedMemory`), then the app, as iOS's (ADR-164): the window hidden or memory getting short trims the Library's thumbnails to those in view; memory short or the process in the system's background list, or any shed while a stack runs, also lets go of the viewer's pictures while the Library is over them, made again when Stacking shows.
- **Backup takes the preferences, and a transfer to a new phone the Library too** (`res/xml/data_extraction_rules.xml`): the cloud backup's quota is far under a Library's size, and going over it stops the whole backup. Left out everywhere: Imports (copies of frames that are in Photos or Files too, as on iOS), the folders' mirrors (links to one launch's descriptors), the cache and Recently Deleted (as on iOS, ADR-170). With minSdk 33 the older `fullBackupContent` rules, read only before Android 12, are left out.

### Adjust

- **Adjust is a mode over Stacking, as on iOS (ADR-171)**: `RenderMode.Adjusting` holds what it shows (`AdjustOpen`), changed only by `AdjustModel` through `AppModel.whileAdjusting`, and the session (ADR-153) decides every rule. Its screen takes Stacking's place, the deck under the photo in a window taller than wide and in a column beside it otherwise; system Back is Done.
- **The crop is a window of the picture**: `TiledPicture` fits and zooms only the window, the rest clipped, in the viewer and in Adjust, wherever the view's pane is the result.
- **A preview reaches a bitmap in one copy** (ADR-139). A settled picture becomes the photo's, its result kept and its zoom too.
- **The background and the heat**: the process going to the background is Adjust's away and coming back its back (`ProcessLifecycleOwner`); a thermal status of severe or worse is the session's hot.

### The camera

- **Take Burst is on Camera2** (`camera/`, `model/AppModelCamera.kt`), as iOS's bursts (ADR-162): a bracket steps `LENS_FOCUS_DISTANCE` from closest focus out, one photo per settled step, which CameraX doesn't expose; a sweep holds focus while the shutter is held. Exposure and white balance lock for a burst. JPEG, HEIC and RAW (DNG through `DngCreator`) where the camera offers them.
- **Focus peaking runs on GLES compute shaders** on one thread of its own, `camera-peaking` (`camera/FocusPeaking.kt`): iOS's thresholds need each frame's mean and variance, which a runtime shader can't reduce to. Camera2's own callbacks run on the main thread, and frames are written through `Blocking`.
- **A burst's photos go into the app's Captures**, not Imports: they are the frames' only copy. Storage counts them and sweeps those no stack uses, as it does Imports, since nothing else on Android reaches that folder. A burst that finishes while the app is busy, or whose frames can't be read, is kept, as on iOS (ADR-162), and with no Files to add it from, the camera asks: Stack It, offered once the app isn't busy, or Discard. The camera's preview feeds a texture the model owns, so a burst outlasts its activity.

### Tests and checks

- **The end-to-end test drives the app as iOS's does** (`script/e2e-android.sh`, `EndToEndTest`): Stack, the case's adjustments and reframe, each export, a stroke in Retouch, then `e2e-check` checks the exports against Android's own references. The run is handed over by the test's runner (`E2ERunner`) before the app starts, in place of iOS's launch environment, since the engine starts with the process, before any activity's intent. Its hooks are debug-only (`model/E2E.kt`); one sets the case's sliders and reframe as Adjust opens. A case whose frames need more memory than the phone gives the app stacks an `android_set` of smaller ones (`e2e.toml`).
- **A run keeps a Library and preferences of its own**, emptied as it starts, so the test needs no fresh install and never touches the phone's Library. The frames reach the app through `run-as` into its cache: a folder adb makes on shared storage is the shell's, which the app can't read.
- **`script/check-phone-rules.sh android` runs before every build**, the same rules as iOS's half: no `GlobalScope`, `Dispatchers.IO` or `Dispatchers.Default` outside `Blocking`, no `runBlocking` or sleep, and no thread or timer of the app's own but its pools and the camera's peaking.
- **A release build checks its libraries are in the notices**: `licenses/android-libraries.txt` must list every library the release ships (`script/android-licenses.sh` writes it), and `script/notices.sh` puts them, the NDK's static libc++ and JNA in the notices' Part 3.

## Alternatives considered

### A cross-platform UI shared with iOS

One UI toolkit for both phones would mean leaving SwiftUI on iOS, or Kotlin Multiplatform's Compose on iOS. Each app follows its platform's controls, sheets and gestures, and the shared logic is already in the engine (ADR-144), so the shells stay native.

### Jetpack ViewModel and Navigation

A `ViewModel` survives configuration changes but belongs to one activity, so a second window or a launch from a share would make a second model over one engine. A model owned by the process is the one owner ADR-143 asks for, and the app's screens switch through `Screen` rather than a back stack.

### JNI by hand in place of JNA

Faster per call, but a second binding to keep beside the generated one. Calls that cross per frame (paint tiles, Adjust's previews) can move to a small JNI shim if a profile shows JNA's cost.

### Reading every frame by copying it in

Simpler, but it doubles the space a large bracket takes and loses reading in place from an SD card, which ADR-145 keeps on iOS.

## Consequences

- Android and iOS share every rule the engine holds; each app's code is its platform's UI, file access and decoding (`AndroidFrameDecoder`).
- A Rust change rebuilds the library and the bindings in the next Gradle build; `just android-engine` does it alone.
- The app holds one engine per process; a second activity shows the same model.
- A content URI never reaches the engine: every frame it reads is a path.

## Code

- `android/app/build.gradle.kts`, `android/build-engine.sh`, `script/check-phone-rules.sh`, `crates/deptheos_ffi/uniffi.toml`.
- Tests: `script/e2e-android.sh`, `android/app/src/androidTest/kotlin/com/deptheos/app/EndToEndTest.kt`, `android/app/src/androidTest/kotlin/com/deptheos/app/E2ERunner.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/E2E.kt`.
- `android/app/src/main/kotlin/com/deptheos/app/DeptheosApp.kt`, `android/app/src/main/kotlin/com/deptheos/app/MainActivity.kt`.
- `android/app/src/main/kotlin/com/deptheos/app/model/AppModel.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/Panel.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/LatestLoad.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/AppModelOpening.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/Running.kt`.
- `android/app/src/main/kotlin/com/deptheos/app/model/LibraryModel.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/HistoryModel.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/AppModelDeleted.kt`.
- `android/app/src/main/kotlin/com/deptheos/app/engine/Requests.kt`, `android/app/src/main/kotlin/com/deptheos/app/engine/Blocking.kt`, `android/app/src/main/kotlin/com/deptheos/app/engine/AppLog.kt`.
- Work that outlasts the screen, memory and backup: `android/app/src/main/kotlin/com/deptheos/app/model/ContinuedWork.kt`, `android/app/src/main/kotlin/com/deptheos/app/ContinuedWorkService.kt`, `android/app/src/main/kotlin/com/deptheos/app/engine/MemoryPressure.kt`, `android/app/src/main/res/xml/data_extraction_rules.xml`.
- Camera: `android/app/src/main/kotlin/com/deptheos/app/camera/CameraController.kt`, `android/app/src/main/kotlin/com/deptheos/app/camera/CameraBurst.kt`, `android/app/src/main/kotlin/com/deptheos/app/camera/FocusPeaking.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/AppModelCamera.kt`.
- Adjust: `android/app/src/main/kotlin/com/deptheos/app/model/AdjustModel.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/AppModelAdjust.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/adjust/AdjustScreen.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/viewer/TiledPicture.kt`.
- Frames: `android/app/src/main/kotlin/com/deptheos/app/model/Bookmarks.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/FileSource.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/AppFiles.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/AppModelAdding.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/AppModelFiles.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/FramesModel.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/AddFrames.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/FramesList.kt`, `android/app/src/main/kotlin/com/deptheos/app/settings/FoldersPage.kt`.
