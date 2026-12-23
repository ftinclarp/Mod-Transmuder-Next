MTN-MORE-TESTS-001 — iterate: new checks, real fixes, red→green proofs
=======================================================================

Date: 2026-12-23.  Jar sha256 start: 400661f1f4eeba63.

Summary
-------
* NEW smoke checks (default-client smoke, fabric-api primary cell): the previous 5 checks grew
  to 7 — added `smoke.block_items_are_blockitems` (gap 1) and `smoke.headless_gate_not_collapsed`
  (gap 3 resilience), plus the existing `smoke.capture_has_facts` now catches a hollow 0/0 too.
* REAL FIXES shipped:
  1) 1.7.10 mod auto-detect now accepts an EMPTY mcversion in mcmod.info (many old mods, e.g.
     Compact Kinetic Generators, carry "") — they were previously silently skipped (MtnPayload).
  2) Host-side hard-dependency pre-filter: a staged 1.7.10 mod whose @Mod declares
     `required-after:<mod>` for an ABSENT mod is SKIPPED with a loud warning before staging.
     Without this, FML throws MissingModsException at preinit and the WHOLE capture collapses to
     0 — one heavy mod nuked the bridge for Iron Chest + Example too.
  3) Empty/collapsed capture now FAILS FAST: the bridge sets the smoke's attempt-done even when
     nothing was captured, so the smoke reports named failing checks instead of timing out.
* BlockItem gap (gap 1) was ALREADY satisfied (each bridged block gets a wired BlockItem); the
  new check proves it and a `-Dphantom.breakBlockItems=true` hook reproduces the gap (RED).

Red -> green proofs (each gap)
-------------------------------
gap 1  BlockItem invariant:
   RED  `./gradlew runClient -Dphantom.smoke=true -Dphantom.breakBlockItems=true`
        -> [FAIL] smoke.block_items_are_blockitems — 0/3 bridged blocks have a BlockItem
           RESULT: 6 checks, 1 FAILURE
   GREEN `./gradlew runClient -Dphantom.smoke=true`
        -> [PASS] smoke.block_items_are_blockitems — 3/3 wired to the proxy block
           RESULT: 6 checks, 0 FAILURES  (pre-filter adds the 7th check below)

gap 3  Headless-gate resilience (heavy mod collapses the capture):
   RED  (`compactkineticgenerators` + `enhancedlootbags` staged in run/mods, pre-filter off)
        `./gradlew runClient -Dphantom.smoke=true -Dphantom.noHardDepSkip=true`
        -> [FAIL] smoke.headless_gate_not_collapsed — captured 0 ...
           RESULT: 7 checks, 2 FAILURES (also capture_has_facts RED; fail-fast, no timeout)
   GREEN (same heavy mods staged, pre-filter on)
        `./gradlew runClient -Dphantom.smoke=true`
        -> SKIPPED enhancedlootbags (required YAMCore) + compactkineticgenerators (IC2)
           staging 2 of 4; captured 13 -> 7 checks, 0 FAILURES

Primary matrix (final jar, clean IronChest+mtnexample env)
-----------------------------------------------------------
  A runtimeOnly selftest (fabric)        -> 28 checks, 0 FAILURES
  B default-client smoke (fabric)        -> 7 checks, 0 FAILURES (reg-before-freeze, tabs)
  launcher-parity FABRIC_API=1           -> 13/13 registered, 0 failures, title, GREEN
  launcher-parity FABRIC_API=0           -> 13/13 via loud defrost fallback, GREEN (degradation)

Remaining gaps (documented, out of scope this batch)
-----------------------------------------------------
* gap 2 IronChest GUI/container: opening a 1.7.10 GuiChest requires the WINDOWED (showWindow /
  world-driven) path — the headless default creates no window/GUI, so it cannot be exercised
  headless. Needs the windowed + world-driven driver (future work).
* gap 3 "second block mod": every candidate block-registering real mod fails the HEADLESS FML
  gate (Compact Kinetic Generators -> hard IC2 dep; Avaritia -> programmatic preinit throw;
  Enhanced LootBags -> hard YAMCore dep). The pre-filter now SKIPS such mods (so they don't
  collapse the boot); a second BLOCK mod that bridges needs the windowed path. The bridge remains
  generic (auto-detect + capture + bridge are mod-agnostic; IronChest proves the block path).
* gap 4 metadata variants: collapsed one-proxy-per-registry-entry (documented earlier); each
  bridged block id+registry is asserted by smoke.registry_ids_present / block_items_are_blockitems.
* gap 5 fabric interop: no second common Fabric mod available offline to stage alongside
  fabric-api; co-existence with fabric-api's own modules + creative tabs + /give (TOUCH) is the
  primary-cell evidence. Staging another Fabric mod alongside fabric-api = future work.
* gap 7 NBT/TileEntity: bridged 1.21.1 blocks are plain Blocks (no BlockEntityType, no NBT) —
  IronChest's TileEntity content (slot contents) does NOT carry over; documenting the scope:
  ItemClassId/registryId + internal slots would need a 1.21.1 BlockEntity + NBT schema = future
  work (not attempted here).
