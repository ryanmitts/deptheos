# ADR-176: A burst can be stacked as it is shot, with Pyramid, in the order shot, and its frames stay on disk

## Status

Accepted.

## Context

A burst from the camera (ADR-162) is saved frame by frame and stacked once its last frame is on disk, so the photographer waits for the whole stack after the shutter and sees no result while shooting.

Pyramid takes each frame once and keeps only running sums, and its collapse after any frame is the stack of the frames so far (ADR-111). Alignment chains each frame to the one before (ADR-112), so it needs no later frame. Depth Map and Wavelet read every frame twice.

A stack run reads its whole list first: it plans memory and read-ahead from it, spreads the frame map's planes over its count, and restarts last to first when the second frame is magnified against the first (ADR-112).

## Decision

### The live stack

- **Pyramid only, behind a camera switch.** Live Stack is offered with Pyramid chosen, and is off by default.
- **A sweep is held to the rate its frames stack at.** With Live Stack on, a sweep takes at most 5 frames a second in RAW, 10 in a 12 MP processed photo and 5 in a larger one, and the Burst Rate menu offers only those. A 48 MP frame stacks a little slower than 5 a second, and its stack catches up after the shutter is let go: at a lower rate a hand-held sweep moves too far between frames for them to align. A bracket's steps come slower than its frames stack.
- **The live result is the render.** When the burst ends, the stack is saved as the new stack's first render and the viewer opens on it. No second stack runs.
- **Frames go to disk first.** The camera writes each frame as before and pushes its path to a `LiveFeed`; the stack reads the file. A sweep that outruns the stack queues paths, not pixels, and the stack catches up after the shutter is let go.
- **The order shot, never reversed.** The first frame is the reference. A burst whose magnification grows has its later frames scaled down to the first.
- **The count is settled at the end.** The stacker is made for the most frames the burst can bring (a bracket's steps, a sweep's cap) and finalized at those that came (`PyramidStacker::finalize_taken`), which moves the frame map's planes to those of a stack of that many. The picture and the map then equal a run over the same frames that did not reverse.
- **Left-out frames are judged at the end.** A frame that can't be read or aligned is left out (ADR-121); the limit is checked against the frames that came.
- **Any failure falls back.** A live stack that fails, is refused for memory, or is canceled (the app left the foreground) leaves the burst to be stacked as any other, since every frame is on disk.

### The stack so far

- **From the pyramid's coarse levels.** After each frame the stacker collapses only down to the finest level no longer than the preview's side (`PyramidStacker::collapse_small`), finished and drawn in the reference's color, and read back on its own thread, the newest replacing one not yet read.
- **An inset on the viewfinder.** The camera shows the stack so far in a corner of the picture with a count of the frames stacked; a tap swaps it with the camera's picture. It is a photo, so it is never mirrored.
- **Chosen before the burst.** Stack Preview While Shooting sets where the stack so far shows (small in the corner, large with the viewfinder in the corner, or off, when it isn't made), so nothing need be touched while shooting.

### The bridge

- `LiveFeed` (`push`, `finish`) and `Engine::live_stack`, one `async` call awaited until the feed has finished and canceled through its `Request` (ADR-143), with an observer for its steps (`LiveStep`) and previews.

## Alternatives considered

### Stacking the viewfinder's video frames

They are smaller and processed differently from the photos, so the picture shown would not be the render, and a second stack would follow.

### Stacking again after the burst when the reverse check would have tripped

It brings back the wait that stacking live removes.

### Handing the stack each photo's pixels, not its file

The frames would decode twice (once for the stack, once from disk for anything later) or never reach disk; with files, a live stack's frames are an ordinary stack's, and a failure loses nothing.

## Consequences

- A live stack holds Pyramid's GPU memory beside the running camera, and is refused before its first frame if that doesn't fit (ADR-111).
- A sweep stacked as it is shot is slower than one stacked after; on a slower phone its stack still lags, and the camera shows how many frames are stacked of those shot.
- A 48 MP stack holds four times a 12 MP one's memory; where that doesn't fit, the burst is stacked after.
- Depth Map and Wavelet bursts are stacked after the burst, as before.

## Code

- `crates/deptheos_core/src/pyramid/mod.rs`, `crates/deptheos_core/src/io/prefetch.rs`.
- `crates/deptheos_app/src/runs/session/live.rs`, `crates/deptheos_app/src/engine.rs`.
- `crates/deptheos_ffi/src/live.rs`.
- `ios/DeptheosMobile/Model/LiveStack.swift`, `ios/DeptheosMobile/Model/AppModel+Capture.swift`, `ios/DeptheosMobile/Camera/CameraView.swift`, `ios/DeptheosMobile/Camera/LiveStackPicture.swift`.
- `android/app/src/main/kotlin/com/deptheos/app/model/LiveStack.kt`, `android/app/src/main/kotlin/com/deptheos/app/model/AppModelCamera.kt`, `android/app/src/main/kotlin/com/deptheos/app/camera/CameraBurst.kt`, `android/app/src/main/kotlin/com/deptheos/app/ui/camera/CameraScreen.kt`.
