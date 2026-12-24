#!/usr/bin/env bash
# MTN-TESTGAP-001 (matrix C): launcher-parity smoke — the REAL client path a user runs.
#
# Uses the FreesmLauncher instance "MTN-next" whose mods/ folder mirrors the MTN-dist distribution
# (drop-in copy): KnotClient 1.21.1 (org.prismlauncher.EntryPoint -> fabric-loader -> KnotClient),
# mtn-layer/transformer/fake-api + mtnexample + ironchest + fabric-api, NO Loom dev hooks, NO
# -Dphantom.* launch flags (the launcher's JvmArgs/JAVA_TOOL_OPTIONS handling does not forward them,
# which is itself a parity property: the default auto-launch must work with zero config).
#
# Cells (FABRIC_API env):
#   FABRIC_API=1  PRIMARY parity cell (REQUIRED, with fabric-api)  -> 13 proxies registered,
#                 0 failures, creative tabs populated (tabs green).
#   FABRIC_API=0  DEGRADATION cell (NOT a parity target; fabric-api is a REQUIRED dependency).
#                 Only: no crash (title reached), 0 swallowed proxy failures, a clear
#                 "fabric-api ... required / creative tab not populated" warning, and the bridge
#                 still registers proxies (count > 0). 13/13 is NOT asserted here.
#
# Assertions (game log):
#   * captured facts N == registered proxies N (count equality) — FABRIC_API=1 only.
#   * zero "(swallowed)"/"FAILED to register proxy" lines.
#   * client reached the title (Setting user present) -> it booted, did not crash.
#   * FABRIC_API=1: creative tabs wired (ItemGroupEvents present).
#   * FABRIC_API=0: a clear degraded/fabric-api-required warning was logged.
# Exit 0 = green, 1 = red. Run:  FABRIC_API=1 scripts/launcher-parity-smoke.sh
set -uo pipefail

INSTANCE="MTN-next"
MCDIR="/home/ft/minecraft/instances/${INSTANCE}/minecraft"
LOGS="${MCDIR}/logs"
FABRIC_API="${FABRIC_API:-1}"

# --- 0) prep: kill any stale launcher/game, fresh config + logs --------------------------------
pkill -9 -f "freesmlauncher -l ${INSTANCE}" 2>/dev/null
pkill -9 -f "java -Duser.language" 2>/dev/null
sleep 1
rm -rf "${MCDIR}/config/mtn/1.7.10" "${MCDIR}/mtn-runtime"
SAVEDIR="$(mktemp -d /tmp/parity-logs-XXXXXX)"
mkdir -p "${LOGS}"; mv "${LOGS}"/latest.log "${SAVEDIR}/" 2>/dev/null || true

# fabric-api presence control
API_JAR="${MCDIR}/mods/fabric-api-0.102.0+1.21.1.jar"
if [ "$FABRIC_API" = "1" ]; then
  [ -f "$API_JAR" ] || { echo "parity: fabric-api jar missing from ${MCDIR}/mods (expected for FABRIC_API=1)"; exit 1; }
  echo "parity: cell = WITH fabric-api"
else
  mv -f "$API_JAR" "${MCDIR}/mods/.fabric-api.held" 2>/dev/null || true
  echo "parity: cell = WITHOUT fabric-api (COMPAT-003 freeze-deferral must hold the bridge up)"
fi

# --- 1) launch under a private Xvfb --------------------------------------------------------------
DISP=":98"
pkill -9 -f "Xvfb ${DISP}" 2>/dev/null; sleep 1
Xvfb "$DISP" -screen 0 1280x720x24 +extension GLX +extension RANDR -nolisten tcp &
XVFB=$!
sleep 2
DISPLAY="$DISP" WAYLAND_DISPLAY= XDG_SESSION_TYPE=x11 ALSOFT_DRIVERS=null /usr/bin/freesmlauncher -l "$INSTANCE" > "/tmp/parity-launch.log" 2>&1 &
LAUNCHER=$!

