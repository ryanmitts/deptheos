#!/usr/bin/env bash
# Replays fixed Adjust sessions (crates/deptheos_app/examples/adjust_replay.rs)
# and writes every sample to a new file in a folder, with the build and the
# temperature state. On the phone it is a program of its own in
# /data/local/tmp: nothing is installed, and the app and its Library are
# never touched.
#
# Usage: script/adjust-replay.sh OUT [mac|android] [OPTIONS]   (or `just adjust-replay`)
#   OUT      the results' folder, outside the repo
#   OPTIONS  the example's: --size 8256x5504, --only TEXT, --memory
set -euo pipefail

out="$1"
on="${2:-mac}"
shift $(($# < 2 ? $# : 2))
mkdir -p "$out"
out="$(cd "$out" && pwd)"
cd "$(dirname "$0")/.."

commit=$(git rev-parse --short HEAD 2>/dev/null || echo unknown)
changed=$(git status --porcelain -- crates Cargo.toml Cargo.lock 2>/dev/null | wc -l | tr -d ' ')
file="$out/$on-$commit-$(date +%Y%m%d-%H%M%S).json"
build=(build --release -p deptheos_app --features examples --example adjust_replay)
notes=(--note "commit=$commit" --note "engine_files_changed=$changed"
    --note profile=release --note "lto=true (Cargo.toml)")

case "$on" in
mac)
    cargo "${build[@]}"
    thermal() { pmset -g therm 2>/dev/null | grep -v '^$' | paste -sd ';' - || echo unknown; }
    power=$(pmset -g batt 2>/dev/null | head -1 || echo unknown)
    notes+=(--note "os=$(sw_vers -productVersion 2>/dev/null || uname -sr)" --note "power=$power")
    notes+=(--note "thermal_at_start=$(thermal)")
    "${CARGO_TARGET_DIR:-target}/release/examples/adjust_replay" --out "$file" "${notes[@]}" "$@"
    ;;
android)
    adb="${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools/adb"
    ndk=$(sed -n 's/^deptheos\.ndk=//p' android/gradle.properties)
    export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Library/Android/sdk}/ndk/$ndk}"
    cargo ndk -t arm64-v8a -P 33 "${build[@]}"
    thermal() { "$adb" shell dumpsys thermalservice | sed -n 's/^Thermal Status: //p' | tr -d '\r'; }
    there=/data/local/tmp/deptheos-adjust-replay
    "$adb" shell "rm -rf $there && mkdir -p $there"
    trap '"$adb" shell rm -rf "$there"' EXIT
    "$adb" push -q "${CARGO_TARGET_DIR:-target}/aarch64-linux-android/release/examples/adjust_replay" "$there/"
    runtime=$(find "$ANDROID_NDK_HOME/toolchains" -path '*aarch64-linux-android/libc++_shared.so' | head -1)
    "$adb" push -q "$runtime" "$there/"
    notes+=(--note "os=Android $("$adb" shell getprop ro.build.version.release | tr -d '\r')")
    notes+=(--note "model=$("$adb" shell getprop ro.product.model | tr -d '\r')")
    notes+=(--note "thermal_at_start=$(thermal)")
    quoted=$(printf '%q ' "${notes[@]}" "$@")
    "$adb" shell "cd $there && TMPDIR=$there LD_LIBRARY_PATH=$there ./adjust_replay --out results.json $quoted"
    "$adb" pull -q "$there/results.json" "$file"
    ;;
*)
    echo "mac or android, not $on" >&2
    exit 2
    ;;
esac
echo "temperature state at the end: $(thermal)" | tee "${file%.json}.end.txt"
echo "$file"
