#!/usr/bin/env bash
# MTN-GUARD-001 — isolation + memory preflight guard (HARD RULE, see reports/MTN-LOGIC-004-GUARD-TASK.md).
# Sourced by scripts/run-headless.sh and scripts/launcher-parity-smoke.sh. Source-only; exports no vars
# required by callers except the globals below.
#
# Enforces:
#   R1  all agent runs use an owned fresh dir /tmp/mtn-agent/<runid>/ (never ~/minecraft/instances/*);
#   R2  never DISPLAY=:0, never call ./gradlew runClient directly for tests (caller must use a guarded
#       wrapper that proves it); never touch user instances;
#   R3  never kill processes we did not start: no pkill -f java|gradle|minecraft|KnotClient|NewLaunch|java9args,
#       no killall. Runs start in their own process group (setsid); cleanup kills only that PGID;
#   R4  pre-flight abort before any heavy run:
#         - any user game/launcher alive (NewLaunch|launchwrapper|KnotClient|org.prismlauncher|RfbSystemClassLoader)
#           -> abort, do NOT wait/kill;
#         - free RAM >= 6000 MB (/proc/meminfo MemAvailable);
#         - free VRAM >= 3000 MiB (nvidia-smi);
#         - one agent client at a time (lockfile);
#         - caller must cap the test client heap (-Xmx2G) and apply a hard timeout on its own PGID.
#
# Public globals:
#   MTN_GUARD_OK       0 = pass, 1 = blocked
#   MTN_GUARD_REASONS  newline-joined abort reasons ("" when ok)
#   MTN_GUARD_EXIT_ABORT  exit code used by callers when blocked (42)
#   MTN_AGENT_BASE     /tmp/mtn-agent (overridable)
#   MTN_AGENT_RUNID    run id (set by mtn_guard_make_workspace)
#   MTN_AGENT_DIR      owned workspace (set by mtn_guard_make_workspace)
#   MTN_AGENT_LOCK     lockfile dir used for the single-agent-client rule
#
# Public functions:
#   mtn_guard_check_env      run all checks (no launch); sets MTN_GUARD_OK / MTN_GUARD_REASONS
#   mtn_guard_report         print human-readable decision to stdout
#   mtn_guard_abort_or_return abort (exit 42) when blocked
#   mtn_guard_make_workspace create /tmp/mtn-agent/<runid>/ and echo its path
#   mtn_guard_lock / mtn_guard_unlock   single-agent client lock
#   mtn_guard_pgid_of        echo the PGID of a pid ('' if gone)
#   mtn_guard_kill_pgid      TERM-then-KILL only the given PGID (no broad kills)

set -uo pipefail

MTN_AGENT_BASE="${MTN_AGENT_BASE:-/tmp/mtn-agent}"
MTN_GUARD_EXIT_ABORT="${MTN_GUARD_EXIT_ABORT:-42}"
MTN_GUARD_REASONS=""
MTN_GUARD_OK=0
MTN_AGENT_RUNID="${MTN_AGENT_RUNID:-}"
MTN_AGENT_DIR=""
MTN_AGENT_LOCK="${MTN_AGENT_BASE}/.lock"

