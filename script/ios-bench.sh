#!/usr/bin/env bash
# Rerun the site's iPhone stacking times on a connected device, into
# web/measured/benchmarks/<label>-<stack>-<format>.json:
#
#   script/ios-bench.sh ["device name"] ["label"] ["file prefix"]
#
# RyPhone Pro and iPhone 18 Pro by default; the prefix is the label's
# (iphone-18-pro), or e.g. ipad-pro-m5 for "iPad Pro 13\" (M5)".
#
# The frames are folders in the app's Documents, copied there once:
# hornet (66 JPEGs), pcb1 (200 JPEGs) and pcb1-cr3 (200 CR3s), e.g.
#   xcrun devicectl device copy to --device <id> --domain-type appDataContainer \
#     --domain-identifier com.deptheos.DeptheosApp --source <folder> --destination Documents/hornet
# It builds the engine in release and the app in Debug (for its `-Benchmark`
# automation), installs it, and times each stack as the Benchmark page's
# Standard mode does: three runs, 30 s idle before each. The device must be
# unlocked and plugged in.
set -euo pipefail

device_name=${1:-RyPhone Pro}
label=${2:-iPhone 18 Pro}
prefix=${3:-}
bundle=com.deptheos.DeptheosApp
repo=$(cd "$(dirname "$0")/.." && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

xcrun devicectl list devices --json-output "$work/devices.json" >/dev/null
device=$(python3 -I - "$work/devices.json" "$device_name" <<'EOF'
import json, sys
devices = json.load(open(sys.argv[1]))["result"]["devices"]
named = [d for d in devices if d["deviceProperties"]["name"] == sys.argv[2]]
print(named[0]["hardwareProperties"]["udid"] if named else "")
EOF
)
[ -n "$device" ] || { echo "error: no device named $device_name" >&2; exit 1; }

echo "==> engine (release)"
"$repo/ios/build-xcframework.sh"
echo "==> app for $device_name"
xcodebuild -project "$repo/ios/DeptheosMobile.xcodeproj" -scheme DeptheosMobile -configuration Debug \
    -destination "id=$device" -derivedDataPath "$work/dd" -allowProvisioningUpdates build -quiet
xcrun devicectl device install app --device "$device" "$work/dd/Build/Products/Debug-iphoneos/DeptheosMobile.app" >/dev/null

container=(--device "$device" --domain-type appDataContainer --domain-identifier "$bundle")
echo "==> timing on $device_name (about 15 minutes)"
run=$(date +%s)
xcrun devicectl device process launch --terminate-existing --device "$device" "$bundle" -- \
    -Benchmark hornet,pcb1,pcb1-cr3 -BenchRun "$run" -BenchLabel "$label" -BenchRepeats 3 -BenchCool 30 >/dev/null
# DONE names this run once every stack has run: "<run> ok" or what failed.
done_line() {
    xcrun devicectl device copy from "${container[@]}" --source Documents/bench-out/DONE \
        --destination "$work/DONE" >/dev/null 2>&1 && cat "$work/DONE"
}
until [[ "$(done_line)" == "$run "* ]]; do
    sleep 30
done
if [ "$(cat "$work/DONE")" != "$run ok" ]; then
    echo "error: the benchmark failed: $(cat "$work/DONE")" >&2
    exit 1
fi
mkdir "$work/out"
xcrun devicectl device copy from "${container[@]}" --source Documents/bench-out \
    --destination "$work/out" >/dev/null
for record in "$work"/out/*.json; do
    name=$(basename "$record")
    if [ -n "$prefix" ]; then
        name=$(python3 -I - "$record" "$prefix" <<'EOF'
import json, sys
record = json.load(open(sys.argv[1]))
print(f"{sys.argv[2]}-{record['stack']['name']}-{record['stack']['format'].lower()}.json")
EOF
)
    fi
    cp "$record" "$repo/web/measured/benchmarks/$name"
    echo "wrote web/measured/benchmarks/$name"
done
