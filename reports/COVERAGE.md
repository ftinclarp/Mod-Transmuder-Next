# COVERAGE — MTN 1.7.10 runtime + glue (headless runClient)

Measurement: JaCoCo agent (`tools/jacoco/jacococli`/`jacocoagent.jar`) on the runClient JVM plus the
loader's exact class dump (`-Dphantom.classDump`) so report classfiles match the instrumented bytes
(**0 "does not match"**). Runs are headless via `scripts/run-headless.sh` (Xvfb, `ALSOFT_DRIVERS=null`).

## Reproducible commands (from `Mod-Transmuder-Next/`)

Layer (`includes=mtn.minecraft_layer.*:mtn.forge_layer.*`; each run appends to
`reports/jacoco-phantom.exec`; then `bash tools/jacoco/coverage_report.sh`):

```sh
# 1) selftest (full FML load, world load, block placement, tab checks)
JAVA_HOME=/usr/lib/jvm/java-21-openjdk timeout 120 scripts/run-headless.sh \
  -Dphantom.runtimeOnly=true -Dphantom.selftest=true \
  -Dphantom.coverage=true -Dphantom.classDump=$PWD/reports/jacoco-dump

# 2) world-driven (IntegratedServer direct: worldgen + entities + 12 commands + tile-ent/NBT)
JAVA_HOME=/usr/lib/jvm/java-21-openjdk timeout 150 scripts/run-headless.sh \
  -Dphantom.gamedir=/tmp/cov-w -Dphantom.world=12345 -Dphantom.worldType=DEFAULT \
  -Dphantom.worldName=CoverW -Dphantom.worldDriven=true -Dphantom.idle_secs=8 \
  -Dphantom.coverage=true -Dphantom.classDump=$PWD/reports/jacoco-dump
```

Glue (host classes): same runs with `-Dphantom.coverageFile=<file>` and
`-Dphantom.coverageIncludes=mtn.core.*:example.phantom.*:mtn.fakeapi.*`; report classfiles =
`build/classes/java/main` with `mtn/core/ClassDumpSink.class` taken from the transformer jar (its
runtime copy; the rest of `mtn.core.*` runs from the host copy). `tools/jacoco/glue_report.sh`
performs that step (takes `MTN_GLUE_EXEC=<exec-file>`) and prints the glue totals.

## Numbers (this session, 2026-12-21)

| set | LINE | METHOD | BRANCH | CLASS |
|---|---|---|---|---|
| layer, baseline (c35d807) | 24.0% | 29.1% | 13.1% | 68.9% |
| layer, now | **30.1%** | **34.4%** | **17.9%** | **72.1%** |
| glue, baseline (c35d807) | 58.1% | 59.6% | 32.1% | 41.2% |
| glue, now | **63.5%** | **64.8%** | **35.0%** | **41.2%** |

