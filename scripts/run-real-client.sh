#!/usr/bin/env bash
# MTN-TURN-37: launch the REAL client (production/intermediary jar) against the REAL user instance
# gameDir (/home/ft/minecraft/instances/MTN-next/minecraft). NO harness automation by default: the
# in-game selftest/world-driver ONLY arms when -Dphantom.selftest=true is passed explicitly (a fresh
# world, join, place ironchest:blockironchest, give ironchest:irongoldupgrade, right-click =
# dev.shadow_unsafe_stub / any world-driven run). A plain launch (no flags) boots the bridge + the
# 1.7.10 phantom client and idles with ZERO /give /setBlock /onUse automation.
#
#   scripts/run-real-client.sh                     # production behavior: no automation
#   scripts/run-real-client.sh -Dphantom.selftest=true [-Dphantom.world=12345 -Dphantom.worldDriven=true]
#   scripts/run-real-client.sh -Dphantom.breakLogicDispatch=true
#
# Reads the READ-ONLY FreesmLauncher stand for the classpath/libraries; flattens fabric-api's nested
# modules into a staging mods/ (the launcher stages them the same way); gameDir/logs/saves stay the
# real instance so the manual log path is authoritative.
set -uo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)" && cd "$SCRIPT_DIR/.."
. "$SCRIPT_DIR/mtn-agent-workspace.sh"

GAME="${GAME:-/home/ft/minecraft/instances/MTN-next/minecraft}"
DISP="${MTN_X_DISPLAY:-:97}"
MTN_GUARD_TIMEOUT="${MTN_GUARD_TIMEOUT:-170}"
MTN_CLIENT_XMX="${MTN_CLIENT_XMX:-2G}"
LAUNCHER_STAND="${LAUNCHER_STAND:-/home/ft/.local/share/FreesmLauncher}"
VANILLA_JAR="${VANILLA_JAR:-/home/ft/.gradle/caches/neoformruntime/artifacts/minecraft_1.21.1_client.jar}"
ASSET_ROOT="${ASSET_ROOT:-/home/ft/.gradle/caches/fabric-loom/assets}"
export MTN_CLIENT_XMX

MYARGS=()
for a in "$@"; do
  case "$a" in
    -Dphantom.keepWorkspace=true) MTN_KEEP_WORKSPACE=1 ;;
    -Dphantom.*) MYARGS+=("$a") ;;
    *) echo "launcher: ignoring arg $a" ;;
  esac
done
MTN_KEEP_WORKSPACE="${MTN_KEEP_WORKSPACE:-0}"
export MTN_KEEP_WORKSPACE

[ -d "$GAME" ] || { echo "real: ABORT — instance gameDir missing: $GAME"; exit 42; }
[ -d "$LAUNCHER_STAND/libraries" ] || { echo "real: ABORT — launcher stand missing: $LAUNCHER_STAND"; exit 42; }
[ -f "$VANILLA_JAR" ] || { echo "real: ABORT — vanilla jar missing: $VANILLA_JAR"; exit 42; }

trap 'mtn_guard_unlock' EXIT
AI="$(mtn_guard_make_workspace)"
# staging dirs: flattened fabric-api mods + native libs (never touch the instance's mods/)
STAGE="$AI/stage"
mkdir -p "$STAGE/mods" "$STAGE/natives"

# flatten fabric-api nested modules exactly like the launcher stages them
API="$GAME/mods/fabric-api-0.102.0+1.21.1.jar"
if [ -f "$API" ]; then
  python3 - "$API" "$STAGE/mods" <<'PY'
import sys, zipfile, os, shutil
src, outdir = sys.argv[1], sys.argv[2]
z = zipfile.ZipFile(src)
mods = [n for n in z.namelist() if n.startswith("META-INF/jars/") and n.endswith(".jar")]
for i, n in enumerate(mods):
    out = os.path.join(outdir, "fabric-api-module-%02d.jar" % i)
    with z.open(n) as fi, open(out, "wb") as fo:
        shutil.copyfileobj(fi, fo)
