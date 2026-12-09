#!/bin/zsh
# The iPhone and iPad screenshots for the website, taken on the Simulator with the app's Debug launch
# arguments (ios/DeptheosMobile/Views/Automation.swift) and, for the shots that need a tap,
# ShotsUITests.swift beside this script. Writes PNGs into $SHOTS_SRC (default ~/DeptheosShots), which
# web/scripts/make-shots.sh turns into the site's images.
#
#   web/scripts/shots/ios.sh                            every shot
#   web/scripts/shots/ios.sh iphone-adjust ipad-adjust  only those
#
# Run `just ios-engine` first. Reinstalls the app on the two simulators below, which wipes their
# Library, and stacks the bundled hornet sample on each. iphone-duo-open isn't taken: the Duo's open
# display can't be chosen from the command line.
set -euo pipefail

root=${0:A:h:h:h:h}
out=${SHOTS_SRC:-$HOME/DeptheosShots}
phone=${SHOTS_PHONE:-FD04452C-8D37-4FFC-8904-FAE8CCFAF0AE}  # Shots iPhone 18 Pro
pad=${SHOTS_PAD:-C4FEE71B-34BA-465F-B535-486C8808C79C}      # Shots iPad Pro 13
id=com.deptheos.DeptheosApp
build=${SHOTS_BUILD:-${TMPDIR:-/tmp}/deptheos-shots-build}
app=$build/Build/Products/Debug-iphonesimulator/DeptheosMobile.app
ready=$build/shot-ready
tests=$root/ios/DeptheosMobileUITests/ShotsUITests.swift
mkdir -p $out
typeset -a only=($@)

wanted() { (( ${#only} == 0 )) || (( ${only[(Ie)$1]} )) }

# The app and the UI tests, Debug, by scheme (by target doesn't resolve the local engine package).
# The shots' test file is in the UI test target only for this build.
cp ${0:A:h}/ShotsUITests.swift $tests
trap 'rm -f $tests' EXIT
xcodebuild -project $root/ios/DeptheosMobile.xcodeproj -scheme DeptheosMobile -configuration Debug \
  -destination 'generic/platform=iOS Simulator' -derivedDataPath $build CODE_SIGNING_ALLOWED=NO \
  build-for-testing -quiet
rm -f $tests
xctestrun=($build/Build/Products/*.xctestrun)

# Boots the simulator, installs the app fresh, sets the status bar and stacks the hornet.
prepare() {
  xcrun simctl boot $1 2>/dev/null || true
  xcrun simctl bootstatus $1 >/dev/null
  xcrun simctl ui $1 appearance dark
  xcrun simctl terminate $1 $id 2>/dev/null || true
  xcrun simctl uninstall $1 $id
  xcrun simctl install $1 $app
  xcrun simctl status_bar $1 override --time 9:41 --batteryLevel 100 --batteryState charged \
    --cellularBars 4 --wifiBars 3
  launch $1 -TrySample YES -StackAfter 8
  sleep 45
}

launch() {
  local udid=$1; shift
  xcrun simctl terminate $udid $id 2>/dev/null || true
  xcrun simctl launch $udid $id "$@" >/dev/null
}

capture() {
  xcrun simctl io $1 screenshot --type=png $out/$2.png >/dev/null 2>&1
  echo "$2: $(sips -g pixelWidth -g pixelHeight $out/$2.png | awk '/pixel/ { printf $2 " " }')"
}

# shot <udid> <name> <seconds> <launch arguments…>: launch, wait, capture.
shot() {
  local udid=$1 name=$2 wait=$3; shift 3
  wanted $name || return 0
  launch $udid "$@"
  sleep $wait
  capture $udid $name
}

# test_shot <udid> <name> <test> [VAR=value…]: runs one of ShotsUITests, captures once it is set.
# SHOT_ARGS, SHOT_WAIT and SHOT_LANDSCAPE reach the test.
test_shot() {
  local udid=$1 name=$2 test=$3; shift 3
  wanted $name || return 0
  rm -f $ready
  env TEST_RUNNER_SHOT_READY=$ready ${@/#/TEST_RUNNER_} xcodebuild test-without-building \
    -xctestrun $xctestrun[1] -destination id=$udid \
    -only-testing:DeptheosMobileUITests/ShotsUITests/$test >$build/$name.log 2>&1 &
  local pid=$!
  for _ in {1..150}; do [[ -e $ready ]] && break; sleep 1; done
  if [[ -e $ready ]]; then sleep 1; capture $udid $name; else echo "$name: not ready, see $build/$name.log" >&2; fi
  wait $pid || echo "$name: the test failed, see $build/$name.log" >&2
}

phone_shots=(iphone-library iphone-result iphone-depth-map iphone-frames-sheet iphone-stack-panel
  iphone-export iphone-add iphone-adjust iphone-crop)
pad_shots=(ipad-stacking ipad-retouch ipad-adjust)
any() { for n in $@; do wanted $n && return 0; done; return 1 }

if any $phone_shots; then
  prepare $phone
  shot $phone iphone-library 8 -ShowLibrary YES
  shot $phone iphone-result 8 -OpenRender 0
  shot $phone iphone-depth-map 10 -OpenRender 0 -ViewDepthMap YES -LightMap 35
  shot $phone iphone-frames-sheet 8 -OpenRender 0 -ShowPanel Frames
  shot $phone iphone-stack-panel 8 -OpenRender 0 -Tool stack
  shot $phone iphone-export 8 -OpenRender 0 -ShowExport YES
  test_shot $phone iphone-add testAdd
  # Adjust and Crop change the render, so they come last.
  test_shot $phone iphone-adjust testAdjust
  test_shot $phone iphone-crop testCrop
  xcrun simctl terminate $phone $id 2>/dev/null || true
  xcrun simctl status_bar $phone clear
fi

if any $pad_shots; then
  prepare $pad
  test_shot $pad ipad-stacking testScreen SHOT_LANDSCAPE=YES "SHOT_ARGS=-OpenRender 0" SHOT_WAIT=8
  test_shot $pad ipad-retouch testScreen SHOT_LANDSCAPE=YES "SHOT_ARGS=-OpenRender 0 -Retouch YES -RetouchAfter 2" SHOT_WAIT=10
  test_shot $pad ipad-adjust testAdjust SHOT_LANDSCAPE=YES
  xcrun simctl terminate $pad $id 2>/dev/null || true
  xcrun simctl status_bar $pad clear
fi
