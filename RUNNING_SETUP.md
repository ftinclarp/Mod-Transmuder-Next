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
  | `../MTN-transformer-1.7.10` | `./gradlew jar` | `build/libs/mtn-transformer-1.7.10.jar` (bundles ASM 5.0.3) |
  | `../MTN-fake-api-1.7.10` | `./gradlew jar` | `build/libs/mtn-fake-api-1.7.10.jar` |

  `../MTN-1.7.10-mcp` is the read-only MCP stand supplying libraries, the 1.7.10
  jar/natives, assets and `mcp/conf`. `checkPhantomPayload` fails fast with the
  exact missing path if any of these has not been built.
- The phantom example mod jar lives in `../MTN-layer-1.7.10/payload/mods/`
  (`mtnexample-1.0.jar`); `runClient` defaults `-Dphantom.modsDir` to it.

## 4-jar target architecture (MTN-REARCH-001)

Four jars make up the runtime and all live together in the Fabric 1.21.1 `mods/`
folder (see `../MTN-dist/mods/`):

| jar | repo | role | mod id |
|---|---|---|---|
| **Mod-Transmuder-Next** | this repo | version-agnostic core `mtn.core.{RuntimeConfig,UrlAssembler,Transform,TransformRegistry,ClassDumpSink}` + Fabric 1.21.1 host (`PhantomBridge`, `PhantomBridgeClient`, `PhantomSelftest`) | `phantom-fabric` |
| **MTN-layer-1.7.10** | `../MTN-layer-1.7.10` | heavy payload: relocated MC 1.7.10 + Forge/FML + launchwrapper, first-wins-merged from vendored payload inputs staged to `build/intermediates` by `prepareLayerInputs` | `mtn-layer` |
| **MTN-transformer-1.7.10** | `../MTN-transformer-1.7.10` | versioned bytecode transforms + phantom loader (`Transformers`,`Relocator`,`PhantomLaunchLoader`, ObjectHolderRef override) + **bundled ASM 5.0.3 relocated to `mtn/internal/asm5/`**; compiled to **Java 8 bytecode** (FML/ASM 5.0.3 must be able to read it) | `mtn-transformer` |
| **MTN-fake-api-1.7.10** | `../MTN-fake-api-1.7.10` | compatibility-shim placeholder (`mtn.fakeapi.Shims`) — early | `mtn-fake-api` |

All four jars are Fabric 1.21.1 library mods (environment `*`, no entrypoints). The host
jar (`phantom-fabric`) is the only one with entrypoints. FabricLoader discovers all four
from `mods/`; the host resolves the three 1.7.10 library jars from their FabricLoader
mod origins (`ModContainer.getOrigin().getPaths()`) via
`PhantomBridge.resolveLibraryJarsFromFabric()` and populates `phantom.layerJar` /
`phantom.extraJars` so `UrlAssembler` builds the SAME URL set as the legacy path
(layer -> transformer -> fake-api -> stand libs -> 1.7.10.jar -> staged mods).
**The host jar is deliberately NOT on the phantom URL set** — the phantom world must
never see `net.fabricmc.*` (FML discovery chokes on it).

Build everything (each repo builds on its own) and run:

```sh
./gradlew jar              # this repo: Mod-Transmuder-Next host+core jar
# plus the three sibling builds listed above (layer: ./gradlew assembleLayer,
# transformer/fake-api: ./gradlew jar)
```

Then drop all four jars plus fabric-api 0.102.0+1.21.1 into the Fabric 1.21.1
`mods/` folder and run runClient with the mode flags.

`runClient` auto-wires the phantom URL set. Default path keeps the legacy
sibling-jar wiring (`-Dphantom.layerJar` / `-Dphantom.extraJars` pointing at the
sibling `build/libs` jars). With `-Dphantom.discoverLibs=true` (headless runs that
stage the 3 libs as Fabric mods via `-Dfabric.addMods=<mods dir>`) the jar-path
`-Dphantom.*` props are left EMPTY so the host resolves mtn-layer/transformer/fake-api
through FabricLoader mod origins instead (`mods/` layout). External 1.7.10 data
props are unaffected either way.
Legacy `-Dphantom.forgeJar` / `-Dphantom.extraJars` on the CLI are still honoured
(appended/override) for back-compat; the default 4-jar-only path needs none of them.

