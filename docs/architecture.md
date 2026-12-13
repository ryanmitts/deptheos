# Architecture

How the code is put together, so a change lands in the right crate and on
the right thread. Why each part is built as it is lives in the decision
records it cites (`docs/decisions/`). Which features each front end has is
in `docs/parity.md`.

## The crates

The front ends depend on `deptheos_app` and nothing below it but what they
must: the desktop on `deptheos_app` and the log (`deptheos_logs`), the
phones' bridge on those, on `deptheos_core` too for its decoder
(`set_host_decoder`) and errors, on `deptheos_render` for Adjust's and
the screen's types and on `deptheos_open` for Android's opener, the CLI
on `deptheos_gpu` for `bench`'s GPU profile. A render's adjustments are
plain data in `deptheos_adjust`, which the color render turns into
shader constants. The stackers in `deptheos_core`
use the aligner only in their tests, and can't reach the color render,
which is `deptheos_render`'s, over them; `StackingSession` in `deptheos_app`
joins the two (`crates/deptheos_app/src/runs/session.rs`). `deptheos_dng` reads a mosaic DNG's
pixels through `deptheos_raw` (ADR-131). Every read of a frame, by those
two and `deptheos_core`'s decoders, opens it through `deptheos_open`, which
the phones' bridge lets Android take over (ADR-174); `deptheos_app` reads
frames' small blocks through it too. Dotted lines are build and dev
dependencies.

```mermaid
graph TD
  ios["ios/DeptheosMobile (SwiftUI)"] --> ffi
  android["android/ (Compose)"] --> ffi
  gpui["deptheos_gpui (desktop)"] --> app
  ffi["deptheos_ffi (phones' bridge)"] --> app
  ffi --> core
  ffi --> logs
  gpui --> logs[deptheos_logs]
  ffi --> open
  ffi --> render
  cli[deptheos_cli] --> app
  cli --> gpu
  webexport[deptheos_webexport] --> core
  webexport --> aligner
  webexport --> adjust
  app[deptheos_app] --> core
  app --> aligner[deptheos_aligner]
  app --> dng
  app --> gpu
  app --> raw
  app --> open
  app --> render[deptheos_render]
  render --> core
  render --> dng
  render --> gpu
  render --> adjust[deptheos_adjust]
  core[deptheos_core] --> gpu[deptheos_gpu]
  core --> dng[deptheos_dng]
  core --> raw[deptheos_raw]
  dng --> raw
  dng --> open[deptheos_open]
  raw --> open
  core --> open
  dng -. build .-> nb[native_build]
  raw -. build .-> nb
  gpui -. dev .-> e2e
  core -. dev .-> aligner
  render -. dev .-> raw
  render -. dev .-> dng
```

## A stack across its threads

The UI thread never blocks (ADR-143). A run gets its own `stack` thread
(`work::thread("stack")` in `crates/deptheos_gpui/src/stacking.rs`; the phones'
`on_thread` in `crates/deptheos_ffi/src/request.rs`), which calls
`Engine::stack`. Frames load ahead of the GPU on prefetch threads
(`FramePrefetcher`, `crates/deptheos_core/src/io/prefetch.rs`), so reading
and decoding overlap alignment and accumulation. The finished stack is
encoded on the pool's background lane and written on the store thread,
which takes every Library write in order, so two writes never race.

```mermaid
sequenceDiagram
  participant UI as app (UI thread; the phones, the bridge's async call)
  participant S as stack thread
  participant P as frame-prefetch threads
  participant W as pool (background lane)
  participant St as store thread
  UI->>S: Engine::stack
  S->>P: FramePrefetcher
  P-->>S: io::load_stack_frame, frame by frame
  S->>S: align, accumulate, blend, finalize (GPU)
  S-->>UI: SessionEvent, then CompletedStack
  UI->>W: History::save → encode_render ("render-encode")
  W-->>St: encoded pictures
  St->>St: History::save_encoded (Renders/<id>/)
  St-->>UI: Render
```

## The main paths

