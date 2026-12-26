#!/usr/bin/env bash
# MTN-TESTGAP-001 (matrix C) — launcher-parity smoke, ISOLATED + GUARDED (MTN-GUARD-001).
# Replaces the old freesmlauncher/user-instance launch. This script:
#   * NEVER touches ~/minecraft/instances/* and never launches the user's launcher.
#   * Builds an owned fresh /tmp/mtn-agent/<runid>/parity dir (gameDir, mods, config, natives);
#     the 7 jars (4 MTN + ironchest + mtnexample + fabric-api) are copied from the repo into the
#     isolated mods/ folder.
#   * References the READ-ONLY launcher stand: the vanilla 1.21.1 client jar (gradle neoform cache),
#     the assets cache (fabric-loom cache) and the FreesmLauncher libraries tree.
#   * Launches the REAL client path: KnotClient (net.fabricmc.loader.impl.launch.knot.KnotClient)
#     with fabric-loader 0.20.1, NO Loom dev hooks, NO -Dphantom.* flags (the same parity property:
#     the default auto-launch must work with zero config).
#   * Runs the preflight guard (abort 42) + setsid/PGID + hard timeout + -Xmx2G and only own-group
#     kills (no pkill -f java|gradle|minecraft|KnotClient|NewLaunch, no killall).
#
# Cells (FABRIC_API env): FABRIC_API=1 PRIMARY (with fabric-api, 13/13).
# Exit 0 = green, 1 = red, 42 = aborted by guard / stand incomplete.
# Run:  FABRIC_API=1 scripts/launcher-parity-smoke.sh
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)" && cd "$SCRIPT_DIR/.."
. "$SCRIPT_DIR/mtn-env-guard.sh"

DISP="${MTN_X_DISPLAY:-:98}"
FABRIC_API="${FABRIC_API:-1}"
MTN_GUARD_TIMEOUT="${MTN_GUARD_TIMEOUT:-180}"
MTN_CLIENT_XMX="${MTN_CLIENT_XMX:-2G}"
LAUNCHER_STAND="${LAUNCHER_STAND:-/home/ft/.local/share/FreesmLauncher}"
VANILLA_JAR="${VANILLA_JAR:-/home/ft/.gradle/caches/neoformruntime/artifacts/minecraft_1.21.1_client.jar}"
ASSET_ROOT="${ASSET_ROOT:-/home/ft/.gradle/caches/fabric-loom/assets}"
ASSET_INDEX="1.21.1-17.json"

MTN_XMX="2G"
export MTN_CLIENT_XMX

CHECK_ENV=0
for a in "$@"; do [ "$a" = "--check-env" ] && { CHECK_ENV=1; break; }; done

mtn_guard_check_env
if [ "$CHECK_ENV" = "1" ]; then
  mtn_guard_report
  mtn_guard_unlock
  [ "$MTN_GUARD_OK" = "0" ] && exit 0
  exit "$MTN_GUARD_EXIT_ABORT"
fi
mtn_guard_abort_or_return
trap 'mtn_guard_unlock' EXIT

# ------------------------------ owned isolated workspace (R1) ------------------------------
AI="$(mtn_guard_make_workspace)"
GAME="$AI/parity/minecraft"
mkdir -p "$GAME/mods" "$GAME/config/fabric" "$GAME/natives" "$GAME/saves" "$GAME/logs"
echo "parity: isolated game dir -> $GAME"

# copy the 7 jars (4 MTN + ironchest + mtnexample [+ fabric-api]) from the repo dist run/mods
find run/mods -maxdepth 1 -name "*.jar" -print0 | while IFS= read -r -d '' j; do
  cp -p "$j" "$GAME/mods/"; done
API_JAR_CACHE="/mnt/Storage/dev/projects/java/mtn/Mod-Transmuder-Next/.gradle/loom-cache/remapped_mods/net_fabricmc_yarn_1_21_1_1_21_1_build_3_v2/net/fabricmc/fabric-api/fabric-api/0.102.0+1.21.1/fabric-api-0.102.0+1.21.1.jar"
if [ "$FABRIC_API" = "1" ]; then
  [ -f "$API_JAR_CACHE" ] || { echo "parity: ABORT — fabric-api remapped jar not found (expected for FABRIC_API=1)"; exit 42; }
  cp -p "$API_JAR_CACHE" "$GAME/mods/" 
  # fabric-api 0.102.0 publishes as a NESTED-MODULES fat jar (48 module jars under META-INF/jars/).
  # Under a direct KnotClient launch those nested jar URLs are not surfaced to the app classloader,
  # so flatten them into the isolated mods/ as individual module jars (same set the launcher stages).
  python3 - "$GAME/mods/fabric-api-0.102.0+1.21.1.jar" "$GAME/mods" <<'PY'
