# MTN-LOGIC-002 / SUBTASK 2 — TE state sync + WORLD-DRIVEN upgrade effect (FINAL)

**Date**: 2026-12-26
**Task**: finish 1.7.10 -> 1.21.1 TE state sync after logic dispatch; prove the real effect with a
real 1.7.10 Iron Chest upgraded by the real `IronChest:ironGoldUpgrade` item in a driven world.
**Repo**: /mnt/Storage/dev/projects/java/mtn/Mod-Transmuder-Next

## Result

```
SUBTASK2: DONE
effect check      te.sync.tier_updated_after_upgrade
RED  FAIL line    [FAIL] te.sync.tier_updated_after_upgrade — … OR state sync (-Dphantom.breakTeStateSync) was not respected — computed ok
GREEN PASS line   [PASS] te.sync.tier_updated_after_upgrade — … — computed ok
log paths         /tmp/mtn-runlogs/green7-final.log  (GREEN, exit 0)
                  /tmp/mtn-runlogs/red7-final.log    (RED,  exit 1)
                  /tmp/mtn-runlogs/ro2-final.log     (runtimeOnly, exit 1)
                  /tmp/mtn-runlogs/red5-dispatch-gtst.log (breakLogicDispatch RED sanity)
                  /tmp/mtn-runlogs/red6-sync-gtst.log     (breakLogicSync sanity)
commands          see "Commands" below
skip semantics    fixed: YES ([SKIP] honest, not counted, non-green exit)
selftest counts   GREEN 89 checks 0 FAILURES 0 SKIPPED; RED 89 checks 3 FAILURES 0 SKIPPED;
                  runtimeOnly 77 checks 0 FAILURES 10 SKIPPED
parity            13/13 (see parity log)
commit            4172798
dist jar sha256   b5cc41419ac36802cf3dc670c0dd81e5bdce5610b7f297aef9522f7a51ec421a
```

## What was proven (world-driven, real 1.7.10 code)

`MtnTeChecks.logicSync` (rewritten) places the 1.21.1 proxy IronChest at a surface pos, then:

1. Places the **real 1.7.10 `IronChest:blockironchest`** (meta 0, 54 slots, tier `iron`) in the
   shadow world at the SAME position (case-insensitive `Block.blockRegistry` lookup).
2. Puts the **real 1.21.1 `ironchest:irongoldupgrade`** stack in the player's hand and calls
   `MtnLogicBridge.dispatchOnUse(..., handStack)`, which resolves the 1.7.10 item
   case-insensitively (`Item.itemRegistry`) to **`IronChest:ironGoldUpgrade`** and runs the real
   `ItemChestChanger.onItemUseFirst` -> `TileEntityIronChest.applyUpgradeItem`.
3. The real upgrade happens: shadow TE becomes **gold / meta 1 / 81 slots**
   (`shadow TE AFTER upgrade: meta=1 invSize=81 tier=gold`).
4. `MtnProxyBlockEntity.checkAndSyncShadowState()` syncs it to the proxy BE:
   `checkAndSyncShadowState changed: invSize=81 tier=gold` -> `proxy tier=gold invSize=81 size()=81`.
5. Staged contents after the resize, `saveAll`, on-disk region NBT asserts
   `MtnChestTier=gold, MtnInvSize=81` + slot0 5 ingots + slot1 2 tagged ingots, then a fresh
   `BlockEntity.createFromNbt` reload is gold/81.

## Fixed in code (this subtask)

- `PhantomBridge.drivePhantomWorld`: calls `MtnLogicBridge.init(cl, server)` with the real server.
- `MtnLogicBridge.ensureShadowWorld`: records the owning `phantomServer`.
- `MtnLogicBridge`: shared `resolveShadowTier` (IronChestType.getModelTexture -> strip .png/trailing
  chest -> enum name; fallback chestTier/getTier/meta) used by snapshot/sync/snapshotShadowTEState/
  takeShadowWorldSnapshot/syncStateToProxy/getShadowWorldTeState and by MtnProxyBlockEntity.
- `MtnLogicBridge`: case-insensitive `Block.blockRegistry`/`Item.itemRegistry` lookups
  (`registryLookup`), so CamelCase game names (`IronChest:blockIronChest`, `IronChest:ironGoldUpgrade`)
  match lower-case 1.21.1 identifiers. Removed exact-case `GameRegistry.findBlock/findItem`.
- `MtnLogicBridge.buildPlayerStub`: `ItemInWorldManager` ctor takes `World` (not `WorldServer`);
  yaw/pitch via public `rotationYaw`/`rotationPitch` fields (no setYaw/setPitch).
- `MtnLogicBridge.getMainHandStack`: real `EntityPlayer.inventory -> InventoryPlayer.currentItem ->
  mainInventory[currentItem]` (+ getCurrentItem/getCurrentEquippedItem/getHeldItem fallbacks).
- `MtnLogicBridge.describeStack`/`applyPlayerInventoryDiff`: use the public `stackSize` field.
- `MtnLogicBridge`: `-Dphantom.breakLogicDispatch/-Dphantom.breakLogicSync` now actually disable the
  `dispatchEnabled`/`syncEnabled` flags (previously never wired — RED hook was a no-op).
- `MtnProxyBlockEntity`: `MAX_SIZE` widened 54 -> 243 so gold (81-slot) survives `clampSize`; tier
  resolution via `MtnLogicBridge.resolveShadowTier`.
