# MTN-LOGIC-004 SUBTASK 4 — one end-to-end logic scenario (world-driven)

One continuous ordered world-driven selftest composing SUBTASK 1-3 effects: E1 place
ironchest:blockironchest proxy + real 1.7.10 chest (same raw coords) + give ironchest:irongoldupgrade
to the ServerPlayer main hand + dispatch through the bridge -> E2 upgrade consumed -> E3 tier
iron 54 / meta 0 -> gold 81 / meta 1 + persist -> E4 break (gold chest block item + 7 iron, NBT
preserved, BE cleared, no on-disk ghost, no leftover 1.7.10 block) -> E5 non-TE mtnexample:myblock
break (1.7.10 getItemDropped spawns) -> E6 final save+reload coherent.

## Production changes (generic, in MtnLogicBridge)
- dispatchOnBreak operates on the SAME raw shadow coords as the upgrade/tier-sync paths, and REUSES
  an existing real 1.7.10 chest at that position (with its metadata) instead of re-placing a fresh
  first-tier one, so breaking an upgraded chest drops the GOLD chest item. Later clears the shadow
  block via clearShadowBlockAt (robust air resolution) so no 1.7.10 block survives the break.
- dispatchOnUse now tracks the actual consumed count via the item stack passed to the 1.7.10
  onItemUseFirst (it shrinks that stack in place) and applies the delta to the 1.21.1 player's main
  hand (applyConsumedDelta, gated by the sync switch) — the SUBTASK-1 inventory-diff effect.
- clearShadowBlockAt (used under RED too) removes the shadow block after a break, incl. the case
  where a chest was staged earlier.
- MtnTeChecks.e2e + PhantomSelftest call: 5 new world-driven checks.

## Commands / logs
GREEN: scripts/run-headless.sh -Dphantom.world=12345 -Dphantom.worldDriven=true \
         -Dphantom.selftest=true -Dphantom.keepWorkspace=true
    -> RESULT 99 checks, 0 FAILURES, 0 SKIPPED; overall PASS; exit 0
    log /tmp/mtn-runlogs/e2e-green4.log ; client run.log kept workspace =</tmp/mtn-agent/20261227-103355-460050/run.log>
RED: -Dphantom.breakLogicSync=true   -> e2e.upgrade.consume [FAIL]        (exit 1) logs e2e-red1-logicsync.{wrapper,runlog}
RED: -Dphantom.breakTeStateSync=true -> e2e.upgrade.tier_persist [FAIL]   (exit 1) logs e2e-red2-testate.{wrapper,runlog}
RED: -Dphantom.breakDrops=true       -> e2e.break.drops_te + e2e.break.drops_non_te [FAIL] (exit 1) logs e2e-red3-drops.{wrapper,runlog}
Parity: FABRIC_API=1 scripts/launcher-parity-smoke.sh -> captured=13 registered=13 failed=0 title=1 GREEN (exit 0)
   log /tmp/mtn-runlogs/parity-e2e.log

## Check names (total 99 = 94 + 5 e2e)
e2e.upgrade.consume      (E2) — hand upgrade 1 -> 0 (consumed), other inventory unchanged
e2e.upgrade.tier_persist (E3) — proxy tier gold / invSize 81 / size() 81 / shadow meta 1 / on-disk MtnChestTier=gold MtnInvSize=81 after real save
e2e.break.drops_te       (E4) — gold chest block item (observed [IronChest], from shadow meta=1) + 7 iron (5 + 2 NBT owner=MTN tier=3), block->air, BE gone, on-disk ghost none, shadow leftover cleared
e2e.break.drops_non_te   (E5) — myblock getItemDropped spawns (observed [myblock], 1 entity)
e2e.end.state_coherent   (E6) — final real save: on-disk block_entities=0 at chest pos; shadow TE null (driven 1.7.10 clear)

## Observed values
tier/invSize/meta: iron 54 / meta 0 -> gold 81 / meta 1 (both 1.7.10 shadow meta and proxy BE tier/invSize, persisted to disk NBT)
drop list: gold chest -> [IronChest] (dispatchOnBreak "reusing existing ... meta=1"); myblock -> [myblock]
iron: 7 (5 + 2 count preserved; NBT owner=MTN, tier=3 preserved); block item converted drop present
ghost: BE cleared (in-memory + on-disk block_entities=0 after real saveAll(false,true,false)); shadow 1.7.10 block removed
consumed delta log: "phantom.logic: applied consumed delta 1: 1.21.1 main hand EMPTY"

## Selftest totals
GREEN 99/99 (0 FAILURES, 0 SKIPPED) exit 0; RED per flag: 99 checks with the mapped e2e check FAIL, exit 1 each.
runtimeOnly: informational only (e2e checks skip honestly without -Dphantom.world; NOT GREEN by design).
parity 13/13.

## Dist
commit: git log HEAD; dist jar sha256 = 6be5c294a9abfb4ab1e05... (build/libs == run/mods == MTN-dist/mods, all identical).
