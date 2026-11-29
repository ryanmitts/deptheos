# ADR-103: The command line: a command per method, paths on stdout, refusals before any work, never over an input

## Status

Accepted.

## Context

`deptheos` runs the engine from a terminal: for shell scripts, batch workflows, and the website's benchmark and figure generators (ADR-160). It ships in every desktop release package (ADR-102). A shell glob can pick up a previous output alongside the frames, and the tool must never overwrite an input photo when it does. A stack can take minutes, so a flag combination that is wrong or does nothing must be refused before any work starts.

## Decision

- **Commands:** `pyramid`, `depth` and `wavelet` stack one bracket; `batch <method> <folders…>` stacks one bracket per folder or splits folders by capture time (ADR-146); `align` writes each frame aligned as a stack of them would be, all one size, into a folder; `sequence grow|turntable` writes numbered frames for a video editor (ADR-147); `redraw` draws one saved render again with its paint through the adjustment and reframe pipeline (ADR-135, ADR-136, ADR-137), exposing the reframe, adjustment sliders, process version and output color space as flags—with camera RAW renders accepting Kelvin white balance, wider output spaces (ProPhoto in 16-bit TIFF or PNG only), or DNG export (which carries reframe and white balance as tags and refuses other sliders and `--space`; ADR-133); `bench` times the methods and aligners. Every stack runs through `Engine::session`, and batch and turntable runs drive `batch::Machine` (ADR-101, ADR-144).
- **One set of flags, typed.** Shared options (`-a/--align`, `-o/--output`, `--bit-depth`, `-j/--jobs` for RAW conversion parallelism, and the rest) are identical across commands, each parsed as a typed `clap` value that maps directly onto the engine's types.
- **A flag that would do nothing is a usage error.** Irrelevant or out-of-range combinations—such as `--jpeg-quality` without JPEG output, `--bit-depth` without TIFF or PNG, `--grid-*` without the grid aligner, DNG Converter flags without `--raw-backend adobe-dng`, dependent adjustment sub-sliders without their parent slider, `--process` without an adjustment, or color flags on a render with no color—fail immediately with exit status 2. Dependent options have no `clap` default so `None` distinguishes omitted flags from explicit defaults.
- **Streams for scripts:** stdout holds only the paths of files written, one per line (`bench` prints its table there instead); progress, warnings and errors go to stderr. `-q` silences progress, `-v` logs the engine's steps at debug level, and `RUST_LOG` overrides both.
- **Exit status:** `0` when everything requested was written; `1` when an error stopped the run or a request was refused (an output matching an input, a folder with no frames); `2` for an unknown or conflicting option, a batch or turntable that finished with failed stacks (it continues without them), or a turntable whose check dropped a stack from the sequence; `130` on Ctrl-C.
- **Ctrl-C:** the first press cancels the engine's root token so the run stops immediately (killing any DNG conversion or codec mid-decode), keeps what it already wrote (marking a sequence manifest incomplete) and cleans up its temporary files. A second press exits at once; the next run sweeps anything left behind.
- **Outputs checked before any frame is read.** An output matching any input frame by file identity (through symlinks, `..` and case-insensitive file systems), or two outputs resolving to the same file, is refused with no override. An output in a missing folder, with an unsupported extension, or `.dng` from non-RAW frames fails the same way. A sweep's `-o` must be a folder. A single stack replaces another existing file at its output path; `batch` and `align` never overwrite an existing file.
- **Globs on Windows** are expanded by `wild`, since `cmd.exe` and PowerShell pass `*` through literally.
- **Parameter sweeps** (`--sweep-radius`, `--sweep-smoothing` on `depth`) align the bracket once and stack every combination from that alignment into the `-o` folder.
- **No Library.** A run writes where `-o` says and never opens a Library, which only the app holding its lock writes (ADR-140); `sequence grow` takes frames, not a render. `redraw` reads one render's folder without the lock so it can run while the app is open, and refuses an output inside that folder.

## Alternatives considered

### `--force` to write over an input

Overwriting a photo of the input bracket is always a mistake (such as running `deptheos pyramid *.jpg -o out.jpg` twice in one folder), and source photos are never modified (ADR-142).

### Warn about an irrelevant flag and continue

Failing with exit status 2 before stacking catches typos and misunderstandings immediately, rather than after a multi-minute GPU run.

## Consequences

- Pipelines can pipe `deptheos` stdout straight to `xargs`, since stdout holds only written paths.
- Every new option that applies only alongside another must be validated up front in the argument checker.

## Code

- `crates/deptheos_cli/src/args.rs`
- `crates/deptheos_cli/src/main.rs`
- `crates/deptheos_cli/src/outputs.rs`
- `crates/deptheos_cli/src/ui.rs`
- `crates/deptheos_cli/src/interrupt.rs`
- `crates/deptheos_cli/src/drive.rs`
- `crates/deptheos_cli/src/batch.rs`
- `crates/deptheos_cli/src/stacking.rs`
- `crates/deptheos_cli/src/align.rs`
- `crates/deptheos_cli/src/redraw.rs`
- `crates/deptheos_cli/src/bench.rs`
- `crates/deptheos_cli/src/sequence/grow.rs`
- `crates/deptheos_cli/src/sequence/turntable.rs`
- `crates/deptheos_cli/src/sequence/store.rs`
