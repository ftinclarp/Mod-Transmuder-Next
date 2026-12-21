# IMPL_PROGRESS — MTN implementation status

## Architecture (4-jar, migrated)
- Mod-Transmuder-Next — Fabric 1.21.1 host + version-agnostic core (`mtn.core.*`) in one jar.
- MTN-layer-1.7.10 — relocated vanilla 1.7.10 + Forge/FML + launchwrapper payload (assembled from
  vendored inputs → `build/intermediates`).
- MTN-transformer-1.7.10 — ASM transforms + loader (bundled ASM 5.0.3).
- MTN-fake-api-1.7.10 — compat-shim stub.

## Runtime/test status (2026-12-21)
- Headless selftest 23/23 PASS; world-driven scenario PASS (entities, 12 commands,
  deterministic spawn-path assertions, tile-entity + NBT round-trip, GuiChest open, and the
  container/GUI family GuiFurnace/GuiDispenser/GuiIngameMenu); clean stop/save; no stray processes.
- Layer coverage LINE 30.1% / METHOD 34.4% / BRANCH 17.9% / CLASS 72.1%
  (previous session 29.1/33.7/17.2/70.7); glue LINE 63.5% / METHOD 64.8% / BRANCH 35.0% / CLASS 41.2%
  (previous session 61.7/62.3/34.7/41.2).
- Harness issues fixed: Xvfb pid cleanup in `run-headless.sh` (stale `:99` cleared, pid killed
  TERM→KILL on exit), isolated auto gamedir per world run, `tools/jacoco/glue_report.sh`
  (ClassDumpSink taken from the transformer jar).
- Spawn-path verified deterministically (`spawn.nat: PASS`); natural tick-spawning is deferred
  (no real player joins, `playerEntities=0` — see MIGRATION-ISSUES #12).
- Deferred / known gaps (see MIGRATION-ISSUES.md): client render-loop / GUI frame rendering under
  Xvfb, natural mob population (vs explicit spawns), OpenAL context teardown warning.

## Recent work
- MTN-LAYER-PACK-001/002: self-contained layer jar, staged `vendored/` inputs, no loose runtime jars.
- MTN-COVERAGE-003: tile-entity + NBT round-trip coverage scenario.
- MTN-COVERAGE-004: harness stabilization + deterministic spawn-path assertions + coverage refresh
  (this session).
- MTN-COVERAGE-005: headless GuiChest open + 1.7.10 framebuffer screenshot + BREAK-proof.
- MTN-COVERAGE-006: container/GUI family (GuiFurnace/GuiDispenser/GuiIngameMenu) on the same
  stubbed-player client-thread path + BREAK-proof on GuiFurnace.
