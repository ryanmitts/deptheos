# Deptheos's commands, in one place. `just` lists them; `just <name>` runs
# one; `just -n <name>` prints what it would run without running it.
# Every recipe is a command you can also run by hand.

# List the commands
[private]
default:
    @just --list --unsorted

# ---------------------------------------------------------------- run

# Run the desktop app (release build)
[group('run')]
desktop:
    cargo run --release -p deptheos_gpui --bin deptheos-gui

# Run the desktop app, debug build with Verbose Logging's debug lines
[group('run')]
desktop-debug:
    RUST_LOG=debug cargo run -p deptheos_gpui --bin deptheos-gui

# Crash the desktop app on purpose, on a scratch home: `just crash panic`, `just crash fault release` (docs/crash-testing.md)
[group('run')]
crash kind profile="debug": (desktop-build profile)
    mkdir -p target/crash-home
    HOME="$PWD/target/crash-home" DEPTHEOS_CRASH={{quote(kind)}} target/{{profile}}/deptheos-gui

# Run the desktop app on `just crash`'s scratch home, to save what a crash left (docs/crash-testing.md)
[group('run')]
crash-home profile="debug": (desktop-build profile)
    mkdir -p target/crash-home
    HOME="$PWD/target/crash-home" target/{{profile}}/deptheos-gui

[private]
desktop-build profile:
    cargo build {{ if profile == "release" { "--release" } else if profile == "debug" { "" } else { error("profile is debug or release") } }} -p deptheos_gpui --bin deptheos-gui

# Run the command line tool: `just cli pyramid ~/shots/bee -o bee.tif`
[group('run')]
cli *args:
    cargo run --release -q -p deptheos_cli -- {{args}}

# Run the website at localhost:5173
[group('run')]
web:
    cd web && npm run dev

# Run the website reachable from a phone on this network
[group('run')]
web-lan:
    cd web && npm run dev:lan

# ---------------------------------------------------------------- test

# The fast tests: the batch machine, stackers, small crates, native codecs, phones' bridge, desktop, command line, website
[group('test')]
check: test-batch test-core test-small test-native test-ffi test-desktop test-tools web-check

# The batch machine's table tests (milliseconds)
[group('test')]
test-batch:
    cargo test -p deptheos_app --lib batch

# The shared app layer, all of it, with its integration tests
[group('test')]
test-app:
    cargo test -p deptheos_app --lib --tests

# The stackers, image loading and saving, and the color render
[group('test')]
test-core:
    cargo test -p deptheos_core -p deptheos_render

# Adjust's values, the aligner, the GPU device, opening a frame and the diagnostic log
[group('test')]
test-small:
    cargo test -p deptheos_adjust -p deptheos_aligner -p deptheos_gpu -p deptheos_open -p deptheos_logs

# The native codecs: the DNG SDK and LibRaw
[group('test')]
test-native:
    cargo test -p deptheos_dng -p deptheos_raw

# The phones' bridge
[group('test')]
test-ffi:
    cargo test -p deptheos_ffi

# The desktop app, on the GPU (seconds)
[group('test')]
test-desktop:
    cargo test -p deptheos_gpui

# The command line tool
[group('test')]
test-tools:
    cargo test -p deptheos_cli

# One test or group by name, in any crate: `just test retouch`
[group('test')]
test name:
    cargo test --workspace -- {{name}}

# Accept the stackers' current golden outputs as their references (crates/deptheos_core/tests/goldens)
[group('test')]
bless-goldens:
    DEPTHEOS_BLESS_GOLDENS=1 cargo test -p deptheos_core --test integration output_is_pinned

# The user-facing sentences: every message's id and wording, both apps
[group('test')]
test-words:
    cargo test -p deptheos_app --lib words
    cargo test -p deptheos_gpui --bin deptheos-gui words

# The process's memory through a session's steps, from a folder of frames (crates/deptheos_ffi/examples/footprint.rs)
[group('test')]
footprint folder:
    cargo run --release -p deptheos_ffi --features examples --example footprint -- {{quote(folder)}}

