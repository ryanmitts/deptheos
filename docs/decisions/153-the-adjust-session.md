# ADR-153: Adjust is one pure state machine shared by all apps; a change is a set then a commit, one preview in flight, undo of whole values for the launch

## Status

Accepted.

## Context

Adjust modifies a render's sliders and reframe (ADR-136, ADR-137) without altering stored pixels (ADR-152). Dragging a slider requests many previews per second while a full-resolution 45 MP render takes far longer, and results return asynchronously after the user may have moved on, left Adjust, backgrounded the app, or retouched the render. Desktop, iOS, and Android need identical rules for when to draw, when to write, what undo reverses, and when a render may be deleted. Retouch solved the same problem with a pure state machine (ADR-148), as did batch stacking (ADR-144).

## Decision

### One pure state machine

- **`adjust::Machine` is one per app.** Each front end's session feeds it events and runs the returned actions in order. It performs no I/O, holds no pixels, and keeps no clock, so its table tests specify the behavior.
- **Its lifecycle is one enum** (ADR-143): `closed`, `opening` (uploading the reduced copy), `ready`, `away` (open with GPU copies freed while backgrounded or under memory pressure), `failed`, and `leaving` (draining the last write or full-size settle). While `ready`, draw state tracks `idle`, `counting` (initial histogram), `scrubbing` (preview in flight), `scrubbed` (preview on screen), `settling` (full picture drawing), and `marking` (finding what clips, with the clipping overlay on).
- **Every request carries an ID** (copy upload, preview, full picture, write). Stale results are dropped (ADR-143).

### Set then commit, one preview in flight

- **`Set` updates the displayed value; `Commit` ends the change.** Drags, of a slider or on the desktop of its number (`crates/deptheos_app/src/adjust/scrub.rs`), send repeated sets then one commit on release, or when the window loses focus; discrete edits (arrow keys, typed values, eyedropper, crop, paste, reset) send one set and one commit. Every control writes and undoes identically without the machine knowing which control spoke.
- **The crop tool's angle is a slider's row without being a `Slider`**, so Copy, Paste and Reset All leave it out: `adjust/angle.rs` has its range, words and parsing (a decimal comma and any minus sign), and each app's rows take a slider or the angle (`adjust::Control`, the bridge's `AdjustControl`), whose value, words, typing, set and reset are the shared layer's. Every change of it goes through `AdjustSession::straighten`, or for a drag outside the crop `CropFrame::rotated`, and starts from the crop as last committed, so an angle moved away and back leaves the crop as it was. Losing focus ends an angle drag of either kind once.
- **A commit that changed the value writes once and records one undo step** through the store thread (ADR-152); a no-op commit does neither. No write happens per drag tick.
- **How clipping is shown is the machine's too** (`ClipView`, ADR-177): kept for the launch, never written, and no undo step. A view of only what clips ends with the change.
- **At most one preview is in flight.** A `Set` during a preview queues only the newest value and runs when that preview lands. A `Commit` waits for any in-flight preview before requesting the full-size settle, keeping rapid edits (such as a held arrow key) responsive. A `Set` during a settle starts a preview and invalidates the settle.

### Undo, writes, leaving, and memory

- **Undo and redo store whole adjustment values**, up to 500 committed steps per render for the app launch across leaves and reopens, like Retouch undo (ADR-148). Stepping writes and draws the restored value; undoing mid-drag commits first so undo reverses that change.
- **Leaving commits any in-progress change** and waits for the final write (and a full-size render if a preview is on screen and GPU copies remain; otherwise it asks the viewer to redraw). Opening another render while leaving skips the old settle and opens once its write lands. Leaving a modified render regenerates its thumbnail (ADR-140): with a slider off neutral it is drawn from the GPU copies before they are freed, when they are of the stored picture's current generation, and written once the saved value is still the one drawn; otherwise it is drawn from the stored pixels.
- **Writes outlive the session.** Exports read a render's adjustments on the store thread, after every write sent before them; pending writes are tracked per render so a deletion requires both paint and Adjust sessions to close and drain writes, and is refused if they do not within the wait.
- **Backgrounding and memory pressure**: going `away` frees GPU copies while keeping values editable and writable; returning rebuilds copies and redraws if needed, and asks again each thumbnail rewrite that was refused, once while it is in flight. Moderate memory shedding trims preview-sized copies; critical shedding goes `away`. When Retouch changes a render's pixel generation, Adjust rebuilds its copies and full picture.

### Shared session and phone bridge

- **`AdjustSession` drives the machine** on the engine's store thread and interactive pool (ADR-143), pulling painted pixels from the paint worker so copies, the eyedropper, and thumbnails include retouching. Damaged files open neutral with a notice; unreadable files refuse to open.
- **On both phones (iOS and Android)**, GPU copies allocate only if `engine::memory::limit()` holds them; otherwise open fails with a worded reason.
- **The UniFFI bridge keeps Swift and Kotlin slider-free**: panel metadata and per-slider formatting, parsing (a decimal point or comma), and normalized track positions live in the engine, and previews cross as in-place buffers (ADR-139).
- **The eyedropper** takes the stored point under the click, which each app finds from the picture it shows, reads only the small patch there (with its paint, from the paint worker), averages it, rejects clipped or near-black samples, and commits the neutralizing white balance.
- **Mode exclusivity stays with each front end**: desktop, iOS, and Android close Retouch before opening Adjust and vice versa. Preview tiers belong to ADR-135 and ADR-138; viewer presentation belongs to ADR-149.

## Alternatives considered

### Write per drag tick, or a save timer

Writing per tick floods the store thread with superseded values; a save timer writes unfinished drags and still risks losing the final change on quit. Writing on commit aligns persistence with undo.

### Undo of slider deltas

Replaying deltas breaks when values clamp or process versions change. Whole adjustment structs are a few hundred bytes, so restoring them directly is simpler and exact.

### Draw the full picture immediately on every commit

Rapid commits (such as a held arrow key) would repeatedly cancel full-size renders and stall feedback. Waiting for the in-flight preview keeps the screen moving.

## Consequences

- Desktop, iOS, and Android share one state machine, so dragging, undoing, writing, and leaving behave identically across all apps.
- Every UI control must send `Commit` when a change ends; forgetting leaves the change unwritten until the next commit, undo, or leave.
- Adjust undo resets on quit, matching Retouch.

## Code

- `crates/deptheos_app/src/adjust/machine.rs`
- `crates/deptheos_app/src/adjust/machine_tests.rs`
- `crates/deptheos_app/src/adjust/session/`
- `crates/deptheos_app/src/adjust/session/tests.rs`
- `crates/deptheos_app/src/adjust/eyedropper.rs`
- `crates/deptheos_app/src/library/adjustments.rs`
- `crates/deptheos_ffi/src/adjust.rs`
- `crates/deptheos_gpui/src/adjust.rs`
- `crates/deptheos_gpui/src/app/adjusting.rs`
- `crates/deptheos_gpui/src/app/mode.rs`
- `crates/deptheos_gpui/src/app/tests/adjust.rs`
- `ios/DeptheosMobile/Model/AdjustModel.swift`
- `ios/DeptheosMobile/Model/AppModel+Adjust.swift`
- `android/app/src/main/kotlin/com/deptheos/app/model/AdjustModel.kt`
- `android/app/src/main/kotlin/com/deptheos/app/model/AppModelAdjust.kt`