### External 1.7.10 data (not the four jars)

Everything else is read-only external data, not a runtime jar of the architecture:

| property | source |
|---|---|
| `-Dphantom.libs` | stand `../MTN-1.7.10-mcp/mcp/jars/libraries/**` (1.7.10 dependency libs: netty, guava, authlib, lwjgl, icu, …) |
| `-Dphantom.jar17` | stand `../MTN-1.7.10-mcp/mcp/jars/versions/1.7.10/1.7.10.jar` (vanilla 1.7.10) |
| `-Dphantom.natives` | stand `../MTN-1.7.10-mcp/mcp/jars/versions/1.7.10/1.7.10-natives` |
| `-Dphantom.assets` | stand `../MTN-1.7.10-mcp/mcp/jars/assets` |
| `-Dphantom.mcpCsvDir` | stand `../MTN-1.7.10-mcp/mcp/conf` (SRG→MCP csv for relocation) |
| `-Dphantom.modsDir` | default `../MTN-layer-1.7.10/payload/mods/` (runtime mod jars, staged + relocated by the host, NOT merged into the layer jar) |
| JDK 8 | `../MTN-1.7.10-mcp/tools/jdk8/` (for the standalone 1.7.10 dev tools; the host itself runs on JDK 21) |

### Layer payload inputs (vendored, staged to build/)

`prepareLayerInputs` stages `vendored/forge-phantom-1.7.10.jar`,
`vendored/launchwrapper-1.12-phantom.jar` and `vendored/Start.class` into the layer repo's
gitignored `build/intermediates/layer/`, and `assembleLayer` merges only those staged copies.
The two phantom jars are **irreplaceable vendored inputs**: the original Forge 1.7.10
universal jar + launchwrapper jar and the sandbox relocation tools (ForgeRemap,
phantom-launch, relocate) were removed with the research sandboxes (MTN-MIGRATE-001) and do
not exist in the read-only stand (the ~/mtn-archive copy has the original
`forge-1.7.10-10.13.4.1614-universal.jar` + decompiled `forge_src` but no relocation tools and
no launchwrapper source), so they cannot be regenerated and stay in `vendored/` as documented
build inputs. The old `payload/classes/`
(1806 files) was fully redundant with `forge-phantom` and was deleted (`MTN-LAYER-PACK-001`);
only its `Start.class` survives, in `vendored/`. `payload/` itself holds only the runtime
`mods/` dir.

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
- `-Dphantom.selftest=true` — 52-check assertion harness (MTN-TE-BRIDGE-001 adds the
  TE/container checks: BE persistence save→reload, NBT/ItemStack round-trip, real IronChest
  import, container open/close; MTN-GUI-001 adds the 8-check `gui1211.*` windowed-client screen
  phase — render, slot visibility, transfer round-trip, close/reopen persist + screenshots);
  exits 0 on PASS, `System.exit(1)` on FAIL (forces a red
  `runClient`). A world-driven run (`-Dphantom.world=... -Dphantom.worldDriven=true`) also runs
  the real-TE import checks (56 checks there; the plain run skips them cleanly).
