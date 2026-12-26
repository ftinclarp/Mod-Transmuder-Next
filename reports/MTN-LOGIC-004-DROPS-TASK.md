TASK: SUBTASK 3 — 1.7.10 block break drops -> 1.21.1 world (MTN-LOGIC-004-DROPS)

BASIC RULES:
B1. All automated runs use scripts/run-headless.sh (Xvfb). NEVER DISPLAY=:0, never plain
    ./gradlew runClient for tests. No window on user's desktop.
B2. Own workspace per run: /tmp/mtn-agent/<runid>/ (gameDir/mods/config). Never write into or
    use ~/minecraft/instances/*. Do not read from user instances.
B3. Never broad-kill: no pkill -f java|gradle|minecraft|KnotClient|NewLaunch, no killall.
    Start own run with setsid, record PGID, kill only that PGID. Kill own GradleDaemon
    (./gradlew --stop) before/after heavy runs; prefer --no-daemon.
B4. Keep it light: no guard/abort logic, no "user game running" checks. Stay isolated (B1-B3).
    If busy, ./gradlew --stop and retry once.
B5. Structure is law (no 1.7.10 declaration edits, runtime ASM only); NO IronChest hardcode in
    production code (registry IDs/captured facts/reflection; test fixture names in tests are fine);
    fabric-api REQUIRED (primary cell); stand MTN-1.7.10-mcp read-only; no <<EOF in fish; batch
    commands; full logs to /tmp/mtn-runlogs/ or reports/, chat gets only tail/counters.

NOTE: the earlier heavy preflight guard (exit 42 "user game running", RAM/VRAM abort) is NOT
wanted — simplify scripts: keep only Xvfb + own workspace + setsid/PGID; drop process-detection
/RAM-gate logic.

STATE: world-driven acceptance GREEN 89/89; runtimeOnly informational (77/0/10 NOT green);
launcher-parity 13/13 GREEN; TE bridge MVP done; SUBTASK 3 NOT started.

GOAL: breaking a 1.21.1 proxy block drops the same items the 1.7.10 world would drop, and proxy
TE state is cleared (no ghost inventory).
Approach A (faithful): in driven 1.7.10 world, destroy matching 1.7.10 block via real break path
(Block.breakBlock + getDrops + TE dropContents; metadata from proxy BE tier/meta), harvest dropped
EntityItems, convert each 1.7.10 ItemStack -> 1.21.1 via existing converter, spawn at broken
position.  B (fallback): call 1.7.10 Block.getItemDropped/getDrops + flush proxy BE inventory.
Both: preserve count/damage/NBT; clear proxy BE on break; persist; generic (no hardcode); reconcile
with 1.21.1 default drops (no dupes); unresolvable 1.7.10 block -> warn not crash (note in NOTES);
no ghost block in driven 1.7.10 world; no 1.7.10 structure edits.

TESTS (world-driven selftest; RED first):
1) 1.7.10 ironchest:blockironchest TE-bridged: place, fill 5 iron, break; 5 iron in 1.21.1 + observed
   1.7.10 block drop list; block removed; proxy BE gone; no ghost after save+reload.
2) mtnexample:myblock (non-TE): break; its getItemDropped appears in 1.21.1.
3) RED proof: -Dphantom.breakDrops=true -> effect check FAIL (exit 1); without -> PASS (exit 0).
   Quote check names + FAIL/PASS lines + log paths + commands. No "disabled PASS" tautology.
4) world-driven selftest GREEN (>=89, 0 FAILURES, 0 SKIPPED); runtimeOnly informational; parity 13/13.

SHIP: commit "logic: drops (effect RED proof)"; fast-forward push; rebuild remapJar; update
MTN-dist/mods jar; report sha256 (all copies equal); update reports/TE-NOTES.md +
reports/MTN-LOGIC-004-DROPS-REPORT.md; do NOT start SUBTASK 4.

STOP: RED effect missing, SKIP counted as PASS, hardcoded production names, structure edit, window
on :0, user instance touched, broad pkill -> FAIL: <gap>, stop. Too big -> commit verified part,
write NEXT in TE-NOTES.md, stop.

REPORT (<=10 lines): STEP: DROPS | DONE | FAIL: <gap>; changed; path A|B (why); effect check RED/
GREEN lines+logs; drops ironchest->...; myblock->...; ghost BE cleared; selftest N/N; parity 13/13;
commit sha; dist sha256; tree clean.
