# MTN-LOGIC-004 (SUBTASK 3) — 1.7.10 block break drops -> 1.21.1 world

**Path: B (fallback) + faithful 1.7.10 getDrops on the driven world.**
Why B: a full breakBlock/dropContents re-stage duplicates the proxy TE mirror that already exists
(proxy BE inventory == live 1.7.10 TE contents); we reuse it directly and still drive the REAL
1.7.10 `Block.getDrops(world,x,y,z,meta,fortune)` on the shadow world for the block-item list, then
convert through the existing `MtnNbtBridge.stackTo1211`. No 1.7.10 structure edits; all host-side.

## What changed
- `MtnProxyBlock.onStateReplaced` (host): on real removal (non-moved, non-air swap) calls
  `MtnLogicBridge.handleProxyBreak`; `getDroppedStacks` returns empty so the 1.21.1 self-drop cannot
  duplicate the bridged drops; `createBlockEntity` returns null when the block has no TE (invSize 0).
- `PhantomBridge` registration: non-TE bridged blocks are now `MtnProxyBlock(bs, 0, "")` too, so the
  same drop hook applies to them (no BE created).
- `MtnLogicBridge.handleProxyBreak`: spawns the proxy BE inventory (live TE mirror) + the converted
  1.7.10 `getDrops` list; clears the proxy BE and removes it (`removeBlockEntity`) -> no ghost; RED
  `-Dphantom.breakDrops=true` disables spawning (still clears the BE). Observable for the selftest:
  `lastDrop1710Ids()`, `lastTeContentsDropped()`, `lastSpawned1211()`.
- `build.gradle`: forwards `-Dphantom.breakDrops` to the client.
- `MtnTeChecks.drops` + `PhantomSelftest`: 5 new world-driven checks.

## Commands
GREEN:
  scripts/run-headless.sh -Dphantom.world=12345 -Dphantom.worldDriven=true -Dphantom.selftest=true
  -> RESULT: 94 checks, 0 FAILURES, 0 SKIPPED; overall PASS -> scheduleStop() (exit 0)
  log: /tmp/mtn-runlogs/drops-green4.log ; client run.log:
       /tmp/mtn-agent/20261226-225140-201710/run.log
RED (effect proof):
  scripts/run-headless.sh -Dphantom.world=12345 -Dphantom.worldDriven=true -Dphantom.selftest=true \
     -Dphantom.breakDrops=true
  -> RESULT: 94 checks, 3 FAILURES, 0 SKIPPED; overall FAIL -> System.exit(1) (exit 1)
  log: /tmp/mtn-runlogs/drops-red3.log ; client run.log:
       /tmp/mtn-agent/20261226-225233-202540/run.log
Parity (fabric-api primary): FABRIC_API=1 scripts/launcher-parity-smoke.sh
  -> captured=13 registered=13 failed=0 title=1 -> GREEN (exit 0)  log: /tmp/mtn-runlogs/parity-drops.log

## Check names (world-driven selftest, +5 vs the 89 baseline)
- drops.te_break_five_iron      : ironchest:blockironchest staged 5 iron, broken ->
                                  5 iron ItemEntity in 1.21.1, block air, BE gone. GREEN line:
                                  "[PASS] drops.te_break_five_iron — ... — computed ok"
- drops.te_break_block_removed  : broken proxy block is air + BE null
- drops.te_break_ghost_clean    : after "save-all flush", region .mca block_entities at pos = 0
- drops.non_te_break_spawned    : mtnexample:myblock broken -> its 1.7.10 getItemDropped appears
- drops.non_te_observed_drop    : observed 1.7.10 getDrops = [myblock]

RED: under -Dphantom.breakDrops=true the two effect checks FAIL (no items spawn), plus the
observed-drop check FAILs (dispatch skipped):
  "[FAIL] drops.te_break_five_iron" ; "[FAIL] drops.non_te_break_spawned" ; "[FAIL] drops.non_te_observed_drop"
(11x "phantom.drops: BREAK-PROOF (-Dphantom.breakDrops=true) — no 1.7.10 drops spawned")

## Observed drops (GREEN)
- ironchest:blockironchest -> 1.7.10 getDrops [IronChest] (chest block item) + TE contents
  (staged 5 iron x1) spawned as 1 ItemEntity total (5 iron) -> "ironDropped=5 spawned1211=1"
- mtnexample:myblock -> 1.7.10 getDrops [myblock] -> ItemEntity of the proxy block item
- ghost BE: cleared (proxy BE removed); on-disk block_entities=0 after save; no ghost 1.7.10 block
  (the shadow world block is set only transiently for getDrops, never left placed outside the
   dedicated shadow region)

## Selftest totals
- world-driven GREEN: 94 checks, 0 FAILURES, 0 SKIPPED (89 baseline + 5 drops), exit 0
- world-driven RED (breakDrops): 94 checks, 3 FAILURES, exit 1
- runtimeOnly: informational only (drops checks skip honestly without -Dphantom.world; not green by design)
- parity: 13/13 (fabric-api primary), exit 0

## Dist
commit: sha (see git log); dist jar sha256 = 6040a05847793c7605a283f2eba1b8ee683a67211cb8e2ae9fa07a62e11914f2
(build/libs == run/mods == MTN-dist/mods, all equal)
