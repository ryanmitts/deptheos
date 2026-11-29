# ADR-151: All apps carry two sample stacks, each copied into a new stack that waits for Stack

## Status

Accepted.

## Context

Someone opening desktop, iOS, or Android for the first time has nothing to stack, and the website's sample downloads are 250 MB and up. An empty Library has to explain what the app does and let a newcomer — or an app store reviewer with ten minutes — exercise stacking immediately without needing a bracket of their own or a network connection.

## Decision

- **Two samples live in the repository once**, each resized to half resolution (4096×2732) as JPEG by `script/sample-stack.swift`, keeping the metadata Render Info shows while stripping camera serial numbers and owner names:
  - **`samples/hornet` (Hornet)**: 66 handheld frames at JPEG quality 70 (64 MB), demonstrating alignment on a handheld burst.
  - **`samples/pcb` (Circuit Board)**: 200 focus-rail frames at JPEG quality 35 (68 MB), demonstrating a deep bracket and stacking speed. Quality 35 avoids visible blocking and matches quality 70 (174 MB) at 100% with slightly less grain, whereas quarter resolution at the same size (55 MB) is visibly softer.
- **All three apps bundle both samples.**
  - Desktop bundles them in `Contents/Resources/samples` on macOS, `share/deptheos/samples` on Linux, and `samples` beside the executable on Windows. A desktop build without bundled samples (such as `cargo install`) falls back to linking to the website.
  - iOS includes `samples/hornet` and `samples/pcb` as folder references in its app bundle.
  - Android includes `samples/` as app assets in `android/app/build.gradle.kts`.
  - Desktop and iOS bundle builds verify that every expected frame is present and no extra files sit beside them via `script/sample-check.sh`.
- **Try a Sample Stack copies frames into user storage, then opens a new stack.** Stacks record frame paths, and bundled paths are not durable: iOS bundle paths change across updates, macOS apps can be translocated or moved, and Android assets live inside the APK. Desktop copies into `Samples/Hornet` or `Samples/Circuit Board` in the Library folder; iOS copies into `Imports/Hornet` or `Imports/Circuit Board` (so Settings' unused-copy cleanup manages them like any import); Android unpacks the selected sample from APK assets into temporary storage, hands that folder to the engine's copy step to copy into `Imports/`, and deletes the unpacked copy afterward.
- **The catalog and copy logic live in the engine** (`deptheos_app::frames::sample`, bridged to the phones via `Engine::copy_sample`). Each app supplies its destination folder: free space is checked first, frames copy atomically into a hidden folder renamed into place once complete, and an intact existing copy is reused rather than duplicated (while a partial or modified folder gets a numbered sibling such as `Hornet 2`). Each attempt opens a new stack rather than adding frames to the current one (ADR-142).
- **Nothing stacks until the user presses Stack.** Opening a sample lands on one out-of-focus source frame so the user sees the before state, chooses a method, and runs the same workflow as with their own photos. The new stack takes its folder's name ("Hornet" or "Circuit Board") until renamed.
- **Entry points and lifecycles**: desktop offers samples from the welcome view and the Help menu; iOS and Android offer them from the empty Library and the Library's add menu. Each front end tracks sample preparation with one lifecycle enum (ADR-143).

## Alternatives considered

### A dozen smaller frames

Every sixth frame at 2400 px weighs 5 MB and produces a passable preview, but it is not a realistic bracket, leaves a sparse focus rail, and lacks detail at 100%. Shipping real brackets costs 132 MB per download and in the repository.

### Fewer Circuit Board frames

Every third frame (67 frames, 58 MB at quality 70) stacks similarly at this size, but keeping all 200 frames at quality 35 weighs roughly the same and preserves the full bracket and 200-tick focus rail.

### The spider stack instead of the hornet

All 46 frames at half size weigh 36 MB, but the hornet produces a crisper 100% result without losing ~15% of the frame to alignment, and its handheld capture matches phone bursts.

### Downloading samples on first use

Keeps app bundles smaller, but requires network access, an always-up host, and download UI in apps that otherwise make no network requests on phones (and only an update check on desktop).

### Reading frames directly from the bundle

Avoids copying and extra disk space, but stack references break on iOS app updates, macOS translocation, or inside Android APK assets where frames cannot be located as files.

## Consequences

- Each app download and the repository carry 132 MB of sample frames.
- Reusing an intact copy means a sample consumes disk space once regardless of how many stacks open from it.
- Desktop and iOS bundle builds fail early via `script/sample-check.sh` if any sample frame is missing; unbundled desktop builds link to the website instead.

## Code

- `crates/deptheos_app/src/frames/sample.rs`
- `crates/deptheos_ffi/src/sample.rs`
- `crates/deptheos_gpui/src/app/sample.rs`
- `ios/DeptheosMobile/Model/AppModel+Sample.swift`
- `android/app/build.gradle.kts`
- `android/app/src/main/kotlin/com/deptheos/app/model/Samples.kt`
- `android/app/src/main/kotlin/com/deptheos/app/model/AppModelStacking.kt`
- `samples/README.md`
- `script/sample-stack.swift`
- `script/sample-check.sh`
