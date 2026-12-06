#!/usr/bin/env bash
# The app's instrumented tests on the connected phone (android/app/src/androidTest):
# installed over the debug app, then run with `am instrument`. Never Gradle's
# connectedAndroidTest, which uninstalls the app when it ends and so
# deletes its Library.
#
# Usage: script/android-test.sh [CLASS]   (or `just android-test`)
#   CLASS  one test class, such as EngineTest (default: all of them)
set -euo pipefail

cd "$(dirname "$0")/.."
adb="${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools/adb"
export JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
# The debug build's id, and the package its classes are in.
package=com.deptheos.app.debug
classes=com.deptheos.app

(cd android && ./gradlew -q :app:installDebug :app:installDebugAndroidTest)
only=()
[[ -n "${1:-}" ]] && only=(-e class "$classes.$1")
out=$(mktemp -t deptheos-android-test)
"$adb" shell am instrument -w -r ${only[@]+"${only[@]}"} "$package.test/androidx.test.runner.AndroidJUnitRunner" | tee "$out" |
    grep -E '^(OK|FAILURES|Tests run)|INSTRUMENTATION_STATUS: (test|stack)=' | sed 's/INSTRUMENTATION_STATUS: //' || true
grep -q '^OK (' "$out" || { echo "failed: $out" >&2; exit 1; }
