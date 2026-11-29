#!/bin/bash
# Builds the engine (crates/deptheos_ffi) for Android and puts it where the
# app reads it: libdeptheos_ffi.so per ABI in app/src/main/jniLibs/, which
# JNA loads, and the generated Kotlin bindings in app/src/main/kotlin/.
# Run it after any Rust change.
#
#   android/build-engine.sh                   # release
#   PROFILE=dev android/build-engine.sh       # faster to build, no LTO
#   ABIS="arm64-v8a x86_64" android/build-engine.sh  # and the emulator's
#
# Needs the NDK android/gradle.properties names (Android Studio's SDK
# Manager), cargo-ndk and the Rust targets:
#   rustup target add aarch64-linux-android x86_64-linux-android
#   cargo install cargo-ndk
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APP="$ROOT/android/app/src/main"
PROFILE="${PROFILE:-release}"
TARGET_DIR_NAME=$([ "$PROFILE" = dev ] && echo debug || echo "$PROFILE")
ABIS="${ABIS:-arm64-v8a}"
# The app's minSdk: the native libraries are compiled for it too.
API_LEVEL=33

# The NDK, pinned by deptheos.ndk in android/gradle.properties, which the
# app's build uses too: the 16 KB page alignment Play requires is its
# linker's. ANDROID_NDK_HOME may name it elsewhere.
NDK_VERSION=$(sed -n 's/^deptheos\.ndk=//p' "$ROOT/android/gradle.properties")
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$SDK/ndk/$NDK_VERSION}"
found=$(sed -n 's/^Pkg\.Revision *= *//p' "$ANDROID_NDK_HOME/source.properties" 2>/dev/null || true)
if [ "$found" != "$NDK_VERSION" ]; then
    echo "error: the NDK at $ANDROID_NDK_HOME is ${found:-missing}, not $NDK_VERSION; install it with Android Studio's SDK Manager (Show Package Details)" >&2
    exit 1
fi
echo "==> NDK $NDK_VERSION"

cd "$ROOT"

args=()
for abi in $ABIS; do
    args+=(-t "$abi")
done
# The profile the libraries were built in, written once they all are: a
# release build refuses any but release (android/app/build.gradle.kts).
MARKER="$APP/jniLibs/engine-profile"
rm -f "$MARKER"
echo "==> cargo ndk ($PROFILE) for $ABIS"
cargo ndk "${args[@]}" -P "$API_LEVEL" -o "$APP/jniLibs" \
    build --profile "$PROFILE" -p deptheos_ffi --lib
# The copies lose their debug info (a dev build's is most of its size); the
# target folder keeps it, for symbolizing a crash (script/android-release.sh
# keeps a release's).
bin="$(ls -d "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin | head -1)"
find "$APP/jniLibs" -name '*.so' -exec "$bin/llvm-strip" --strip-debug {} +

# Play refuses a library whose LOAD segments aren't aligned to 16 KB pages.
for so in "$APP"/jniLibs/*/*.so; do
    for align in $("$bin/llvm-readelf" -lW "$so" | awk '$1 == "LOAD" { print $NF }'); do
        if (( align < 16384 )); then
            echo "error: $so has a LOAD segment aligned to $align, under 16 KB" >&2
            exit 1
        fi
    done
done
echo "$PROFILE" > "$MARKER"

# The bindings come from the unstripped library's metadata. They replace the
# folder only when they changed, so Gradle doesn't recompile the same
# Kotlin; the folder holds only generated bindings, so a renamed file can't
# linger beside its replacement.
first_abi=${ABIS%% *}
case "$first_abi" in
    arm64-v8a) triple=aarch64-linux-android ;;
    x86_64) triple=x86_64-linux-android ;;
    *) echo "error: unknown ABI $first_abi" >&2; exit 1 ;;
esac
LIB="${CARGO_TARGET_DIR:-$ROOT/target}/$triple/$TARGET_DIR_NAME/libdeptheos_ffi.so"
echo "==> Kotlin bindings"
fresh="$(mktemp -d)"
trap 'rm -rf "$fresh"' EXIT
cargo run -q -p deptheos_ffi --features bindgen --bin uniffi-bindgen-kotlin -- \
    generate --library "$LIB" --language kotlin --no-format --out-dir "$fresh"
if diff -rq "$fresh/uniffi" "$APP/kotlin/uniffi" >/dev/null 2>&1; then
    echo "    unchanged"
else
    rm -rf "$APP/kotlin/uniffi"
    mkdir -p "$APP/kotlin"
    mv "$fresh/uniffi" "$APP/kotlin/uniffi"
fi

echo "==> Done"
find "$APP/jniLibs" -name '*.so' -exec ls -la {} +
find "$APP/kotlin/uniffi" -name '*.kt'
