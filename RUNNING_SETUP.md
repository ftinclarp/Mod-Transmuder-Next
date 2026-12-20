# RUNNING_SETUP — phantom 1.21.1 proxy bridge: automated runs

This repo is the Fabric 1.21.1 side of the phantom bridge. `./gradlew runClient`
boots the real client **headless** (no GUI window): the phantom 1.7.10 engine runs
server-side inside the same JVM and drives the 1.21.1 proxy registry bridge.

## Prerequisites

- Java 21: `export JAVA_HOME=/usr/lib/jvm/java-21-openjdk`
- `xvfb-run` (package `xorg-server-xvfb`) if running from a Wayland session
- The three sibling 1.7.10 repositories, checked out next to this one under the
  same parent directory and built once:

  | sibling repo | build command | artifact consumed by `runClient` |
  |---|---|---|
  | `../MTN-layer-1.7.10` | `./gradlew assembleLayer` | `build/libs/mtn-layer-1.7.10.jar` (the 1.7.10 payload) |
  | `../MTN-transformer-1.7.10` | `./gradlew jar` | `build/libs/mtn-transformer-1.7.10.jar` + `lib/asm-all-5.0.3.jar` |
  | `../MTN-fake-api-1.7.10` | `./gradlew jar` | `build/libs/mtn-fake-api-1.7.10.jar` |

  `../MTN-1.7.10-mcp` is the read-only MCP stand supplying libraries, the 1.7.10
  jar/natives, assets and `mcp/conf`. `checkPhantomPayload` fails fast with the
  exact missing path if any of these has not been built.
- The phantom example mod jar lives in `../MTN-layer-1.7.10/payload/mods/`
  (`mtnexample-1.0.jar`); `runClient` defaults `-Dphantom.modsDir` to it.

## 4-jar target architecture (MTN-REARCH-001)

Four jars make up the runtime; the Fabric host is this repo's own `jar` (a single
jar holding the version-agnostic core `mtn.core.*` **and** the Fabric 1.21.1 host
classes; there is no separate `core` module). Build everything and run:

```sh
./gradlew jar              # this repo: Mod-Transmuder-Next host+core jar
# plus the three sibling builds listed above
```

| jar | repo | role | path |
|---|---|---|---|
| **Mod-Transmuder-Next** | this repo | version-agnostic core `mtn.core.{RuntimeConfig,UrlAssembler,Transform,TransformRegistry,ClassDumpSink}` + Fabric 1.21.1 host (`PhantomBridge`, `PhantomBridgeClient`, `PhantomSelftest`) | `build/libs/mod-transmuder-next.jar` (production `remapJar`; dev jar `build/devlibs/mod-transmuder-next-dev.jar`) |
| **MTN-layer-1.7.10** | `../MTN-layer-1.7.10` | heavy payload: relocated MC 1.7.10 + Forge/FML + launchwrapper, first-wins-merged | `build/libs/mtn-layer-1.7.10.jar` (~9 MB) |
| **MTN-transformer-1.7.10** | `../MTN-transformer-1.7.10` | versioned bytecode transforms + phantom loader (`Transformers`,`Relocator`,`PhantomLaunchLoader`, ObjectHolderRef override); compiled to **Java 8 bytecode** (FML/ASM 5.0.3 must be able to read it) | `build/libs/mtn-transformer-1.7.10.jar` (26 KB) |
| **MTN-fake-api-1.7.10** | `../MTN-fake-api-1.7.10` | compatibility-shim placeholder (`mtn.fakeapi.Shims`) — early | `build/libs/mtn-fake-api-1.7.10.jar` (1 KB) |

`runClient` auto-wires all four: `-Dphantom.layerJar` = the layer jar (single-jar
payload replacing the separate forge jar + launchwrapper + classes dir; byte-equivalent
because the merge is first-wins in the same runtime URL order), and
`-Dphantom.extraJars` = ASM 5.0.3 + transformer + fake-api. **The host jar is
deliberately NOT on the phantom URL set** — the phantom world must never see
fabric-dependent host classes (FML discovery chokes on `net.fabricmc.*`).
Legacy `-Dphantom.forgeJar` / `-Dphantom.extraJars` on the CLI are still honoured
(appended/override) for back-compat. The host keeps the 1.7.10-specific FML/Forge
bootstrap + proxy registration (`PhantomBridge`) — that host placement is a
documented remaining gap; the phantom structure is untouched ("structure is law").

## Standard headless run (all modes)

Run from the repo root. The payload + extra jars are injected by `runClient` itself,
so only the mode flags are needed:

```sh
rm -rf /tmp/phantom-fabric-run/relocated-mods
JAVA_HOME=/usr/lib/jvm/java-21-openjdk ./gradlew runClient \
  -Dphantom.runtimeOnly=true
```

Mode flags (append to the same command):

