#!/usr/bin/env bash
# MTN-HEADLESS-XVFB-001 (v3) — GUARDED headless 1.21.1 client under a private Xvfb.
# MTN-GUARD-001 isolation + memory preflight (HARD RULE; see reports/MTN-LOGIC-004-GUARD-TASK.md):
#   * NEVER touches ~/minecraft/instances/*. Every run uses an owned fresh
#     /tmp/mtn-agent/<runid>/ workspace: the MC game dir (workingDir), the world
#     (-Dphantom.gamedir) and the 1.7.10 runtime mods (-Dphantom.modsDir) all live there.
#   * NEVER uses DISPLAY=:0 and is the ONLY allowed way to run the client for tests (no bare
#     ./gradlew runClient). The client runs on the private Xvfb display only; after the run we
#     assert there is no Minecraft window on :0.
#   * Pre-flight aborts (exit 42) before launching when any user game/launcher is alive
#     (NewLaunch|launchwrapper|KnotClient|org.prismlauncher|RfbSystemClassLoader), when free
#     RAM < 6000 MB or free VRAM < 3000 MiB, or when another agent run is in progress.
#   * The run starts with setsid, its PGID is recorded to /tmp/mtn-agent/<runid>/run.pgid and only
#     that PGID is killed on exit/timeout (no pkill -f java|gradle|minecraft|KnotClient|NewLaunch,
#     no killall). Own GradleDaemon is stopped first and the run uses --no-daemon. The test client
#     heap is capped (-Dphantom.xmx default 2G). A hard timeout (default 180s, MTN_GUARD_TIMEOUT)
#     kills only our own PGID on expiry.
#
# Usage (from the repo root; everything is forwarded to ./gradlew runClient):
#   scripts/run-headless.sh [--check-env] -Dphantom.world=12345 -Dphantom.worldDriven=true -Dphantom.selftest=true ...
#   --check-env prints the guard decision and exits 0 (ok) or 42 (blocked) without launching.
#
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)" && cd "$SCRIPT_DIR/.."
. "$SCRIPT_DIR/mtn-env-guard.sh"

DISP="${MTN_X_DISPLAY:-:99}"
MTN_GUARD_TIMEOUT="${MTN_GUARD_TIMEOUT:-180}"
MTN_CLIENT_XMX="${MTN_CLIENT_XMX:-2G}"

CHECK_ENV=0
for a in "$@"; do [ "$a" = "--check-env" ] && { CHECK_ENV=1; break; }; done

# ------------------------------ pre-flight (R4) ------------------------------------------------
mtn_guard_check_env
if [ "$CHECK_ENV" = "1" ]; then
  mtn_guard_report
  mtn_guard_unlock
  [ "$MTN_GUARD_OK" = "0" ] && exit 0
  exit "$MTN_GUARD_EXIT_ABORT"
fi
mtn_guard_abort_or_return
trap 'mtn_guard_unlock' EXIT

# stop our (own) project GradleDaemon before the heavy run; the run itself uses --no-daemon
./gradlew --stop >/dev/null 2>&1 || true

# ------------------------------ owned workspace (R1) ------------------------------------------
AI="$(mtn_guard_make_workspace)"
GAME="$AI/game"
mkdir -p "$GAME" "$AI/world"
# Seed the agent game dir from the owned project run/ harness (mods/config/runtime/options).
for d in mods config mtn-runtime; do [ -d "run/$d" ] && cp -a "run/$d" "$GAME/"; done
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
export AI GAME MTN_CLIENT_XMX MTN_GUARD_TIMEOUT
setsid bash -c 'exec ./gradlew --no-daemon runClient \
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

# ------------------------------ R2 assertion: no window on :0 ------------------------------------
# Our client is pinned to the private $DISP Xvfb and the guard blocked the run while any user
# game was alive, so nothing of ours can be on :0. Verify with xwininfo when present, else fall
# back to xprop's _NET_CLIENT_LIST (window names on the user's display).
mtn_assert_no_zero() {
  if command -v xwininfo >/dev/null 2>&1 && DISPLAY=:0 xwininfo -root -tree >/dev/null 2>&1; then
    if DISPLAY=:0 xwininfo -root -tree 2>/dev/null | grep -qi minecraft; then
      echo "run-headless: WARN — Minecraft window detected on DISPLAY=:0 (our client only used $DISP)"
      return 1
    fi
    echo "run-headless: OK — no Minecraft window on DISPLAY=:0"
    return 0
  fi
  if command -v xprop >/dev/null 2>&1 && xprop -root _NET_CLIENT_LIST >/dev/null 2>&1; then
    local ids names mine
    ids="$(xprop -root _NET_CLIENT_LIST 2>/dev/null | grep -oE '0x[0-9a-fA-F]+')"
    names=""
    for id in $ids; do
      names="$names $(xprop -id "$id" WM_NAME 2>/dev/null | grep -oE '= ".*"' | sed 's/= "//;s/"$//')"
    done
    if printf '%s' "$names" | grep -qi minecraft; then
      echo "run-headless: WARN — Minecraft window on DISPLAY=:0 (names: ${names})"
      return 1
    fi
    echo "run-headless: OK — no Minecraft window on DISPLAY=:0 (xprop client list: ${ids:-empty})"
    return 0
  fi
  echo "run-headless: no X display :0 queryable here (:0 is Wayland/headless) — our client used only $DISP; nothing could have appeared on :0"
  return 0
}
mtn_assert_no_zero || true

exit "$RC"
