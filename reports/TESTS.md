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
12 vanilla commands, tile-entity + NBT round-trip (MTN-COVERAGE-003), clean save+stop.

### Tile-entity / NBT assertions (new, MTN-COVERAGE-003)

| # | assertion | real behaviour checked |
|---|---|---|
| a | placed chest block yields `TileEntityChest` at (3,65,3) | 1.7.10 BlockChest TE registration + `World.getTileEntity` |
| b | `writeToNBT` emits `>= 1` "Items" tags | inventory NBT serialisation |
| c | `readFromNBT` round-trip returns the same item + `stackSize == 3` | deep NBTTagCompound/NBTTagList/ItemStack persistence |

BREAK proof: replacing the placed block with a non-TE block produced
`tile.place: FAIL ... no TileEntityChest` (assertion fails); reverted → `tile: PASS`.

## Layer coverage tooling

`tools/jacoco/coverage_report.sh` (layer, from loader dump) and the glue report step in
COVERAGE.md — both report **0 "does not match"**.
