# ADR-113: Golden references hold each stacker's output within a GPU's rounding, and the Rust tests run on the developer's GPU and on CI's software GPUs, one integration-test binary per crate

## Status

Accepted.

## Context

Synthetic property tests check behavior such as sharpness recovery and footprint masking, but refactors of accumulators, shader composition or stacker state machines must be shown not to change output on any GPU backend, despite differences in fast math, rounding and FMA fusion.

Nearly all engine and desktop tests need a GPU adapter: stackers and goldens, GPU DNG rendering (ADR-130), warps, session tests and headless desktop window tests. Without an adapter, tests skip via `GpuContext::new_or_skip`, so a CI runner without a GPU would pass while skipping most of the suite. Software rendering is slow on full-size stacks, but test frames are small. Locally, rebuild speed matters because each integration-test binary relinks `wgpu`, the shader compiler and native C++ libraries.

## Decision

### Golden references

- Each stacker (Pyramid, Depth, Wavelet) stacks a fixed four-frame synthetic bracket (including one aligned frame with exposure correction and one left-out frame) at multiple settings and compares both the result and the frame or depth map against 16-bit PNG references in `crates/deptheos_core/tests/goldens/`.
- An output passes when at most 0.1% of pixels differ by more than one 8-bit step in a channel (near-tie winner flips) and the remaining pixels stay at or above 75 dB PSNR. Reruns on the same GPU reach ~110 dB, while a 0.1% exposure error or 0.002 px warp shift drops PSNR to 70–74 dB.
- `just bless-goldens` (`DEPTHEOS_BLESS_GOLDENS=1`) updates references in the same commit as an intentional change.
- CPU-side input decoding is pinned exactly with hashes at the input stage (ADR-132).

### Where the tests run

- **Local GPU suite.** The Rust suite runs locally on the developer's GPU through `justfile` recipes, kept fast by the per-user native library cache (ADR-134).
- **One integration-test binary per crate.** `tests/integration/main.rs` combines test modules in `deptheos_core` and `deptheos_app`. Only tests needing process isolation are separate binaries—for example, tests that measure process-wide Metal peak memory, install the global logger, initialize rayon's global pool, or swap the process-wide host decoder.
- **End-to-end tests with real frames.** `crates/deptheos_e2e` and `e2e.toml` drive real brackets through every app: desktop (`just e2e`), iOS in the Simulator (`just e2e-ios`) and Android on a device or emulator (`just e2e-android`, `EndToEndTest`). Mobile runs use scaled frame sets where needed for Simulator limits (ADR-110), scaling crop coordinates axis by axis. Cases can apply adjustments, reframes and export spaces, verifying format, bit depth, metadata tags (ADR-133), color space and visual match against human-blessed quarter-scale references stored outside the repo (`~/DeptheosE2E`) within a GPU-rounding PSNR threshold.
- **Mobile bridge and instrumentation tests.** `crates/deptheos_ffi` is tested from Rust; iOS runs UI tests (`ios/DeptheosMobileUITests`) driven via debug launch arguments; Android runs instrumented tests (`EndToEndTest`, `EngineTest`, `DecoderTest`) covering the UniFFI bridge, decoder and full app flows.
- **GitHub Actions.** `tests.yml` runs the workspace under `cargo-nextest` on macOS, Windows and Linux, plus website parameter checks. Windows (WARP) and Linux (lavapipe) run GPU tests on software adapters (`DEPTHEOS_SOFTWARE_GPU=1`) with `DEPTHEOS_REQUIRE_GPU=1` so skipping fails the job; macOS VMs may skip when no Metal adapter is exposed. `web.yml` checks notices and runs website typechecks, unit tests and builds without compiling Rust. `release.yml` validates tags, notices, design tokens and website parameters before building native packages.
- **Website browser checks** (`just web-smoke`) run locally against a live Vite server in headless Chrome.

## Alternatives considered

### Visual checks, property tests, or exact output hashes

Visual and property tests miss subtle regressions. Exact hashes fail across GPU vendors and software renderers due to rounding differences.

### Float or 8-bit references, or larger test frames

Raw `f32` references double repo bloat without helping accuracy, while 8-bit references round by up to half the failure threshold. Larger synthetic frames inflate git history with incompressible noise.

### GPU tests only on developer hardware

Windows or Linux breakage would go unseen until release testing. Software adapters are slow on full photos, but under-1 MP test frames finish within nextest's five-minute CI timeout.

### One integration-test binary per file

Splitting `deptheos_core`'s integration tests across separate binaries triggered 25 relinks after every edit; consolidating into one binary cut relinks to 9 and nearly halved compile-and-run time.

## Consequences

- Refactors meant to preserve output are verified by golden tests; intentional algorithm changes re-bless goldens in the same commit.
- Changes smaller than the golden tolerance go unseen by goldens.
- New integration tests join their crate's `tests/integration/` module unless they require process isolation.
- Tests needing a GPU skip through `GpuContext::skip_test` so `DEPTHEOS_REQUIRE_GPU=1` catches unexpected skips in CI.
- Hardware performance, memory and real GPU drivers on Windows, Linux, iOS and Android are still verified on physical devices before release (ADR-102).

## Code

- `crates/deptheos_core/tests/integration/main.rs`
- `crates/deptheos_core/tests/integration/golden.rs`
- `crates/deptheos_core/tests/goldens/`
- `crates/deptheos_core/src/io/input.rs`
- `crates/deptheos_gpu/src/context.rs`
- `crates/deptheos_e2e/`
- `e2e.toml`
- `crates/deptheos_gpui/src/test_support.rs`
- `crates/deptheos_gpui/src/app/tests/e2e.rs`
- `ios/DeptheosMobile/Views/Automation.swift`
- `script/e2e-ios.sh`
- `script/e2e-android.sh`
- `android/app/src/androidTest/kotlin/com/deptheos/app/EndToEndTest.kt`
- `android/app/src/androidTest/kotlin/com/deptheos/app/EngineTest.kt`
- `android/app/src/androidTest/kotlin/com/deptheos/app/DecoderTest.kt`
- `.github/workflows/tests.yml`
- `.github/workflows/web.yml`
- `.github/workflows/release.yml`
- `.config/nextest.toml`
- `justfile`
