#!/usr/bin/env bash
# The phone apps' rules the compilers don't hold, the same on both (ADR-143,
# ADR-173). `just lint` runs it, and each app's build its own half: the
# Android app's Gradle build and ios/build-xcframework.sh.
#   - The shared pools and detached work only in Blocking: GlobalScope and
#     Dispatchers.IO or Default on Android, Task.detached and
#     DispatchQueue.global on iOS, but iOS's bookmark resolver
#     (Model/Bookmarks.swift) and memory-pressure source
#     (Model/MemoryPressure.swift).
#   - No thread held waiting: runBlocking or a sleep on Android; a
#     semaphore, a group, a queue's sync or a sleep on iOS.
#   - No thread, queue or timer of the app's own but Blocking's and the
#     camera's: Android's peaking thread (camera/FocusPeaking.kt), iOS's
#     capture queues (Camera/CameraController.swift).
#   - iOS: every geometry reading goes through `measure` (ADR-169).
# Comment lines are skipped.
#
# Usage: script/check-phone-rules.sh [android|ios]   (both by default)
set -euo pipefail

cd "$(dirname "$0")/.."
ANDROID=android/app/src/main/kotlin/com/deptheos/app
IOS=ios/DeptheosMobile
failed=0

# rule DIR EXT PATTERN ALLOWED MESSAGE: a line of code in DIR's *.EXT files
# matching PATTERN fails, but in the files ALLOWED matches (paths under DIR).
rule() {
    local dir=$1 ext=$2 pattern=$3 allowed=$4 message=$5 found
    found=$(grep -rnE "$pattern" "$dir" --include="*.$ext" |
        grep -vE '^[^:]+:[0-9]+:[[:space:]]*(//|\*|/\*)' || true)
    if [[ -n "$allowed" ]]; then
        found=$(grep -vE "^$dir/($allowed):" <<<"$found" || true)
    fi
    if [[ -n "$found" ]]; then
        echo "$found" >&2
        echo "error: $message" >&2
        failed=1
    fi
}

android() {
    rule "$ANDROID" kt 'GlobalScope|Dispatchers\.(IO|Default)' 'engine/Blocking\.kt' \
        "GlobalScope or Dispatchers.IO or Default outside engine/Blocking.kt (ADR-143)"
    rule "$ANDROID" kt '(^|[^A-Za-z_])runBlocking|Thread\.sleep' '' \
        "runBlocking or Thread.sleep holds a thread waiting (ADR-143)"
    rule "$ANDROID" kt '(^|[^A-Za-z_.])([Tt]hread|HandlerThread|Timer|fixedRateTimer|timer)[[:space:]]*[({]|Executors\.|ThreadPoolExecutor|newSingleThreadContext|newFixedThreadPoolContext|asCoroutineDispatcher' \
        'engine/Blocking\.kt|camera/FocusPeaking\.kt' \
        "a thread or timer of the app's own outside Blocking and the camera's peaking (ADR-173)"
}

ios() {
    rule "$IOS" swift 'Task\.detached|DispatchQueue\.global' \
        'Engine/Blocking\.swift|Model/Bookmarks\.swift|Model/MemoryPressure\.swift' \
        "Task.detached or DispatchQueue.global outside Blocking, the bookmark resolver and the memory-pressure source (ADR-143)"
    rule "$IOS" swift 'DispatchSemaphore|DispatchGroup|\.sync[[:space:]]*[({]|Thread\.sleep|(^|[^.A-Za-z_])u?sleep[[:space:]]*\(' '' \
        "a semaphore, a group, a queue's sync or a sleep holds a thread waiting (ADR-143)"
    rule "$IOS" swift '(^|[^A-Za-z_.])(Thread|OperationQueue|DispatchQueue|Timer)[[:space:]]*\(|Thread\.detachNewThread|Timer\.(scheduledTimer|publish)' \
        'Engine/Blocking\.swift|Camera/CameraController\.swift' \
        "a thread, queue or timer of the app's own outside Blocking and the camera's capture queues (ADR-143)"
    rule "$IOS" swift 'onGeometryChange' 'Views/Measure\.swift' \
        "onGeometryChange outside Views/Measure.swift; use measure (ADR-169)"
}

case "${1:-}" in
    android) android ;;
    ios) ios ;;
    "") android; ios ;;
    *) echo "usage: $0 [android|ios]" >&2; exit 2 ;;
esac
exit "$failed"
