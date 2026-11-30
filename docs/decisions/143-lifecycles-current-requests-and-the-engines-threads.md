# ADR-143: Each lifecycle is one enum; a result applies only while its request is current; the engine owns every blocking thread, each request carries a cancel token from one tree, and quit finishes only what must

## Status

Accepted.

## Context

Separate booleans, `Option`s and counters allow invalid states, and stale async results landing after navigation corrupt the UI.

Blocking work fails in the opposite way. Swift's cooperative pool has one thread per core and assumes tasks never block; blocking calls stall every `await` or deadlock. Cooperative pool, GCD and GPUI background threads have 512 KB stacks, whereas decoders need 8 MiB. Unbounded per-request threads and unbudgeted codec pools oversubscribe the CPU; uncancelable codecs hang quit; concurrent Library writes race; and UI-thread file checks stall on unresponsive network shares.

## Decision

### State and request identity

- **One enum per lifecycle.** Each lifecycle is a single `enum` (or discriminated union) owned by one module and mutated only through its methods. Variant-specific data lives inside its variant so missing cases fail to compile, and transitions log at debug. New modes are variants, never flags.
- **Latest-wins request identity.** State stores the in-flight request's identity or generation; every completion checks after each `await` that its request is still current before mutating state. Cancel saves work; identity guarantees correctness.
- **Consuming types enforce call order** for fixed sequences (sequence writer close, GPU upload preparation, CLI temp-store commit).

### Engine-owned threads and CPU budget

The UI thread owns state and never blocks. The engine owns every blocking thread, built via one builder with an 8 MiB stack (including rayon, the aligner pool and DNG SDK host threads):

- **Dedicated workers:** stack thread (one stack/batch at a time), paint worker (ADR-148), prefetch/conversion threads, and one **serial store thread**.
- **Serial store thread:** runs every Library write in FIFO order (saves, renames, picks, deletes, restores, relinks, `sources.json`, working versions, paint commits, adjustments, desktop preferences). Debounced writes coalesce rapid edits and drop when superseded. JPEG XL encodes on the pool into `.partial` folders; the store thread only writes manifests and renames into place.
- **Bounded two-lane pool:** `clamp(cores / 2, 2, 8)` workers serving **interactive** (opens, previews, tiles, preflights, Adjust draws) and **background** (thumbnails, conversions, exports, sequences, sizing) lanes. Interactive runs first; background never takes the last free worker; platform QoS/priority follows the lane. Same-kind interactive slots are latest-wins.
- **Unstoppable OS calls stay off the pool:** bookmark resolution runs on a dedicated timed-out thread so a hung share cannot pin a worker (ADR-145).
- **Shared CPU budget:** rayon uses `cores` threads for inner loops; concurrent codecs divide cores across the pool's workers or read-ahead decodes, reading thread count and cancel token from thread-local work context. A render opened in the viewer decodes on every core (`History::open_render`): its slot runs one at a time.

### Unified cancel tree and codec cancellation

- **`Cancel` tree (`deptheos_core::cancel`).** Wraps an `AtomicBool` for cheap relaxed polling and passes `&AtomicBool` to `deptheos_raw`/`deptheos_dng`. Cancellation pushes to children and runs `on_cancel` hooks to wake condition variables, LibRaw or child processes.
- **Hierarchy:** root token (quit only) → per-run tokens (stack, batch, sequence, export, Retouch, Library read) → per-operation work. Quit-required work (exports, render encodes) uses unparented `must_finish` tokens.
- **Codecs and waits:** DNG SDK uses a thread-safe `dng_abort_sniffer` and fast-read flag checks; LibRaw uses its progress callback and `setCancelFlag()`; libjxl aborts the next stage via its parallel runner wrapper. Codec cancellation returns `CoreError::Canceled`, never a left-out frame (ADR-121). All engine waits use cancel-aware condition variables or channels.

### Front-end doorways and phone rules

- **Desktop** submits work via `crate::work` (`interactive`, `background`, `write`, `store`), returning futures whose drop cancels the token with the owning GPUI state.
- **iOS and Android** call UniFFI `async`/`suspend` functions that dispatch to engine threads and await a one-shot channel without blocking the caller's executor. Because UniFFI does not propagate task/coroutine cancellation into running work, cancelable calls carry an explicit `Request`; Library writes take no `Request` and finish. Paint and Adjust sessions queue work synchronously and deliver updates via ordered observer streams/channels. Platform-local blocking work runs on dedicated `Blocking` queues/lanes (8 MiB stacks on Android), never Swift's cooperative pool or Kotlin's `Dispatchers.IO`/`Default`.
- **Enforcement:** `script/check-phone-rules.sh` rejects forbidden executors, blocking waits and ad hoc threads/timers outside approved files on both phones. iOS debug builds set `LIBDISPATCH_COOPERATIVE_POOL_STRICT=1` in the shared scheme.