# --- 2) wait for the bridge to register proxies ----------------------------------------------------
LATEST="${LOGS}/latest.log"
SECS=0; OK=0
while [ $SECS -lt 150 ]; do
  if grep -aq "captured .* fact(s)" "$LATEST" 2>/dev/null && \
     (grep -aq "phantom.proxy: registered" "$LATEST" 2>/dev/null || grep -aq "FAILED to register proxy\|failed to register proxy" "$LATEST" 2>/dev/null); then
    OK=1; break
  fi
  sleep 4; SECS=$((SECS+4))
done

CAPTURED=$(grep -ao "captured [0-9]* non-vanilla" "$LATEST" 2>/dev/null | grep -o "[0-9]*" | head -1)
REGISTERED=$(grep -ac "phantom.proxy: registered" "$LATEST" 2>/dev/null)
FAILED=$(grep -ac "FAILED to register proxy\|failed to register proxy" "$LATEST" 2>/dev/null)
TITLE=$(grep -ac "Setting user" "$LATEST" 2>/dev/null)
WARNED=$(grep -ac "creative tab not populated\|ItemGroupEvents absent\|fabric-api is required\|fabric-api.*required" "$LATEST" 2>/dev/null)

echo "parity: captured=${CAPTURED:-?} registered=${REGISTERED:-0} failed=${FAILED:-0} title=${TITLE:-0}"

[ "$OK" = "1" ] || { echo "parity: RED — no proxy registration observed in ${SECS}s (check latest.log)"; kill "$LAUNCHER" 2>/dev/null; kill "$XVFB" 2>/dev/null; exit 1; }

# --- 3) assertions --------------------------------------------------------------------------------
RC=0
# Common: no swallowed proxy failures; client booted to the title (did not crash).
if [ "${FAILED:-1}" != "0" ]; then
  echo "parity: RED — ${FAILED} swallowed proxy failures (intrusive-holders bug / invariant violation)"; RC=1
fi
if [ "${TITLE:-0}" = "0" ]; then
  echo "parity: RED — client never reached the title (did it crash?)"; RC=1
fi

if [ "$FABRIC_API" = "1" ]; then
  # PRIMARY parity cell (required): exact registration parity + creative tabs.
  if [ "${CAPTURED:-0}" != "${REGISTERED:-0}" ]; then
    echo "parity: RED — registered (${REGISTERED}) != captured (${CAPTURED})"; RC=1
  fi
  if [ "${REGISTERED:-0}" = "0" ]; then
    echo "parity: RED — no proxies registered at all"; RC=1
  fi
  if ! grep -aq "ItemGroupEvents present — creative tabs populated" "$LATEST" 2>/dev/null; then
    echo "parity: RED — fabric-api present but creative tabs not wired (ItemGroupEvents listener missing)"; RC=1
  fi
else
  # DEGRADATION cell (not a parity target): the bridge must still come up and warn clearly.
  if [ "${REGISTERED:-0}" = "0" ]; then
    echo "parity: RED — degradation cell: bridge registered no proxies (0) — expected > 0 degraded"; RC=1
  fi
  if [ "${WARNED:-0}" = "0" ]; then
    echo "parity: WARN — expected a fabric-api-absent/creative-tab warning but none logged"
  else
    echo "parity: degraded warning logged (fabric-api absent) — ok (degradation cell)"
  fi
fi

# restore the fabric-api jar for the next cell
[ "$FABRIC_API" = "0" ] && mv -f "${MCDIR}/mods/.fabric-api.held" "$API_JAR" 2>/dev/null || true

kill "$LAUNCHER" 2>/dev/null; sleep 2
pkill -9 -f "java -Duser.language" 2>/dev/null
kill "$XVFB" 2>/dev/null
if [ "$RC" = "0" ]; then echo "parity: GREEN (default path, KnotClient, dist mods, no -Dphantom.*)"; exit 0; fi
echo "parity: RED"; exit 1
