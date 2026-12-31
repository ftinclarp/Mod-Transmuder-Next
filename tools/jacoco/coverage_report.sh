#!/usr/bin/env bash
# TESTS-REAL-001 PART A (honest v2) — build the JaCoCo XML/CSV/HTML reports for the phantom 1.7.10
# runtime from the ACTUAL transformed bytes the phantom loader passed to defineClass.
#
# The phantom loader (tools/phantom-launch/.../PhantomLaunchLoader.java) transforms classes at
# defineClass (nopSystemExit / hideMapRaised / mods-jar relocation+remap / VerbATIM ObjectHolderRef
# override). Reconstructing those transforms off-line is fragile (CRC "does not match"). Instead the
# loader itself dumps the exact byte[] it is about to define (-Dphantom.classDump) for the
# mtn.minecraft_layer.* + mtn.forge_layer.* namespaces; because those are precisely the bytes the
# JaCoCo agent instruments during defineClass, CRCs always match (0 "does not match").
#
# Prerequisite: a coverage runClient that sets BOTH -Dphantom.coverage=true and
# -Dphantom.classDump=$PWD/reports/jacoco-dump -> reports/jacoco-phantom.exec + reports/jacoco-dump/.
# Reproducible exact command lives in reports/COVERAGE.md.
set -euo pipefail
cd "$(dirname "$0")/../.."
REPO=$PWD
MTN_TMP="${MTN_TMP:-/mnt/Storage/dev/projects/java/mtn/MTN-tmp}"
mkdir -p "$MTN_TMP/mtn-agent"
DUMP="$REPO/reports/jacoco-dump"

[ -f reports/jacoco-phantom.exec ] || { echo "missing reports/jacoco-phantom.exec — run the coverage client first (see reports/COVERAGE.md)"; exit 1; }
if [ ! -d "$DUMP" ]; then
    echo "missing $DUMP — the loader did not dump classes; run with -Dphantom.classDump=$DUMP"; exit 1
fi
NC=$(find "$DUMP" -name '*.class' | wc -l)
echo "== 1/2 jacococli report against the loader-dumped classfiles ($NC classes)"

rm -rf reports/jacoco-phantom-html
java -jar tools/jacoco/jacococli.jar report reports/jacoco-phantom.exec \
    --classfiles "$DUMP" \
    --name "phantom-1.7.10-in-1.21.1-runClient" \
    --xml reports/jacoco-phantom.xml \
    --csv reports/jacoco-phantom.csv \
    --html reports/jacoco-phantom-html 2>&1 | tee "$MTN_TMP/mtn-agent/jacoco-report-stage.log"
if grep -q "does not match" "$MTN_TMP/mtn-agent/jacoco-report-stage.log"; then
    echo "!! unexpected mismatches:"
    grep "does not match" "$MTN_TMP/mtn-agent/jacoco-report-stage.log"
    exit 1
fi

echo "== 2/2 summary + package totals"
python3 tools/coverage_summary.py reports/jacoco-phantom.xml

echo "OK: reports/jacoco-phantom.{xml,csv,html} (classfiles = loader dump at $DUMP)"
