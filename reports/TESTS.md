# TESTS — automated test inventory

## Headless selftest (1.21.1 host + 1.7.10 runtime)

`scripts/run-headless.sh -Dphantom.runtimeOnly=true -Dphantom.selftest=true`
→ **44/44 PASS, exit 0, clean `scheduleStop()`** (Xvfb, `ALSOFT_DRIVERS=null`).
Last verified 2026-12-24 (MTN-TE-BRIDGE-001 final matrix; also under the coverage agent — see COVERAGE.md).

Checks: FML load to LoadComplete, registry capture and proxy registration, item/block creation,
block placement + read-back (`world.placement[0..2]`), hand-item identity, Building Blocks /
Ingredients / Search tab membership and geometry, and the MTN-TE-BRIDGE-001 additions below
(proxy-BE persistence save→reload, NBT/ItemStack round-trip, real IronChest import, container
open/close). A world-driven run (`-Dphantom.world=...`) adds the real-TE import checks (same
44 total; the plain run skips them cleanly).

### NBT / TileEntity bridge across the host boundary (new, MTN-TE-BRIDGE-001)

The host-side 44-check selftest now exercises the 1.7.10 ↔ 1.21.1 bridge end-to-end (see
`MTN-TE-BRIDGE-001-VERIFY.md` / `TE-NOTES.md`):

| # | check group | real behaviour checked | RED proof |
|---|---|---|---|
| a | `te.persist.*` (5) | place IronChest proxy + stage 5 iron ingots + tagged stack, `saveAll` flush, read the region `.mca` from disk, reload `BlockEntity.createFromNbt` | `-Dphantom.breakTePersist=true` → Items not saved → RED |
| b | `te.roundtrip.*` (5) | real 1.7.10 iron_ingot x17 damage 2 + tag → `stackTo1211` → host custom_data → `stackTo1710`; synthetic all-types tag `to1211→to1710→write1710→read1710→to1211` | `-Dphantom.breakNbtRoundtrip=true` → RED |
| c | `te.import.*` (4, world-driven only) | capture real IronChest TE `writeToNBT`, normalise Items ids, import into proxy BE, reverse sanity | `-Dphantom.breakTeImport=true` → RED |
| d | `te.open.*` (4) | right-click proxy → `GenericContainerScreenHandler` rows=6 over the BE → `closeHandledScreen` | `-Dphantom.breakTeOpen=true` → RED |

Honest scope: `te.open.*` proves the *server-side* open/handler wiring and close (plus packet
sync); actual windowed client screen rendering and mouse interaction are a windowed-only manual
check, not automated headlessly.

## World-driven scenario (coverage driver)

`-Dphantom.world=12345 -Dphantom.worldDriven=true -Dphantom.idle_secs=8` (+ optional coverage)
→ starts the 1.7.10 IntegratedServer directly: worldgen, 3 spawned entities (zombie/cow/arrow),
12 vanilla commands, deterministic spawn-path assertions (MTN-COVERAGE-004), tile-entity + NBT
round-trip (MTN-COVERAGE-003), headless GuiChest open + 1.7.10 screenshot (MTN-COVERAGE-005),
clean save+stop.

`scripts/run-headless.sh` now starts its own Xvfb, records its pid, kills it (TERM→KILL) on
EXIT/INT/TERM, and auto-injects an isolated `-Dphantom.gamedir=/tmp/mtn-run-XXXXXX` for world
runs so no stale game dir is reused.

### Tile-entity / NBT assertions (new, MTN-COVERAGE-003)

| # | assertion | real behaviour checked |
|---|---|---|
| a | placed chest block yields `TileEntityChest` at (3,65,3) | 1.7.10 BlockChest TE registration + `World.getTileEntity` |
| b | `writeToNBT` emits `>= 1` "Items" tags | inventory NBT serialisation |
| c | `readFromNBT` round-trip returns the same item + `stackSize == 3` | deep NBTTagCompound/NBTTagList/ItemStack persistence |

BREAK proof: replacing the placed block with a non-TE block produced
`tile.place: FAIL ... no TileEntityChest` (assertion fails); reverted → `tile: PASS`.

### GuiChest headless open (new, MTN-COVERAGE-005)

| # | assertion | real behaviour checked |
|---|---|---|
| a | after the scheduled `displayGuiScreen(new GuiChest(...))` runs on the 1.7.10 client thread, `mc.currentScreen` is an instance of the relocated `GuiChest` (checked ~6 s later) | the GUI was actually opened and kept as the current screen through the client render loop |
| b | GuiChest LINE/METHOD coverage appears in the report | `GuiScreen.setWorldAndResolution → GuiContainer.initGui/drawScreen/updateScreen` + `GuiChest` ctor / draw layers ran with the stub player |
| c | 1.7.10 `ScreenShotHelper.saveScreenshot` writes a non-empty PNG of the chest GUI | the GUI drew onto the 1.7.10 framebuffer (not the host window) |

