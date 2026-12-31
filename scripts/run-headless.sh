#!/usr/bin/env bash
# MTN-HEADLESS-XVFB-001 (v3) — ISOLATED headless 1.21.1 client under a private Xvfb.
# Isolation (workspace + process group) only; no process detection, no RAM/VRAM gates, no exit-42:
#   * Every run uses an owned fresh $MTN_TMP/mtn-agent/<runid>/ workspace (HDD, in the project tree,
#     never /tmp tmpfs): the MC game dir
#     (workingDir), the world (-Dphantom.gamedir) and the 1.7.10 runtime mods (-Dphantom.modsDir)
#     all live there. Never touches ~/minecraft/instances/*.
#   * Runs on a private Xvfb display (never DISPLAY=:0), never calls ./gradlew runClient directly.
#   * The run starts with setsid, its PGID is recorded to <workspace>/run.pgid and only that PGID
#     is killed on exit/timeout (no pkill -f java|gradle|minecraft|KnotClient|NewLaunch, no
#     killall). Own GradleDaemon is stopped first and the run uses --no-daemon. The test client
#     heap is capped (-Dphantom.xmx default 2G). A hard timeout (default 180s, MTN_GUARD_TIMEOUT)
#     kills only our own PGID on expiry.
#
# Usage (from the repo root; everything is forwarded to ./gradlew runClient):
#   scripts/run-headless.sh -Dphantom.world=12345 -Dphantom.worldDriven=true -Dphantom.selftest=true ...
# Add -Dphantom.keepWorkspace=true to keep this run's $MTN_TMP/mtn-agent/<runid>/ workspace
# (default: the workspace is removed on exit and $MTN_TMP/mtn-agent is pruned to the last 2 dirs).
#
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)" && cd "$SCRIPT_DIR/.."
. "$SCRIPT_DIR/mtn-agent-workspace.sh"

DISP="${MTN_X_DISPLAY:-:99}"
MTN_GUARD_TIMEOUT="${MTN_GUARD_TIMEOUT:-180}"
MTN_CLIENT_XMX="${MTN_CLIENT_XMX:-2G}"

trap 'mtn_guard_unlock' EXIT

# stop our (own) project GradleDaemon before the heavy run; the run itself uses --no-daemon
./gradlew --stop >/dev/null 2>&1 || true

# ------------------------------ owned workspace (R1) ------------------------------------------
AI="$(mtn_guard_make_workspace)"
# -Dphantom.keepWorkspace=true keeps this run's workspace (skips the tidy removal of it)
MTN_KEEP_WORKSPACE=0
for a in "$@"; do [ "$a" = "-Dphantom.keepWorkspace=true" ] && MTN_KEEP_WORKSPACE=1; done
# R1 isolation: the 1.21.1 integrated-server save defaults to the shared repo run/<saves> and persists
# between runs (accumulated test drops + stale session.lock). Reset it per run so every run starts with
# a FRESH 1.21.1 world. Never touches ~/minecraft/instances/*; does NOT touch run/mtn-runtime (the
# phantom 1.7.10 driver needs it).
rm -rf "$SCRIPT_DIR/../run/saves" 2>/dev/null || true
GAME="$AI/game"
mkdir -p "$GAME" "$AI/world"
# Seed the agent game dir from the owned project run/ harness (mods/config — read-only sources).
# The 1.7.10 runtime (payload extract + relocated mods + gamedir) is PER-RUN under
# $AI/world/runtime-mtn (MtnPayload honors -Dphantom.gamedir); nothing here touches run/mtn-runtime.
for d in mods config; do [ -d "run/$d" ] && cp -a "run/$d" "$GAME/"; done
for f in options.txt usercache.json; do [ -f "run/$f" ] && cp -p "run/$f" "$GAME/"; done
[ -d "run/.fabric" ] && cp -a "run/.fabric" "$GAME/.fabric"
chmod -R u+w "$GAME" 2>/dev/null || true
echo "run-headless: agent workspace=$AI (game=$GAME, world=$AI/world, mods=$GAME/mods)"

