# Helpers for desktop.sh: one Deptheos instance on a scratch HOME, by PID.
S=${SHOTS_SCRATCH:?set SHOTS_SCRATCH to a scratch folder}
H=$S/home BIN=$S/deptheos-gui DRIVE=$S/drive OUT=${SHOTS_OUT:-$HOME/DeptheosShots}
PIDFILE=$S/app.pid

pid() { cat $PIDFILE; }
# Exits unless the PID is our binary on the scratch HOME.
ours() {
  local p=$(pid)
  ps eww -p $p 2>/dev/null | grep -q "HOME=$H" || { echo "pid $p is not ours" >&2; exit 9; }
}
launch() {
  (cd $S && HOME=$H exec $BIN "$@" >>$S/app.log 2>&1) &
  echo $! >$PIDFILE
  sleep 1; ours
  for i in {1..60}; do $DRIVE window $(pid) >/dev/null 2>&1 && break; sleep 0.5; done
  $DRIVE activate $(pid); sleep 1
}
front() { ours; $DRIVE activate $(pid); $DRIVE front $(pid) || { echo "not frontmost" >&2; exit 3; }; }
k() { front; $DRIVE key $(pid) "$@" || exit 3; sleep 0.4; }
click() { front; $DRIVE click $(pid) "$@" || exit 3; sleep 0.5; }
dclick() { front; $DRIVE dclick $(pid) "$@" || exit 3; sleep 0.5; }
move() { front; $DRIVE move $(pid) "$@" || exit 3; sleep 0.3; }
drag() { front; $DRIVE drag $(pid) "$@" || exit 3; sleep 0.5; }
typ() { front; $DRIVE type $(pid) "$@" || exit 3; sleep 0.3; }
# shot <name> [x y w h in window points]: the window, no shadow, as PNG.
shot() {
  ours; local id=$($DRIVE window $(pid) | cut -d' ' -f1)
  if [[ -n ${2:-} ]]; then
    screencapture -x -o -l $id $S/full.png && sips -c $(( $5 * 2 )) $(( $4 * 2 )) --cropOffset $(( $3 * 2 )) $(( $2 * 2 )) $S/full.png --out $OUT/$1.png >/dev/null
  else
    screencapture -x -o -l $id $OUT/$1.png
  fi
  echo "$1: $(sips -g pixelWidth -g pixelHeight $OUT/$1.png | awk '/pixel/ {printf $2 " "}')"
}
# A look for checking, not kept.
peek() { ours; local id=$($DRIVE window $(pid) | cut -d' ' -f1); screencapture -x -o -l $id $S/peek.png; }
quit() {
  ours; local p=$(pid)
  $DRIVE activate $p; $DRIVE front $p && $DRIVE key $p 12 cmd
  for i in {1..20}; do kill -0 $p 2>/dev/null || return 0; sleep 0.5; done
  kill $p
}
# Keycodes.
K_A=0 K_S=1 K_F=3 K_C=8 K_X=7 K_B=11 K_E=14 K_1=18 K_2=19 K_3=20 K_4=21 K_0=29 K_O=31 K_P=35 K_J=38 K_K=40
K_M=46 K_N=45 K_RET=36 K_ESC=53 K_TAB=48 K_LEFT=123 K_RIGHT=124 K_DOWN=125 K_UP=126 K_SPACE=49
