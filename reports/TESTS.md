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
