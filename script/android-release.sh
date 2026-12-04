#!/usr/bin/env bash
# The Android release (`just android-release`): the bundle Play takes,
# dist/Deptheos-<version>-android-arm64.aab, signed with the upload key
# (ADR-175). BUILD_NUMBER is the versionCode (script/build-number.sh), past
# the last upload to Play, which refuses a code it has had. The release
# workflow runs it.
#
# What reads its crashes is kept in ~/DeptheosSymbols/android/<version>-<build>/:
# the engine with its line tables, as native-debug-symbols.zip (the shape
# Play takes), and R8's mapping.txt.
set -euo pipefail

cd "$(dirname "$0")/.."
if [[ ! "${BUILD_NUMBER:-}" =~ ^[1-9][0-9]*$ ]]; then
    echo "error: set BUILD_NUMBER to a number past the last upload to Play and under the release workflow's next run: BUILD_NUMBER=<n> just android-release" >&2
    exit 1
fi
export JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"

(cd android && ./gradlew -q :app:bundleRelease)
out="dist/Deptheos-$(script/version.sh)-android-arm64.aab"
mkdir -p dist
cp android/app/build/outputs/bundle/release/app-release.aab "$out"
echo "==> $out"

# The library build-engine.sh stripped, and the one it stripped it from:
# the same build, by its build id.
abi=arm64-v8a
unstripped="${CARGO_TARGET_DIR:-$PWD/target}/aarch64-linux-android/release/libdeptheos_ffi.so"
shipped="android/app/src/main/jniLibs/$abi/libdeptheos_ffi.so"
ndk="${ANDROID_HOME:-$HOME/Library/Android/sdk}/ndk/$(sed -n 's/^deptheos\.ndk=//p' android/gradle.properties)"
readelf="$(ls -d "$ndk"/toolchains/llvm/prebuilt/*/bin | head -1)/llvm-readelf"
id() { "$readelf" -n "$1" | sed -n 's/.*Build ID: //p'; }
if [[ "$(id "$unstripped")" != "$(id "$shipped")" ]]; then
    echo "error: $unstripped isn't the build of $shipped" >&2
    exit 1
fi

symbols="$HOME/DeptheosSymbols/android/$(script/version.sh)-$BUILD_NUMBER"
rm -rf "$symbols"
mkdir -p "$symbols/$abi"
cp "$unstripped" "$symbols/$abi/"
(cd "$symbols" && zip -qr native-debug-symbols.zip "$abi" && rm -r "$abi")
cp android/app/build/outputs/mapping/release/mapping.txt "$symbols/"
echo "==> Symbols: $symbols"
ls -la "$symbols"
