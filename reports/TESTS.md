# TESTS — automated test inventory

## Headless selftest (1.21.1 host + 1.7.10 runtime)

`scripts/run-headless.sh -Dphantom.runtimeOnly=true -Dphantom.selftest=true`
→ **23/23 PASS, exit 0, clean `scheduleStop()`** (Xvfb, `ALSOFT_DRIVERS=null`).
Last verified this session 2026-12-21 (also under the coverage agent — see COVERAGE.md).

Checks: FML load to LoadComplete, registry capture and proxy registration, item/block creation,
block placement + read-back (`world.placement[0..2]`), hand-item identity, Building Blocks /
Ingredients / Search tab membership and geometry.

## World-driven scenario (coverage driver)

`-Dphantom.world=12345 -Dphantom.worldDriven=true -Dphantom.idle_secs=8` (+ optional coverage)
→ starts the 1.7.10 IntegratedServer directly: worldgen, 3 spawned entities (zombie/cow/arrow),
12 vanilla commands, deterministic spawn-path assertions (MTN-COVERAGE-004), tile-entity + NBT
round-trip (MTN-COVERAGE-003), clean save+stop.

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
