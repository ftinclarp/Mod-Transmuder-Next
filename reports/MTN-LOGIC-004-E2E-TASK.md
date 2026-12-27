TASK: SUBTASK 4 — one end-to-end logic scenario (world-driven, headless)

FLOW (single world-driven run, ordered):
E1 place ironchest:blockironchest proxy; give ironchest:irongoldupgrade to ServerPlayer main hand;
   right-click (dispatch through bridge).
E2 assert upgrade consumed (count -1, other items unchanged; diff applied).
E3 assert proxy BE tier/invSize/meta + blockstate/model/texture + container slot count (iron 54 ->
   gold 81, meta 1); markDirty/persist; save+reload keeps gold.
E4 break; drops spawn (gold chest block item + 5 iron converted, count/damage/NBT preserved); block
   removed; BE gone; no ghost after save+reload; no leftover 1.7.10 ghost block in driven world.
E5 non-TE: place mtnexample:myblock -> break -> 1.7.10 getItemDropped spawns in 1.21.1.
E6 final save+reload: state coherent (no ghost BE/items; chunk + driven 1.7.10 coherent).

CHECKS (world-driven, compose existing effects, do not duplicate bodies):
  e2e.upgrade.consume (E2); e2e.upgrade.tier_persist (E3, incl save+reload);
  e2e.break.drops_te (E4); e2e.break.drops_non_te (E5); e2e.end.state_coherent (E6)
Total expected >= 99 (94 baseline + 5 e2e).

RED (effect-based, same check RED/GREEN):
  breakLogicSync -> e2e.upgrade.consume FAIL (exit 1)
  breakTeStateSync -> e2e.upgrade.tier_persist FAIL
  breakDrops -> e2e.break.drops_te / drops_non_te FAIL
Quote one line per flag (check FAIL + exit). If any e2e check still passes under its flag -> fix.

VERIFY: GREEN 0 FAILURES 0 SKIPPED exit 0; the three RED runs; runtimeOnly informational; parity 13/13;
no :0; own workspace; /tmp/mtn-agent <= 2 dirs; no broad kill.

SHIP: commit "test: logic e2e (world-driven)" + push; remapJar + MTN-dist jar + sha256 (equal);
TE-NOTES.md + reports/MTN-LOGIC-004-E2E-REPORT.md; do NOT start corpus/variants/tiered-GUI until accepted.

REPORT <=12 lines; STOP -> FAIL: <gap>.