BREAK proof: `GUI_CHEST_OPEN_ENABLED=false` (skip the `displayGuiScreen(GuiChest)`, everything else
identical) →
`gui.chest.assert: currentScreen=…GuiMainMenu instanceof GuiChest=false` + `overall FAIL` →
`System.exit(1)` → `BUILD FAILED`; reverted → `instanceof GuiChest=true` → `gui.chest: PASS` →
`BUILD SUCCESSFUL`.

### Container/GUI family (new, MTN-COVERAGE-006)

After the GuiChest open, `exerciseGuiFamily` opens GuiFurnace → GuiDispenser → GuiIngameMenu in a
bounded sequence on the 1.7.10 client thread (same stubbed-player path, reusing
`buildGuiPlayerStub`). Each GUI is asserted as `mc.currentScreen instanceof` the relocated class
after ~2 s of client rendering, then closed back to the menu; the build fails if ANY family GUI
assertion fails.

| # | assertion | real behaviour checked |
|---|---|---|
| a | `GuiFurnace` (real `TileEntityFurnace` + the stub `InventoryPlayer`) asserts as current screen | GuiContainer/ContainerFurnace construction + GuiFurnace ctor/draw layers + slots over a live furnace TE |
| b | `GuiDispenser` (real `TileEntityDispenser`) asserts as current screen | GuiContainer/ContainerDispenser + GuiDispenser ctor/draw with a live dispenser TE |
| c | `GuiIngameMenu` (no container) asserts as current screen | plain GuiScreen path (buttons, pause menu) with no player deref |
| d | all three appear in the merged coverage report | GuiFurnace/GuiDispenser/GuiIngameMenu + ContainerFurnace/ContainerDispenser methods actually ran |

BREAK proof (GuiFurnace): `GUI_FURNACE_OPEN_ENABLED=false` (skip GuiFurnace open, everything else
identical) →
`gui.fam.assert: expected=GuiFurnace ok=false currentScreen=…GuiChest` + `overall FAIL
(furnace=fail-open:GuiFurnace, dispenser=pass, menu=pass)` → `System.exit(1)` → `BUILD FAILED`;
reverted → `gui.fam: sequence results furnace=pass dispenser=pass menu=pass` → `gui.fam: PASS` →
`BUILD SUCCESSFUL`.

Excluded: GuiInventory (crafting-grid ContainerPlayer/InventoryCrafting + on-screen player-model
skin render need heavy extra stubbing) — see MIGRATION-ISSUES #14.

## Layer coverage tooling

`tools/jacoco/coverage_report.sh` (layer, from loader dump) and `tools/jacoco/glue_report.sh`
(glue; builds the classfile set with `ClassDumpSink.class` from the transformer jar) — both
report **0 "does not match"**.

## Natural-spawn-path assertions (new, MTN-COVERAGE-004)

World-driven run with `-Dphantom.world=12345 -Dphantom.worldDriven=true` and this session's
`run-headless.sh` (auto-isolated gamedir). Logged by `spawn.nat:` lines in the world run:

| # | assertion | real behaviour checked |
|---|---|---|
| a | live world is an instance of `mtn.minecraft_layer.net.minecraft.world.WorldServer` | 1.7.10 `WorldServer` host wiring inside the 1.21.1-driven runtime |
| b | `EntityList.stringToClassMapping` contains `Pig`, `Cow`, `Sheep`, `Chicken` (map size 57) | vanilla passive-mob registry populated through the transform layer |
| c | worldgen natural passives present (informational: DEFAULT 104–120, FLAT 0) | worldgen-driven natural population vs explicit spawns |

