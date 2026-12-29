#!/usr/bin/env bash
# Runs a single benchmark configuration and appends one line to run/bench-results.jsonl.
# Usage: bench/run-one.sh <label> <opengl|vulkan> <renderDistance> [extra gradle props...]
#   e.g. bench/run-one.sh gl+nvidium opengl 32
#        bench/run-one.sh gl+sodium  opengl 32 -PnvidiumDisable=true
# Env: WARMUP (default 30), DURATION (60), POS (camera "x,y,z,yaw,pitch"), BENCH_WS (Hyprland workspace, default the current one),
#      ATTEMPTS (default 3; use 1 for smoke tests after a code change so a crash is analysed, not retried),
#      TIMEOUT (seconds per attempt, default WARMUP+DURATION+300; the client can hang before the world loads,
#               e.g. NeoForge's early GLX loading window vs Vulkan: "X Error ... GLXBadDrawable")
set -euo pipefail
cd "$(dirname "$0")/.."
OPTS=run/options.txt
WARMUP=${WARMUP:-30}
DURATION=${DURATION:-60}
ATTEMPTS=${ATTEMPTS:-3}
TIMEOUT=${TIMEOUT:-$((WARMUP + DURATION + 300))}
POS=${POS:-29,110,-45,45,20}
label=$1 backend=$2 rd=$3; shift 3

set_opt() { # key value
  if grep -q "^$1:" "$OPTS"; then sed -i "s|^$1:.*|$1:$2|" "$OPTS"; else echo "$1:$2" >> "$OPTS"; fi
}
set_opt preferredGraphicsBackend "\"$backend\""
set_opt renderDistance "$rd"
set_opt fullscreen false     # fullscreen on Wayland forces vsync (FIFO); use a floating 1600x900 window instead
set_opt enableVsync false
set_opt maxFps 260
set_opt pauseOnLostFocus false          # if the window loses focus, do not open the (blurred) pause menu
set_opt inactivityFpsLimit '"minimized"' # only throttle when actually minimized, never when merely unfocused

mkdir -p run/logs
touch run/bench-results.jsonl
echo "=== $label rd=$rd backend=$backend $*"
for attempt in $(seq 1 "$ATTEMPTS"); do
  before=$(wc -l < run/bench-results.jsonl 2>/dev/null || echo 0)
  if [ -x bench/park-window.sh ]; then bench/park-window.sh "${BENCH_WS:-}" & else sleep 0 & fi  # optional local helper
  parker=$!
  timeout --kill-after=15 "$TIMEOUT" \
     ./gradlew runClient --no-daemon -q -PbenchLabel="$label" -PbenchWarmup="$WARMUP" -PbenchDuration="$DURATION" -PbenchPos="$POS" "$@" \
     > "run/logs/bench-$label-rd$rd.out" 2>&1 || echo "    (gradle exit $? — see run/logs/bench-$label-rd$rd.out; 124 = ${TIMEOUT}s timeout)"
  kill "$parker" 2>/dev/null || true # still waiting for a window if the game died early
  wait "$parker" 2>/dev/null || true
  if [ "$(wc -l < run/bench-results.jsonl 2>/dev/null || echo 0)" -gt "$before" ]; then
    # Only runs in the same window size and with the world ticking are comparable, and a label must not lie
    # about which renderer was measured.
    if tail -1 run/bench-results.jsonl | jq -e '.width == 1600 and .height == 900 and (.paused | not)
        and (.nvidium != (.label | test("sodium")))' > /dev/null; then break; fi
    echo "    INVALID result, dropped: $(tail -1 run/bench-results.jsonl | jq -c '{width, height, paused, nvidium}')"
    sed -i '$d' run/bench-results.jsonl
    continue
  fi
  echo "    no result written (attempt $attempt) — retrying"
done
tail -n +"$((before + 1))" run/bench-results.jsonl