### Quit and backgrounding

- **Must finish:** store queue, active export/sequence writes, and any finished stack awaiting save. Everything else cancels via root.
- **Desktop** cancels root, waits up to 60 s for the store queue and writers (a second Quit exits at once), flushes logs, and calls `_exit` if a codec or GPU thread is still unwinding so static destructors cannot race live threads.
- **iOS** drains the store queue in a background task, cancels non-lasting requests via a foreground token, drops full-size pictures, and continues stacks/batches under `BGContinuedProcessingTask` (ADR-165).
- **Android** flushes paint and awaits the store queue on backgrounding, keeping stacks, batches and exports alive via a foreground service (ADR-173).

## Alternatives considered

### Separate booleans for lifecycle state

Allows impossible states every reader must guard against; one enum enforces validity at compile time.

### Platform thread pools or `Task.detached`

Duplicating lanes, slots and budgets in Swift/Kotlin cannot coordinate with codecs; `Task.detached` blocks Swift's 512 KB cooperative pool.

### Async runtime tokens or rayon/GPUI as the pool

Async runtimes add heavy machinery for CPU/GPU work needing plain `AtomicBool`s. Rayon lacks priorities/cancellation; GPUI's background executor uses 512 KB GCD threads and is desktop-only.

### Chunked JPEG XL input for cancellation

Most decode work runs after the last byte arrives; aborting inside the parallel runner stops mid-decode without changing input handling.

## Consequences

- Desktop `_exit` skips `atexit` handlers; logs flush beforehand and leftover DNG cache files sweep on next launch.
- Every phone engine call is async/suspend with an explicit `Request`.
- Each codec returns `Canceled` within 100 ms on a 45 MP frame under cancellation tests.

## Code

- `web/src/latest.ts`
- `crates/deptheos_app/src/adjust/machine.rs`
- `crates/deptheos_core/src/cancel.rs`
- `crates/deptheos_core/src/threads.rs`
- `crates/deptheos_app/src/engine/work.rs`
- `crates/deptheos_app/src/engine/store.rs`
- `crates/deptheos_app/src/library/history.rs`
- `crates/deptheos_app/src/frames/conversions/mod.rs`
- `crates/deptheos_raw/src/lib.rs`
- `crates/deptheos_raw/native/raw_c_api.cpp`
- `crates/deptheos_dng/native/dng_bridge_internal.h`
- `crates/deptheos_dng/native/dng_common.cpp`
- `crates/deptheos_dng/native/dng_fast_read.cpp`
- `crates/deptheos_dng/native/jxl_c_api.cpp`
- `crates/deptheos_gpui/src/work.rs`
- `crates/deptheos_gpui/src/renders/opening.rs`
- `crates/deptheos_gpui/src/app/quit.rs`
- `crates/deptheos_gpui/src/bookmarks.rs`
- `crates/deptheos_ffi/src/request.rs`
- `ios/DeptheosMobile/Model/AppModel.swift`
- `ios/DeptheosMobile/Model/AppModel+Lifecycle.swift`
- `ios/DeptheosMobile/Model/AppModel+Opening.swift`
- `ios/DeptheosMobile/Model/LatestLoad.swift`
- `ios/DeptheosMobile/Engine/Blocking.swift`
- `ios/DeptheosMobile.xcodeproj/xcshareddata/xcschemes/DeptheosMobile.xcscheme`
- `ios/build-xcframework.sh`
- `android/app/src/main/kotlin/com/deptheos/app/engine/Requests.kt`
- `android/app/src/main/kotlin/com/deptheos/app/engine/Blocking.kt`
- `android/app/src/main/kotlin/com/deptheos/app/model/AppModel.kt`
- `android/app/src/main/kotlin/com/deptheos/app/model/AppModelOpening.kt`
- `android/app/src/main/kotlin/com/deptheos/app/model/LatestLoad.kt`
- `script/check-phone-rules.sh`
