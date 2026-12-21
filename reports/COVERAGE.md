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
| layer, now | **28.6%** | **33.9%** | **16.9%** | **71.0%** |
| glue, baseline (c35d807) | 58.1% | 59.6% | 32.1% | 41.2% |
| glue, now | **59.2%** | **60.4%** | **32.9%** | **41.2%** |

Layer totals now: 20,266/70,975 lines, 1,200/1,689 classes (115 packages); merged exec = selftest
run + two isolated-gamedir world runs; 0 "does not match" on both reports. The line/class totals
grew versus the baseline because the fresh isolated-gamedir world run loaded many more classes
than the earlier reuse-gamedir runs. Glue totals: 739/1,248 lines, 7/17 classes, 0 "does not
match". (JaCoCo class-level XML sums differ slightly from root counters because of nested and
anonymous classes; the root counters above are authoritative. The XML-root vs CSV line-total
difference is a known aggregation artifact, noted in MIGRATION-ISSUES #12.)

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
