#!/usr/bin/env bash
# The Android release (`just android-release`): the bundle Play takes and an
# APK, signed with the upload key (ADR-175). BUILD_NUMBER is the versionCode
# (script/build-number.sh), past the last upload to Play, which refuses a
# code it has had.
set -euo pipefail

cd "$(dirname "$0")/.."
if [[ ! "${BUILD_NUMBER:-}" =~ ^[1-9][0-9]*$ ]]; then
    echo "error: set BUILD_NUMBER to a number past the last upload to Play: BUILD_NUMBER=<n> just android-release" >&2
    exit 1
fi
export JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"

(cd android && ./gradlew -q :app:bundleRelease :app:assembleRelease)
ls android/app/build/outputs/bundle/release/*.aab android/app/build/outputs/apk/release/*.apk
