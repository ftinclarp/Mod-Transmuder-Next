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
runtime copy; the rest of `mtn.core.*` runs from the host copy).

## Numbers (this session, 2026-12-21)

| set | LINE | METHOD | BRANCH | CLASS |
|---|---|---|---|---|
| layer baseline (selftest + world-1) | 23.9% | 28.9% | 13.0% | 68.9% |
| layer after + tile-ent/NBT scenario | **24.0%** | **29.1%** | **13.1%** | 68.9% |
| glue (selftest + world) | 58.1% | 59.6% | 32.1% | 41.2% |

## Targeted-area increase (this session)

The tile-entity + NBT round-trip scenario (see COVERAGE-EXPAND.md) is the only scenario that ever
places a chest TileEntity; per-class in the merged report:

| class area | covered lines | coverage |
|---|---|---|
| TileEntityChest | 35/123 | 22.2% (≈0% before — no prior scenario created a chest TE) |
| NBTTagCompound | 32/103 | 23.7% |
| NBTTagList | 14/71 | 16.5% |
| ItemStack | 71/223 | 24.1% |