print("real: flattened %d fabric-api modules" % len(mods))
PY
  # also copy the other instance mods into the staging mods set (same jars the real client loads)
  for j in "$GAME"/mods/*.jar; do
    b="$(basename "$j")"
    [ "$b" = "fabric-api-0.102.0+1.21.1.jar" ] && continue
    cp -p "$j" "$STAGE/mods/$b"
  done
else
  echo "real: WARN — no fabric-api fat jar in instance mods; using instance mods as-is"
fi
# TURN-38 (B): the dev harness (selftest/smoke/world-driver) is a SEPARATE testmod jar
# (build/libs/mod-transmuder-next-dev.jar), never part of the production jar. Stage it along with the
# production jar ONLY when explicit dev flags are requested; a plain no-flag launch stages the
# production jar alone (zero in-game automation).
if [ "${#MYARGS[@]}" -gt 0 ]; then
  DEV_JAR="$SCRIPT_DIR/../build/libs/mod-transmuder-next-dev.jar"
  if [ -f "$DEV_JAR" ]; then
    cp -p "$DEV_JAR" "$STAGE/mods/mod-transmuder-next-dev.jar"
    echo "real: staged DEV testmod jar (mod-transmuder-next-dev.jar) for flags ${MYARGS[*]}"
  else
    echo "real: WARN — dev flags set but $DEV_JAR missing (run ./gradlew remapDevJar); dev harness unavailable"
  fi
fi

# classpath: launcher-stand libraries + vanilla + staging mods (one java -cp, like the launcher)
CLASSPATH="$(python3 - "$LAUNCHER_STAND" "$VANILLA_JAR" "$STAGE/mods" <<'PY'
import sys, os, json
stand, vanilla, modsdir = sys.argv[1], sys.argv[2], sys.argv[3]
metadir = os.path.join(stand, "meta")
COMPONENTS = [
    "net.minecraft/1.21.1.json",
    "org.lwjgl3/3.3.3.json",
    "net.fabricmc.fabric-loader/0.20.1.json",
    "net.fabricmc.intermediary/1.21.1.json",
]
def local_path(g, a, v, cls=None):
    rel = os.path.join("libraries", *g.split("."), a, v)
    base = f"{a}-{v}"
    cands = [f"{base}{('-'+cls) if cls else ''}.jar"]
    if cls:
        cands.append(base + ".jar")
    for c in cands:
        p = os.path.join(stand, rel, c)
        if os.path.isfile(p):
            return p
    return None
jar = []
for comp in COMPONENTS:
    meta = os.path.join(metadir, comp)
    if not os.path.isfile(meta):
        continue
    try:
        d = json.load(open(meta))
    except Exception:
        continue
    for l in d.get("libraries", []):
        n = l.get("name", "")
        if not n:
            continue
        parts = n.split(":")
        if len(parts) < 3:
            continue
        g, a, v = parts[0], parts[1], parts[2]
        cls = parts[3] if len(parts) >= 4 else None
        if cls and "linux" not in cls:
            continue
        p = local_path(g, a, v, cls)
        if p and p not in jar:
            jar.append(p)
for f in sorted(os.listdir(modsdir)):
    if f.endswith(".jar"):
        p = os.path.join(modsdir, f)
        if os.path.isfile(p) and p not in jar:
            jar.append(p)
if vanilla not in jar:
    jar.append(vanilla)
print(":".join(jar))
PY
)"
[ -n "$CLASSPATH" ] || { echo "real: ABORT — empty classpath"; exit 42; }

# lwjgl natives (3.3.3) into the staging natives dir
for n in lwjgl-natives-linux lwjgl-glfw-natives-linux lwjgl-openal-natives-linux lwjgl-stb-natives-linux lwjgl-tinyfd-natives-linux lwjgl-jemalloc-natives-linux lwjgl-freetype-natives-linux; do
  j="$LAUNCHER_STAND/libraries/org/lwjgl/$n/3.3.3/$n-3.3.3.jar"
  [ -f "$j" ] && unzip -o -q -j "$j" "*.so" -d "$STAGE/natives" 2>/dev/null
done

# private Xvfb
for p in $(pgrep -af "Xvfb $DISP" 2>/dev/null | awk '{print $1}'); do
  echo "real: removing stale Xvfb on $DISP (pid $p)"; kill -TERM "$p" 2>/dev/null || true
done
sleep 1
Xvfb "$DISP" -screen 0 1280x720x24 +extension GLX +extension RANDR -nolisten tcp &
XVFB_PID=$!
sleep 1
export DISPLAY="$DISP" WAYLAND_DISPLAY= XDG_SESSION_TYPE=x11 ALSOFT_DRIVERS=null

JAVA="${JAVA:-/usr/lib/jvm/java-21-openjdk/bin/java}"
PH_FLAGS=()
for a in "${MYARGS[@]}"; do PH_FLAGS+=("$a"); done
PH_FLAGSTR="${PH_FLAGS[*]}"
export JAVA CLASSPATH GAME DISP ASSET_ROOT STAGE AI MTN_CLIENT_XMX PH_FLAGSTR MTN_TMP

echo "real: launching KnotClient game=$GAME stageModes=$STAGE/mods flags=${PH_FLAGS[*]}"
setsid bash -c 'cd "$GAME" && exec env DISPLAY="$DISP" WAYLAND_DISPLAY= XDG_SESSION_TYPE=x11 \
  "$JAVA" -Xmx"$MTN_CLIENT_XMX" -Djava.io.tmpdir="$MTN_TMP" -Djava.library.path="$STAGE/natives" $PH_FLAGSTR \
  -cp "$CLASSPATH" \
  net.fabricmc.loader.impl.launch.knot.KnotClient \
  --gameDir "$GAME" --assetsDir "$ASSET_ROOT" --assetIndex 17 \
  --uuid 00000000-0000-0000-0000-000000000000 --accessToken 0 --userType Legacy \
  --version 1.21.1 --versionType release --username Agent \
  > "$AI/launch.log" 2>&1' &
LAUNCH_PID=$!
echo "$LAUNCH_PID" > "$AI/launch.pid"
PGID="$(mtn_guard_pgid_of "$LAUNCH_PID")"
echo "$PGID" > "$AI/run.pgid"
echo "real: launched KnotClient (pid $LAUNCH_PID, pgid ${PGID:-?}) log=$AI/launch.log"
echo "real: instance logs/latest.log = $GAME/logs/latest.log"
echo "REAL_RUN=$AI"