Layer totals now: 21,766/72,407 lines, 1,269/1,759 classes (118 packages); merged exec = selftest
runs + prior world runs + the GUI-family world runs that open GuiChest, GuiFurnace, GuiDispenser
and GuiIngameMenu headlessly — 0 "does not match" on both reports. The line/class totals grew
because the GUI scenarios load the container/GUI classes (GuiChest, GuiFurnace, GuiDispenser,
GuiIngameMenu, ContainerChest/Furnace/Dispenser, Slot, TileEntityFurnace/Dispenser, …). Glue
totals: 957/1,508 lines, 105/162 methods, 7/17 classes, 0 "does not match" (exec = selftest glue
run + a superflat world glue run so the new host-side GUI-family driver code is measured).
(JaCoCo class-level XML sums differ slightly from root counters because of nested and anonymous
classes; the root counters above are authoritative. The XML-root vs CSV line-total difference is a
known aggregation artifact, noted in MIGRATION-ISSUES #12.)

## Spawn/entity area (new deterministic spawn-path scenario)

Per-class line coverage (JaCoCo class rows):

| class | before | after |
|---|---|---|
| EntityList | 61.8% (81/131) | 62.6% (82/131) |
| EntityPig | 30.6% (22/72) | 47.2% (34/72) |
| EntityCow | 39.5% (17/43) | 48.8% (21/43) |
| EntitySheep | 33.3% (34/102) | 54.9% (56/102) |
| EntityChicken | 25.0% (18/72) | 54.2% (39/72) |

(The sourcefile rows show slightly different figures — e.g. EntitySheep.java 54.8% 57/104 and
EntityList.java 64.5% 89/138 — due to JaCoCo's class-vs-sourcefile aggregation; not a defect.)

## Targeted-area increase (this session)

The tile-entity + NBT round-trip scenario (see COVERAGE-EXPAND.md) is the only scenario that ever
places a chest TileEntity; per-class in the merged report:

| class area | covered lines | coverage |
|---|---|---|
| TileEntityChest | 35/123 | 22.2% (≈0% before — no prior scenario created a chest TE) |
| NBTTagCompound | 32/103 | 23.7% |
| NBTTagList | 14/71 | 16.5% |
| ItemStack | 71/223 | 24.1% |

## GUI area (new, MTN-COVERAGE-005 — headless GuiChest open)

The world-driven run now also opens the relocated 1.7.10 GuiChest headlessly on the 1.7.10 client
thread and keeps it rendering for ~6 s (`exerciseGuiChest` in `PhantomBridge`; host-side reflection
only, structure intact). The 1.7.10 client sits at the main menu (no player/world), so the driver
stubs a minimal `EntityClientPlayerMP` via `sun.misc.Unsafe` for the fields the Menu-adjacent tick
loop + `GuiContainer` path read (`capabilities`, `dataWatcher` health id 6, `inventory`,
`openContainer`, `worldObj` = the live driven WorldServer, `posX/Y/Z`), then schedules
`Minecraft.func_152344_a` → `displayGuiScreen(new GuiChest(playerInventory, chestInv))`.

Per-class in the merged report (was not loaded before — no prior scenario opened a GUI):

| class | coverage |
|---|---|
| GuiChest | LINE 20/20 (100.0%), METHOD 4/4 (100.0%), BRANCH 2/4, CLASS 1/1 |
| GuiContainer | 28 lines covered (was 0) |
| ContainerChest | 14 lines covered (was 0) |
| InventoryBasic | 12 lines covered (was 0) |
| Slot | 9 lines covered (was 0) |
| GuiScreen | 44 lines covered (was 22) |

Screenshot (1.7.10 `ScreenShotHelper.saveScreenshot`, the GUI lives on the 1.7.10 LWJGL2
framebuffer): `reports/GuiChest-1.7.10.png`. Assertion + BREAK proof: see
`TESTS.md` / `COVERAGE-005-GuiChest.md`.

## Reproducible GuiChest world run (MTN-COVERAGE-005)

The existing world-driven command now opens GuiChest once the world server is up (idle window must
cover the ~6 s GUI render; `idle_secs=50` in these runs):

```sh
JAVA_HOME=/usr/lib/jvm/java-21-openjdk timeout 175 scripts/run-headless.sh \
  -Dphantom.gamedir=/tmp/mtn-gui-chest -Dphantom.world=12345 -Dphantom.worldType=DEFAULT \
  -Dphantom.worldName=GuiChestW -Dphantom.worldDriven=true -Dphantom.idle_secs=50 \
  -Dphantom.coverage=true -Dphantom.classDump=$PWD/reports/jacoco-dump

## Container/GUI family (new, MTN-COVERAGE-006)

After the GuiChest open, `exerciseGuiFamily` opens a bounded sequence on the 1.7.10 client thread
using the same stubbed-player technique (`buildGuiPlayerStub`, shared with GuiChest): each GUI is
opened via `Minecraft.func_152344_a` → `displayGuiScreen(...)`, held ~1.5–2 s (>>20 client ticks),
asserted as `mc.currentScreen instanceof` the relocated class, then closed back to the menu.
Sequence: **GuiFurnace** (real `TileEntityFurnace` + `InventoryPlayer`), **GuiDispenser** (real
`TileEntityDispenser`), **GuiIngameMenu** (no container). GuiInventory is **not** opened — it pulls
the crafting grid (ContainerPlayer/InventoryCrafting) and an on-screen player-model skin render,
i.e. heavy extra stubbing (recorded, see MIGRATION-ISSUES #14).

Per-class before → after (merged report; "—" = class not loaded = 0):

| class | before | after |
|---|---|---|
| GuiFurnace | LINE 0/19, METHOD 0/4 | LINE 15/19 (78.9%), METHOD 4/4 (100%), BRANCH 2/4, CLASS 1/1 |
| GuiDispenser | LINE 0/14, METHOD 0/4 | LINE 14/14 (100%), METHOD 4/4 (100%), BRANCH 1/2, CLASS 1/1 |
| GuiIngameMenu | LINE 0/42, METHOD 0/5 | LINE 23/42 (54.8%), METHOD 4/5 (80%), BRANCH 2/18, CLASS 1/1 |
| ContainerFurnace | — | LINE 11/65 (16.9%), METHOD 1/6, CLASS 1/1 |
| ContainerDispenser | — | LINE 11/29 (37.9%), METHOD 1/3, CLASS 1/1 |
| TileEntityFurnace | LINE 0/139, METHOD 0/28 | LINE 9/139 (6.5%), METHOD 6/28 (21.4%), CLASS 1/1 |
| TileEntityDispenser | LINE 0/67, METHOD 0/18 | LINE 6/67 (9.0%), METHOD 4/18 (22.2%), CLASS 1/1 |
| GuiInventory / ContainerPlayer | LINE 0/63 / 0/66 | unchanged (skipped) |

Also grown: GuiContainer 80→83 lines covered; InventoryBasic 12→13. Screenshot (GuFurnace, 1.7.10
`ScreenShotHelper`): `reports/GuiFurnace-1.7.10.png`. Repeatable family world run (FLAT used here to
avoid the pre-existing worldgen race, see MIGRATION-ISSUES #13):

```sh
JAVA_HOME=/usr/lib/jvm/java-21-openjdk timeout 120 scripts/run-headless.sh \
  -Dphantom.gamedir=/tmp/mtn-gui-chest -Dphantom.world=12345 -Dphantom.worldType=FLAT \
  -Dphantom.worldName=GuiChestFamW -Dphantom.worldDriven=true -Dphantom.idle_secs=60 \
  -Dphantom.coverage=true -Dphantom.classDump=$PWD/reports/jacoco-dump
```
```