`spawn.nat: PASS` = a and b both hold; `playerEntities=0` means the vanilla tick-spawn routine
is player-anchored and does not run in this directly-driven server (see MIGRATION-ISSUES #12).

BREAK proof (non-tautology): replacing `"Sheep"` with `"ZzzNoSuchMob123"` in the EntityList
natural-registry check produced
`EntityList natural types registered=false` and `spawn.nat: FAIL spawn path wiring broken`;
reverting to `"Sheep"` restored `spawn.nat: PASS spawn path verified`.

## Windowed container GUI, both sides (new, MTN-GUI-001)

Two windowed GUI checks, driven on Xvfb (never on `:0`); see `MTN-GUI-001-VERIFY.md`.

**1.21.1 host (`GenericContainerScreen`, plain fabric selftest).** The right-click MtnProxyBlock path
is now followed all the way to a **rendered client screen** — a multi-tick phase
(`MtnGuiChecks` in PhantomSelftest phase 3) opens the proxy BE (5 iron in slot 0), waits for the
packet-opened `GenericContainerScreen` (rows=6), and adds these checks:

| # | check | real behaviour checked |
|---|---|---|
| a | `gui1211.open_handler` | `MtnProxyBlock.onUse` opens a `GenericContainerScreenHandler` rows=6 on the server player |
| b | `gui1211.screen_opens` | the client renders `GenericContainerScreen` (rows=6) after the right-click (OpenScreenS2CPacket → HandledScreens) |
| c | `gui1211.screen_slot_visible` | the rendered screen's slot 0 shows the 5 iron ingots (BE content synced/visible) |
| d | `gui1211.transfer_out` + `gui1211.transfer_roundtrip` | `ScreenHandler.quickMove` moves BE slot0 → player and back (item transfer both directions) |
| e | `gui1211.persist_reopen` + `gui1211.reopen_screen` | close + reopen re-renders the screen and slot 0 still holds the 5 iron |
| f | `gui1211.cleanup` | the probe block is removed afterwards |

GREEN: `RESULT: 52 checks, 0 FAILURES` (exit 0). RED `-Dphantom.breakTeOpen=true` (onUse no-op) →
`gui1211.screen_opens ... FAIL` (+ `open_handler`/`screen_slot_visible`/`transfer_*`/`reopen` →
8 FAILURES) → exit 1. Screenshots: `reports/GUI-1211-open.png`, `reports/GUI-1211-reopen.png`
(854×480, >13k colours — a real rendered container screen, not a blank frame). NOTE: the client's
GLFW swap would stall ~10 s in under Xvfb vsync; the selftest now calls `glfwSwapInterval(0)` once
at the first tick, which keeps the host window rendering for the whole windowed run.

**1.7.10 client (`GuiChest`, windowed world-driven run).** With
`-Dphantom.world -Dphantom.showWindow=true -Dphantom.gui1710=true`, a real `GuiChest` (passed a
**real IInventory: the driven-world 54-slot IronChest TileEntity** — the explicitly-allowed
fallback; direct `Block.onBlockActivated` needs a client-side player the directly-driven server
does not have):

| # | check | real behaviour checked |
|---|---|---|
| a | `currentScreen instanceof GuiChest` | the relocated 1.7.10 GuiChest is the active screen in the **windowed** (LWJGL2) client |
| b | `guiContainerSlots == 90` | `GuiContainer.inventorySlots` = ContainerChest wrapping the real 54-slot TE (+36 player) |
| c | transfer round-trip (`Container.transferStackInSlot` slot0 → player → back) | 5 iron ingots move out of the TE into the player slots and back |
| d | close → `currentScreen=GuiMainMenu` | clean close, no crash |
| e | `ScreenShotHelper` + ffmpeg x11grab | `reports/GUI-1710-chest.png` (1.7.10 framebuffer) + `reports/GUI-both-windows.png` (full Xvfb root, both the 1.21.1 host and 1.7.10 windows) |

GREEN: `gui1710: PASS — windowed GuiChest opened on the IronChest TileEntity, rendered, transferred
5 iron round-trip, closed` (exit 0 after the idle stop). RED `-Dphantom.breakGui1710=true` (skips
`displayGuiScreen`) → `gui1710: BREAK-PROOF GATE OFF ... overall FAIL (result=break-skipped)` →
exit 1. When `gui1710` is armed, the headless GuiChest/family coverage is skipped so its screens do
not overwrite the windowed chest on the single shared 1.7.10 client.

---

## MTN-VISUAL-001 — bridged localization + textures/models (added 2026-12-24)

The proxy bridge now carries **resolved display names** (parsed `en_US.lang` + `StatCollector`/
`getLocalizedName` hints, tier-metadata-key candidates) and generates a **runtime resource pack**
with the mods' textures + 1.21.1 item/block models + blockstates into
`<configDir>/mtn/1.7.10/generated-resources` (auto-enabled, lowercase paths, idempotent marker).
TE-proxy blocks render as **chests** (vanilla `ChestBlockEntityRenderer` via `LidOpenable`).

New selftest checks (`visual.*`, 9) in the plain selftest (`-Dphantom.runtimeOnly -Dphantom.selftest`):

| # | check | asserts |
|---|---|---|
| a | `visual.lang_item_name` | `mtnexample:myitem` shows **My Item** (not raw id) |
| b | `visual.lang_block_item_name` | `mtnexample:myblock` shows a resolved name (no raw id / `tile.`) |
| c | `visual.lang_upgrade_name` | `ironchest:irongoldupgrade` shows **Iron to Gold Chest Upgrade** |
| d | `visual.lang_container_title` | proxy container title resolves to **Iron Chest** (never the raw `"MTN TE ..."`) |
| e | `visual.assets_pack_installed` | the `mtn_generated` runtime pack is registered on the client |
| f | `visual.assets_models_generated` | generated model/texture files exist for bridged items + blocks |
| g | `visual.texture_resolves` | the item texture resolves from the loaded pack (no missing checker, no uppercase-path rejection) |
| h | `visual.models_resolve` | the generated model json resolves from the loaded pack |
| i | `gui1211.place_and_stage` (new) | the GUI phase places the proxy chest and stages a bridged upgrade item |

GREEN: **RESULT: 61 checks, 0 FAILURES** (exit 0) — includes the existing `te.*` (52) + `gui1211.*`
(9) + `visual.*` (8) + container-title wired into `openContainer`. Screenshots now also include
`reports/VISUAL-1211-chest-world.png` (in-world chest BER) and `GUI-1211-open.png` shows the title
**Iron Chest** + the bridged upgrade item in slot 1.

RED proofs: `-Dphantom.breakLang=true` → 4 FAILURES (`visual.lang_*` + `visual.lang_container_title`)
exit 1; `-Dphantom.breakAssets=true` → 3 FAILURES (`assets_models_generated`, `texture_resolves`,
`models_resolve`) exit 1. Both reverted → GREEN. Windowed `gui1710`, smoke (8/8) and
`FABRIC_API=1` parity (captured=13 registered=13 failed=0 title=1) stay GREEN. Details:
`reports/MTN-VISUAL-001-VERIFY.md`.

## Isolation + memory guard (MTN-GUARD-001) — operational rules every test run follows

- Agent test runs live ONLY under `/tmp/mtn-agent/<runid>/` (game dir, world gamedir, mods,
  isolated `parity/minecraft`). **`~/minecraft/instances/*` is never read-for-run or modified.**
- Only `scripts/run-headless.sh` launches the client (private Xvfb; never `DISPLAY=:0`, never a bare
  `./gradlew runClient`). After each run the wrapper asserts no *minecraft* window on `DISPLAY=:0`.
- Preflight aborts (exit 42) when any user game/launcher is alive
  (`NewLaunch|launchwrapper|KnotClient|org.prismlauncher|RfbSystemClassLoader`), free RAM < 6000 MB,
  free VRAM < 3000 MiB, or another agent client is running. `--check-env` prints the decision
  without launching (exit 0 ok / 42 blocked).
- Only our own process group is killed (`setsid` + PGID file); no broad `pkill`/`killall`.
  `--no-daemon`, client `-Xmx2G`, hard timeout `MTN_GUARD_TIMEOUT` (default 180 s).
- The `-Dphantom.runtimeOnly=true` selftest is **informational**: world-driven effect checks skip
  honestly (`[SKIP]` ≠ `[PASS]`) and the run is NOT GREEN by design. Acceptance is the world-driven
  run (89 checks, 0 FAILURES, 0 SKIPPED; RED `-Dphantom.breakTeStateSync=true` → 3 FAILURES).

### Launcher parity, isolated (MTN-GUARD-001 rework)

`FABRIC_API=1 scripts/launcher-parity-smoke.sh` no longer launches the user's launcher or touches
`~/minecraft/instances/*`. It builds an owned `/tmp/mtn-agent/<runid>/parity/minecraft` (mods,
natives), references the read-only FreesmLauncher stand (libraries + meta jsons) and the gradle
caches (vanilla 1.21.1 client jar, loom assets), and launches **KnotClient directly** with
fabric-loader 0.20.1 — still the default auto-launch path, no `-Dphantom.*` flags:

- classpath resolved from the stand's meta jsons (1.21.1 version, org.lwjgl3 3.3.3,
  fabric-loader 0.20.1, intermediary — ASM 9.10.1 etc.); fabric-api 0.102.0's nested
  `META-INF/jars` module jars are flattened into the isolated mods/;
- VERIFY (2026-12-26): **captured=13 registered=13 failed=0 title=1 → GREEN**, exit 0, with
  `ItemGroupEvents present — creative tabs populated`; `--check-env` aborts 42 when a user game
  is running. Evidence: `/tmp/mtn-runlogs/parity-isolated4.log` (guarded world-driven proof in
  `/tmp/mtn-runlogs/guard-final.log` — RESULT 89/89, exit 0, no Minecraft window on `:0`).
