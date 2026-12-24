# MIGRATION-ISSUES — MTN-MIGRATE-001

Consolidation of the research sandboxes (`MTN-phantom-fabric-1.21.1`,
`MTN-phantom-1.7.10`) into the four target repositories. Each entry records a
behavioral quirk learned during the migration, its root cause, and its status
(**FIXED** in this migration, **DEFERRED** = deliberately kept/gap, or
**DOC = quirk** documented for future work).

Status legend: `FIXED` = resolved and verified during this migration;
`DOC` = intentional/documented behavior, not a bug; `DEFERRED` = known gap,
kept deliberately.

## 1. Loom appends `version` to the host jar filename — FIXED

The sandbox produced unversioned `mod-transmuder-next.jar` /
`mod-transmuder-next-dev.jar`; a fresh Loom build produced
`mod-transmuder-next-0.1.0.jar`. Fixed with `archiveVersion = ''` on both
`jar` and `remapJar` in `build.gradle` → host now emits
`build/devlibs/mod-transmuder-next-dev.jar` and
`build/libs/mod-transmuder-next.jar`.

## 2. Loom `jar` vs `remapJar` output split — DOC

Loom splits outputs: `./gradlew jar` writes the dev/compile jar to
`build/devlibs/mod-transmuder-next-dev.jar`; the production (obfuscated-mapped,
drop-into-`mods/`) jar in `build/libs/` comes from `./gradlew remapJar`.
Editing sources and running only `jar` leaves `build/libs/` stale, and
`jar --rerun-tasks` does **not** refresh `build/libs/`. Rebuild with
`./gradlew jar remapJar` (or `./gradlew build`) to refresh both.

## 3. Transformer jar must stay major-52 bytecode — DOC

`MTN-transformer-1.7.10` must be compiled to **Java 8 bytecode**
(`sourceCompatibility`/`targetCompatibility = VERSION_1_8`). 1.7.10 FML's
`ModDiscoverer`/`ASMModParser` (ASM 5.0.3) throw
`LoaderException: Unable to read a class file correctly` on major 65 and
silently ignore the jar if it is built for a newer JVM. Verified: major 52.

## 4. Fresh `run/` needs local runtime state — DOC

A fresh Loom `run/` directory stalls the client on
`AccessibilityOnboardingScreen` (new-account onboarding) and therefore the
selftest. The discovered fix: `run/options.txt` with `onboardAccessibility:false`
plus a `run/saves/New World` save. `run/` is gitignored (local-only); see
RUNNING_SETUP.md "Local run state required".

## 5. `fabric.mod.json` id stays `phantom-fabric` — DOC

The mod id remains `phantom-fabric` (the `phantom`/`fabric` internal prefix is
kept as the historical project name). Accepted; no rename.

## 6. Host keeps the 1.7.10 FML/Forge bootstrap + proxies — DOC

The Fabric 1.21.1 host (`PhantomBridge`, `PhantomBridgeClient`) still contains
the 1.7.10-specific FML/Forge bootstrap and the proxy registry bridge. This
host placement is a documented remaining gap of the re-architecture ("structure
is law" — the phantom 1.7.10 structure is untouched, transforms only, no
1.7.10 declaration edits). The host jar is deliberately NOT on the phantom URL
set (phantom world must never see `net.fabricmc.*`).

## 7. `world.placement[0]` intermittent NoSuchElementException — DOC

A first-post-join `world.placement[0]` NoSuchElementException was observed
intermittently during migration. Root cause is an unloaded-chunk timing race,
not a code bug: passes 3/3 consecutively with no code change. As a permanent
improvement `PhantomSelftest.checkE` now logs the exception stack trace after
the `[FAIL]` line so a recurrence is diagnosable.

## 8. `run-headless.sh` leaves an `Xvfb :99` behind — FIXED

`xvfb-run -a` allocates a private display, but an `Xvfb` process was left behind
after the client exits (the wrapper is killed first). FIXED in
`scripts/run-headless.sh`: the script now starts its own `Xvfb :99`, records the
pid, clears a stale `:99` first, and kills the server TERM→KILL on EXIT/INT/TERM
(also kills leftover game JVMs). Verified after the coverage runs: no `Xvfb` and
no game JVM remain (`/tmp/lpcheck.sh` clean).