- `-Dphantom.smoke=true` (MTN-TESTGAP-001, matrix B) — default-mode smoke (no runtimeOnly): asserts
  zero swallowed proxy failures, `registered == captured` (13 == 13), every captured 1.7.10 id
  present in the 1.21.1 registries, and the freeze-timing invariant. **fabric-api 0.102.0+1.21.1 is
  a REQUIRED dependency** — the primary cell is the with-fabric-api run; a fabric-less run is only
  a degradation smoke (must not crash and must log a clear "fabric-api required / creative tab not
  populated" warning; 13/13 registration is NOT asserted there).
- MTN-MORE-TESTS-001 additions to the smoke (now 7 checks) + proof hooks:
  - `smoke.block_items_are_blockitems` — every bridged block's 1.21.1 ITEM entry is a BlockItem
    wired to the same proxy block (proves /give + creative work). BREAK-proof: `-Dphantom.breakBlockItems=true`
    registers a plain Item instead -> that check goes RED (0/3).
  - `smoke.headless_gate_not_collapsed` — the headless 1.7.10 FML gate did not collapse to 0 facts
    (captured>0). A single staged real mod with a hard dep absent (IC2 / YAMCore / ...) previously
    threw MissingModsException and nuked the whole capture; the host-side pre-filter now SKIPS such
    mods with a loud warning before staging. BREAK-proof: `-Dphantom.noHardDepSkip=true` re-stages
    them and the smoke goes RED (captured 0, fail-fast — no timeout).
  - Empty/collapsed capture FAILS FAST instead of the smoke timing out.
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

### MTN-TE-BRIDGE-001 — 1.7.10 tile-entity → 1.21.1 container bridge

First NBT/TileEntity bridge (1.7.10 ↔ 1.21.1), exercised by the 44-check selftest:

- (a) **TE capture**: each captured 1.7.10 mod block records `hasTE` + TE class/registry id +
  inventory size (`phantom.te: block ... hasTE=.. class=.. id=.. invSize=..`). IronChest
  `cpw.mods.ironchest.TileEntityIronChest` → size 54; `mtnexample:mychest_block` → size 27.
- (b) **proxy BlockEntity**: TE-bridged blocks are placed as `MtnProxyBlock` (BlockEntityProvider)
  and get one `phantom:te_proxy` `BlockEntityType` backed by `MtnProxyBlockEntity` (DefaultedList,
  size clamped 9–54). Its inventory persists in the real 1.21.1 chunk save and reloads.
- (c) **NBT/ItemStack conversion** (`MtnNbtBridge`): 1.7.10 `ItemStack` (id/damage/tag) ↔ 1.21.1
  `ItemStack` (+ `minecraft:custom_data` `{MtnDmg,MtnSource}`). Full tag/byte round-trip.
- (d) **real-data import** (world-driven `-Dphantom.world=...`): snapshot the real IronChest TE
  `writeToNBT`, normalise Items ids, convert and load into the proxy BE; reverse sanity.
- (e) **container/GUI**: right-clicking the proxy block opens a vanilla
  `GenericContainerScreenHandler` (rows = size/9) backed by the proxy BE. MTN-GUI-001 now drives
  this through to the **rendered client screen** (windowed `GenericContainerScreen`, rows=6,
  slot 0 content, `quickMove` transfer round-trip, close/reopen persist) — see below.
- RED/GREEN proofs: `-Dphantom.breakTePersist` (BE skips Items), `-Dphantom.breakNbtRoundtrip`
  (drops tag/damage), `-Dphantom.breakTeImport` (no import), `-Dphantom.breakTeOpen` (no open;
  also the 1.21.1 GUI RED proof);
  `-Dphantom.teBridge=false` opts out of proxying. See `reports/MTN-TE-BRIDGE-001-VERIFY.md` and
  `reports/TE-NOTES.md`.

The phantom window is **hidden** by default (`-Dphantom.showWindow` unset → headless). MTN-GUI-001
explicitly sets `-Dphantom.showWindow=true` to open the real 1.7.10 window on the Xvfb display for
the windowed GUI evidence.

### MTN-GUI-001 — windowed container GUI on BOTH runtimes (Xvfb only, never `:0`)

Two windowed GUI proofs; details + RED/GREEN logs in `reports/MTN-GUI-001-VERIFY.md`.

**Side A — 1.21.1 host `GenericContainerScreen`** (plain fabric selftest):

```sh
scripts/run-headless.sh -Dphantom.runtimeOnly=true -Dphantom.selftest=true
```

The selftest is now 52 checks: the new `gui1211.*` phase renders the packet-opened
`GenericContainerScreen`, asserts rows=6 + visible 5-iron slot 0, does a `quickMove` transfer
round-trip, close/reopen persistence, and writes `reports/GUI-1211-open.png` /
`reports/GUI-1211-reopen.png`. RED: `-Dphantom.breakTeOpen=true` → 8 FAILURES, exit 1.
The selftest calls `glfwSwapInterval(0)` on the first tick — under Xvfb the GLFW swap would
otherwise stall (~10 s of continuous rendering) once the run no longer stops immediately.

**Side B — 1.7.10 windowed `GuiChest` on the real IronChest TileEntity**:

```sh
scripts/run-headless.sh -Dphantom.world=12345 -Dphantom.worldDriven=true \
  -Dphantom.showWindow=true -Dphantom.gui1710=true -Dphantom.idle_secs=40
```

The 1.7.10 client opens a real LWJGL2 window on the Xvfb DISPLAY and a real `GuiChest` backed by
the driven-world 54-slot IronChest TE (explicitly-allowed `displayGuiScreen` fallback; real
`Block.onBlockActivated` needs a client-side player the directly-driven server lacks). Asserts the
GuiChest is the active screen (90-slot container), transfers 5 iron chest→player→chest on the
GuiChest's container, closes cleanly, and writes `reports/GUI-1710-chest.png` (1.7.10 framebuffer)
plus `reports/GUI-both-windows.png` (ffmpeg x11grab — the 1.21.1 host window AND the 1.7.10 chest
window on the same Xvfb, none on `:0`). RED: `-Dphantom.breakGui1710=true` (skips the open) →
`gui1710: overall FAIL (result=break-skipped)` → exit 1. When `gui1710` is armed the headless
GuiChest/family coverage is skipped so its screens do not overwrite the windowed chest on the
single shared 1.7.10 client.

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
  `Sound engine started`) and selftest remains 44/44 PASS. Add `ALSOFT_DRIVERS=null`
  to any hand-written `xvfb-run ... env WAYLAND_DISPLAY= XDG_SESSION_TYPE=x11` line too.