# Adjust at 45 MP against its frame budgets (ADR-138): synthetic, or a RAW given
[group('test')]
adjust-bench *raw:
    cargo run --release -p deptheos_app --features examples --example adjust_bench -- {{raw}}

# Fixed Adjust sessions replayed and timed into a results folder: this machine, or `android` for the connected phone, whose app it never touches
[group('test')]
[positional-arguments]
adjust-replay out on='mac' *args:
    script/adjust-replay.sh "$@"

# The benches, probes and iOS smoke run still build
[group('test')]
test-examples:
    cargo check -p deptheos_aligner -p deptheos_core -p deptheos_dng -p deptheos_gpu -p deptheos_raw --features examples --examples
    cargo check -p deptheos_app --features examples --examples
    cargo check -p deptheos_ffi --features examples --examples

# The website: types and tests
[group('test')]
web-check:
    cd web && npm run typecheck && npm test

# The website in a real browser (start `just web` first)
[group('test')]
web-smoke url="http://localhost:5173":
    cd web && npx tsx scripts/smoke.ts {{url}} && npx tsx scripts/touch-check.ts {{url}}

# Both phone apps compiled against the bridge as it is (minutes): it checked for Android and the Kotlin built on its bindings, then `ios-engine` and `ios-build`
[group('test')]
phones: && ios-engine ios-build
    script/check-android-bridge.sh

# The camera rig tool
[group('test')]
test-stackrig:
    cd tools/stackrig && swift test

# ---------------------------------------------------------------- tidy

# Format all the Rust
[group('tidy')]
fmt:
    cargo fmt --all

# Lint all the Rust, tests included, check its formatting, the phone apps' thread rules, and that no doc or comment names a file that doesn't exist
[group('tidy')]
lint: check-paths
    script/check-phone-rules.sh
    cargo clippy --workspace --tests -- -D warnings
    cargo fmt --all --check

# Fail on a doc or comment naming a file that isn't in the repository (exceptions in script/check-paths.allow)
[group('tidy')]
check-paths:
    python3 script/check-paths.py

# Every lifecycle in the code, by its `Lifecycle:` doc line
[group('tidy')]
lifecycles:
    git grep -n 'Lifecycle:' -- crates ios android/app/src web/src tools

# Write the apps' colors from design/tokens.json (design/README.md); `just tokens --check` fails on one out of date
[group('tidy')]
tokens *args:
    node script/tokens.mjs {{args}}

# ---------------------------------------------------------------- iOS

# Rebuild the Rust engine for iOS (after any engine change)
[group('ios')]
ios-engine:
    PROFILE=dev ios/build-xcframework.sh

# Build the iOS app for the Simulator
[group('ios')]
ios-build:
    xcodebuild -project ios/DeptheosMobile.xcodeproj -scheme DeptheosMobile \
        -destination 'generic/platform=iOS Simulator' CODE_SIGNING_ALLOWED=NO build -quiet

# The website's iPhone stacking times, on a connected device (script/ios-bench.sh says what it needs)
[group('ios')]
ios-bench device="RyPhone Pro" label="iPhone 18 Pro" prefix="":
    script/ios-bench.sh "{{device}}" '{{label}}' "{{prefix}}"

# The viewer's controls hide, zoom and come back with a camera faked at the top and either side (LayoutTests)
[group('ios')]
ios-layout device="iPad Pro 13-inch (M5)":
    xcodebuild -project ios/DeptheosMobile.xcodeproj -scheme DeptheosMobile \
        -destination 'platform=iOS Simulator,name={{device}}' \
        -only-testing:DeptheosMobileUITests/LayoutTests test -quiet

# ---------------------------------------------------------------- Android

# Rebuild the Rust engine for Android and its Kotlin bindings (after any engine change)
[group('android')]
android-engine:
    PROFILE=dev android/build-engine.sh

