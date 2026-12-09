#!/bin/zsh
# The desktop app's website screenshots, into $SHOTS_OUT (default ~/DeptheosShots), for make-shots.sh.
# Runs a copy of the release build on a scratch HOME, never the real Library. Needs the screen
# unlocked, Accessibility and Screen Recording for the terminal, and the sandbox off.
#
#   SHOTS_SCRATCH=/some/scratch/dir web/scripts/shots/desktop.sh
# Coordinates are window points for the 1440×900 window a fresh HOME opens at.
set -euo pipefail
here=${0:A:h} repo=${0:A:h:h:h:h}
source $here/lib.sh

# Scratch HOME with copies of the frames: paths show as ~/Pictures/….
rm -rf $H && mkdir -p $H/Pictures/deptheos-raw-slice $H/Pictures/deptheos-bad $OUT
cp -R $repo/samples/hornet $repo/samples/pcb $H/Pictures/
raw=${SHOTS_RAW:-$HOME/Desktop/sample_images/hornet2}
for n in {8547..8552}; do cp $raw/9U1A$n.CR3 $H/Pictures/deptheos-raw-slice/; done
print "not an image" >$H/Pictures/deptheos-bad/bad-01.jpg
print "not an image either" >$H/Pictures/deptheos-bad/bad-02.jpg
(cd $repo && cargo build --release -p deptheos_gpui --bin deptheos-gui)
cp $repo/target/release/deptheos-gui $BIN
swiftc -O $here/drive.swift -o $DRIVE
caffeinate -dimsu & caf=$!
trap 'kill $caf 2>/dev/null; [[ -f $PIDFILE ]] && ps eww -p $(pid) 2>/dev/null | grep -q "HOME=$H" && kill $(pid)' EXIT
# Over the title bar's empty middle first, so a hovered control's tooltip ends
# (leaving the window alone doesn't end it), then out of the window.
away() { move 760 18; sleep 0.3; move 700 -40; }

# Empty Library and the batch dialog.
launch; sleep 2; away
shot library-empty
k $K_B cmd,shift; sleep 1; shot batch-dialog; k $K_ESC
quit; sleep 1

# Hornet: two frames excluded, then stacked.
launch $H/Pictures/hornet; sleep 4
click 155 109; k $K_X; click 155 190 cmd; k $K_X; sleep 1.5; away
shot stacking-frames
shot inspector-defaults 1170 0 270 900
k $K_X; k $K_RET cmd; sleep 15; away
shot app-window
k $K_K; click 155 869                       # star the render, show frame 20
k $K_3; sleep 2; away; shot compare-contribution
k $K_1; k $K_M; sleep 3; away; shot depth-map
k $K_M; k $K_2; k $K_C; k $K_1 cmd; sleep 3; away; shot split-frame
k $K_C; k $K_1; k $K_P; sleep 3; away; shot paint-edge
k $K_ESC; sleep 1; k $K_0 cmd
k $K_E cmd; sleep 2; away; shot export-jpeg; k $K_ESC; sleep 0.5

# Adjust: a few sliders off neutral, clipping, then Crop at 4:5, straightened.
k $K_A; sleep 3
k $K_DOWN; for i in {1..6}; do k $K_RIGHT; done                                 # Temperature +6
k $K_DOWN; k $K_DOWN; k $K_RIGHT shift                                         # Exposure +0.10
k $K_DOWN; k $K_RIGHT shift; for i in {1..5}; do k $K_RIGHT; done              # Contrast +15
k $K_DOWN; k $K_LEFT shift; k $K_LEFT shift                                    # Highlights -20
k $K_DOWN; k $K_RIGHT shift; k $K_RIGHT shift; for i in {1..5}; do k $K_RIGHT; done  # Shadows +25
k $K_DOWN; k $K_DOWN; k $K_DOWN; k $K_RIGHT shift; for i in {1..5}; do k $K_RIGHT; done  # Clarity +15
sleep 2; away; shot adjust
k $K_J; sleep 2; away; shot adjust-clipping; k $K_J
k $K_C; sleep 2
click 1314 237; sleep 1                     # 4:5
drag 1307 341 1313 341; sleep 1             # Straighten about +1.7°
move 1000 820; sleep 1.5; away; sleep 1     # clears the slider's tooltip
shot adjust-crop
k $K_ESC; k $K_ESC; sleep 1
quit; sleep 1

# Circuit board: the run caught part way, then the Library.
launch $H/Pictures/pcb; sleep 5; away
id=$($DRIVE window $(pid) | cut -d' ' -f1)
k $K_RET cmd
for i in {1..8}; do screencapture -x -o -l $id $S/burst$i.png; sleep 0.15; done
cp $S/burst3.png $OUT/stacking-progress.png   # about halfway; check it
sleep 4; k $K_2 cmd,alt; sleep 2; away; shot library
quit; sleep 1

# RAW slice: the Export dialog with DNG (closed without exporting).
launch $H/Pictures/deptheos-raw-slice; sleep 4
k $K_RET cmd; sleep 20
k $K_E cmd; sleep 2; away; shot export-dng; k $K_ESC
quit; sleep 1

# Frames that aren't images: the failed run.
launch $H/Pictures/deptheos-bad; sleep 3
k $K_RET cmd; sleep 4; away; shot stack-failed
quit
