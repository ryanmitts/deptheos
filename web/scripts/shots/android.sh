#!/bin/bash
# The Android screenshots for the website, from the debug app (com.deptheos.app.debug, its own
# Library) on a connected phone, driven with adb input and uiautomator dumps. Writes PNGs into
# $SHOTS_SRC (default ~/DeptheosShots), the untouched captures into its android-raw/.
#
#   ANDROID_SERIAL=<serial> web/scripts/shots/android.sh
#
# Needs the phone unlocked and awake (Developer options ▸ Stay awake, on a cable), the debug app
# installed (just android-app) and the Hornet sample in its Library (Library ▸ More ▸ Try a Sample
# Stack ▸ Hornet). One UI ignores SystemUI demo mode, so the status bar is blanked afterwards with
# the row beneath it. HIDE_EDGE=1 hides the Edge panel handle; turning it back on may need
# Settings ▸ Display ▸ Edge panels toggled by hand. Coordinates are for a 1080×2340 screen.
set -euo pipefail
OUT=${SHOTS_SRC:-$HOME/DeptheosShots}
T=$(mktemp -d)
mkdir -p "$OUT/android-raw"
a() { adb ${ANDROID_SERIAL:+-s "$ANDROID_SERIAL"} "$@"; }

dump() { a shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; a exec-out cat /sdcard/ui.xml >"$T/ui.xml"; }
# Center of the first node whose text or content-desc is $1.
find_xy() {
  python3 - "$T/ui.xml" "$1" <<'PY'
import sys, re, xml.etree.ElementTree as E
for n in E.parse(sys.argv[1]).iter('node'):
    if sys.argv[2] in (n.get('text'), n.get('content-desc')):
        a = list(map(int, re.findall(r'\d+', n.get('bounds'))))
        print((a[0] + a[2]) // 2, (a[1] + a[3]) // 2)
        break
PY
}
# Tap a node by label, waiting up to 20 s for it to appear.
tap() {
  for _ in $(seq 1 20); do
    dump; xy=$(find_xy "$1")
    if [ -n "$xy" ]; then a shell input tap $xy; sleep 1; return; fi
    sleep 1
  done
  echo "not found: $1" >&2; exit 1
}
swipe() { a shell input swipe "$@"; sleep 1; }
# Blank the status bar (height $3) with the row beneath it.
clean() {
  ffmpeg -loglevel error -y -i "$1" -filter_complex \
    "[0]split[a][b];[b]crop=iw:1:0:$3,scale=iw:$3[bar];[a][bar]overlay=0:0" "$2"
}
save() {
  sleep 1
  a exec-out screencap -p >"$OUT/android-raw/$1.png"
  clean "$OUT/android-raw/$1.png" "$OUT/$1.png" "${2:-116}"
  echo "$1"
}

# Settings changed below, put back on exit.
rot=$(a shell settings get system accelerometer_rotation)
urot=$(a shell settings get system user_rotation)
edge=$(a shell settings get secure edge_enable)
restore() {
  a shell settings put system user_rotation "$urot"
  a shell settings put system accelerometer_rotation "$rot"
  [ "${HIDE_EDGE:-0}" = 1 ] && a shell settings put secure edge_enable "$edge"
  rm -rf "$T"
}
trap restore EXIT
[ "${HIDE_EDGE:-0}" = 1 ] && a shell settings put secure edge_enable 0

a shell am force-stop com.deptheos.app.debug
a shell am start -n com.deptheos.app.debug/com.deptheos.app.MainActivity >/dev/null
sleep 3
save android-library

tap "Hornet, 1 render"
sleep 2
save android-result

tap Stack
save android-stack-panel
tap Close

tap "View Options"
tap "Depth Map"
sleep 2
save android-depth-map
tap "Close Depth Map"

# Adjust: warmer, a little brighter and punchier, then a 4:5 crop with a golden-section guide.
tap Adjust
swipe 540 2056 640 2056 400            # Temperature
tap Tone
swipe 540 1398 540 900 500             # open the sheet
swipe 540 778 590 778 400              # Exposure
swipe 540 964 640 964 400              # Contrast
swipe 540 1150 420 1150 400            # Highlights
swipe 540 1336 640 1336 400            # Shadows
swipe 540 2002 650 2002 400            # Clarity
swipe 540 220 540 1100 500             # back to half height
save android-adjust
swipe 900 1657 200 1657 400            # tool chips to Crop
tap Crop
tap 4:5
swipe 540 2090 470 2090 500            # Straighten about +0.9°
swipe 540 1433 540 1150 500            # open the sheet for the Guide button
swipe 600 1005 100 1005 400            # Guide sits under Reset Crop until scrolled
tap Guide
tap "Golden Section"
swipe 540 205 540 1450 500             # back to half height
save android-crop
# Put the render back: Reset All leaves the crop, so Reset Crop first.
swipe 540 1433 540 1150 500
tap "Reset Crop"
swipe 540 205 540 1450 500
tap More
tap "Reset All"
dump; [ -n "$(find_xy 'Reset All')" ] && a shell input keyevent KEYCODE_BACK   # menu left open when it was already off
tap Close

tap Retouch
swipe 455 1915 640 1915 500            # source frame about 30 of 66
sleep 5                                # let the first-use hint fade
save android-retouch
tap Done

tap "Export…"
save android-export
tap Close

tap "Renders and Frames"
swipe 540 1250 540 300 600
sleep 1
save android-sources
tap Close

a shell settings put system accelerometer_rotation 0
a shell settings put system user_rotation 1
sleep 3
tap More
tap "Zoom to Fit"
save android-result-landscape 91