- **Hardware GL**: `Xvfb + glxinfo -B` reports NVIDIA RTX 3060, GL 4.6, direct
  rendering — no `LIBGL_ALWAYS_SOFTWARE` needed. LLVMpipe software rendering is
  only a fallback if a different driver/host fails to create a GL context; do not
  set `LIBGL_ALWAYS_SOFTWARE=1` by default.
- Pass the usual `-Dphantom.touch=true` / `-Dphantom.selftest=true` /
  `-Dphantom.coverage=true` flags through the script for the corresponding mode;
  the client stays hidden (no `-Dphantom.showWindow`).

---

## MTN-VISUAL-001 — bridged localization + generated assets (added 2026-12-24)

- **Resolved names.** Every bridged item/block/container shows its localized display name
  (host-parsed `assets/<modid>/lang/en_US.lang` + `en_us.lang`; 1.7.10 `StatCollector` /
  `getLocalizedName` / `getItemStackDisplayName` as hints; tier-metadata-key candidates for blocks).
  Container titles (`TileEntity.getInventoryName`) fall back to the resolved block name when no
  `container.*`/translation exists — never the raw `"MTN TE ..."` string. The models/names apply in
  inventory, hotbar, creative tabs and `/give`.
- **Generated runtime resource pack.** The host generates (idempotent `.mtn-generated` marker,
  regenerated on mod-set change) `<configDir>/mtn/1.7.10/generated-resources`:
  `pack.mcmeta` + `assets/<modid>/textures/**` (1.7.10 `items`/`blocks` re-homed to 1.21.1
  `item`/`block`; filenames lowercased) + `models/item|block/*.json` + `blockstates/*.json` for
  every bridged entry. It is **auto-enabled** as a client pack (`mtn_generated`, top, fixed) at
  `CLIENT_STARTED` — no manual enabling, no mixins.
- **Chest rendering.** Proxy-TE blocks (IronChest, chest-like) render as **real chests** via the
  vanilla `ChestBlockEntityRenderer` (`MtnProxyBlockEntity implements LidOpenable`); plain blocks
  use generated `cube_all` models; missing textures fall back to safe vanilla placeholders.
