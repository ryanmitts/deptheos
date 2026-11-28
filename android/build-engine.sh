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
# Needs the NDK (Android Studio's SDK Manager), cargo-ndk and the Rust
# targets:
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

# The NDK: ANDROID_NDK_HOME, else the newest under the SDK.
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
if [ -z "${ANDROID_NDK_HOME:-}" ]; then
    ndk=$(ls -d "$SDK"/ndk/*/ 2>/dev/null | sort -V | tail -1)
    if [ -z "$ndk" ]; then
        echo "error: no NDK under $SDK/ndk; install one with Android Studio's SDK Manager" >&2
        exit 1
    fi
    export ANDROID_NDK_HOME="${ndk%/}"
fi
echo "==> NDK $ANDROID_NDK_HOME"

cd "$ROOT"

args=()
for abi in $ABIS; do
    args+=(-t "$abi")
done
echo "==> cargo ndk ($PROFILE) for $ABIS"
cargo ndk "${args[@]}" -P "$API_LEVEL" -o "$APP/jniLibs" \
    build --profile "$PROFILE" -p deptheos_ffi --lib
# The copies lose their debug info (a dev build's is most of its size); the
# target folder keeps it, for symbolizing a crash.
strip="$(ls -d "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin | head -1)/llvm-strip"
find "$APP/jniLibs" -name '*.so' -exec "$strip" --strip-debug {} +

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
