#!/usr/bin/env bash
# The app's rules the compiler doesn't hold (ADR-143, ADR-173), checked by
# every Gradle build as ios/build-xcframework.sh checks iOS's:
#   - GlobalScope and Dispatchers.IO only in engine/Blocking.kt: the app's
#     blocking work goes through Blocking.
#   - No thread of the app's own but Blocking's pools and the camera's
#     peaking thread (camera/FocusPeaking.kt).
# Comment lines are skipped.
set -euo pipefail

cd "$(dirname "$0")/app/src/main/kotlin/com/deptheos/app"

code() { grep -rnE "$1" . --include='*.kt' | grep -vE '^[^:]+:[0-9]+:[[:space:]]*(//|\*|/\*)' || true; }

failed=0
found=$(code 'GlobalScope|Dispatchers\.IO' | grep -vE '^\./engine/Blocking\.kt:' || true)
if [[ -n "$found" ]]; then
    echo "$found" >&2
    echo "error: GlobalScope or Dispatchers.IO outside engine/Blocking.kt (ADR-143)" >&2
    failed=1
fi
found=$(code '(^|[^A-Za-z_])([Tt]hread|HandlerThread|Timer)[[:space:]]*[({]|Executors\.|ThreadPoolExecutor|newSingleThreadContext|newFixedThreadPoolContext|asCoroutineDispatcher' |
    grep -vE '^\./(engine/Blocking|camera/FocusPeaking)\.kt:' || true)
if [[ -n "$found" ]]; then
    echo "$found" >&2
    echo "error: a thread of the app's own outside Blocking and the camera's peaking (ADR-173)" >&2
    failed=1
fi
exit "$failed"