- **Checks.** Selftest is now 61 checks: new `visual.lang_*` (item/block/upgrade names +
  container title), `visual.assets_pack_installed`, `visual.assets_models_generated`,
  `visual.texture_resolves`, `visual.models_resolve`, plus `gui1211.place_and_stage` (the GUI phase
  stages a bridged upgrade item and captures an in-world chest screenshot). RED:
  `-Dphantom.breakLang=true` → 4 FAILURES; `-Dphantom.breakAssets=true` → 3 FAILURES. Both forwarded
  to the client JVM by `build.gradle`. Screenshots: `reports/GUI-1211-open.png` (title **Iron
  Chest** + bridged upgrade in slot 1), `reports/VISUAL-1211-chest-world.png` (in-world chest BER).
- Recipe (plain, GREEN): `scripts/run-headless.sh -Dphantom.runtimeOnly=true -Dphantom.selftest=true`
  → 61/61; windowed 1.7.10 GuiChest unchanged
  (`-Dphantom.world=12345 -Dphantom.worldDriven=true -Dphantom.showWindow=true
  -Dphantom.gui1710=true -Dphantom.idle_secs=40`); parity
  `FABRIC_API=1 scripts/launcher-parity-smoke.sh` → 13/13. Full matrix + proofs:
  `reports/MTN-VISUAL-001-VERIFY.md`.

## Isolation + memory preflight guard (MTN-GUARD-001) — HARD RULE

The agent NEVER touches user processes or user launcher instances:

- **Never touch `~/minecraft/instances/*`** (Prism/FreesmLauncher instances: GTNH, MTN-next, …).
  All automated runs use an owned, fresh per-run workspace under **`/tmp/mtn-agent/<runid>/`**
  (`game` dir, `world` gamedir, `mods`, `parity/minecraft`, natives). The parity smoke builds its
  own isolated dir and copies the jars there; it references the launcher stand and asset caches
  **read-only** and never points at a user instance.
- **Tests are launched ONLY through `scripts/run-headless.sh`** (private Xvfb, `WAYLAND_DISPLAY=`,
  `XDG_SESSION_TYPE=x11`, `ALSOFT_DRIVERS=null`). Never run `./gradlew runClient` directly for
  tests, never use `DISPLAY=:0`. After each run the wrapper asserts no *minecraft* window exists on
  `DISPLAY=:0`.
- **Never kill processes you did not start**: no `pkill -f java|gradle|minecraft|KnotClient|NewLaunch|java9args`,
  no `killall`. Runs start with `setsid`, the PGID is recorded to the workspace and cleanup kills
  only that PGID (own GradleDaemon is stopped first; the client run uses `--no-daemon`; client heap
  capped at `-Xmx2G`).
- **Pre-flight guard aborts (exit 42)** before any heavy run when:
  - any user game/launcher is alive (`NewLaunch|launchwrapper|KnotClient|org.prismlauncher|RfbSystemClassLoader`)
    → “user game running; skipping automated run” (no wait, no kill);
  - free RAM < 6000 MB, or free VRAM < 3000 MiB;
  - another agent client is already running (lockfile).
- **`--check-env`** prints the guard decision and exits 0 (ok) / 42 (blocked) without launching:
  `scripts/run-headless.sh --check-env` and `FABRIC_API=1 scripts/launcher-parity-smoke.sh --check-env`.
- Hard timeout for a game run: `MTN_GUARD_TIMEOUT` (default 180 s); on expiry only our own PGID is
  killed. Exit code 42 is reserved for “aborted by guard/user-env”, distinct from a test failure (1).

## Acceptance mode

The **acceptance** run is WORLD-DRIVEN (SKIP is not PASS):

    scripts/run-headless.sh -Dphantom.world=12345 -Dphantom.worldDriven=true -Dphantom.selftest=true

A `-Dphantom.runtimeOnly=true` selftest is **INFORMATIONAL only**: without a real 1.7.10 world the
world-driven effect checks are honestly skipped (`[SKIP]`, never `[PASS]`), its result is
NOT GREEN by design (skips ⇒ non-green exit), and it must not be used to claim green.