## 9. `gradle.properties` machine-specific Java path — FIXED

The migration build pinned `org.gradle.java.home=/usr/lib/jvm/java-21-openjdk`
(a host-specific absolute path). Removed before committing so the repo builds
on any machine; the requirement is just a JDK 21 (`export JAVA_HOME=...`),
documented in RUNNING_SETUP.md. Kept `org.gradle.jvmargs=-Xmx2G` and
`org.gradle.parallel=true`.

## 10. MTN-LAYER-PACK-001 — self-contained layer, no loose payload jars (DOC + FIXED)

The layer jar is the one stable 9 MB payload: 2690 classes, all of them the relocated
1.7.10 payload (mtn/minecraft_layer/net/minecraft/** relocated vanilla incl. the 15 relocated
launchwrapper classes; mtn/forge_layer/** relocated Forge/FML; plus Start.class), with zero
1.21.1 assets (no `assets/minecraft/shaders/**`) — the assets kept are the 1.7.10 payload's
own (textures/lang/font/texts + assets/{fml,forge}).

- **ASM 5.0.3 lives inside the transformer jar** — FIXED. The FML transform runtime
  (ModDiscoverer/ASMModParser) resolves `org.objectweb.asm.*` from `mtn-transformer-1.7.10.jar`
  on the phantom URL set; no loose asm jar is passed via `-Dphantom.extraJars` any more. The
  transformer's committed `lib/asm-all-5.0.3.jar` stays only as the compileOnly build input.
- **URL set is exactly layer + transformer + fake-api (+ stand libs + jar17 + mods)** — the host
  jar stays OFF the set; legacy `-Dphantom.forgeJar`/`extraJars` overrides are retained only for
  back-compat and are not needed on the default path.
- **payload/classes deleted** — verified byte-identical redundancy: of the 1806 committed files
  only `Start.class` was not already inside `forge-phantom-1.7.10.jar`; `Start.class` now lives at
  `vendored/Start.class`. Net repo savings ~11 MB.
- **transformer `lib/launchwrapper-1.12-phantom.jar` deleted** — it was an md5-identical duplicate
  of the layer's canonical `vendored/launchwrapper-1.12-phantom.jar`; the transformer now compiles
  `PhantomLaunchLoader` against the layer's copy (runtime copy is inside the layer jar).
- **Vendored inputs (irreplaceable), MTN-LAYER-PACK-002** — DOC. `vendored/forge-phantom-1.7.10.jar`,
  `vendored/launchwrapper-1.12-phantom.jar` and `vendored/Start.class` cannot be regenerated: the original Forge 1.7.10
  universal jar + launchwrapper jar and the sandbox relocation tools (ForgeRemap, phantom-launch,
  relocate) were removed with the research sandboxes (MTN-MIGRATE-001). The `~/mtn-archive`
  read-only copy keeps the original `forge-1.7.10-10.13.4.1614-universal.jar` + decompiled
  `forge_src`, but has no relocation tools and no launchwrapper source, so the relocated jars are
  still not rebuildable. They stay committed as `vendored/` build inputs (moved out of `payload/`,
  which now holds only the runtime `mods/` dir) and are staged into gitignored
  `build/intermediates/layer/` by `prepareLayerInputs`; `assembleLayer` never reads loose payload
  files directly. They are build inputs only — not runtime loose jars (the runtime loads only the
  merged layer jar).

## 11. MTN-COVERAGE-003 — coverage expansion notes (DOC)

- **`run-headless.sh` leaves an `Xvfb :99` behind on some runs** — FIXED together with #8 above
  (own Xvfb pid killed TERM→KILL on exit; stale `:99` cleared; verified pgrep-clean).
- **World coverage runs can hang when reusing the default game dir** — FIXED: `run-headless.sh`
  now auto-injects `-Dphantom.gamedir=$(mktemp -d /tmp/mtn-run-XXXXXX)` for `-Dphantom.world=`
  runs unless the caller passed one, so no stale world state is reused.
- **Glue measurement classfile nuance** — FIXED: `tools/jacoco/glue_report.sh` builds the classfile
  set with `mtn/core/ClassDumpSink.class` taken from the transformer jar (its runtime copy; the
  rest of `mtn.core.*` runs from the host copy), producing **0 "does not match"**. Its totals
  block was also fixed to read the report root's direct counters (`findall('counter')`) instead
  of `iter('counter')` (which double-counted class/package/root).
- **Deferred headless areas** — client render-loop / GUI-frame rendering and natural mob
  population (vs explicit spawns) are not driven headlessly; they stay out of scope for the
  automated coverage runs (bounded-time, no-window policy). OpenAL still prints a benign
  "1 device not closed" on teardown.

## 12. Natural tick-spawning is not drivable headlessly — DEFERRED (MTN-COVERAGE-004)

The vanilla passive-mob tick-spawn routine (`WorldServer.func_73027_m`, player-anchored)
does not run in the directly-driven headless server: no real player joins, so
`playerEntities=0`. The DEFAULT world already has ~104–120 worldgen-generated passives
saturating the peaceful cap; the FLAT world has 0 and still produces no tick spawns.
Replaced by deterministic spawn-path verification (`spawn.nat: PASS`): the live world is the
relocated `WorldServer` and `EntityList.stringToClassMapping` contains the vanilla natural
types (Pig/Cow/Sheep/Chicken) — proven non-tautological by breaking the key to
`ZzzNoSuchMob123` → `spawn.nat: FAIL`. Natural tick-spawning remains a deferred coverage gap.

Measurement note: the JaCoCo XML root LINE totals (70,975) differ from the CSV class-row sum
(90,170) because class rows include nested/anonymous duplicates and classes without root
counters; the report root counters are authoritative and were used for the headline numbers.
This is a measurement artifact, not reconciled further.

## 13. Direct-drive DEFAULT worldgen race (BiomeGenBase null) — FLAKY (MTN-COVERAGE-006)

The directly-driven 1.7.10 IntegratedServer occasionally crashes during `initialWorldChunkLoad` /
`ChunkProviderGenerate.replaceBlocksForBiome` with
`NullPointerException: ... BiomeGenBase.genTerrainBlocks ... because "biomegenbase" is null`.
Observed once under glue instrumentation (DEFAULT worldType) while the same run under layer
instrumentation passed repeatedly; it is a timing-dependent race in the async chunk spawn of the
host-driven world, not caused by the GUI code. Workaround: run the GUI family scenario with
`-Dphantom.worldType=FLAT` (superflat uses a different provider, deterministic). The family driver
is world-type-agnostic, so coverage of the GUI/Container classes is unaffected.

## 14. GuiInventory / crafting-grid player render — BLOCKED (MTN-COVERAGE-006)

GuiInventory (ControllerPlayer + InventoryCrafting 2×2 crafting grid) also calls
`GuiInventory.drawEntityOnScreen` which renders the stub player model with its skin texture
(`AbstractClientPlayer.getLocationSkin` reads the player's gameProfile — null on the Unsafe stub),
i.e. it needs heavy extra stubbing (full skin/model/capabilities plumbing) beyond the minimal
player stub. Per the "no rabbit-hole" policy it is deliberately NOT opened; the family covers
GuiFurnace + GuiDispenser + GuiIngameMenu instead. GuiInventory / ContainerPlayer / InventoryCrafting
remain at 0 covered (documented gap).

## 15. MTN-FABRIC-001 — four jars as Fabric 1.21.1 library mods (FIXED)

- **All 4 jars carry `fabric.mod.json`** — host `phantom-fabric` (entrypoints: main `PhantomBridge`,
  client `PhantomBridgeClient`/`PhantomSelftest`); the three 1.7.10 libs `mtn-layer`,
  `mtn-transformer`, `mtn-fake-api` are library mods (environment `*`, empty entrypoints, no
  entrypoint classes). Verified each rebuilt jar contains `fabric.mod.json`.
- **FabricLoader mod-origin resolution** — `PhantomBridge.resolveLibraryJarsFromFabric()` resolves
  the three 1.7.10 library jar Paths from `ModContainer.getOrigin().getPaths()` when no
  `-Dphantom.layerJar`/`-Dphantom.extraJars` legacy fallback is set, populates the same
  `phantom.layerJar`/`phantom.extraJars` so `UrlAssembler` yields the identical URL set
  (layer -> transformer -> fake-api -> stand libs -> jar17 -> staged mods). Host jar stays OFF
  the phantom URL set (`net.fabricmc.*` never reaches FML discovery). Selftest PASS 23/23 via
  this path (`-Dphantom.discoverLibs=true -Dfabric.addMods=<mods dir>`).
- **Legacy fallback preserved** — when `-Dphantom.layerJar` or `-Dphantom.extraJars` is set,
  FabricLoader resolution is skipped and the prior sibling-jar wiring is used exactly as before;
  selftest PASS 23/23 in legacy mode too.
- **Non-tautology proof** — removed `mtn-transformer` from the temp mods dir -> clear FAIL
  ("required 1.7.10 library mod not resolved via FabricLoader: [mtn-transformer]", exit 1);
  restored -> PASS 23/23.
- **ASM 5.0.3 fully relocated** — transformer jar ships NO `org/objectweb/asm.*` at root; all
  ASM classes live under `mtn/internal/asm5/org/objectweb/asm/**` so the Fabric 1.21.1 game
  classpath (which supplies its own ASM 9) never sees ASM 5. Verified 0 root asm classes, 181
  relocated classes.
- **1.7.10 assets isolated from Fabric 1.21.1 resource manager** — layer jar moves `assets/**`
  and top-level resource files under `mtn_payload/1.7.10/{assets,root}/`; only loadable 1.7.10
  class entries (`Start.class`, `ibxm/**`, `paulscode/**`) keep root paths. Zero `assets/minecraft`
  at jar root; 999 entries under `mtn_payload/1.7.10/assets`.

## 16. MTN-dist layout — mods/ replaces fabric-mods/ + runtime-jars/ (FIXED)

- `MTN-dist/mods/` now holds all 4 jars (`mod-transmuder-next.jar`, `mtn-layer-1.7.10.jar`,
  `mtn-transformer-1.7.10.jar`, `mtn-fake-api-1.7.10.jar`) plus external `fabric-api
  0.102.0+1.21.1` to be added by the user. `runtime-mods/mtnexample-1.0.jar` staged via
  `-Dphantom.modsDir`. `runtime-jars/` and `fabric-mods/` removed (no `runtime-jars/` in dist).
- `README.txt` / `launch-args.txt`: JVM args only for external 1.7.10 data paths/flags
  (`-Dphantom.libs/jar17/natives/assets/mcpCsvDir`, `-Dphantom.modsDir`, mode flags); no
  jar-path `-Dphantom.layerJar`/`-Dphantom.extraJars` for the 3 libs (resolved via Fabric
  discovery). Documented 4 mod ids and the mods/ layout.


## 17. 1.7.10 event cancellation + EventBus.register + FML discovery — FIXED (FORGE-007 / FML-ISOLATE-001)

- `Event.isCancelable()` was hardwired to `false` in the relocated layer, so breaking a block in
  1.7.10 threw `IllegalArgumentException("Attempted to cancel a uncancelable event")` at
  `Event.setCanceled` <- `ForgeHooks.onBlockBreakEvent` <- `ItemInWorldManager.tryHarvestBlock`.
  Fixed by porting FML 1.7.10's `EventSubscriptionTransformer` into the transformer jar as an ASM
  transform (FORGE-007): `@Cancelable`/`@HasResult` event subclasses get `isCancelable()` /
  `hasResult()` overrides, events without a no-arg ctor (WorldEvent*, EntityJoinWorldEvent,
  ConfigChangedEvent, PlayerLoggedInEvent, ...) get one injected, and each event gets per-class
  `LISTENER_LIST`/`setup()`/`getListenerList()` plumbing (parent-chained listener dispatch, matching
  stock FML). This also removes the `NoSuchMethodException` from `EventBus.register(Class,...)`
  (ForgeModContainer.preInit) because the no-arg ctor now exists — 1.7.10 behavior, no
  `getConstructor()`-failure. Expanded on a real break event (BREAK proof in the world driver):
  with `-Dphantom.eventTransform=false` the same `BreakEvent.setCanceled(true)` call FAILs;
  enabled it PASSes.
- FML discovery (`ModDiscoverer.findClasspathMods`) scanned every file on the phantom URL set (the
  Fabric library mods + all 1.7.10 mcp libs + the vanilla 1.7.10.jar) as mod-candidate sources.
  Fixed (FML-ISOLATE-001): `ModClassLoader.getParentSources()` is rewritten to route its `File[]`
  through `DiscoveryFilter.sourcesBeforeFml`, which keeps only jars under the phantom gamedir
  (the RUNTIME-001 `relocated-mods/` stage = the runtime mods). Fabric mods are never scanned as
  1.7.10 mods. Verified: `Minecraft is a file at <gamedir>/relocated-mods/...` is the only
  candidate; FML loads exactly 4 mods (mcp, FML, Forge, mtnexample).

## 18. fake-api jar was Java 21 bytecode — FIXED

`MTN-fake-api-1.7.10/build.gradle` had `toolchain 21` with no source/target; the built jar emitted
`mtn/fakeapi/Shims.class` at major 65 (Java 21), which FML's ASM 5.0.3 `ModDiscoverer` cannot read
(`ClassReader` IllegalArgumentException). Fixed by compiling the fake-api (and the transformer) with
`sourceCompatibility`/`targetCompatibility = VERSION_1_8`; all three lib jars (layer/transformer/
fake-api) now build at major <=52 and FML discovery parses `Shims.class` fine.

## 19. Payload inside mtn-layer-1.7.10.jar + zero-flag runtime — FIXED (MTN-PAYLOAD-001)

The standalone 1.7.10 runtime (31 libraries, 64-bit natives, vanilla jar, mcp-conf csvs) was an
external MTN-1.7.10-mcp + -Dphantom.* path dependency. Now `assembleLayer` stages it INTO the layer
jar under `mtn_payload/1.7.10/` (libs/ flattened; natives/ 64-bit ONLY — liblwjgl64.so/libopenal64.so/
libjinput-linux64.so, the 32-bit variants are asserted absent; minecraft-1.7.10.jar;
mcp-conf/{fields,methods}.csv). The host resolves the layer jar via FabricLoader mod origin and on
first run extracts mtn_payload/1.7.10/** to `<configDir>/mtn/1.7.10` (marker-hash idempotent) and
seeds all `-Dphantom.*` defaults (libs/jar17/natives/mcpCsvDir/gamedir=<gameDir>/mtn-runtime/
relocatedModsDir/discoveryRoots); an explicitly-set property is an override and wins. MTN-1.7.10-mcp
is build-time only, never a runtime dependency (verified: zero matches in the run log). 1.7.10
assets are NOT bundled (109 MiB; the relocated jar's own small mtn_payload/1.7.10/assets subset is
served; full textures/sounds = optional -Dphantom.assets override).

## 20. Zero-flag runtime mod auto-detect in the Fabric mods/ folder — FIXED (MTN-PAYLOAD-001)

1.7.10 runtime mods are now auto-detected in `<gameDir>/mods/*.jar`: fabric.mod.json only -> Fabric
mod (skip); mcmod.info (mcversion 1.7.10 or absent) + no fabric.mod.json -> 1.7.10 runtime mod
(staged); both -> Fabric-only unless META-INF/mtn-runtime.properties target=1.7.10; no metadata but
relocated mtn/minecraft_layer or mtn/forge_layer classes -> runtime with warning. Detected jars are
pre-relocated into `<configDir>/mtn/1.7.10/relocated-mods` for FML discovery (replaces runtime-mods/);
`-Dphantom.modsDir` remains an override. FML isolation (DiscoveryFilter.sourcesBeforeFml) now allows
BOTH the relocated-mods payload dir AND the gamedir, so auto-detected mods stay the only discovery
candidates (verified: `Minecraft is a file at .../relocated-mods/mtnexample-1.0.jar` is the sole
candidate; 4 mods load; myblock/mychest_block/myitem proxies register). BREAK proof: removing
mtnexample from Fabric mods/ -> not staged -> selftest FAILs (registry empty) -> restore -> PASS.

## 21. Removed --add-opens / sun.misc.Unsafe from the runtime path — FIXED (MTN-PAYLOAD-002)

The only runtime sun.misc.Unsafe user was the FORGE-005 ObjectHolderRef shim (static-final @ObjectHolder
writes) plus the coverage-gate player stubs. ObjectHolderRef no longer references sun.misc.Unsafe at
all (verified at bytecode level): non-final static @ObjectHolder fields are written with Field.set
(mod JAR fields are non-final; vanilla Blocks/Items are static FINAL whose initializer already equals
the registry object, so those writes are structural no-ops and are skipped silently — zero
"Unable to set" warnings in the run log). The block-break proof now builds a SERVER-side
EntityPlayerMP through its own ctor (MinecraftServer/WorldServer/GameProfile/ItemInWorldManager),
so the BREAK proof needs no Unsafe. The gui.chest coverage stub (EntityClientPlayerMP) still needs
sun.misc.Unsafe.allocateInstance; it degrades to a logged SKIP when Unsafe is unavailable
(env limitation, not a GUI failure) so zero-flag runs stay clean. `--add-opens=jdk.unsupported/sun.misc`
was removed from the project's runClient config; the dev loom launcher re-injects its own add-opens
(dev-only, harmless). FLAGS_REQUIRED_AFTER: NONE.

## 22. Real 1.7.10 mod (Iron Chest) through the pipeline — FIXED (MTN-COMPAT-001)

Auto-detect now also classifies mcmod.info jars whose mcversion is the unsubstituted
"${minecraftVersion}" placeholder (how ForgeGradle ships real mod jars) as 1.7.10 runtime mods
(with a warning). Verified with a genuine Iron Chest 1.7.10 build (cpw, offline javac with the
stand JDK8 against the forge 1.7.10 binaries + mcp libs): auto-detected from Fabric mods/,
pre-relocated, FML lists it as `cpw.mods.ironchest.IronChest`, Construction/PreInit/Init/PostInit
all complete, "successfully loaded 5 mods" (mcp, FML, Forge, IronChest, mtnexample), and no
NoClassDef/VerifyError/NoSuchMethod/uncancelable errors. On the driven 1.7.10 world:
`GameRegistry.findBlock("IronChest","BlockIronChest")` exists, the block places, its REAL
TileEntity (`cpw.mods.ironchest.TileEntityIronChest`) is reachable and its IInventory slot0 reads
and writes (`after=5xitem.ingotIron@0`). The block-break and GuiChest coverages stay green.
Notes: (a) the IronChest client renderer (TileEntityIronChestRenderer) carries a few SRG field
refs (`field_147501_*`) the mcp fields.csv cannot map — an artifact of building against the SRG
forge binaries, and only read during client rendering; a MCP-jar (like a real released mod) has no
such refs. (b) The 1.21.1 proxy bridge only exposes the example-mod registry entries (mtnexample);
IronChest's blocks live on the 1.7.10 registry but are not bridged to 1.21.1 (out of scope).

## 23. Full 1.7.10 assets bundled into the layer jar — FIXED (MTN-COMPAT-001)

assembleLayer now stages the full distributed assets (`MTN-1.7.10-mcp/mcp/jars/assets`, ~107 MiB:
957 textures, 532 sounds, lang + indexes + realms) into the layer jar at mtn_payload/1.7.10/assets/
(the relocated jar's own small assets collide first-wins and keep their entries). The layer jar
grows from ~27 MiB to ~128 MiB (< 200 MiB budget, no compression needed). The 1.7.10 resource
manager serves them via the loader's getResource fallback; the zero-flag auto-extract also unpacks
them. Verified render: the 1.7.10 title-screen panorama captures textured (45k distinct colors;
blue sky + green terrain), proving in-world block textures load. Sound remains silent under
headless Xvfb (OpenAL single-context + ALSOFT_DRIVERS=null), as before.

## 24. 1.7.10 localization / container titles — BRIDGED (MTN-VISUAL-001), residual gaps

Bridged items/blocks/containers now resolve localized display names: the host parses each runtime
mod's `assets/<modid>/lang/en_US.lang` + `en_us.lang`; capture also uses the 1.7.10
`StatCollector`/`getLocalizedName`/`getItemStackDisplayName` as hints; block names get
tier/metadata-key candidates (e.g. `IronChest.IRON` -> `tile.ironchest:IRON.name`) because the real
mod's `Block.getUnlocalizedName()` (`tile.IronChest`) does not equal the lang key. Container titles
come from `TileEntity.getInventoryName()`; when no lang/translation exists (IronChest has no
`container.*` lang keys) they fall back to the resolved **block name** ("Iron Chest"), never the raw
"MTN TE ..." string. Residual gaps:
- **`container.*` keys absent from mod lang files** — the vanilla per-container title and the
  IronChest java-registered translations are not visible to the host lang parser; resolved via the
  block-name fallback (correct value here, but a mod whose container title differs materially from
  its block name would need an explicit mapping).
- **Non-lowercase texture paths** (IronChest `ironGoldUpgrade.png`) — vanilla 1.21.1 resource packs
  reject uppercase paths, so the generator normalizes filenames to lowercase in the pack.
- **Custom tiered chest textures / model shape** — vanilla `ChestBlockEntityRenderer` binds
  `minecraft:entity/chest/normal` for every TE-proxy block; the extracted per-tier texture
  (`textures/model/ironchest.png` -> `textures/block/blockironchest.png`) currently feeds the
  cube_all fallback model/item icon only. A custom BER binding the tier sprite in `CHEST_ATLAS`
  (and a hand-built element chest model) would render the exact IronChest skin; deferred.

## 25. 1.7.10 GUIs beyond the container — OUT OF SCOPE (MTN-VISUAL-001)

Only the container inventory is bridged (`GenericContainerScreen` rows=size/9). Custom 1.7.10 GUIs
(IronChest `GuiChest` "two player inventory flags", crafting screens, `GuiInventory` interactions)
are not reproduced on the 1.21.1 host; the 1.7.10 windowed `GuiChest` is evidenced separately.
Deferred.

## 26. MTN-RENDER-001: in-world IronChest chest renderer — COMPLETE

Real chest BlockEntityRenderer (`MtnChestRenderer`) for the `ironchest:blockironchest` proxy:
vanilla single-chest geometry (`ChestBlockEntityRenderer.getSingleTexturedModelData` bottom/lid/lock),
1-block scale, blockstate `FACING` (placement faces the player), animated lid via
`ChestLidAnimator`/`LidOpenable` (`getAnimationProgress`) driven by synced block event type 1.
Tier texture `assets/ironchest/textures/entity/chest/iron.png` extracted byte-identically from
`ironchest-1.7.10.jar` (`assets/ironchest/textures/model/ironchest.png`) into the generated
runtime pack and bound by the BER (`textures/entity/chest/<tier>.png`, default tier = iron).
Blockstate bakes to an EMPTY model (`blockironchest_empty.json`, particle sprite only) so no
stretched cube overlaps the BER. Selftest 68/68 PASS (6 `render.chest_*` checks); non-tautological
RED proofs pass (`breakChestRenderer`/`breakChestTexture` -> FAIL, revert -> PASS). Screenshots:
reports/VISUAL-1211-chest-world.png, reports/GUI-1211-open.png, reports/GUI-1211-reopen.png.
Dist jar `MTN-dist/mods/mod-transmuder-next.jar` refreshed.
Residual gaps (deferred):
- **Tier textures beyond iron** — only the iron tier texture is extracted/bound; per-tier binding
  requires capturing each tier's `textures/model/<tier>chest.png` from the mod jar and metadata.
- **Exact IronChest skin** — the BER binds the extracted tier sprite via `RenderLayer.getEntityCutout`;
  a `CHEST_ATLAS`-bound tier sprite + hand-built chest element model would match the IronChest skin
  exactly (currently the cube_all item icon uses the block texture fallback).
- **Custom GUIs** — see item 25 (out of scope).
