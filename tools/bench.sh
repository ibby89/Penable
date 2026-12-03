#!/bin/bash
# Frame timings on a connected device. Touches only the separate bench app.
set -u
cd "$(dirname "$0")/.."
A=${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}
P=app.reanotes.dev.bench

# Every gesture first checks that the bench app (or its options popup) is in front.
focused() { $A shell dumpsys window | grep mCurrentFocus | grep -qE "$P/|PopupWindow" || { echo "bench app is not in front" >&2; exit 1; }; }
inp() { focused; $A shell input "$@"; }

tap() { # content description of a button
  $A shell uiautomator dump /sdcard/rea-ui.xml >/dev/null
  xy=$($A shell cat /sdcard/rea-ui.xml | tr '>' '\n' | grep "package=\"$P\"" | grep "content-desc=\"$1\"" | head -1 |
    sed -E 's/.*bounds="\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]".*/\1 \2 \3 \4/' | awk '{print int(($1+$3)/2), int(($2+$4)/2)}')
  [ -n "$xy" ] || { echo "button not found: $1" >&2; exit 1; }
  inp tap $xy
  $A shell sleep 0.5
}
reset() { focused; $A shell dumpsys gfxinfo $P reset >/dev/null; }
report() {
  printf '  %-6s ' "$1"
  $A shell dumpsys gfxinfo $P | awk -F': ' '
    /^Total frames/{n=$2} /^Janky frames:/{j=$2} /^50th percentile/{a=$2} /^90th percentile/{b=$2} /^99th percentile/{c=$2; print "frames="n" janky="j" p50="a" p90="b" p99="c; exit}'
}

$A install -r app/build/outputs/apk/bench/app-bench.apk >/dev/null || exit 1
for n in ${*:-0 3000}; do
  echo "== $n strokes"
  $A shell am force-stop $P
  $A shell am start -W -n $P/app.reanotes.SeedActivity --ei strokes $n --ei texts ${TEXTS:-0} >/dev/null
  $A shell sleep 2
  $A shell am force-stop $P
  $A logcat -c
  $A shell am start -W -n $P/app.reanotes.LibraryActivity | awk '/TotalTime/{print "  start  "$2" ms to first frame"}'
  $A shell sleep 3
  $A logcat -d -s ReaNotes:I AndroidRuntime:E | grep -oE "loaded .*|FATAL.*" | sed 's/^/  /'
  reset
  for i in 1 2 3 4; do inp swipe 800 1900 800 900 500; inp swipe 800 900 800 1900 500; done
  report pan
  reset
  for i in $(seq 0 29); do inp stylus swipe 300 $((600 + i * 50)) 700 $((620 + i * 50)) 120; $A shell sleep 0.15; done
  report lift
  tap Eraser; tap Rubber
  reset
  for i in 1 2 3; do inp stylus swipe 300 $((700 + i * 300)) 1400 $((750 + i * 300)) 700; done
  report rubber
  tap "Erase whole strokes"; tap "Pen"
done