import sys, zipfile, os, shutil
src, outdir = sys.argv[1], sys.argv[2]
z = zipfile.ZipFile(src)
cnt = 0
for n in z.namelist():
    if n.startswith("META-INF/jars/") and n.endswith(".jar"):
        target = os.path.join(outdir, os.path.basename(n))
        if not os.path.exists(target):
            with z.open(n) as f, open(target, "wb") as w:
                shutil.copyfileobj(f, w)
        cnt += 1
print(f"parity: flattened {cnt} fabric-api nested module jars -> {outdir}")
PY
  echo "parity: cell = WITH fabric-api"
else
  echo "parity: cell = WITHOUT fabric-api (degradation cell, not a parity target)"
fi
echo "parity: isolated mods = $(ls "$GAME/mods")"

# seed a fresh config + resource pack resolvers (auto-extracted by the runtime)
cp -a run/config/mtn "$GAME/config/" 2>/dev/null || true

# ------------------------------ read-only stand sanity ------------------------------------
[ -f "$VANILLA_JAR" ] || { echo "parity: ABORT — vanilla 1.21.1 client jar missing at $VANILLA_JAR"; exit 42; }
[ -f "$ASSET_ROOT/indexes/$ASSET_INDEX" ] || { echo "parity: ABORT — asset index $ASSET_INDEX missing at $ASSET_ROOT"; exit 42; }
[ -d "$LAUNCHER_STAND/libraries" ] || { echo "parity: ABORT — launcher libraries stand missing at $LAUNCHER_STAND/libraries"; exit 42; }

# ------------------------------ build classpath + natives (read-only reference) ---------------
# Replicate Prism's dependency resolution from the read-only meta jsons: the 1.21.1 version,
# the org.lwjgl3 3.3.3 component, the fabric-loader component and the intermediary — each maven
# coord resolved to the local stand library jar, plus the isolated mods + vanilla client jar.
CLASSPATH="$(python3 - "$LAUNCHER_STAND" "$VANILLA_JAR" "$GAME/mods" <<'PY'
import json, os, sys
stand, vanilla, modsdir = sys.argv[1], sys.argv[2], sys.argv[3]
metadir = os.path.join(stand, "meta")
COMPONENTS = [
    "net.minecraft/1.21.1.json",
    "org.lwjgl3/3.3.3.json",
    "net.fabricmc.fabric-loader/0.20.1.json",
    "net.fabricmc.intermediary/1.21.1.json",
]
jar = []
def local_path(g, a, v, cls=None):
    rel = os.path.join("libraries", *g.split("."), a, v)
    base = f"{a}-{v}"
    cands = [f"{base}{('-'+cls) if cls else ''}.jar"]
    if cls:  # also try classifier-agnostic builds used by some stands
        cands.append(base + ".jar")
    for c in cands:
        p = os.path.join(stand, rel, c)
        if os.path.isfile(p):
            return p
    return None
for comp in COMPONENTS:
    meta = os.path.join(metadir, comp)
    if not os.path.isfile(meta):
        continue
    try:
        d = json.load(open(meta))
    except Exception as e:
        sys.stderr.write(f"meta skip {comp}: {e}\n"); continue
    for l in d.get("libraries", []):
        n = l.get("name", "")
        if not n:
            continue
        parts = n.split(":")
        if len(parts) < 3:
            continue
        g, a, v = parts[0], parts[1], parts[2]
        cls = parts[3] if len(parts) >= 4 else None
        if cls:                       # only keep the current-OS natives on the classpath
            if "linux" not in cls:
                continue
        p = local_path(g, a, v, cls)
        if p and p not in jar:
            jar.append(p)
# isolated mods + vanilla client
for f in sorted(os.listdir(modsdir)):
    if f.endswith(".jar"):
        p = os.path.join(modsdir, f)
        if p not in jar:
            jar.append(p)
if vanilla not in jar:
    jar.append(vanilla)
print(":".join(jar))
PY
)"
[ -n "$CLASSPATH" ] || { echo "parity: ABORT — empty classpath (stand incomplete)"; exit 42; }

# extract lwjgl 3.3.3 natives into the isolated natives dir (read-only source)
for n in lwjgl-natives-linux lwjgl-glfw-natives-linux lwjgl-openal-natives-linux lwjgl-stb-natives-linux lwjgl-tinyfd-natives-linux lwjgl-jemalloc-natives-linux lwjgl-freetype-natives-linux; do
  jar="$LAUNCHER_STAND/libraries/org/lwjgl/$n/3.3.3/$n-3.3.3.jar"
  [ -f "$jar" ] && unzip -o -q -j "$jar" "*.so" -d "$GAME/natives" 2>/dev/null
done

# ------------------------------ private Xvfb (R2) ------------------------------------------
for p in $(pgrep -af "Xvfb $DISP" 2>/dev/null | awk '{print $1}'); do
  echo "parity: removing stale Xvfb on our display $DISP (pid $p)"
  kill -TERM "$p" 2>/dev/null || true
done
sleep 1
Xvfb "$DISP" -screen 0 1280x720x24 +extension GLX +extension RANDR -nolisten tcp &
XVFB_PID=$!
echo "$XVFB_PID" > "$AI/xvfb.pid"
export DISPLAY="$DISP" WAYLAND_DISPLAY= XDG_SESSION_TYPE=x11 ALSOFT_DRIVERS=null

