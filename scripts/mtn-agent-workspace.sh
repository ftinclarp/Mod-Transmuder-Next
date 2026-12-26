#!/usr/bin/env bash
# MTN-AGENT-WORKSPACE — minimal agent-run helpers for the headless wrappers (source-only).
# Isolation only: every automated run uses an owned fresh dir /tmp/mtn-agent/<runid>/ and kills
# only its own process group (setsid). No process detection, no RAM/VRAM gates, no exit-42 abort.
#
# Public globals:
#   MTN_AGENT_BASE  /tmp/mtn-agent (overridable)
#   MTN_AGENT_RUNID run id (set by mtn_guard_make_workspace)
#   MTN_AGENT_DIR   owned workspace (set by mtn_guard_make_workspace)
#   MTN_AGENT_LOCK  stale single-agent lock dir (optional; only mtn_guard_unlock touches it)
#
# Public functions:
#   mtn_guard_make_workspace  create /tmp/mtn-agent/<runid>/ and echo its path
#   mtn_guard_unlock          remove the agent lock dir if we own it
#   mtn_guard_pgid_of         echo the PGID of a pid ('' if gone)
#   mtn_guard_kill_pgid       TERM-then-KILL only the given PGID (no broad kills)

set -uo pipefail

MTN_AGENT_BASE="${MTN_AGENT_BASE:-/tmp/mtn-agent}"
MTN_AGENT_RUNID="${MTN_AGENT_RUNID:-}"
MTN_AGENT_DIR=""
MTN_AGENT_LOCK="${MTN_AGENT_BASE}/.lock"

# --- owned workspace -----------------------------------------------------------------------------
mtn_guard_make_workspace() {
  if [ -z "$MTN_AGENT_RUNID" ]; then MTN_AGENT_RUNID="$(date +%Y%m%d-%H%M%S)-$$"; fi
  MTN_AGENT_DIR="${MTN_AGENT_BASE}/${MTN_AGENT_RUNID}"
  mkdir -p "$MTN_AGENT_DIR"
  printf '%s\n' "$MTN_AGENT_DIR"
}

mtn_guard_unlock() {
  if [ -d "$MTN_AGENT_LOCK" ] && [ -f "$MTN_AGENT_LOCK/owner" ] \
     && [ "$(cat "$MTN_AGENT_LOCK/owner" 2>/dev/null | awk '{print $1}')" = "$$" ]; then
    rm -rf "$MTN_AGENT_LOCK"
  fi
}

# --- PGID helpers (kill ONLY our own process group) -----------------------------------------------
mtn_guard_pgid_of() {
  local pid="$1"
  [ -n "$pid" ] || { echo ""; return; }
  ps -o pgid= "$pid" 2>/dev/null | awk '{print $1}'
}

mtn_guard_kill_pgid() {
  local pgid="$1"
  [ -n "$pgid" ] || return 0
  # sanity: never allow killing the session leader of the user's session (pgid must be > 1 and not ours)
  [ "$pgid" -gt 1 ] || return 0
  local my_pgid
  my_pgid="$(ps -o pgid= $$ 2>/dev/null | awk '{print $1}')"
  [ "$pgid" = "$my_pgid" ] && return 0   # refuse to kill-off our own shell
  echo "mtn-agent: killing own run PGID $pgid (TERM then KILL)"
  kill -TERM -- "-$pgid" 2>/dev/null || true
  sleep 2
  kill -KILL -- "-$pgid" 2>/dev/null || true
}

# --- workspace tidy-up (call from the EXIT trap) -------------------------------------------------
# Removes this run's workspace unless MTN_KEEP_WORKSPACE=1, then prunes /tmp/mtn-agent to the last
# 2 per-run dirs so the box never fills up with accumulated workspaces.
mtn_guard_tidy_workspace() {
  if [ "${MTN_KEEP_WORKSPACE:-0}" != "1" ] && [ -n "${MTN_AGENT_DIR:-}" ] && [ -d "$MTN_AGENT_DIR" ]; then
    rm -rf "$MTN_AGENT_DIR"
    MTN_AGENT_DIR=""
  fi
  local n d
  n=0
  for d in $(ls -dt "${MTN_AGENT_BASE}"/*/ 2>/dev/null); do
    n=$((n+1))
    if [ "$n" -gt 2 ]; then rm -rf "$d"; fi
  done
}
