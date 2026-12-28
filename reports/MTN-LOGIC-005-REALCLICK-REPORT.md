# MTN-LOGIC-005 — REAL right-click -> dispatchOnUse (REALCLICK)

## Goal
Wire the REAL 1.21.1 right-click (`ServerPlayerInteractionManager.useItemOn`) into
`dispatchOnUse` so using `ironchest:irongoldupgrade` on `ironchest:blockironchest` in a live
game upgrades chest tier 54/iron -> 81/gold, instead of silently opening the container.

## Diagnosis
- `MtnProxyBlock.onUse` had the dispatch gated behind `worldDriven || runtimeOnly`, so only the
  e2e/touch harness reached it; a real game (no flags) only opened the container (zero
  `phantom.logic/dispatchOnUse/consumed-delta/tier-change` lines).
- `dispatchOnUse` itself was never wired to item use.
- World-ready regression found mid-flight: `IntegratedServerLoader.start()` is the LOAD path; on a
  fresh session with no `level.dat`, `readLevelProperties()` throws -> `RecoverWorldScreen`, no
  integrated-server thread (jstack: render thread idle in `glfwWaitEventsTimeout`, only the 1.7.10
  phantom `Server thread` present). Fixed by switching the selftest to `createAndStart()` (create
  path) + a per-run 1.21.1 gameDir via `runClient --gameDir=<workspace>/game` + a per-run 1.7.10
  gamedir (`<gamedir>/runtime-mtn`) from `MtnPayload` honoring `-Dphantom.gamedir`.
- `applyTEStateToProxy` was a logging stub; it now writes the proxy BE via
  `MtnProxyBlockEntity.applyShadowState(tier, invSize)` so tier/invSize/persist land on the real path.
- `gui1211` client-render flake: a join race newly exposed by the fresh per-run world (screen opened
  before the client fully joined). Test-only fix: wait for client in-game (player + network ready)
  before opening, re-open once in the initial window, and do server open+quickMove atomically.
- RED hook `phantom.breakRealClick` was missing from build.gradle's `-D` forwarding whitelist so the
  client never saw it; added to the list.

## Fix (generic, no mod hardcode beyond test fixtures; no 1.7.10 edits)
1. `MtnLogicBridge`: `realClickEnabled` (+ `dispatchRealClick`, break-proof under
   `-Dphantom.breakRealClick`), real `applyTEStateToProxy` (writes the 1.21.1 proxy BE).
2. `MtnProxyBlock.onUse`: ungated dispatchRealClick; `itemHandled` -> SUCCESS (container NOT opened);
   else `openContainer`.
3. `MtnNamedItem` / `MtnNamedBlockItem.useOnBlock`: dispatchRealClick when targeting a proxy block
   in the main hand; handled -> SUCCESS.
4. `MtnTeChecks.realClick` (te.11): `e2e2.real_click.upgrade` + `e2e2.real_click.chest_opens`
   driving the REAL `interactBlock` path; tier/persist asserted via a real `saveAll` + on-disk
   `MtnChestTier=gold` / `MtnInvSize=81`.
5. `PhantomSelftest`: world created via `createAndStart` (not `start`); 300s world-ready window;
   per-run `runDirectory` verified in logs.
6. `build.gradle`: forward `breakRealClick`; `runClient --gameDir` per-run.
7. `scripts/run-headless.sh`: reset shared `run/saves` (stale session.lock) per run; per-run
   1.7.10 runtime never touches the manual `run/mtn-runtime`.

## Proof
- GREEN (world-driven): `RESULT 101 checks, 0 FAILURES, 0 SKIPPED` (exit 0); `e2e2.real_click.upgrade`
  + `e2e2.real_click.chest_opens` PASS (te.realclick: `upgrade consumed=true tier gold/81 meta=1
  containerNotOpened=true onDisk(gold,81)=true`; `chest_opens opened=true rows=6`).
- RED: `-Dphantom.breakRealClick=true` -> `[FAIL] e2e2.real_click.upgrade`, `101 checks,
  1 FAILURES`, exit 1 (dispatchRealClick returns false -> container opens, upgrade not consumed).
- parity 13/13 unchanged.
- Dist jar sha256: see commit (build==run/mods==MTN-dist/mods).

## Follow-up: manual-gameplay shadow world (2026-12-28)
- Manual (non-world-driven) gameplay right-click was a no-op: the runtimeOnly Minecraft stub used
  `Unsafe.class.getDeclaredField("THE_UNSAFE")` (wrong name) -> `failed to create Minecraft stub:
  THE_UNSAFE` -> no shadow world -> `dispatchOnUse SKIPPED`. World-driven e2e passed only because
  the driven run already had a real 1.7.10 world.
- Fixed `MtnLogicBridge.buildMinecraftStub`: holder-field fallback `theUnsafe/THE_UNSAFE/theUnsafe0/f`;
  the stub now injects a real `java.net.Proxy.NO_PROXY` (private-final `proxy`), a Session
  (IntegratedServer ctor -> `mc.getSession().getUsername()`), and a GameSettings (`loadAllWorlds`
  reads `mc.gameSettings.difficulty`). `loadAllWorlds` is `protected` (getDeclaredMethod); the layer
  `MinecraftServer` has no `getWorldServer(int)` — poll `worldServers[0]` / `worldServerForDimension`.
  One stub per JVM (dedupe latch); `forceShadowStub` reuses an existing shadow.
- New `dev.shadow_unsafe_stub` check (non-driven only): boot without `-Dphantom.world`, create the
  Unsafe-stub shadow, one dispatchOnUse, assert upgrade consumed + tier iron 54 -> gold 81 / meta 1.
  GREEN: `stub consumed=true tiergold/81 meta=1?true` PASS (76 checks, 0 FAILURES, 21 skips).
  RED: `-Dphantom.breakShadowWorld=true` -> `[FAIL] dev.shadow_unsafe_stub`, exit 1 (stub disabled,
  BREAK-PROOF). `breakShadowWorld` added to build.gradle forwarding whitelist.
- World-driven suite unchanged: 101 checks, 0 FAILURES, 0 SKIPPED, exit 0.
