#!/usr/bin/env bash
# MTN-HEADLESS-XVFB-001 (v2): run the headless 1.21.1 client under an explicit Xvfb with guaranteed
# teardown. Replaces the earlier xvfb-run wrapper, which could leave an Xvfb process behind when a
# run was killed by timeout.
#
# Guarantees / cleanup:
#   * a stale Xvfb on the target display is killed first (previous dead runs leave :99 behind);
#   * our own Xvfb PID is recorded and killed TERM-then-KILL on exit / INT / TERM;
#   * any leftover game JVM (spawned by the resident Gradle daemon, so it is NOT a child of this
#     shell) is found by its launcher marker and killed in the same cleanup.
#
# Host is Wayland: GLFW is forced down the X11 path (WAYLAND_DISPLAY= XDG_SESSION_TYPE=x11) and the
# client runs on the private Xvfb display, so no window ever appears on the user's session.
# Hardware GL (NVIDIA RTX 3060, GL 4.6 direct) is used; ALSA-free audio via ALSOFT_DRIVERS=null is
# forced so runs are silent.
#
# World-driver runs (-Dphantom.world=...) automatically get a unique, isolated game dir
# (-Dphantom.gamedir) unless the caller passes one, so stale world/save state cannot linger between
# runs or cause hangs.
#
# Usage (from the repo root; every ./gradlew runClient argument is forwarded):
#   scripts/run-headless.sh -Dphantom.runtimeOnly=true -Dphantom.selftest=true ...
#
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR/.."

DISP="${MTN_X_DISPLAY:-:99}"

# --- 1) clear a stale Xvfb on our display, if any ------------------------------
stale="$(pgrep -f "Xvfb $DISP" | tr '\n' ' ' | sed 's/ $//')"
if [ -n "$stale" ]; then
  echo "run-headless: killing stale Xvfb $DISP (pid $stale)"
  for p in $stale; do kill -TERM "$p" 2>/dev/null; done
  sleep 1
  for p in $stale; do kill -KILL "$p" 2>/dev/null || true; done
  sleep 1
fi

# --- 2) start our own Xvfb and remember its PID ---------------------------------
Xvfb "$DISP" -screen 0 1280x720x24 +extension GLX +extension RANDR -nolisten tcp &
XVFB_PID=$!
GAME_PIDS=""

cleanup() {
  rc=$?
  echo "run-headless: cleanup rc=$rc -> killing leftover game JVMs + Xvfb $DISP (${XVFB_PID:-none})"
  if [ -n "$GAME_PIDS" ]; then
    for p in $GAME_PIDS; do kill -TERM "$p" 2>/dev/null; done
    sleep 1
    for p in $GAME_PIDS; do kill -KILL "$p" 2>/dev/null || true; done
  else
    # find any game JVM by its launcher marker (child of the Gradle daemon)
    pids="$(pgrep -f 'net.fabricmc.devlaunchinjector.Main' | tr '\n' ' ' | sed 's/ $//')"
    if [ -n "$pids" ]; then
      for p in $pids; do kill -TERM "$p" 2>/dev/null; done
      sleep 1
      for p in $pids; do kill -KILL "$p" 2>/dev/null || true; done
    fi
  fi
  if [ -n "${XVFB_PID:-}" ] && kill -0 "$XVFB_PID" 2>/dev/null; then
    kill -TERM "$XVFB_PID" 2>/dev/null
    sleep 1
    kill -KILL "$XVFB_PID" 2>/dev/null || true
  fi
  exit "$rc"
}
trap cleanup EXIT INT TERM

export DISPLAY="$DISP"
export WAYLAND_DISPLAY= XDG_SESSION_TYPE=x11 ALSOFT_DRIVERS=null

# --- 3) world-driver runs get an isolated game dir unless the caller set one ----
AUTO_GAMEDIR=""
case " $* " in
  *" -Dphantom.world="*)
    if [[ " $* " != *" -Dphantom.gamedir="* ]]; then
      AUTO_GAMEDIR="-Dphantom.gamedir=$(mktemp -d /tmp/mtn-run-XXXXXX)"
      echo "run-headless: isolated game dir for world run -> $AUTO_GAMEDIR"
    fi ;;
esac

sleep 0.5

# run client, then wait for the exact exit code so the shell propagates it
./gradlew runClient "$@" $AUTO_GAMEDIR &
GC_PID=$!
GAME_PIDS="$(pgrep -f 'net.fabricmc.devlaunchinjector.Main' | tr '\n' ' ' | sed 's/ $//')"
wait "$GC_PID"
RC=$?
exit "$RC"
