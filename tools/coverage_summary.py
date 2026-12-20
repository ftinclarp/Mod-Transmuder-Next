#!/usr/bin/env python3
"""TESTS-REAL-001 PART A — JaCoCo XML summary for the phantom 1.7.10 runtime coverage report
(reports/jacoco-phantom.xml). Adapted from the MCP repo's tools/jacoco_summary.py; additionally:
  - verifies the XML contains ONLY mtn/minecraft_layer.* + mtn/forge_layer.* packages (fails loud),
  - prints a per-top-level-package breakdown (line %) inside each layer list.

Usage: coverage_summary.py <jacoco.xml> [<jacoco.xml> ...]
"""
import sys, xml.etree.ElementTree as ET

ALLOWED_PREFIXES = ("mtn/minecraft_layer", "mtn/forge_layer")

def summarize(path):
    t = ET.parse(path).getroot()
    print("=" * 76)
    print("REPORT:", path)
    total = {}
    for c in t.findall('counter'):
        total[c.get('type')] = (int(c.get('missed')), int(c.get('covered')))
    order = ['INSTRUCTION', 'BRANCH', 'LINE', 'COMPLEXITY', 'METHOD', 'CLASS']
    print(f"{'metric':<12} {'missed':>8} {'covered':>9} {'total':>9} {'cov%':>7}")
    for k in order:
        if k in total:
            m, cv = total[k]
            tot = m + cv
            pct = 100.0 * cv / tot if tot else 0.0
            print(f"{k:<12} {m:>8} {cv:>9} {tot:>9} {pct:>6.1f}%")

    # honesty gate: only the two runtime namespaces are allowed
    bad = []
    for p in t.findall('package'):
        nm = p.get('name')
        if not nm.startswith(ALLOWED_PREFIXES):
            bad.append(nm)
    if bad:
        print("\n!! HONESTY-FAIL: XML contains non-phantom packages:", sorted(set(bad))[:10],
              "… total", len(set(bad)))
        sys.exit(2)
    print(f"\npackage set OK: only {len(t.findall('package'))} pkgs, all in "
          f"{' or '.join(ALLOWED_PREFIXES)}")

    def linepct(p):
        d = {}
        for c in p.findall('counter'):
            d[c.get('type')] = (int(c.get('missed')), int(c.get('covered')))
        line = d.get('LINE', (0, 0))
        ins = d.get('INSTRUCTION', (0, 0))
        ltot = line[0] + line[1]
        itot = ins[0] + ins[1]
        return (p.get('name'), line[0], ltot, 100.0 * line[1] / ltot if ltot else 0.0,
                100.0 * ins[1] / itot if itot else 0.0)

    pkgs = [linepct(p) for p in t.findall('package') if linepct(p)[2] > 0]

    # aggregate into readable top-level groups:
    #   mtn/minecraft_layer/net/minecraft/<topdir>  (e.g. block, item, world, ...)
    #   mtn/forge_layer/cpw/mods/<...> and mtn/forge_layer/net/minecraftforge/<...>
    def group(nm):
        parts = nm.split('/')
        if nm.startswith('mtn/forge_layer/cpw/mods'):
            return '/'.join(parts[:5])          # mtn/forge_layer/cpw/mods/<mod>[/...]
        if nm.startswith('mtn/forge_layer/net/minecraftforge'):
            return '/'.join(parts[:5])          # mtn/forge_layer/net/minecraftforge/<mod>[/...]
        if nm.startswith('mtn/minecraft_layer/net/minecraft'):
            if len(parts) >= 5:
                return '/'.join(parts[:5])      # mtn/minecraft_layer/net/minecraft/<topdir>[/...]
        return nm
    agg = {}
    for nm, mis, ltot, lc, ic in pkgs:
        g = group(nm)
        a = agg.setdefault(g, [0, 0, 0, 0, 0])   # lines missed, lines total, ins miss, ins tot
        # recompute line/ins from the package's numbers
        ins = dict((p.get('name'), p) for p in t.findall('package')).get(nm)
        dd = {}
        for c in ins.findall('counter'):
            dd[c.get('type')] = (int(c.get('missed')), int(c.get('covered')))
        li = dd.get('LINE', (0, 0))
        ii = dd.get('INSTRUCTION', (0, 0))
        a[0] += li[0]; a[1] += li[1]
        a[2] += ii[0]; a[3] += ii[1]
        a[4] += 1

    rows = sorted(agg.items(), key=lambda kv: -(kv[1][1] / (kv[1][0] + kv[1][1]) if (kv[1][0] + kv[1][1]) else 0))
    print(f"\nAGGREGATED COVERAGE BY TOP-LEVEL GROUP (sorted by line% desc)")
    print(f"{'group':<52} {'pkgs':>5} {'lines':>7} {'line%':>7} {'ins%':>7}")
    for g, (lm, lc, im, ic, npk) in rows:
        ltot, itot = lm + lc, im + ic
        print(f"{g:<52} {npk:>5} {ltot:>7} {100.0*lc/ltot if ltot else 0:>6.1f}% {100.0*ic/itot if itot else 0:>6.1f}%")

    # totals per top-level package: mtn/minecraft_layer vs mtn/forge_layer
    print("\nTOTALS PER TOP-LEVEL PACKAGE")
    print(f"{'layer':<30} {'pkg':>5} {'lines missed':>12} {'lines total':>12} {'line%':>7} {'ins%':>7}")
    for layer in ("mtn/minecraft_layer", "mtn/forge_layer"):
        lay = [p for p in t.findall('package') if p.get('name').startswith(layer)]
        lm = sum(int(c.get('missed')) for p in lay for c in p.findall('counter') if c.get('type') == 'LINE')
        lc = sum(int(c.get('covered')) for p in lay for c in p.findall('counter') if c.get('type') == 'LINE')
        im = sum(int(c.get('missed')) for p in lay for c in p.findall('counter') if c.get('type') == 'INSTRUCTION')
        ic = sum(int(c.get('covered')) for p in lay for c in p.findall('counter') if c.get('type') == 'INSTRUCTION')
        ltot, itot = lm + lc, im + ic
        print(f"{layer:<30} {len(lay):>5} {lm:>12} {ltot:>12} {100.0*lc/ltot if ltot else 0:>6.1f}% "
              f"{100.0*ic/itot if itot else 0:>6.1f}%")
    return total

if __name__ == '__main__':
    if len(sys.argv) < 2:
        print(__doc__)
        sys.exit(1)
    for f in sys.argv[1:]:
        summarize(f)
