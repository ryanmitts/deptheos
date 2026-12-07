# ADR-144: The rules the apps share are pure functions and reducers in the engine: the batch run, the Library's tiles, render thumbnails, adding frames and adjustment rules

## Status

Accepted.

## Context

ADR-101 places logic shared across front ends in `deptheos_app`. Several workflow rules—driving a batch run, deriving Library tiles, managing render thumbnail caches, planning frame additions, and inheriting or pasting adjustments—are easy to duplicate across desktop, iOS, Android and the CLI. Independent copies diverge on cancellation, counts, retries and stale async results, creating platform-specific bugs.

## Decision

Each shared rule is a pure function or reducer in `deptheos_app` with table tests, run on the UI thread with no I/O, no pixel ownership and no wall-clock access. User-facing text comes from `deptheos_app.ftl` (ADR-161). Each front end feeds inputs, carries out returned actions, and keeps only platform-specific concerns.

### Batch run (`deptheos_app::runs::batch::Machine`)

- **Events in, actions out.** Desktop, CLI (`batch` and `sequence turntable`), iOS and Android (via `BatchQueue` over UniFFI) drive the same state machine.
- **Coupled save reporting.** Finished stacks report through `Machine::stacked`, returning the exact stack and recorded frame list alongside follow-up actions so a front end cannot save a render under the wrong stack or list.
- **Per-app differences:** desktop saves asynchronously; iOS and Android await each save before the next stack; CLI keeps no history.

### Library tiles (`deptheos_app::library::tiles`)

- **Derived from in-memory history.** One pure function takes renders, failures, unstacked stacks, filter, search and today's date, returning grouped days, batch runs, stack tiles, Jump To spans, counts and badges.
- **Shared rules:** one tile per stack at its newest entry; batches grouped under their start day; failures hidden once their stack has a render; unstacked stacks under All only (sorted by name, unnamed last); search across stack names (including untitled), render names and batch labels; filtered count lines and `"N of M"` badges; Delete Failed Stacks acting only on visible failures.
- **Integration:** desktop calls directly; iOS and Android call `library_tiles` / `libraryTiles` with lightweight summaries and memoize until inputs change. Jump To's empty-span layout stays per app.

### Render thumbnails (`deptheos_app::library::thumbnails::Thumbnails`)

- **Pulled pure reducer.** Front ends send visibility, read, rewrite, delete and shed events (with explicit timestamps for testing) and receive `Read`, `Keep` and `Drop` actions.
- **App-owned pixels.** Each app stores native images (`RenderImage` on desktop, `CGImage` on iOS, `Bitmap` drawn as `ImageBitmap` on Android) updated only on `Keep` and `Drop`. iOS and Android use `ThumbnailPolicy`.
- **Policy:** one batch read at a time (up to 24, newest visible first); failed reads retry up to 3 times after 5 s only when wanted again; LRU eviction never drops visible thumbnails; memory shedding keeps only what is in view.
- **Per-app limits:** 400 kept on desktop; 96 on iOS and Android. Desktop seeds on save and warms at launch; mobile loads on visibility and sheds on memory pressure or backgrounding.

### Adding frames (`deptheos_app::frames::list::add::plan`)

- **Evaluated when listing lands.** Takes expanded files, unreadable folders, target stack, live on-screen stack state and source (window vs. system), returning the outcome, files to add, unreadable-folder notices and whether to offer New Stack Instead.
- **Shared rules:** unreadable folders always report; listings landing after a stack switch or run start refuse with an explanation; New Stack Instead triggers when the list has frames or system-delivered files (desktop open-with, Android `SEND`/`VIEW` intents, ADR-173) hit a stack with renders; additions merge into the live list without re-reading disk.
- **Integration:** iOS and Android use `list_expand` / `listExpand` and `add_plan` / `addPlan`, keeping picker/copy UI per app.

### Splitting a folder just added (`deptheos_app::runs::batch::offer`)

- **The batch's own plan.** `split_offer` plans the folder as Batch does with Auto sort, reading capture times through a function passed in, and offers Split into N Stacks when that plan has two or more stacks, so N is what Batch then makes. Only an add of one folder is offered: `Input::List` takes the whole list, not the frames just added.
- **After the add, in the background.** It runs once the frames are listed, on the background lane. iOS skips it when a frame is in iCloud and not downloaded, since reading its time would download it. One notice carries it and New Stack Instead.
- **`SplitOffer::applies`** ends the offer when a frame of the folder leaves the list, or the RAW/JPEG choice or RAW decoder changes. Excluding frames doesn't, as Batch reads the folder. More frames added, a run or another stack on screen end it too.

### Choosing frames (`deptheos_app::frames::list`)

