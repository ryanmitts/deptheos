# ADR-116: A phone decodes one frame at a time, and its stack stops before the system ends it

## Status

Accepted.

## Context

A phone's CPU and GPU share one pool, and the system ends an app that goes past its limit: about 6.1 GB on an 11 GB iPhone with the increased memory limit, with no message and the stack in progress lost. ADR-111 plans a stack before its first decode: the stacker's GPU memory, the staging buffers, and each decode at its decoder's measured peak (`io::decode_bytes`).

The plan used to spend what was left on decodes at once, up to four on a phone. Its figures held on the desktop, but on an iPhone a 46-frame, 45 MP JPEG stack decoding four at once peaked about 1 GB over its estimate in pass 2, and the memory left swung by up to 2 GB between frames. With an older stacker that held more on the GPU, the same stack was ended by the system twice. The estimate's error grows with every decode it counts, so the more it planned at once, the less its margin meant.

The check during the run (`Headroom`) stopped a stack only on two readings in a row under 256 MB. Between two frames the memory left fell by up to 1 GB, so the system could end the app between readings that were all well above that floor.

## Decision

- **One decode at a time on a phone.** Where the stack's budget is shared (`MemoryPool::Shared`: iOS and Android), the next frame decodes once the last is handed over, while the GPU stacks it. A stack with no header to size it by does the same. The peak is then one sum: the stacker's GPU memory, two staging buffers and one decode, and a stack that doesn't fit beside that is refused before it starts. The desktop keeps its decodes at once, sized by source type and a byte budget (ADR-111).
- **Faster stacking asks for two.** A switch in both phones' Settings, off by default, lets two frames decode at once where the stack fits beside two decodes and a third staging buffer; otherwise the stack decodes one. It changes only the speed, and is never saved with a stack.
- **The margin during the run is what a frame has taken.** Before each frame, the stack reads what the app has left and keeps the largest fall from one frame to the next, leaving out the fall over each pass's first frame: the stacker's memory lands with that frame's work, and the plan already counts it. A reading under that fall plus the floor waits for the GPU, which frees what finished work let go, and reads again; still under, the stack stops with `GpuError::LowMemory`.

## Alternatives considered

### Two decodes at once, or a cap chosen per phone

Two at once by default is about twice as fast on a stack the decoder paces, but it counts the decoder's figure twice and needs a fallback to one, so a stack's memory depends on what the app held when it started. It is offered as Faster stacking instead, for those who want the speed. A cap per phone would be a number with nothing measured behind it.

### Correcting the decode figures and keeping the search

A measured figure per decoder on each phone would make the search safe again, but its errors would still multiply with the decodes, and the frame-to-frame climb seen on the iPhone is not yet explained. One decode leaves one figure to get right.

### A fixed, larger floor

A fixed floor large enough for a 45 MP frame is too large for a 12 MP one and may be too small for a 100 MP RAW. The largest fall between frames in the run itself follows the frame, the decoder and the phone.

## Consequences

- A phone's stack is paced by its decoder: a 45 MP JPEG takes about 220 ms a frame on an iPhone, about twice as long as two at once.
- A stack near the limit can stop where it used to finish, after a fall as large as a frame's; it stops with a message rather than the app being ended.
- The phones' `prefetch_bytes` share of what is left is gone; the desktop's read-ahead budget is its setting alone.

## Code

- `crates/deptheos_app/src/runs/session/reading.rs`
- `crates/deptheos_app/src/engine/memory.rs`
- `crates/deptheos_core/src/io/prefetch.rs`
- `crates/deptheos_app/src/preferences.rs`