- `PhantomSelftest`: honest `skip(name, why)` ([SKIP] logged, not counted, never PASS), `CHECKER`
  sink for all 6 MtnTeChecks phases, `RESULT: N checks, F FAILURES, S SKIPPED`, and finish exits 1
  (RED or NOT GREEN when skipped > 0).
- `MtnTeChecks`: `Checker.skip`, realTeImport honest skips, logicDispatch honest skips without a
  shadow world (removed fake `mode_skipped` PASS), logicSync rewritten (above), removed nested
  duplicate `persistence` call.

## Check names (te.sync.*) actually asserted

- `te.sync.be_created`
- `te.sync.dispatch_attempted` (or `te.sync.dispatch_enabled` under breakLogicDispatch)
- `te.sync.sync_attempted` (or `te.sync.sync_enabled` under breakLogicSync)
- `te.sync.shadow_chest_placed` (world-driven only; runtimeOnly -> skip)
- `te.sync.tier_updated_after_upgrade` (the effect; never skipped when a shadow world exists;
  RED under `breakTeStateSync=true`)
- `te.sync.upgrade_persistence_on_disk` (gold/81 + items on disk; RED under breakTeStateSync)
- `te.sync.upgrade_reload_from_saved_nbt` (fresh createFromNbt gold/81; RED under breakTeStateSync)
- `te.sync.cleanup` (also removes the shadow TE so later checks are not resized)

## Log excerpts

GREEN `green7-final.log`:
```
phantom.logic: resolved 1.7.10 item ironchest:irongoldupgrade -> ItemChestChanger
phantom.logic: dispatchOnUse onItemUseFirst SUCCESS for ironchest:blockironchest -> result=true
phantom.te: checkAndSyncShadowState changed: invSize=81 tier=gold
te.sync: tier_updated original=iron shadowBefore=iron/54 shadowAfter=gold/81/meta=1 proxy=gold/81/81 breakTeStateSync=false -> true
[PASS] te.sync.tier_updated_after_upgrade — …
[PASS] te.sync.upgrade_persistence_on_disk — …
[PASS] te.sync.upgrade_reload_from_saved_nbt — …
============ RESULT: 89 checks, 0 FAILURES, 0 SKIPPED ============
overall PASS -> scheduleStop() (clean, exit 0)   [exit 0]
```

RED `red7-final.log` (breakTeStateSync=true):
```
te.sync: tier_updated original=iron shadowBefore=iron/54 shadowAfter=gold/81/meta=1 proxy=iron/54/54 breakTeStateSync=true -> false
[FAIL] te.sync.tier_updated_after_upgrade — … OR state sync (-Dphantom.breakTeStateSync) was not respected — computed ok
[FAIL] te.sync.upgrade_persistence_on_disk — … — computed ok
[FAIL] te.sync.upgrade_reload_from_saved_nbt — … — computed ok
============ RESULT: 89 checks, 3 FAILURES, 0 SKIPPED ============
overall FAIL -> System.exit(1) (runClient build FAILS)   [exit 1]
```

runtimeOnly `ro2-final.log` (no 1.7.10 shadow world, honest skips, non-green):
```
[SKIP] te.import.place_proxy — no driven 1.7.10 world (phantom.world unset)
… (4 te.import skips)
[SKIP] te.logic.dispatch_attempted — no 1.7.10 shadow world available (runtimeOnly)
[SKIP] te.logic.sync_attempted — no 1.7.10 shadow world available (runtimeOnly)
[SKIP] te.sync.shadow_chest_placed / tier_updated_after_upgrade / upgrade_persistence_on_disk / upgrade_reload_from_saved_nbt — no 1.7.10 shadow world available (runtimeOnly)
============ RESULT: 77 checks, 0 FAILURES, 10 SKIPPED ============
overall NOT GREEN (skipped=10; not all effects proven) -> System.exit(1)   [exit 1]
```

breakLogicDispatch RED `red5-dispatch-gtst.log`: `[PASS] te.sync.dispatch_enabled`,
`te.sync.tier_updated_after_upgrade -> false`, 3 FAILURES, exit 1 (hook now genuinely wired).
breakLogicSync sanity `red6-sync-gtst.log`: `te.sync.sync_enabled` confirms the flag is honoured;
no inventory-diff effect assert exists, so the run stays green (documented).

## Commands

```
# GREEN (world-driven)
scripts/run-headless.sh -Dphantom.world=12345 -Dphantom.worldDriven=true -Dphantom.selftest=true
# RED (effect fails, not skipped)
scripts/run-headless.sh -Dphantom.world=12345 -Dphantom.worldDriven=true -Dphantom.selftest=true -Dphantom.breakTeStateSync=true
# runtimeOnly (honest skips, non-green)
scripts/run-headless.sh -Dphantom.selftest=true -Dphantom.runtimeOnly=true
# optional breakLogicDispatch sanity
scripts/run-headless.sh -Dphantom.world=12345 -Dphantom.worldDriven=true -Dphantom.selftest=true -Dphantom.breakLogicDispatch=true
```

Build: `./gradlew compileJava`, `./gradlew remapJar -q`,
`cp build/libs/mod-transmuder-next.jar run/mods/mod-transmuder-next.jar`,
`rm -f run/.fabric/processedMods/phantom-fabric-*.jar`.