# ------------------------------ launch KnotClient (own PGID, R3) ----------------------------
LOGLATEST="$GAME/logs/latest.log"
# The bare KnotClient launch has no log4j rolling-file appender, so all console output lands in
# the captured stdout ($AI/launch.log); assert against that (not logs/latest.log).
GREPTARGET="$AI/launch.log"
JAVA="${JAVA:-/usr/lib/jvm/java-21-openjdk/bin/java}"
export CLASSPATH GAME MTN_CLIENT_XMX DISP AI ASSET_ROOT JAVA
setsid bash -c 'cd "$GAME" && exec env DISPLAY="$DISP" WAYLAND_DISPLAY= XDG_SESSION_TYPE=x11 \
  "$JAVA" -Xmx"$MTN_CLIENT_XMX" -Djava.library.path="$GAME/natives" \
  -cp "$CLASSPATH" \
  net.fabricmc.loader.impl.launch.knot.KnotClient \
  --gameDir "$GAME" \
  --assetsDir "$ASSET_ROOT" \
  --assetIndex 17 \
  --uuid 00000000-0000-0000-0000-000000000000 \
  --accessToken 0 \
  --userType Legacy \
  --version 1.21.1 \
  --versionType release \
  --username Agent \
  > "$AI/launch.log" 2>&1' &
LAUNCH_PID=$!
echo "$LAUNCH_PID" > "$AI/launch.pid"
PGID="$(mtn_guard_pgid_of "$LAUNCH_PID")"
echo "$PGID" > "$AI/run.pgid"
echo "parity: launched KnotClient (pid $LAUNCH_PID, pgid ${PGID:-?}) log=$AI/launch.log game=$GAME"

cleanup() {
  local rc=$?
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

# ------------------------------ wait for registration (hard timeout) -------------------------
SECS=0; OK=0
while [ "$SECS" -lt "$MTN_GUARD_TIMEOUT" ]; do
  if ! kill -0 "$LAUNCH_PID" 2>/dev/null; then break; fi
  if grep -aq "captured .* fact" "$GREPTARGET" 2>/dev/null && \
     (grep -aq "phantom.proxy: registered\|FAILED to register proxy\|failed to register proxy" "$GREPTARGET" 2>/dev/null); then
    OK=1; break
  fi
  sleep 5; SECS=$((SECS+5))
done

# still running after registration? stop only our own group
if kill -0 "$LAUNCH_PID" 2>/dev/null; then
  mtn_guard_kill_pgid "$PGID"; wait "$LAUNCH_PID" 2>/dev/null || true
fi

CAPTURED=$(grep -ao "captured [0-9]* non-vanilla" "$GREPTARGET" 2>/dev/null | grep -o "[0-9]*" | head -1)
REGISTERED=$(grep -ac "phantom.proxy: registered" "$GREPTARGET" 2>/dev/null)
FAILED=$(grep -ac "FAILED to register proxy\|failed to register proxy" "$GREPTARGET" 2>/dev/null)
TITLE=$(grep -ac "Setting user" "$GREPTARGET" 2>/dev/null)
WARNED=$(grep -ac "creative tab not populated\|ItemGroupEvents absent\|fabric-api is required\|fabric-api.*required" "$GREPTARGET" 2>/dev/null)

echo "parity: captured=${CAPTURED:-?} registered=${REGISTERED:-0} failed=${FAILED:-0} title=${TITLE:-0} (log=$GREPTARGET)"

[ "$OK" = "1" ] || { echo "parity: RED — no proxy registration observed in ${SECS}s"; exit 1; }

RC=0
[ "${FAILED:-1}" = "0" ] || { echo "parity: RED — ${FAILED} swallowed proxy failures"; RC=1; }
[ "${TITLE:-0}" != "0" ] || { echo "parity: RED — client never reached the title"; RC=1; }
if [ "$FABRIC_API" = "1" ]; then
  [ "${CAPTURED:-0}" = "${REGISTERED:-0}" ] || { echo "parity: RED — registered (${REGISTERED}) != captured (${CAPTURED})"; RC=1; }
  [ "${REGISTERED:-0}" != "0" ] || { echo "parity: RED — no proxies registered"; RC=1; }
  grep -aq "ItemGroupEvents present — creative tabs populated" "$GREPTARGET" 2>/dev/null \
    || { echo "parity: RED — creative tabs not wired"; RC=1; }
else
  [ "${REGISTERED:-0}" != "0" ] || { echo "parity: RED — degradation: no proxies registered"; RC=1; }
  [ "${WARNED:-0}" != "0" ] || echo "parity: WARN — no fabric-api-absent warning logged"
fi

if [ "$RC" = "0" ]; then
  echo "parity: GREEN (default path, KnotClient, isolated mods, no -Dphantom.*)"
  exit 0
fi
echo "parity: RED"
exit 1