# ------------------------------ private Xvfb (R2) ----------------------------------------------
# Kill only a leftover Xvfb on OUR dedicated display (older crashed agent runs leave it behind).
for p in $(pgrep -af "Xvfb $DISP" 2>/dev/null | awk '{print $1}'); do
  echo "run-headless: removing stale Xvfb on our display $DISP (pid $p)"
  kill -TERM "$p" 2>/dev/null || true
done
sleep 1
Xvfb "$DISP" -screen 0 1280x720x24 +extension GLX +extension RANDR -nolisten tcp &
XVFB_PID=$!
echo "$XVFB_PID" > "$AI/xvfb.pid"
export DISPLAY="$DISP" WAYLAND_DISPLAY= XDG_SESSION_TYPE=x11 ALSOFT_DRIVERS=null

# ------------------------------ launch in own process group (R3) --------------------------------
# Forward every caller arg; add isolation + heap-cap args. --no-daemon -> no separate GradleDaemon.
# Export our vars so the setsid'd gradle bash sees them (gradle runs in its own process/group).
# MTN_TMP is exported so the runClient JVM picks -Djava.io.tmpdir=$MTN_TMP (build.gradle reads it).
export AI GAME MTN_CLIENT_XMX MTN_GUARD_TIMEOUT MTN_TMP
setsid bash -c 'exec ./gradlew --no-daemon runClient \
    -Djava.io.tmpdir="$MTN_TMP" \
    -Dphantom.xmx="$MTN_CLIENT_XMX" \
    -Dphantom.workdir="$GAME" \
    -Dphantom.gamedir="$AI/world" \
    "$@"' _ "$@" > "$AI/run.log" 2>&1 &
LAUNCH_PID=$!
echo "$LAUNCH_PID" > "$AI/launch.pid"
PGID="$(mtn_guard_pgid_of "$LAUNCH_PID")"
echo "$PGID" > "$AI/run.pgid"
echo "run-headless: launched (pid $LAUNCH_PID, pgid ${PGID:-?}) -> $AI/run.log"

# ------------------------------ hard timeout (R4) + cleanup only own PGID ------------------------
cleanup() {
  local rc=$?
  # kill our own run group if it is still alive
  local p
  if [ -n "${LAUNCH_PID:-}" ] && kill -0 "$LAUNCH_PID" 2>/dev/null; then
    local pg
    pg="$(mtn_guard_pgid_of "$LAUNCH_PID")"
    [ -n "$pg" ] && mtn_guard_kill_pgid "$pg" || true
  fi
  if [ -n "${XVFB_PID:-}" ] && kill -0 "$XVFB_PID" 2>/dev/null; then
    kill -TERM "$XVFB_PID" 2>/dev/null; sleep 1
    kill -KILL "$XVFB_PID" 2>/dev/null || true
  fi
  mtn_guard_tidy_workspace
  mtn_guard_unlock
  exit "$rc"
}
trap cleanup EXIT INT TERM

RC=0; FIN=0; ELAPSED=0
while [ "$ELAPSED" -lt "$MTN_GUARD_TIMEOUT" ]; do
  if ! kill -0 "$LAUNCH_PID" 2>/dev/null; then FIN=1; break; fi
  sleep 5; ELAPSED=$((ELAPSED+5))
done
if [ "$FIN" = "1" ]; then
  wait "$LAUNCH_PID"; RC=$?
else
  echo "run-headless: TIMEOUT after ${MTN_GUARD_TIMEOUT}s -> killing own run PGID only"
  pg="$(mtn_guard_pgid_of "$LAUNCH_PID")"
  [ -n "$pg" ] && mtn_guard_kill_pgid "$pg" || true
  wait "$LAUNCH_PID" 2>/dev/null || true; RC=124
fi
echo "run-headless: run finished rc=$RC (log tail:)"
tail -n 5 "$AI/run.log" 2>/dev/null

exit "$RC"
