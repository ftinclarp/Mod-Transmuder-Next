#!/usr/bin/env bash
# Glue coverage report: the host-side integration classes (example.phantom.*, mtn.core.*,
# mtn.fakeapi.*) recorded by a runClient run with glue includes.
#
# classfile wrinkle (MTN-COVERAGE-003, MIGRATION-ISSUES #11): mtn.core/ClassDumpSink executes from
# the TRANSFORMER jar copy (it is instantiated inside the loader's URLClassLoader), while the rest
# of mtn.core.* runs from the host copy. So the report classfile set is build/classes/java/main with
# mtn/core/ClassDumpSink.class overridden by the transformer jar's entry -> 0 "does not match".
#
# Prerequisites:
#   * runheaded glue runs:
#       scripts/run-headless.sh -Dphantom.runtimeOnly=true -Dphantom.selftest=true \
#         -Dphantom.coverage=true -Dphantom.coverageFile=$MTN_TMP/mtn-agent/glue.exec \
#         -Dphantom.coverageIncludes=mtn.core.*:example.phantom.*:mtn.fakeapi.*
#   * and optionally a world run with the same glue includes to broaden the host paths.
#   * MTN_GLUE_EXEC points at the exec (default $MTN_TMP/mtn-agent/glue.exec). All staging artifacts
#     (class staging dir + stage log) live under $MTN_TMP/mtn-agent (HDD, in the project tree).
set -euo pipefail
cd "$(dirname "$0")/../.."
REPO=$PWD
MTN_TMP="${MTN_TMP:-/mnt/Storage/dev/projects/java/mtn/MTN-tmp}"
mkdir -p "$MTN_TMP/mtn-agent"
TRANS="${MTN_TRANSFORMER_JAR:-$REPO/../MTN-transformer-1.7.10/build/libs/mtn-transformer-1.7.10.jar}"
EXEC="${MTN_GLUE_EXEC:-$MTN_TMP/mtn-agent/glue.exec}"

[ -f "$EXEC" ] || { echo "missing exec: $EXEC  (run with -Dphantom.coverageFile=$EXEC and glue includes)"; exit 1; }
[ -f "$TRANS" ] || { echo "missing transformer jar: $TRANS"; exit 1; }

CF="$(mktemp -d "$MTN_TMP/mtn-agent/glue-classes-XXXXXX")"
cp -r build/classes/java/main/. "$CF/"

python3 - "$TRANS" "$CF" <<'PYEOF'
import zipfile, os, sys
jar, cf = sys.argv[1], sys.argv[2]
name = 'mtn/core/ClassDumpSink.class'
dst = os.path.join(cf, name)
os.makedirs(os.path.dirname(dst), exist_ok=True)
with zipfile.ZipFile(jar) as z:
    with z.open(name) as src, open(dst, 'wb') as out:
        out.write(src.read())
print("glue: ClassDumpSink taken from", os.path.basename(jar))
PYEOF

rm -rf reports/glue-html
java -jar tools/jacoco/jacococli.jar report "$EXEC" \
    --classfiles "$CF" \
    --name "mtn-glue-host" \
    --xml reports/glue.xml \
    --csv reports/glue.csv \
    --html reports/glue-html 2>&1 | tee "$MTN_TMP/mtn-agent/jacoco-glue-stage.log"
if grep -q "does not match" "$MTN_TMP/mtn-agent/jacoco-glue-stage.log"; then
    echo "!! unexpected class mismatches:"
    grep "does not match" "$MTN_TMP/mtn-agent/jacoco-glue-stage.log"
    exit 1
fi

echo "== glue totals:"
python3 - <<'PYEOF'
import xml.etree.ElementTree as ET
from collections import defaultdict
tot = defaultdict(lambda: [0, 0])
for elem in ET.parse('reports/glue.xml').getroot().findall('counter'):
    ty = elem.get('type')
    if ty in ('LINE', 'METHOD', 'BRANCH', 'CLASS', 'INSTRUCTION'):
        m, c = int(elem.get('missed')), int(elem.get('covered'))
        tot[ty][0] += m; tot[ty][1] += c
for k in ['LINE', 'METHOD', 'BRANCH', 'CLASS']:
    m, c = tot[k]
    print(f'  {k}: {100.0*c/(c+m):.1f}% ({c}/{c+m})')
PYEOF
echo "OK: reports/glue.{xml,csv,html}"