_mtn_guard_add_reason() { MTN_GUARD_REASONS="${MTN_GUARD_REASONS}
  - $1"; MTN_GUARD_OK=1; }

# --- R4a: abort if any user game / launcher is alive (never wait, never kill) --------------------
mtn_guard_check_user_game() {
  local pat='NewLaunch|launchwrapper|KnotClient|org.prismlauncher|RfbSystemClassLoader'
  local own_pgid pid pgid line
  own_pgid="$(ps -o pgid= $$ 2>/dev/null | awk '{print $1}')"
  while IFS= read -r line; do
    [ -z "$line" ] && continue
    pid="$(printf '%s' "$line" | awk '{print $1}')"
    [ -n "$pid" ] || continue
    [ "$pid" = "$$" ] && continue
    # skip our own process group (e.g. parity launches KnotClient itself in the same group)
    pgid="$(ps -o pgid= "$pid" 2>/dev/null | awk '{print $1}')"
    [ "$pgid" = "$own_pgid" ] && continue
    if [ -n "$MTN_AGENT_RUNID" ] && printf '%s' "$line" | grep -qF "$MTN_AGENT_RUNID"; then continue; fi
    [ -d "/proc/$pid" ] || continue
    _mtn_guard_add_reason "user game running: [$pid] $(printf '%s' "$line" | cut -c1-160) — skipping automated run (never touch user processes)"
    break
  done < <(pgrep -af "$pat" 2>/dev/null || true)
}

# --- R4b: free RAM >= 6000 MB -------------------------------------------------------------------
mtn_guard_check_mem() {
  local avail_mb
  avail_mb="$(awk '/^MemAvailable:/{print int($2)}' /proc/meminfo 2>/dev/null || true)"
  if [ -z "$avail_mb" ] || [ "$avail_mb" -lt 6000 ]; then
    _mtn_guard_add_reason "free RAM ${avail_mb:-?} MB < 6000 MB required (16 GB box; must coexist with the user's GTNH)"
  fi
}

# --- R4c: free VRAM >= 3000 MiB -----------------------------------------------------------------
mtn_guard_check_vram() {
  local free_mib
  if ! command -v nvidia-smi >/dev/null 2>&1; then
    _mtn_guard_add_reason "nvidia-smi not found — cannot verify >= 3000 MiB free VRAM"
    return
  fi
  free_mib="$(nvidia-smi --query-gpu=memory.free --format=csv,noheader,nounits 2>/dev/null | head -1 | tr -d ' ')"
  if [ -z "$free_mib" ] || [ "${free_mib%%.*}" -lt 3000 ]; then
    _mtn_guard_add_reason "free VRAM ${free_mib:-?} MiB < 3000 MiB required"
  fi
}

# --- R4d: one agent client at a time (lockfile) -------------------------------------------------
mtn_guard_lock() {
  mkdir -p "$MTN_AGENT_BASE"
  if ! mkdir "$MTN_AGENT_LOCK" 2>/dev/null; then
    _mtn_guard_add_reason "another agent run is in progress (lock $MTN_AGENT_LOCK) — at most one agent client at a time"
    return 1
  fi
  printf '%s\n' "$$ $(date -Is)" > "$MTN_AGENT_LOCK/owner" 2>/dev/null
  return 0
}

mtn_guard_unlock() {
  if [ -d "$MTN_AGENT_LOCK" ] && [ -f "$MTN_AGENT_LOCK/owner" ] \
     && [ "$(cat "$MTN_AGENT_LOCK/owner" 2>/dev/null | awk '{print $1}')" = "$$" ]; then
    rm -rf "$MTN_AGENT_LOCK"
  fi
}

# --- R1: owned workspace ------------------------------------------------------------------------
mtn_guard_make_workspace() {
  if [ -z "$MTN_AGENT_RUNID" ]; then MTN_AGENT_RUNID="$(date +%Y%m%d-%H%M%S)-$$"; fi
  MTN_AGENT_DIR="${MTN_AGENT_BASE}/${MTN_AGENT_RUNID}"
  mkdir -p "$MTN_AGENT_DIR"
  printf '%s\n' "$MTN_AGENT_DIR"
}

# --- report / abort helpers ---------------------------------------------------------------------
mtn_guard_report() {
  if [ "$MTN_GUARD_OK" = "0" ]; then
    echo "mtn-guard: OK — no user game, memory sufficient, single agent slot free"
  else
    echo "mtn-guard: ABORT — reasons:${MTN_GUARD_REASONS}"
  fi
}

mtn_guard_abort_or_return() {
  if [ "$MTN_GUARD_OK" != "0" ]; then
    mtn_guard_report >&2
    mtn_guard_unlock
    exit "$MTN_GUARD_EXIT_ABORT"
  fi
}

# --- R3: PGID helpers (kill ONLY our own process group) -----------------------------------------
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
  [ "$pgid" = "$my_pgid" ] && return 0   # refuse to kill-off our own guard shell
  echo "mtn-guard: killing own run PGID $pgid (TERM then KILL)"
  kill -TERM -- "-$pgid" 2>/dev/null || true
  sleep 2
  kill -KILL -- "-$pgid" 2>/dev/null || true
}

# --- full preflight -----------------------------------------------------------------------------
mtn_guard_check_env() {
  MTN_GUARD_OK=0; MTN_GUARD_REASONS=""
  mtn_guard_check_user_game
  mtn_guard_check_mem
  mtn_guard_check_vram
  mtn_guard_lock || true
}