- `-Dphantom.touch=true` — TOUCH-001 visual touch: loads "New World", logs the
  `mtn_example:*` entries in Building Blocks / Ingredients / Search tabs, places
  blocks, holds `mtn_example:myitem`, saves `run/screenshots/TOUCH-world.png`,
  clean `scheduleStop()`.
- `-Dphantom.selftest=true` — 23-check assertion harness; exits 0 on PASS,
  `System.exit(1)` on FAIL (forces a red `runClient`).
- `-Dphantom.world=<seed>` (non-runtimeOnly; MTN-WORKING-COVERAGE-002 GOAL-3 hook) — once the phantom
  1.7.10 client is at the main menu, start its `IntegratedServer` DIRECTly from the host: worldgen +
  server tick + spawned entities/zombie/cow/arrow + 10 vanilla commands. Pair with
  `-Dphantom.worldDriven=true` (idle stop saves+shuts the phantom world first) and
  `-Dphantom.idle_secs=N` (host waits N s then `scheduleStop`). Options: `-Dphantom.worldType=DEFAULT|LARGE_BIOMES|FLAT|AMPLIFIED`,
  `-Dphantom.worldName=...`. The world saves under `<gamedir>/saves/<folder>/` (RegionFile `.mca` +
  `level.dat`).
- `-Dphantom.coverage=true` — enables the JaCoCo agent (0.8.12, only
  `mtn.minecraft_layer.*` + `mtn.forge_layer.*`). Pair it with
  `-Dphantom.classDump=$PWD/reports/jacoco-dump` so the phantom loader dumps the exact byte[]
  it defines (byte-exact CRCs, honest report). Afterwards regenerate with
  `JAVA_HOME=/usr/lib/jvm/java-21-openjdk bash tools/jacoco/coverage_report.sh`.
  Full coverage command (headless, under Xvfb):
  `scripts/run-headless.sh -Dphantom.runtimeOnly=true
  -Dphantom.coverage=true -Dphantom.touch=true -Dphantom.classDump=$PWD/reports/jacoco-dump`.

The phantom window is **always hidden** while these modes run; only
`-Dphantom.showWindow=true` reveals it (used for manual visual inspection, never
in automation).

### Local run state required by the selftest/touch modes

`run/` is a local, git-ignored Loom directory. The selftest and touch modes load the
existing **"New World" save** and wait for `TitleScreen` with no overlay, so `run/` must
contain:

- `run/options.txt` with `onboardAccessibility:false` — a fresh `run/` defaults that to
  `true`, which shows `AccessibilityOnboardingScreen` instead of `TitleScreen` and makes the
  selftest wait until its 180 s timeout.
- `run/saves/New World/` — the world started by `-Dphantom.selftest=true` / `touch`.

## Wayland + Xvfb (this host)

The host runs **Wayland** (`XDG_SESSION_TYPE=wayland`, `WAYLAND_DISPLAY=wayland-1`).
LWJGL 3 / GLFW defaults to the native Wayland backend, which does not play well
with headless automation, so we force the X11 path and give the client a private
virtual display with `Xvfb`.

Exact command (fish script in the repo; forwards all `$argv` to `runClient`):

```sh
scripts/run-headless.sh -Dphantom.runtimeOnly=true -Dphantom.selftest=true
```

Under the hood the script runs:

```sh
xvfb-run -a -s "-screen 0 1280x720x24 +extension GLX +extension RANDR" \
  env WAYLAND_DISPLAY= XDG_SESSION_TYPE=x11 ALSOFT_DRIVERS=null \
  ./gradlew runClient <flags>
```

Notes verified on this host:

- **No window on `:0`**: the client renders into the Xvfb private display, never
  the user's session. `DISPLAY=:0 xwininfo -root -tree | grep -i minecraft`
  returns nothing during and after an automated run.
- **Silent audio (`ALSOFT_DRIVERS=null`)**: the script forces OpenAL-soft's null
  backend so headless runs never open the host's real output device (previously
  `OpenAL initialized on device Logitech G PRO X Gaming Headset ...`). The 1.21.1
  **Sound engine still starts** (`OpenAL initialized on device No Output` /
  `Sound engine started`) and selftest remains 23/23 PASS. Add `ALSOFT_DRIVERS=null`
  to any hand-written `xvfb-run ... env WAYLAND_DISPLAY= XDG_SESSION_TYPE=x11` line too.
- **Hardware GL**: `Xvfb + glxinfo -B` reports NVIDIA RTX 3060, GL 4.6, direct
  rendering — no `LIBGL_ALWAYS_SOFTWARE` needed. LLVMpipe software rendering is
  only a fallback if a different driver/host fails to create a GL context; do not
  set `LIBGL_ALWAYS_SOFTWARE=1` by default.
- Pass the usual `-Dphantom.touch=true` / `-Dphantom.selftest=true` /
  `-Dphantom.coverage=true` flags through the script for the corresponding mode;
  the client stays hidden (no `-Dphantom.showWindow`).
