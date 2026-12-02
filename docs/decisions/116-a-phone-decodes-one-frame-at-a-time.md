# ADR-116: A phone decodes one frame at a time

## Status

Accepted.

## Context

A phone's CPU and GPU share one pool, and the system ends an app that goes past its limit: about 6.1 GB on an 11 GB iPhone with the increased memory limit, with no message and the stack in progress lost. ADR-111 plans a stack before its first decode: the stacker's GPU memory, the staging buffers, and each decode at its decoder's measured peak (`io::decode_bytes`).

The plan used to spend what was left on decodes at once, up to four on a phone. Its figures held on the desktop, but on an iPhone a 46-frame, 45 MP JPEG stack decoding four at once peaked about 1 GB over its estimate in pass 2, and the memory left swung by up to 2 GB between frames. With an older stacker that held more on the GPU, the same stack was ended by the system twice. The estimate's error grows with every decode it counts, so the more it planned at once, the less its margin meant.

## Decision

- **One decode at a time on a phone.** Where the stack's budget is shared (`MemoryPool::Shared`: iOS and Android), the next frame decodes once the last is handed over, while the GPU stacks it. A stack with no header to size it by does the same. The peak is then one sum: the stacker's GPU memory, two staging buffers and one decode, and a stack that doesn't fit beside that is refused before it starts. The desktop keeps its decodes at once, sized by source type and a byte budget (ADR-111).

## Alternatives considered

### Two decodes at once, or a cap chosen per phone

Two at once is about twice as fast on a stack the decoder paces, but it counts the decoder's figure twice and needs a fallback to one, so a stack's memory depends on what the app held when it started. A cap per phone would be a number with nothing measured behind it.

### Correcting the decode figures and keeping the search

A measured figure per decoder on each phone would make the search safe again, but its errors would still multiply with the decodes, and the frame-to-frame climb seen on the iPhone is not yet explained. One decode leaves one figure to get right.

## Consequences

- A phone's stack is paced by its decoder: a 45 MP JPEG takes about 220 ms a frame on an iPhone, about twice as long as two at once.
- The phones' `prefetch_bytes` share of what is left is gone; the desktop's read-ahead budget is its setting alone.

## Code

- `crates/deptheos_app/src/runs/session/reading.rs`
- `crates/deptheos_app/src/engine/memory.rs`
- `crates/deptheos_core/src/io/prefetch.rs`
