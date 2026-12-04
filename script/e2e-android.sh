#!/usr/bin/env bash
# The Android end-to-end test: a set of real frames through the app on the
# phone over adb (android/app/src/androidTest/…/EndToEndTest.kt: Stack,
# each export, Retouch, Export), then every file it exported checked by
# e2e-check, the same checks the desktop's and iOS's tests make
# (crates/deptheos_e2e).
#
# Usage: script/e2e-android.sh CASE [--bless]   (or `just e2e-android CASE`)
#   CASE     a case of e2e.toml that runs on Android: its set, method,
#            settings, exports and whether it paints
#   --bless  sign this run's pictures off as the case's references
#
# Environment:
#   ANDROID_SERIAL           the phone, when more than one is connected
#   DEPTHEOS_E2E_OUT         where the exports are kept (default: a temporary folder)
#   DEPTHEOS_E2E_REFERENCES  the pictures signed off (default ~/DeptheosE2E/references)
#   DEPTHEOS_E2E_SETS        overrides e2e.toml's folder of sets
#
# The run is handed to the app by the test's runner (E2ERunner) in place
# of iOS's launch environment, and keeps a Library of its own, emptied as
# it starts, so the phone's Library is never touched (model/E2E.kt). The
# Gradle build builds the engine first (`just android-engine`).
set -euo pipefail

cd "$(dirname "$0")/.."

case_name=""
bless=()
while (($#)); do
    case "$1" in
        --bless) bless=(--bless) ;;
        -*) echo "unknown option $1" >&2; exit 2 ;;
        *) case_name="$1" ;;
    esac
    shift
done
[[ -n "$case_name" ]] || { sed -n '2,22p' "$0" >&2; exit 2; }

adb="${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools/adb"
export JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
# The debug build's id, and the package its classes are in.
package=com.deptheos.app.debug
classes=com.deptheos.app
# Pushed to the shell's folder, then copied into the app's cache, which only the app (and run-as) can reach.
staging=/data/local/tmp/deptheos-e2e
device="/data/user/0/$package/cache/e2e"

echo "== checker"
cargo build -q -p deptheos_e2e
json=$(target/debug/e2e-check case "$case_name" --android)
field() { python3 -c "import json,sys; v=json.loads(sys.argv[1])[sys.argv[2]]; print(' '.join(v) if isinstance(v,list) else v)" "$json" "$1"; }
[[ " $(field on) " == *" android "* ]] || { echo "case $case_name doesn't run on Android (its \`on\` in e2e.toml)" >&2; exit 2; }
set_dir=$(field setDir)
[[ -d "$set_dir" ]] || { echo "no frames at $set_dir" >&2; exit 2; }
"$adb" get-state >/dev/null || { echo "no phone: connect one with USB debugging on" >&2; exit 2; }

out="${DEPTHEOS_E2E_OUT:-$(mktemp -d -t deptheos-e2e)}/$case_name/android"
references="${DEPTHEOS_E2E_REFERENCES:-$HOME/DeptheosE2E/references}/$case_name"
rm -rf "$out"
frames="$out/frames/$(basename "$set_dir")"
mkdir -p "$frames" "$out/exports"
# The frames the checker reads (not a folder's Thumbs.db or a zip), as
# e2e-check lists them.
python3 -c "import json,sys; print('\0'.join(json.loads(sys.argv[1])['frames']), end='')" "$json" |
    xargs -0 -I{} cp -p {} "$frames/"
printf '%s' "$json" >"$out/case.json"

echo "== app and test"
(cd android && ./gradlew -q :app:installDebug :app:installDebugAndroidTest)

echo "== the frames, to the phone"
"$adb" shell rm -rf "$staging"
"$adb" shell mkdir -p "$staging/frames" "$staging/exports"
"$adb" push -q "$frames" "$staging/frames/"
"$adb" push -q "$out/case.json" "$staging/case.json"
"$adb" shell run-as "$package" sh -c "'rm -rf cache/e2e && mkdir -p cache/e2e && cp -r $staging/. cache/e2e/'"
"$adb" shell rm -rf "$staging"

echo "== the test, on $case_name"
# A stack asks to post its progress the first time: allowed for the run, as the phone had it after.
notify=android.permission.POST_NOTIFICATIONS
allowed=$("$adb" shell dumpsys package "$package" | grep -c "$notify: granted=true" || true)
"$adb" shell pm grant "$package" "$notify"
"$adb" logcat -c
# Read as it comes: a long run outgrows the phone's log buffer.
"$adb" logcat -s Deptheos >"$out/log.txt" &
logcat=$!
status=0
"$adb" shell am instrument -w -r -e e2e "$device" -e class "$classes.EndToEndTest" \
    "$package.test/$classes.E2ERunner" >"$out/instrument.txt" || status=$?
kill "$logcat" 2>/dev/null || true
"$adb" exec-out run-as "$package" tar -cf - -C cache/e2e/exports . | tar -xf - -C "$out/exports"
# The run's frames and Library go; the phone's own Library stays.
"$adb" shell run-as "$package" rm -rf cache/e2e files/E2E || true
((allowed > 0)) || "$adb" shell pm revoke "$package" "$notify" || true
if ((status != 0)) || ! grep -q '^OK (1 test)' "$out/instrument.txt" || grep -q 'AssumptionViolated' "$out/instrument.txt"; then
    grep -E 'INSTRUMENTATION_STATUS: stack=|Error|Exception|FAILURES' "$out/instrument.txt" | head -20 >&2 || true
    echo "the test failed: $out/instrument.txt, the app's log in $out/log.txt" >&2
    exit 1
fi

echo "== the exports"
target/debug/e2e-check notes "$frames" "$out/exports" --case "$case_name" --android --references "$references" ${bless[@]+"${bless[@]}"}
echo "exports in $out/exports"
