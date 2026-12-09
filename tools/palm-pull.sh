#!/bin/bash
# Copies the bench app's field log (touches, decisions, volume-key marks) to research/palm/data/.
# Usage: tools/palm-pull.sh [clear]   ("clear" empties the log on the device afterwards)
set -u
cd "$(dirname "$0")/.."
A=${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}
LOG=/sdcard/Android/data/app.penable.bench/files/decisions.log
dev=$($A shell getprop ro.product.model | tr -d '\r')
mkdir -p "research/palm/data/$dev"
out="research/palm/data/$dev/$(date +%Y%m%d-%H%M%S)-field.decisions"
$A pull "$LOG" "$out" >/dev/null 2>&1 || { echo "no log on the device" >&2; exit 1; }
echo "saved $out: $(wc -l < "$out") lines, $(grep -c ' mark ' "$out") marks"
[ "${1:-}" = clear ] && $A shell ": > $LOG" && echo "device log cleared"