- **`Choice::apply`** takes which frames are included and which are acted on, in list order, and returns which are then included: only these, none before the first, none after the last, or the first included frame and every Nth one after it. Every Nth works within two or more frames, otherwise over the whole list. Only `Only` includes a frame. The bridge has it as `list_choose` and `list_can_choose`.
- **`OrderWarning::of`** words the notes over the list and says whether to offer Sort by Capture Time (ADR-146).

### Adjustment rules (`deptheos_app::library::adjustments::rules`)

- **Pure functions over `RenderAdjustments`:** inheritance on new renders (base sliders in base process version; reframe only when pixels align identically, ADR-147, ADR-152), paste (sliders and vignette only, preserving target reframe, process version and incompatible white-balance scales), and reset all (neutral sliders in latest process, keeping reframe).

### What can be done now (`deptheos_app::enabled`)

- **One function of what the app holds.** Each app says what it holds (`AppNow`: the render shown, the run, an open, the mode, frames being added, a sheet over it, an export under way) and gets back what Export, a comparison, Retouch, Adjust and Delete Library… can do, and why Export, Retouch or Adjust can't (`Blocked`, worded for the desktop's tooltips).
- **Per-app differences:** only the desktop shows a result before it is saved as a render, runs sequences and holds one export at a time, so the bridge's `AppNow` leaves those out. The desktop switches between Retouch and Adjust directly; the phones open either only from viewing. The desktop's Delete Library… keeps its own states (`library_delete.rs`).

## Alternatives considered

### Incremental mutable Library view model

Missed events leave stale tiles until restart; deriving from in-memory history is fast and always consistent.

### Sharing only partial helpers

Unshared transition glue is where front ends diverged.

### Pixel-owning thumbnail cache in Rust

Forces one FFI pixel format and complicates GPUI texture-atlas release; app-owned pixels avoid copies while sharing all policy.

### Planning adds inside the async listing call

Eligibility depends on on-screen state when listing finishes, known only on the UI thread after `await`.

## Consequences

- Rule changes land once with table tests and apply uniformly across desktop, iOS, Android and CLI.
- Mobile sends lightweight record summaries across FFI on history/search changes rather than every redraw, loading thumbnails in bounded batches.

## Code

- `crates/deptheos_app/src/runs/batch/machine.rs`
- `crates/deptheos_app/src/runs/batch/offer.rs`
- `crates/deptheos_app/src/frames/list.rs`
- `crates/deptheos_app/src/library.rs`
- `crates/deptheos_app/src/library/tests.rs`
- `crates/deptheos_app/src/library/history/strip.rs`
- `crates/deptheos_app/src/library/thumbnails.rs`
- `crates/deptheos_app/src/library/thumbnails/tests.rs`
- `crates/deptheos_app/src/frames/list/add.rs`
- `crates/deptheos_app/src/frames/list/add/tests.rs`
- `crates/deptheos_app/src/library/adjustments/rules.rs`
- `crates/deptheos_app/src/enabled.rs`
- `crates/deptheos_app/src/library/history.rs`
- `crates/deptheos_app/i18n/en-US/deptheos_app.ftl`
- `crates/deptheos_gpui/src/app/batch_run.rs`
- `crates/deptheos_gpui/src/renders/library_layout.rs`
- `crates/deptheos_gpui/src/renders/library.rs`
- `crates/deptheos_gpui/src/renders/thumbnails.rs`
- `crates/deptheos_gpui/src/renders/mod.rs`
- `crates/deptheos_gpui/src/app/list.rs`
- `crates/deptheos_gpui/src/app/enabled.rs`
- `crates/deptheos_cli/src/drive.rs`
- `crates/deptheos_cli/src/batch.rs`
- `crates/deptheos_cli/src/sequence/turntable.rs`
- `crates/deptheos_ffi/src/batch.rs`
- `crates/deptheos_ffi/src/library.rs`
- `crates/deptheos_ffi/src/list.rs`
- `crates/deptheos_ffi/src/enabled.rs`
- `ios/DeptheosMobile/Model/AppModel+Batch.swift`
- `ios/DeptheosMobile/Model/AppModel+Library.swift`
- `ios/DeptheosMobile/Model/HistoryModel.swift`
- `ios/DeptheosMobile/Model/AppModel+Adding.swift`
- `ios/DeptheosMobile/Model/AppModel+Enabled.swift`
- `ios/DeptheosMobile/Views/LibraryView.swift`
- `ios/DeptheosMobile/Views/LibraryTiles.swift`
- `android/app/src/main/kotlin/com/deptheos/app/model/AppModelBatch.kt`
- `android/app/src/main/kotlin/com/deptheos/app/model/LibraryModel.kt`
- `android/app/src/main/kotlin/com/deptheos/app/model/HistoryModel.kt`
- `android/app/src/main/kotlin/com/deptheos/app/model/AppModelAdding.kt`
- `android/app/src/main/kotlin/com/deptheos/app/model/AppModelEnabled.kt`
