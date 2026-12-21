# IMPL_PROGRESS — MTN implementation status

## Architecture (4-jar, migrated)
- Mod-Transmuder-Next — Fabric 1.21.1 host + version-agnostic core (`mtn.core.*`) in one jar.
- MTN-layer-1.7.10 — relocated vanilla 1.7.10 + Forge/FML + launchwrapper payload (assembled from
  vendored inputs → `build/intermediates`).
- MTN-transformer-1.7.10 — ASM transforms + loader (bundled ASM 5.0.3).
- MTN-fake-api-1.7.10 — compat-shim stub.

## Runtime/test status (2026-12-21)
- Headless selftest 23/23 PASS; world-driven scenario PASS (entities, 12 commands,
  tile-entity + NBT round-trip); clean stop/save; no stray processes.
- Layer coverage LINE 24.0% / METHOD 29.1% / BRANCH 13.1% / CLASS 68.9%;
  glue LINE 58.1% / METHOD 59.6% / BRANCH 32.1% / CLASS 41.2%.
- Deferred / known gaps (see MIGRATION-ISSUES.md): client render-loop / GUI frame rendering under
  Xvfb, natural mob population (vs explicit spawns), OpenAL context teardown warning, and the
  Xvfb process left behind by `run-headless.sh` (kill by pid after each run).

## Recent work
- MTN-LAYER-PACK-001/002: self-contained layer jar, staged `vendored/` inputs, no loose runtime jars.
- MTN-COVERAGE-003: tile-entity + NBT round-trip coverage scenario (this session).