# The release, as the release workflow builds it: the bundle Play takes, numbered past the last upload: `BUILD_NUMBER=12 just android-release` (ADR-175)
[group('android')]
android-release:
    script/android-release.sh

# The debug app (Deptheos Debug, com.deptheos.app.debug), built (the engine first), installed and opened on the connected phone
[group('android')]
android-app:
    cd android && JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}" ./gradlew -q :app:installDebug
    "${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools/adb" shell am start -n com.deptheos.app.debug/com.deptheos.app.MainActivity

# Android lint over the app's own code (the engine built first)
[group('android')]
android-lint:
    cd android && JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}" ./gradlew -q :app:lintDebug

# The app's JVM tests (android/app/src/test), no phone needed (the engine built first; one class: just android-unit LatestLoadTest)
[group('android')]
android-unit class="":
    cd android && JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}" ./gradlew -q :app:testDebugUnitTest {{ if class == "" { "" } else { "--tests '*." + class + "'" } }}

# The instrumented tests on the connected phone, over the installed app, its Library kept (one class: just android-test EngineTest)
[group('android')]
android-test class="":
    script/android-test.sh {{quote(class)}}

# ---------------------------------------------------------------- release

# The workspace version
[group('release')]
version:
    @script/version.sh

# Build Deptheos.app and its DMG, signed and notarized: `just bundle-mac --no-notarize`
[group('release')]
bundle-mac *args:
    script/bundle-mac.sh {{args}}

# Build the Linux tarball, .deb and .rpm
[group('release')]
bundle-linux arch="":
    script/bundle-linux.sh {{arch}}

# Time three reference stacks with the release CLI, with their peak memory (docs/releasing.md)
[group('release')]
baselines sets="~/Desktop/sample_images":
    script/baselines.sh {{sets}}

# The full source with the LibRaw submodule, as a release attaches it: dist/Deptheos-<version>-source.tar.gz
[group('release')]
source-tarball:
    script/source-tarball.sh

# What lightcraft changed in the files the sliders take from (ADR-137)
[group('tidy')]
upstream *rev:
    script/upstream.sh {{rev}}

# Regenerate THIRD_PARTY_NOTICES.txt
[group('release')]
notices:
    script/notices.sh

# List the Android app's Java and Kotlin libraries for the notices (then `just notices`)
[group('release')]
android-licenses:
    script/android-licenses.sh

# Check THIRD_PARTY_NOTICES.txt is up to date
[group('release')]
notices-check:
    script/notices.sh --check

# Check the bundled sample stacks are here whole
[group('release')]
samples-check:
    script/sample-check.sh

# Build the website
[group('release')]
web-build:
    cd web && npm run build

# Deploy the website
[group('release')]
web-deploy:
    cd web && npm run deploy

# The desktop app's website screenshots into ~/DeptheosShots, on a scratch HOME (screen unlocked); then `web/scripts/make-shots.sh`
[group('release')]
shots-desktop:
    SHOTS_SCRATCH="${SHOTS_SCRATCH:-${TMPDIR:-/tmp}/deptheos-shots}" web/scripts/shots/desktop.sh

# The iPhone and iPad website screenshots into ~/DeptheosShots on the Shots simulators (`just ios-engine` first): `just shots-ios iphone-adjust`
[group('release')]
shots-ios *names:
    web/scripts/shots/ios.sh {{names}}

# The Android website screenshots into ~/DeptheosShots from the debug app on the connected phone (`just android-app` first; ANDROID_SERIAL picks the phone)
[group('release')]
shots-android:
    web/scripts/shots/android.sh

# Apply .github/labels.tsv to the public repository's issue labels (makes or updates; removes none)
[group('release')]
labels repo="ryanmitts/deptheos":
    #!/usr/bin/env bash
    set -euo pipefail
    grep -v '^#' .github/labels.tsv | while IFS=$'\t' read -r name color description; do
        [[ -n "$name" ]] || continue
        gh label create "$name" --repo {{quote(repo)}} --color "$color" --description "$description" --force </dev/null
    done