- Stack: `Engine::stack` → `StackingSession::run` → `pass_one`
  (`FramePrefetcher` → `io::load_stack_frame` → `Aligner::align_prepared` →
  `Stacker::accumulate`) → `end_pass_one` → `blend_frame` (depth and
  wavelet) → `finalize` → `CompletedStack` → `History::save`, every app's
  one save: `History::encode_render` on the pool → `History::save_encoded`
  on the store thread.
- Live stack (the phones' cameras, ADR-176): `LiveFeed::push` per frame written
  → `Engine::live_stack` → `StackingSession::run_live`
  (`FramePrefetcher::push` → `Aligner::align_prepared` →
  `Stacker::accumulate` → `Stacker::collapse_small`, the stack so far) →
  `Stacker::finalize_taken` → `CompletedStack`, saved as any stack.
- RAW: `io::load_frame` → `decode_linear` → `DngImage::read_with_pixels`
  (the DNG SDK; a mosaic DNG's pixels from LibRaw, ADR-131) or
  `deptheos_raw::read` (LibRaw) → 16-bit linear camera RGB with its
  `LinearColor` (ADR-130). With Adobe DNG Converter chosen,
  `StackConversions` converts each frame to DNG first. Shown and exported
  in a look through `DngRenderPipeline::draw` (ADR-130, ADR-135). A
  stack loads a Bayer frame LibRaw would finish with PPG as its mosaic
  (`io::load_stack_frame` → `deptheos_raw::read_mosaic`), demosaiced on
  the GPU as it is uploaded, to the same pixels (ADR-179).
- Phone decode: JPEG, PNG and TIFF through the engine's own decoders, as
  on the desktop. HEIF (and WebP on Android): `io::load_frame` →
  `HostAdapter` (`crates/deptheos_ffi/src/decode.rs`,
  installed by `set_host_decoder` in `Engine::start`) → Swift's
  `AppleFrameDecoder.openFrame` and `decodeInto`, or Kotlin's
  `AndroidFrameDecoder` (`android/app/src/main/kotlin/com/deptheos/app/engine/AndroidFrameDecoder.kt`) → `input_frame` (ADR-132).
  DNG and camera RAW stay with the engine's decoders unless a stack asks
  for `CameraRaw::Host`.
- View: desktop `AppView::view` → `Viewer::on`, iOS `AppModel.view(_:)`
  and Android `ViewerModel.on` → `ViewControl::on`; each → `View::on`
  (ADR-149) → the actions, loaded by the desktop's `Loads` or the phones'
  `LatestLoad`.
- Paint: `PaintSession::begin_stroke`, `dabs`, `end_stroke` →
  `Machine::on` → the `paint` worker (`Command::EndStroke`) →
  `StoreJob::Commit` → `Writers::commit` on the store thread →
  `paint.sqlite` (ADR-148); tiles go back to the app through the session's
  `Observer`.
- Adjust: a slider (desktop `Adjust::set` and `commit` in
  `crates/deptheos_gpui/src/adjust.rs`, the phones through the bridge's
  `AdjustSession`) → `AdjustSession::set_control`, `commit` →
  `adjust::Machine::on` → a preview on the pool, a settle, and the write
  on the store thread (`adjustments.json`, ADR-152, ADR-153); each flat
  preview and the settled picture go back through the session's
  `Observer` to the viewer, which shows them as `View` says (ADR-149).

## The Library on disk

One app holds a Library at a time (`library.lock`, ADR-140); every write
goes through the store thread.

```
<Library>/
  library.lock, library-owner.json   the app that holds it
  sources.json                       the Library's format, the frames' roots and bookmarks (ADR-145)
  list.json                          the working version on screen
  Stacks/<id>.json                   a stack's name, numbering and working version
  Renders/<id>/                      render.json, result.jxl, thumb.jpg, and as needed
                                     frame_map.jxl, color.dng, profile.icc, paint.sqlite,
                                     adjustments.json (ADR-152)
  Failed/<id>.json                   a stack a batch couldn't make
  Deleted/<id>/                      Recently Deleted, kept 30 days
```
