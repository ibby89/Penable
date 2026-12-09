#!/bin/bash
# Records the raw touch, pen and volume-key stream from a connected device to
# research/palm/data/ (git-ignored; see research/palm/README.md).
# Usage: tools/palm-record.sh <step-name> [seconds]   (Ctrl-C also stops it)
# Volume down = "a touch just went wrong"; volume up = "a deliberate gesture was ignored".
set -u
cd "$(dirname "$0")/.."
A=${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}
step=${1:?step name, e.g. s1-write-palm-rest}
secs=${2:-0}
dev=$($A shell getprop ro.product.model | tr -d '\r')
dir=research/palm/data/$dev
mkdir -p "$dir"
out="$dir/$(date +%Y%m%d-%H%M%S)-$step.log"
{
  echo "# step=$step device=$dev date=$(date -u +%FT%TZ) app_in_front=$($A shell dumpsys window | grep mCurrentFocus | tr -d '\r')"
  $A shell getevent -lp | grep -E "add device|name:|ABS_MT_POSITION|ABS_X|ABS_Y"
} > "$out"
LOG=/sdcard/Android/data/app.penable.bench/files/decisions.log
$A shell "[ -f $LOG ] && : > $LOG"  # fresh decision log for this step (bench app only)
echo "recording to $out (Ctrl-C to stop)"
cmd="getevent -lt"
if [ "$secs" -gt 0 ]; then $A shell "timeout $secs $cmd" >> "$out"; else $A shell "$cmd" >> "$out"; fi
$A pull $LOG "${out%.log}.decisions" >/dev/null 2>&1 && echo "decisions: $(wc -l < "${out%.log}.decisions") lines"
echo "saved: $(wc -l < "$out") lines"
