#!/usr/bin/env bash
# The Android half of `just phones`: the bridge (crates/deptheos_ffi) checked
# for the phone's target, its cfg(target_os) code included, and the app's
# Kotlin compiled against bindings generated from the host library, and its
# JVM tests run (android/app/src/test), without building the engine. The
# bindings are the same from either library; the app's own
# (android/build-engine.sh's) are put back after.
set -euo pipefail

cd "$(dirname "$0")/.."
export JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$SDK/ndk/$(sed -n 's/^deptheos\.ndk=//p' android/gradle.properties)}"

echo "==> cargo check for aarch64-linux-android"
cargo ndk -t arm64-v8a -P 33 check -p deptheos_ffi --lib

echo "==> Kotlin bindings from the host library"
cargo build -q -p deptheos_ffi --lib
case "$(uname)" in
    Darwin) lib=libdeptheos_ffi.dylib ;;
    *) lib=libdeptheos_ffi.so ;;
esac
work="$(mktemp -d)"
cargo run -q -p deptheos_ffi --features bindgen --bin uniffi-bindgen-kotlin -- \
    generate --library "${CARGO_TARGET_DIR:-$PWD/target}/debug/$lib" --language kotlin --no-format --out-dir "$work/new"

bindings=android/app/src/main/kotlin/uniffi
restore() {
    if [[ -e "$work/swapped" ]]; then
        rm -rf "$bindings"
        if [[ -d "$work/kept" ]]; then mv "$work/kept" "$bindings"; fi
    fi
    rm -rf "$work"
}
trap restore EXIT
if diff -rq "$work/new/uniffi" "$bindings" >/dev/null 2>&1; then
    echo "    the same as the app's"
else
    echo "    not the app's: compiled in their place, which are put back after"
    touch "$work/swapped"
    if [[ -d "$bindings" ]]; then mv "$bindings" "$work/kept"; fi
    mv "$work/new/uniffi" "$bindings"
fi

echo "==> The app's Kotlin and its tests', and its JVM tests run"
(cd android && ./gradlew -q :app:compileDebugKotlin :app:compileDebugAndroidTestKotlin :app:testDebugUnitTest -Pdeptheos.engine=skip)
