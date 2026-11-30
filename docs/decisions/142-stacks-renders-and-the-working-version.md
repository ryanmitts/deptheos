# ADR-142: Work is stacks of renders, each stack with one working version; a past render is shown, never opened; the workflow rules every app keeps

## Status

Accepted.

## Context

Photographers stack a bracket, tweak settings or exclude frames, restack, compare attempts, revisit earlier renders without losing unstacked edits, and batch-stack cards of many brackets. Two invariants govern the workflow: viewing a past render never overwrites what the user is editing, and starting a new stack is always an explicit act. Every feature on desktop, iOS and Android follows these rules.

## Decision

### The model

- **Frame list:** a stack's frames (included or excluded) with a RAW or JPEG choice for paired shots (ADR-146). Frames may span folders; excluding skips a frame without removing it.
- **Render:** an immutable finished stack in the Library (ADR-140) recording the frames, inclusions, settings and geometry that made it. Retouching (ADR-148) and adjustments (ADR-152) save beside it without altering it.
- **Stack:** one line of work identified by an explicit `StackId`, never inferred from paths or folders. Renders number `#1, #2, …` monotonically without reuse. A stack takes its user-given name or its first frame's folder name.
- **Working version:** per stack, the editable frame list and settings plus its **base** render. A stack is **Edited** when its working version differs from its base in frames, RAW/JPEG choice, method, sliders, crop, aligner, decoder, Align Frames or frame order; left-out frames and app Settings (ADR-150) never mark it Edited. **Stack** creates a new render and makes it the base. The on-screen working version lives in `list.json`; others live in `Stacks/<id>.json`.
- **Explicit stack creation.** Only New Stack starts a stack from Stacking; batches, camera bursts and Library imports make their own. Adding or removing frames—even all of them—stays in the stack; adding to a non-empty stack offers New Stack Instead (ADR-144). A folder added that holds several stacks offers Split into N Stacks, which only opens New Batch on it with Auto sort chosen; the frames stay in the stack they were added to, so canceling New Batch loses nothing.
- **The Library is home** on desktop, iOS and Android: a chronological grid of stack tiles grouped by day and batch (ADR-144). Opening a stack opens its working version; New Batch starts from the Library, or from Split into N Stacks.
- **Adjustment inheritance.** A new render inherits its base's adjustment sliders (in the base's process version) and its reframe when pixels align identically (ADR-147, ADR-152). Adjustments belong to renders, never working versions, so they never mark a stack Edited. First renders, batches, and renders with missing or unreadable bases start neutral. Inheritance reads on the store thread in order with base writes.
- **Batch:** stacks many brackets in one pass (one per folder or auto-split by capture time, ADR-146) without an upfront review step. Failed batch stacks save under `Failed/` to open, fix and retry.

### A past render is shown, not opened

- **Showing a render changes only the picture.** Frames and Stack Settings always hold the editable working version, and Stack always stacks it.
- **Derived relation.** Each front end stores only the shown render; its relation to the working version and base (`Showing`) is derived on demand:

  ```text
  Nothing ──Stack finishes──▶ Base (the new render)
  Base ──a render picked──▶ Other
  Other(r) ──the base picked, or r deleted──▶ Base
  Other(r) ──Revert to #r──▶ Base (r is now the base)
  Base, edited ──Revert──▶ Base, unedited
  any ──the stack's last render deleted──▶ Nothing
  ```

  The title names the shown render and marks Edited when the working version differs from its base. A change summary, slider ticks (shown render) and edit dots (changes since base) explain how the controls relate to the picture.
- **Revert to #n** is the sole command that loads a render's frames and settings into the working version and sets it as the base. Offered only when it changes something, it runs immediately unless unstacked edits would be lost.
- **Render Info** is a read-only setup record highlighting differences from the working version.
- **Compare and Retouch act on the shown render.** Picking another render while comparing switches the result side; Retouch opens on the shown render.
- **Shared model and copy.** Relation logic, summaries, confirmations and Render Info rows live in `deptheos_app::library::stacks`.

### Workflow rules

- **Undo works only in Retouch, Adjust and the delete notice** (ADR-140, ADR-148, ADR-153); elsewhere it is disabled so it never reverts off-screen edits. Revert has no undo.
- **Shared vocabulary and behavior.** Terms, summaries and Library groupings come from `deptheos_app` and `docs/terms-and-usage.md` (ADR-161). Preference keys stay fixed when labels change (ADR-141).
- **Only irreversible actions confirm.** Navigation and normal deletes never ask (deletes go to Recently Deleted with Undo, ADR-140). Emptying Recently Deleted, Delete Library, resetting retouching, and Revert that loses unstacked edits confirm.

## Alternatives considered

### Infer stacks from file sets or folders

File-set grouping forks a stack whenever a frame is excluded; folder grouping merges unrelated brackets and cannot span folders. Explicit `StackId`s avoid both.

### Load a render's setup on click, or use a read-only mode

Loading on click destroys unstacked edits during comparison. A modal read-only viewing mode locks every panel, requires an explicit exit and hides the working version. Showing only the picture is safe with no mode.

### Folders or sessions in the Library

Upfront hierarchy adds friction before stacking; a flat chronological grid lets users stack immediately and organize by naming and starring.

### Global undo for list and setting changes

Renders are immutable and working versions persist automatically, so navigation cannot lose work; global undo risks reverting off-screen edits.

## Consequences

- Opening a Library render opens its stack showing that render; opening a stack shows its base. Neither alters the working version.
- Deleting a working version's base re-bases it onto the newest remaining render (or clears the base if none remain).
- Adding or removing frames leaves the shown render in place while the UI describes how the working version differs from it.

## Code

- `crates/deptheos_app/src/library/stacks.rs`
- `crates/deptheos_app/src/library/stacks/showing.rs`
- `crates/deptheos_app/src/library/stacks/setup.rs`
- `crates/deptheos_app/src/frames/list.rs`
- `crates/deptheos_app/src/runs/batch.rs`
- `crates/deptheos_app/src/library/history.rs`
- `crates/deptheos_app/src/library/adjustments/rules.rs`
- `crates/deptheos_app/i18n/en-US/deptheos_app.ftl`
- `docs/terms-and-usage.md`
- `crates/deptheos_gpui/src/app/working.rs`
- `crates/deptheos_gpui/src/params.rs`
- `crates/deptheos_gpui/src/renders/tiles.rs`
- `crates/deptheos_gpui/src/renders/menus.rs`
- `crates/deptheos_gpui/src/renders/info.rs`
- `crates/deptheos_gpui/src/app/actions.rs`
- `crates/deptheos_ffi/src/engine.rs`
- `ios/DeptheosMobile/Model/AppModel.swift`
- `ios/DeptheosMobile/Model/AppModel+Working.swift`
- `ios/DeptheosMobile/Views/RenderInfoView.swift`
- `ios/DeptheosMobile/Views/InspectorView.swift`
- `ios/DeptheosMobile/Views/SourcesSidebar.swift`
- `android/app/src/main/kotlin/com/deptheos/app/model/AppModel.kt`
- `android/app/src/main/kotlin/com/deptheos/app/model/AppModelRenders.kt`
- `android/app/src/main/kotlin/com/deptheos/app/ui/Inspector.kt`
- `android/app/src/main/kotlin/com/deptheos/app/ui/RendersList.kt`
- `android/app/src/main/kotlin/com/deptheos/app/ui/StackSettings.kt`
