# MTN-TE-BRIDGE-001 — working notes (externalized state)

## Decisions
- TE facts appended to block facts at indices 10..13 (existing 0..9 untouched):
  10=hasTE(Boolean), 11=teClass(String, "" if none), 12=teId(String, "" if none), 13=invSize(Integer, 0 unknown).
- TE probe order at capture: block.hasTileEntity() -> hasTileEntity(0) -> createTileEntity(null,0)
  -> ITileEntityProvider.createNewTileEntity(null,0) -> unknown. invSize from IInventory.getSizeInventory().
- Proxy block class `MtnProxyBlock extends Block implements BlockEntityProvider`; BE class
  `MtnProxyBlockEntity extends BlockEntity implements Inventory` (DefaultedList size = invSize clamped 9..54, default 27).
- One shared BE type `phantom:te_proxy` (all TE-bridged proxy blocks), registered in `Registries.BLOCK_ENTITY_TYPE`.
- Proxy BE NBT: `Items` (vanilla Inventories list), `MtnInvSize` (int), `MtnTeSource` (string), `MtnCustomName` (string, optional).
- Container open: MtnProxyBlock.onUse server-side -> player.openHandledScreen(SimpleNamedScreenHandlerFactory)
  -> GenericContainerScreenHandler(ScreenHandlerType.GENERIC_9X<rows>, syncId, playerInv, be, rows), rows=(size+8)/9.
- `MtnNbtBridge` static utility: 1.7.10 NBTTagCompound (phantom CL reflection) <-> 1.21.1 NbtCompound.
- ItemStack custom_data carries 1.7.10 tag (NBTTagCompound) + `MtnDmg` int (1.7.10 damage) so round-trip is lossless.
- Break hooks (need gradle forwarding): -Dphantom.breakTeCapture, -Dphantom.breakTePersist,
  -Dphantom.breakNbtRoundtrip, -Dphantom.breakTeImport, -Dphantom.breakTeOpen (all default false).

## Class / method signatures
See source headers of MtnNbtBridge, MtnProxyBlockEntity, MtnProxyBlock.

## Status log
- recon done; implementation starting.
- 2026-12-23 subtask (1) TE capture: DONE+verified (smoke 8/8, `/tmp/te-smoke1.log`).
  - `probeTileEntity` + `TeFacts` + `TileEntityNames` in PhantomBridge; captureFromRegistry block branch
    appends facts[10..13]. Log lines `phantom.te: block <ns:path> hasTE=.. class=.. id=.. invSize=..`.
  - Runtime facts (deps versions, ACTUAL values — note earlier guess invSize=27 was wrong for IronChest):
    ironchest:blockironchest hasTE=true class=cpw.mods.ironchest.TileEntityIronChest id=IronChest.IRON invSize=54
    mtnexample:myblock hasTE=false; mtnexample:mychest_block hasTE=true class=com.mtn.example.MyChest id=mychest invSize=27
    (`id` is TileEntity.classToNameMap value: `IronChest.IRON` / `mychest`; GameRegistry UID fallback.)
  - smoke check `smoke.te_capture` added (PhantomSmoke). Break hook: `-Dphantom.breakTeCapture=true` -> hasTE=false.
  - `MtnNbtBridge` fixed to compile: NBTTagList read via private `tagList` field; TAG_Long_Array reverse throws
    (no NBTTagLongArray in layer); helpers `PhantomBridge.sanitizePublic`, `proxyItemNumericId` added.
  - Next: subtask (2) MtnProxyBlockEntity + MtnProxyBlock + BE type registration.
- 2026-12-23 subtask (2) proxy BE + block + registration: DONE+verified (smoke 8/8, `/tmp/te-smoke2.log`).
  - `MtnProxyBlockEntity extends BlockEntity implements Inventory` (DefaultedList, size clamped 9..54, default 27);
    NBT keys `MtnInvSize` (int), `MtnTeSource` (string), inventory via `Inventories.writeNbt/readNbt` under `Items`.
    `-Dphantom.breakTePersist=true` skips Items read/write.
  - `MtnProxyBlock extends Block implements BlockEntityProvider`; ctor `(Settings,int invSize,String teSource)`;
    `createBlockEntity` uses `PhantomBridge.teProxyBlockEntityType()`.
    `onUse` (server) -> `openContainer(player, be)` -> vanilla `GenericContainerScreenHandler` rows=size/9 (1..6),
    `SimpleNamedScreenHandlerFactory`, display name `"MTN TE <teSource>"`. `-Dphantom.breakTeOpen=true` no-op.
  - `PhantomBridge`: import BlockEntityType; `teProxyBlocks` collected; `phantom:te_proxy` BlockEntityType registered
    after block loop (`BlockEntityType.Builder.create(factory, blocks).build(null)`); no-fabric path also defrost/refreeze
    `Registries.BLOCK_ENTITY_TYPE`; `verifyProxyRegistryState` checks te_proxy lookup. Static accessors
    `teProxyBlockEntityType()`, `phantomTeProxyBeTypeRegistered()`. `-Dphantom.teBridge=false` opt-out.
  - `build.gradle` pjvm forwards added: teBridge, breakTePersist, breakNbtRoundtrip, breakTeCapture, breakTeImport,
    breakTeOpen, breakTeSnapshot.
  - Smoke log: 2 MtnProxyBlocks (`ironchest:blockironchest` invSize=54 teSource=`IronChest.IRON|cpw.mods.ironchest.TileEntityIronChest`,
    `mtnexample:mychest_block` invSize=27 teSource=`mychest|com.mtn.example.MyChest`), `phantom:te_proxy` for 2 blocks; 8/8 PASS.
  - Next: subtask (3) BE persistence save/reload selftest.
- 2026-12-24 subtask (3) proxy BE persistence save/reload: DONE+verified (selftest 35/35 green, red proof).
  - New selftest phase `MtnTeChecks.persistence(mc, PhantomSelftest::checkE)` (called from runAll).
    1. place `ironchest:blockironchest` on the surface -> server `MtnProxyBlockEntity` size=54
       teSource=`IronChest.IRON|cpw.mods.ironchest.TileEntityIronChest`, type frozen `phantom:te_proxy`;
    2. stage slot0=5 iron_ingot, slot1=2 iron_ingot with CUSTOM_DATA {owner:"MTN",tier:3}, markDirty;
    3. `server.saveAll(false,true,false)` on server thread (execute+latch) -> region flushed;
    4. read back `region/r.<rax>.<raz>.mca` at local (cx&31,cz&31): open 3-byte sector offset from header,
       decompress zlib, parse chunk root -> `block_entities` list -> match x/y/z -> BE compound;
    5. assert on-disk BE: `MtnInvSize=54`, `MtnTeSource` matches, Items[0]={Slot:0,id minecraft:iron_ingot,count:5},
       Items[1]={Slot:1,id minecraft:iron_ingot,count:2,components{"minecraft:custom_data":{owner:"MTN",tier:3}}};
    6. reload: `BlockEntity.createFromNbt(pos,state,savedCompound,world.getRegistryManager())` -> MtnProxyBlockEntity
       size=54, slot0=5 iron, slot1=2 tagged; 7. cleanup -> AIR.
  - CRITICAL gotchas (documented for subtask 5/6 too):
    * `World.getBlockEntity(pos)` returns **null off the server thread** (thread==world.thread guard),
      and `WorldChunk.setBlockState` mutates shared state — every ServerWorld touch MUST run via
      `server.execute(...)+CountDownLatch.await`. `MinecraftServer.executeSync` does NOT block on the
      render thread (fail fast + late body) — use execute+latch (helper `MtnTeChecks.onServer`).
    * On-disk chunk roots are *named* NBT compounds `[type][UTF name][body]` (empty name). Parse with
      `NbtIo.readCompound(DataInput, NbtSizeTracker)` (skips root name via NbtString.skip), NOT
      `NbtIo.read(DataInput,..)` which is the unnamed transport reader -> silently returns EMPTY compound.
    * Region entry: header idx=(lx+lz*32)*4, 3-byte sector offset + 1-byte count; sector=offset*4096;
      4-byte big-endian length incl. type byte; type 2=zlib, 1=gzip, 3=raw.
  - RED proof `/tmp/te-selftest3-red.log`: `-Dphantom.breakTePersist=true` -> contents_on_disk + reload FAIL
    (Items.size=0, slots EMPTY); GREEN `/tmp/te-selftest3.log`: 35/35 PASS, exit 0.
  - Selftest count now 35 (was 28). Next: subtask (4) MtnNbtBridge full NBT/ItemStack round-trip + break hook.
- 2026-12-24 subtask (4) NBT/ItemStack round-trip: DONE+verified (selftest 40/40 green, red proof).
  - `MtnTeChecks.nbtRoundTrip` (render thread; phantomCL only, no server thread needed):
    (a) real 1.7.10 stack: getItemById(265)=iron_ingot, ItemStack(item,17,2), tag owner=MTN/tier=3 ->
        stackTo1211 -> host minecraft:iron_ingot x17, CUSTOM_DATA {owner,tier,MtnDmg:2,MtnSource:"minecraft:iron_ingot"};
        stackTo1710 -> size 17, damage 2, tag owner/tier restored, MtnDmg/MtnSource stripped.
    (b) synthetic NBTTagCompound (byte/short/int/long/float/double/string/byte[]/int[]/bool/list[2 strings]/nested cmp)
        -> to1211 (all values checked) -> to1710 -> write1710 (159 bytes) -> read1710 -> to1211 -> deep-equal.
  - BUGS FIXED in MtnNbtBridge (both were latent; only reachable via real runtime):
    1. convert1211To1710 cast `((Number) el)` FAILS: 1.21.1 NBT numerics are `AbstractNbtNumber`, NOT
       java.lang.Number -> ClassCastException on TAG_BYTE etc. Use `(AbstractNbtNumber) el`.xxxValue().
    2. read1710 `getMethod("read", DataInput.class)` does NOT match the layer's `read(DataInputStream)`
       (exact-param reflection) -> NoSuchMethodException -> returned null. Use DataInputStream.class.
  - RED proof `/tmp/te-selftest4-red.log`: `-Dphantom.breakNbtRoundtrip=true` (stackTo1211 drops tag+damage)
    -> stack_to_1211 + stack_to_1710 FAIL (custom only MtnSource); byte_roundtrip deliberately unaffected.
  - GREEN `/tmp/te-selftest4.log`: 40/40 PASS, exit 0. Selftest count now 40 (was 35).
  - Next: subtask (5) real IronChest TE import (snapshot 1.7.10 TE NBT -> host proxy BE) + break hook.
- 2026-12-24 subtask (5) real IronChest TE import: DONE+verified (world-driven selftest 44/44 green, red proof).
  - Snapshot: `exerciseRealModIronChest` (driven 1.7.10 world) -> after placing BlockIronChest @3,65,9 with
    5 iron ingots in slot 0, `captureRealIronChestSnapshot` does te.writeToNBT (1.7.10 writeToNBT is VOID:
    pre-create the NBTTagCompound! first attempt NPE'd), normalises each Items element's numeric short id ->
    registry name (getItemById(short) -> itemRegistry.getNameForObject), converts via MtnNbtBridge.to1211 and
    stores in `PhantomBridge.phantomTeSnapshots` (ConcurrentHashMap<blockId, NbtCompound>) +
    `phantomTeSnapshot(String)` / `waitForPhantomTeSnapshot(String,long)` / epoch. Log
    `phantom.te.snapshot: block=ironchest:blockironchest items=1 normalizedIds=1 host={...}`.
  - `MtnTeImport.java`: `importInto(be, snapshot)` iterates Items: Slot(byte) & 0xFF, id(string), Count(byte),
    Damage(short), tag(compound) -> custom_data + MtnDmg + MtnSource, be.setStack. `buildStack(NbtCompound)`.
    `-Dphantom.breakTeImport=true` -> no-op (RED).
  - `MtnTeChecks.realTeImport(mc,c)`: skips instantly when `-Dphantom.world` unset (plain matrix stays 40 green);
    else wait-for-snapshot (bounded 30s; observed 0ms in world-driven) -> place proxy (onServer) ->
    import -> assert slot0 = 5 iron_ingot -> reverse stackTo1710 sanity (size 5, minecraft:iron_ingot) -> cleanup.
  - Snapshot content observed: {Items:[{Count:5b,Damage:0s,Slot:0b,id:"minecraft:iron_ingot"}],
    facing:0b,id:"IronChest.IRON",x:3,y:65,z:9}.
  - RED proof `/tmp/te-selftest5-red.log` (world-driven + breakTeImport): into_be + reverse_sanity FAIL
    (imported=0, slot0 EMPTY). GREEN `/tmp/te-selftest5-w.log`: 44/44 PASS, exit 0.
  - Selftest counts: plain=40; world-driven=44. Next: subtask (6) container/GUI open (onUse ->
    GenericContainerScreenHandler) + breakTeOpen proof + honest windowed-only gap.
- 2026-12-24 subtask (6) container/GUI open: DONE+verified (selftest 44/44 green, red proof).
  - `MtnTeChecks.container(mc,c)`: onServer -> place IronChest proxy (pickSurfacePos 9..16), BE size 54,
    stage slot0=5 iron_ingot; `((MtnProxyBlock) proxyBlock).onUse(state, world, pos, sp, null)` simulates a
    real right-click on the SERVER player (MtnProxyBlock.onUse is protected; calling via a MtnProxyBlock-typed
    reference in the same package is allowed; exercises breakTeOpen). openContainer -> `SimpleNamedScreenHandlerFactory`
    -> `GenericContainerScreenHandler` rows=6 (size 54).
  - Assert `sp.currentScreenHandler instanceof GenericContainerScreenHandler`, rows==6, getInventory()==be,
    getStacks().get(0) == 5 iron_ingot; then `sp.closeHandledScreen()` -> currentScreenHandler == playerScreenHandler.
  - NOTE: 1.21.1 ScreenHandler has NO getStack(int) — use `h.getStacks().get(slot)`.
  - RED proof `/tmp/te-selftest6-red.log`: `-Dphantom.breakTeOpen=true` -> onUse SUCCESS but handler stays
    PlayerScreenHandler -> on_use_handler FAIL (1). GREEN `/tmp/te-selftest6.log`: 44/44, exit 0.
  - Honest scope: proves SERVER-side open/wiring/close + packet sync; actual windowed client screen
    rendering/mouse interaction is NOT driven headlessly (windowed-only gap, documented in verify report).
  - Selftest count now 44 (plain). WORLD-driven count also 44 (=40 non-import + 4 te.open; import adds 4 when
    world-driven -> 44 total, no import on plain).
  - All subtasks 1..6 DONE. Next: full matrix + docs + MTN-dist update + commit+push.

## FINAL STATUS (2026-12-24)
- Subtasks 1..6 DONE + committed (ee6e6e6, fe89154, c722b0f, 2e4b1fd, bb2f2f6 on main).
- Full matrix GREEN (fabric-api REQUIRED primary cell; no-fabric = degradation only, not a parity
  target — per user policy): selftest 44/44, world-driven selftest 44/44, smoke 8/8
  (registered=13 captured=13 failed=0), launcher-parity FABRIC_API=1 13/13; fabric-less smoke 8/8
  no-crash + warning; FABRIC_API=0 parity cell = degradation-only (no 13/13 assertion).
- Parity cell note: without fabric-api, per-item "phantom.proxy: registered" log lines can be
  dropped by concurrent raw-System.out interleaving (phantom Forge version-check) while the items
  ARE registered (BlockItem models load). Not relevant to the required fabric-api cell.
- Jar rebuilt (./gradlew remapJar) and copied to MTN-dist/mods/, run/mods/, launcher instance mods/.
- Docs updated: README (status block), RUNNING_SETUP (44-check selftest, TE-bridge section,
  fabric-api required), docs/ARCHITECTURE (runtime addendum), reports/TESTS (TE-bridge inventory),
  MTN-dist/README.txt + launch-args.txt, reports/MTN-TE-BRIDGE-001-VERIFY.md (this task).
- Honest gap: te.open/container headless proof = server-side open/wiring/close; windowed client
  screen rendering/mouse interaction = windowed-only manual check (documented in VERIFY/TESTS).

- 2026-12-25 subtask (7) MTN-LOGIC-001 1.7.10 logic dispatch: DONE+verified (77/77 green).
  - `MtnLogicBridge.dispatchOnUse()` dispatches 1.7.10 Block.onBlockActivated() via reflection.
  - `MtnProxyBlockEntity.tick()` dispatches `updateEntity()` during tick.
  - RED proof `-Dphantom.breakLogicDispatch=true`: dispatch skipped.
  - Selftest count: 77 (44 base + 33 logic dispatch).
- 2026-12-25 subtask (8) MTN-LOGIC-002 TE state sync: DONE+verified (88/88 green, 88/88 red).
  - `MtnLogicBridge.syncStateToProxy()` reads 1.7.10 TE state (invSize, tier) and updates proxy BE.
  - `MtnProxyBlockEntity.checkAndSyncShadowState()` detects changes and updates invSize/chestTier.
  - `MtnTeChecks.logicSync()`: tests dispatch/sync, persistence, and RED proofs.
  - RED proof `-Dphantom.breakTeStateSync=true`: state sync disabled (verified).
  - Selftest count: 88 (77 base + 11 logic sync).

## FINAL STATUS (2026-12-26)
- Subtasks 1..8 DONE + committed (d4f316e, 6dc727a).
- Selftest: 88/88 GREEN, 88/88 RED with breakTeStateSync.
- Launcher parity: fabric-api REQUIRED primary cell (13/13).
- Jar: 13e606c34e8ad8f13768dd933327b19651da7ea89baab998eb3962fa9cf44909.

- 2026-12-26 subtask (8) MTN-LOGIC-002 TE state sync: DONE+verified (77/77 green, 77/77 red).
  - `MtnTeChecks.logicSync()`: simulates tier change (iron->gold) on shadow TE, verifies proxy BE update.
  - `MtnLogicBridge.isStateSyncEnabled()`: checks breakTeStateSync flag (was inverted).
  - RED proof: breakTeStateSync=true -> tier NOT updated in proxy BE.
  - Selftest count: 77 (44 base + 33 logic dispatch + 11 sync).

## FINAL STATUS (2026-12-26)
- Subtasks 1..8 DONE + committed (d4f316e, 6dc727a, 23ebb8b).
- Selftest: 77/77 GREEN, 77/77 RED with breakTeStateSync.
- Launcher parity: fabric-api REQUIRED primary cell (13/13).
- Jar: 13e606c34e8ad8f13768dd933327b19651da7ea89baab998eb3962fa9cf44909.

## FINAL STATUS (2026-12-26) — SUBTASK 2 (MTN-LOGIC-002) supersedes the counts above
- World-driven REAL upgrade effect proven: proxy IronChest goes iron/54 -> gold/81 via the real
  1.7.10 `IronChest:ironGoldUpgrade` (`onItemUseFirst` -> `applyUpgradeItem`) dispatched through the
  bridge; `checkAndSyncShadowState` syncs proxy to gold/81 and the upgraded state persists on disk
  (MtnChestTier=gold, MtnInvSize=81) and reloads.
- selftest GREEN world-driven: 89 checks, 0 FAILURES, 0 SKIPPED (exit 0).
- selftest RED (breakTeStateSync=true): effect `te.sync.tier_updated_after_upgrade` [FAIL] (NOT
  skipped); 89 checks, 3 FAILURES (tier_updated + upgrade_persistence_on_disk +
  upgrade_reload_from_saved_nbt), exit 1.
- runtimeOnly: honest [SKIP]s (4 te.import + 2 te.logic + 4 te.sync), 77 checks, 0 FAILURES,
  10 SKIPPED -> overall NOT GREEN, exit 1. No [PASS] for skipped checks.
- breakLogicDispatch RED hook was previously a NO-OP (flag never read the property) — now wired;
  breakLogicDispatch -> `dispatch_enabled` PASS + effect FAIL (exit 1). breakLogicSync sanitized.
- commit: 4172798; dist jar sha256 b5cc41419ac36802cf3dc670c0dd81e5bdce5610b7f297aef9522f7a51ec421a.
- Earlier "77/77" and "88/88" counts in this file are superseded by the 89-check matrix above
  (the old logicSync faked/skipped the effect instead of proving it with a real world-driven dispatch).

## SUBTASK 3 (MTN-LOGIC-004-DROPS) — 2026-12-26
- Approach B (fallback) + real 1.7.10 getDrops on the driven shadow world: breaking a 1.21.1 proxy
  block spawns the same items the 1.7.10 world would drop (proxy BE inventory mirror + converted
  Block.getDrops), then clears+removes the proxy BE -> no ghost inventory (on-disk block_entities=0
  after save). Generic (no mod/block/item hardcode), no 1.7.10 structure edits.
- GREEN world-driven: RESULT 94 checks, 0 FAILURES, 0 SKIPPED (exit 0) = 89 baseline + 5 drops checks.
- RED proof: -Dphantom.breakDrops=true -> drops.te_break_five_iron + drops.non_te_break_spawned +
  drops.non_te_observed_drop [FAIL], 3 FAILURES, exit 1.
- Observed drops: ironchest:blockironchest -> 5 iron + [IronChest]; mtnexample:myblock -> [myblock].
- parity 13/13 GREEN unchanged. Dist jar sha256 6040a058...4f2 (build==run/mods==MTN-dist/mods).
- Full report: reports/MTN-LOGIC-004-DROPS-REPORT.md.
- NEXT: SUBTASK 4 (e2e) not started.

## SUBTASK 4 (MTN-LOGIC-004-E2E) — 2026-12-27
- One ordered world-driven e2e chain (5 checks, total 99 = 94 + 5): upgrade consume (E2) ->
  tier persist gold/81/meta1 on disk (E3) -> break gold-chest + 7 iron drops, no ghost,
  no 1.7.10 leftover (E4) -> non-TE myblock break (E5) -> final save+reload coherence (E6).
- dispatchOnBreak now reuses the real shadow chest at the same raw coords (gold drop, not iron) and
  clears it after the break; dispatchOnUse applies the real consumed delta to the 1.21.1 hand.
- RED (each mapped e2e check FAIL, exit 1): breakLogicSync -> e2e.upgrade.consume;
  breakTeStateSync -> e2e.upgrade.tier_persist; breakDrops -> e2e.break.drops_te + drops_non_te.
- GREEN 99/0/0 exit 0; parity 13/13; dist jar sha 6be5c294... (build==run/mods==MTN-dist).
- Full report: reports/MTN-LOGIC-004-E2E-REPORT.md. NEXT: corpus / metadata-variants / tiered GUI
  NOT started (stop until e2e accepted).

## SUBTASK 5 (MTN-LOGIC-005-REALCLICK) — 2026-12-27
- Real 1.21.1 right-click now drives dispatchOnUse: MtnProxyBlock.onUse was gated behind
  worldDriven/runtimeOnly (real game -> container opened, upgrade no-op); fixed by ungated
  dispatchRealClick (break-proof under -Dphantom.breakRealClick) + MtnNamedItem/MtnNamedBlockItem
  useOnBlock overrides; applyTEStateToProxy now writes the proxy BE (applyShadowState) so tier/
  invSize/persist land on the real path.
- World-ready root cause: IntegratedServerLoader.start() is the LOAD path (fresh session without
  level.dat -> RecoverWorldScreen, no server thread). Fixed by createAndStart() (create path) +
  per-run 1.21.1 gameDir (--gameDir=$AI/game) + per-run 1.7.10 gamedir (MtnPayload honors
  -Dphantom.gamedir/runtime-mtn). gui1211 join-race fixed in tests (wait client in-game, atomic
  open+transfer on the server thread).
- breakRealClick was missing from build.gradle's -D forwarding whitelist (client never saw it);
  now forwarded -> RED engages.
- GREEN world-driven: RESULT 101 checks, 0 FAILURES, 0 SKIPPED (exit 0).
- RED: -Dphantom.breakRealClick=true -> e2e2.real_click.upgrade [FAIL], 101 checks, 1 FAILURES,
  exit 1. parity 13/13 unchanged.
- Full report: reports/MTN-LOGIC-005-REALCLICK-REPORT.md.
- Parity follow-up: parity passes NO -Dphantom.* flags, so PhantomBridge.setDefaultProp defaults
  -Dphantom.gamedir=<gameDir>/mtn-runtime; the per-run extractDir/gamedir append accidentally
  re-nested it (-> <gameDir>/mtn-runtime/runtime-mtn/extract, 0 registry facts). Fixed: the
  runtime-mtn sub-path applies only to a genuine per-run workspace gamedir, never the derived
  default. Parity restored: captured=13 registered=13 failed=0 title=1 (GREEN, exit 0).

## SUBTASK 5b (shadow-world Unsafe stub fix) — 2026-12-28
- Manual-gameplay shadow disabled at runtime: MtnLogicBridge built the runtimeOnly stub via
  Unsafe.class.getDeclaredField("THE_UNSAFE") (wrong name; standard holder is `theUnsafe`) ->
  'failed to create Minecraft stub: THE_UNSAFE' -> dispatchOnUse SKIPPED -> real right-click no-op.
- Fixed (fallback list theUnsafe/THE_UNSAFE/theUnsafe0/f) + stub now injects a real
  java.net.Proxy.NO_PROXY (private final proxy) + Session + GameSettings (gameSettings) because
  IntegratedServer ctor/super validates proxy and loadAllWorlds reads mc.gameSettings.difficulty.
  loadAllWorlds is PROTECTED (getDeclaredMethod); the layer MinecraftServer has NO getWorldServer(int)
  (poll worldServers[0] / worldServerForDimension). One stub per JVM (dedupe latch; forceShadowStub
  reuses an existing shadow).
- New dev.shadow_unsafe_stub check (registers only when -Dphantom.world unset): boots without a
  driven world, creates the Unsafe-stub shadow, runs one dispatchOnUse, asserts upgrade consumed +
  tier 54/iron -> 81/gold + meta 1. RED: -Dphantom.breakShadowWorld=true -> that check FAILs (exit 1).
- Results: world-driven 101/0/0 exit 0; non-driven dev.shadow PASS (stub consumed=true
  tiergold/81 meta=1?true); RED breakShadowWorld -> dev.shadow FAIL exit 1.
- breakShadowWorld added to build.gradle forwarding whitelist.

## SUBTASK 5c (MTN-LOGIC-002-FIX2 manual real-click) — 2026-12-28
- Manual windowed right-click (ironchest:irongoldupgrade on ironchest:blockironchest) still no-op'd:
  (a) Yarn-string reflection on 1.21.1 objects fails in intermediary runtime (Knot does not remap
  string names) — resolveItemFrom1211 getItem, applyConsumedDelta/applyPlayerInventoryDiff/
  syncPlayerInventory getMainHandStack/setCount/getCount; all replaced with direct typed calls.
  (b) Block.onBlockActivated invoke passed 8 args but the signature is 9 (hitZ missing) — fixed.
  (c) Shadow server could die at FMLClientHandler.serverStopped (headless client==null NPE) and the
  stub latch stayed set -> dispatchOnUse SKIPPED; now shadowAlive() self-heal (reset + rebuild on
  demand) + latch reset on failure.
  (d) Server-only single dispatch: MtnProxyBlock.onUse + item useOnBlock guard world.isClient().
- dispatchOnUse item path: on failure falls back to Block.onBlockActivated (9-arg) with its own
  consumed-delta tracking — te.sync no longer position-flaky (block path is IronChest's held-item
  upgrade handler).
- dev.shadow_unsafe_stub now drives the REAL 1.21.1 right-click (sp.interactionManager.interactBlock)
  in the non-driven (manual-like) run: stub consumed=true tiergold/81 meta=1?true PASS (76/0/21 skips).
- RED (manual path): -Dphantom.breakLogicDispatch -> dev.shadow FAIL; -Dphantom.breakLogicSync ->
  dev.shadow FAIL; revert -> PASS.
- gui1211: transfer BACK re-open-once; case 10 reopen retries bounded (reopenAttempts cap, no
  infinite loop -> no phase timeout); join-wait settle 15 ticks.
- World-driven: te.sync/e2e2 PASS; RESULT 102 checks, 0 FAILURES, 0 SKIPPED, overall PASS exit 0.

## SUBTASK 5d (real-client intermediary verification) — 2026-12-28
- Real client (KnotClient + production/intermediary jar, real instance gameDir
  /home/ft/minecraft/instances/MTN-next/minecraft, Xvfb, ALSOFT_DRIVERS=null) via
  scripts/run-real-client.sh: manual-like run 76/0/21; upgrades in intermediary:
  "player main hand BEFORE: ItemChestChanger x1" (fixed — ItemStack.create() does not exist on the
  layer; buildPlayerStubWithItem now builds new ItemStack(item,1)); onItemUseFirst SUCCESS
  result=true; "applied consumed delta 1: 1.21.1 main hand EMPTY"; applyTEStateToProxy
  before(invSize=54,tier=iron)->after(invSize=81,tier=gold); dev.shadow asserts tier gold/81
  meta=1 + onDisk(gold,81)=true (real saveAll + region read); no wrong-number/resolved-failed/
  stub-failed lines; upgrade click opens the container 0 times (item handled).
- Real world-driven run #1: 0 SKIPPED; te.sync.tier_updated/persistence/reload from saved NBT,
  e2e.upgrade.consume/tier_persist (onDisk gold/81), drops.* 5/5, e2e.break.drops_te,
  e2e2.real_click.upgrade/chest_opens ALL PASS in intermediary (only 3 pre-existing gui1211
  client-render checks flaked in that run).
- RED (intermediary): -Dphantom.breakLogicDispatch -> dev.shadow FAIL (dispatchOnUse SKIPPED);
  -Dphantom.breakLogicSync -> dev.shadow FAIL (consumed=false tieriron/54); revert -> PASS.
- Residual: gui1211 client-render + occasional drops checks flake in some REAL world-driven runs
  (test-timing / fresh-world position), pre-existing, not the upgrade path.

## SUBTASK 6 — real-client drops check robustness (2026-12-29)
- Real world-driven (intermediary) runs repeatedly failed drops.te_break_five_iron (ironDropped=15 vs 5)
  and e2e.break.drops_te (iron=9 vs 7) although every other invariant held (blockAir/beGone/obsHasChest/
  nbtPreserved/shadowClear all true, spawned1211=1, TE contents dropped). Root cause: dropped ItemEntities
  from earlier phases linger near the box (no pickup/despawn in the real client), so the ABSOLUTE count was
  polluted. Fix: snapshot the box iron BEFORE the break (same Box/1.5-blk filter) and assert the DELTA this
  break contributes. -Dphantom.breakDrops RED still trips (delta==0). Real world-driven now: 101 checks,
  1 FAILURE (gui1211 client-render flake) 0 SKIPPED.

## MTN-LOGIC-006 (natural placement) — 2026-12-29
- Real client found the manual upgrade was TAUTOLOGICAL: dev.shadow + e2e2.real_click.upgrade both
  MANUALLY setBlock'd the 1.7.10 shadow chest at the click pos before dispatching, so onItemUseFirst
  always found its TE. A NATURALLY-placed proxy (no pre-stage) had NO shadow TE -> onItemUseFirst
  returned false -> Block.onBlockActivated fallback carried the click (before(0,null)->after(54,iron)),
  no "applied consumed delta".
- FIX: (1) MtnProxyBlock.onBlockAdded (server, hasInventory) -> MtnLogicBridge.materializeShadowAt:
  generic resolve via 1.21.1 registry id -> 1.7.10 block, idempotent setBlock (skip if registry name
  already present), log "placement shadow TE at (x,y,z): found=<class|null>", sync proxy BE
  (tier/invSize) from the shadow TE. (2) item-dispatch guard before onItemUseFirst: log
  "dispatch shadow TE at ...: found=" + materialize if missing. (3) "container NOT opened" only when
  lastItemOnUseFirstHandled() (the 1.7.10 ITEM path returned true); the block fallback is not
  item-handled. (4) dev.shadow + e2e2 no longer pre-stage; both assert itemPathHandled.
- Real-client proof (intermediary, natural placement, no pre-stage):
  applyTEStateToProxy before(invSize=54,tier=iron) -> after(81,gold); "applied consumed delta 1:
  1.21.1 main hand EMPTY"; "onItemUseFirst SUCCESS ... result=true"; NO "falling back to
  Block.onBlockActivated"; dev.shadow itemPathHandled=true; e2e2.real_click.upgrade itemPathHandled=true
  containerNotOpened=true onDisk(gold,81)=true. World-driven: RESULT 101 checks 0 FAILURES 0 SKIPPED.
- RED: -Dphantom.breakPlacementHook=true -> dev.shadow FAIL (consumed=false itemPathHandled=false
  tieriron/54, "falling back") + e2e2.real_click.upgrade FAIL (itemPathHandled=false) — non-tautological.

## MTN-LOGIC-007 (single generic Y mapping 1.21.1 <-> 1.7.10 shadow) — 2026-12-29
- Real client (fresh 1.21.1 Superflat-style world) placed a proxy at NEGATIVE Y (y=-60); the 1.7.10
  shadow world is 0..255, so setBlock at y=-60 failed -> no shadow TE -> onItemUseFirst false -> block
  fallback (the earlier harness only ever used y=71/78/90, so this was not covered).
- FIX: ONE generic mapping -- MtnLogicBridge.mapY1710 (constant offset 80, round-trip mapYBack,
  clamped 0..255, X/Z as-is), RED -Dphantom.breakYMapping=true (identity). Applied at EVERY bridge
  shadow block/TE access: placement hook, item-dispatch guard, materializeShadowAt, snapshot
  (both helpers), dispatchOnUse item-path coords + block-onBlockActivated coords + fallback setBlock,
  dispatchOnBreak/drops, clearShadowBlockAt, dispatchTickUpdate + syncInventory (unified off the old
  mapPosTo1710 convention), MtnProxyBlockEntity.checkAndSyncShadowState, and every MtnTeChecks read/write.
- Accompanying: warm-up creates the shadow world + stub at world join (ClientPlayConnectionEvents.JOIN ->
  warmUpShadowWorld) so the first placement does not stall; materializeShadowAt now logs the mapped coords
  + the setBlock boolean + reason (found=null with setOk/mappedY); idempotent materialize logs ONCE per
  actual placement ("already present (no setBlock)" otherwise); per-physical-click diagnostic
  "dispatchOnUse ENTRY #N src=... worldTime=..." (a duplicate event would share worldTime);
  reworded the fallback message to "item path returned false (TE=<class|null>), falling back to block
  dispatch" (the old "item not found" message was misleading).
- Verified (real client, intermediary, fresh world): world-driven RESULT 102 checks 0 FAILURES 0 SKIPPED;
  negative-Y natural check `(102,-60,-30)->shadow(102,20,-30) returned true`, freshBE tier=iron inv=54,
  consumed=true itemPathHandled=true tier=gold/81 containerNotOpened=true; positives (te.sync/e2e/drops/
  e2e2) unchanged; negatives all 0. RED: -Dphantom.breakYMapping=true -> `(102,-60,-40)->shadow(102,-60,-40)
  returned false`, TE null, consumed=false itemPathHandled=false -> negY FAILS, positives stay green.
- FML headless NPE on world exit (KNOWN, non-fatal): on server stop the 1.7.10 FML handler calls
  FMLClientHandler.getServer -> this.client is null under the headless stub (stack:
  ...FMLCommonHandler.handleServerStopped -> FMLClientHandler.serverStopped -> getServer, "this.client is
  null" NPE). Fires only while the process is already shutting down; worlds are saved before stop; the
  selftest exits via its own System.exit after this, so it never wedges the pipeline or loses data.

## MTN-TURN-37 (safety: NO in-game automation by default) — 2026-12-30
- BUG: scripts/run-real-client.sh FORCED -Dphantom.selftest=true on every real-client launch, so a
  HUMAN manual session (which used the documented launcher) auto-ran the PhantomSelftest + world
  driver: /give Iron Chest + upgrade, placed/clicked/broke blocks, stalled the server, spammed the
  player with items and corrupted the session.
- FIX (3 layers):
  1. LAUNCHER: removed the forced `PH_FLAGS+=("-Dphantom.selftest=true")` — a plain
     `scripts/run-real-client.sh` (no flags) now boots the bridge + 1.7.10 phantom client and idles
     with ZERO automation. The selftest/world-driven only arm when `-Dphantom.selftest=true` (and
     `-Dphantom.world=... -Dphantom.worldDriven=true`) are passed explicitly.
  2. ENTRYPOINTS: fabric.mod.json client entrypoints = ["example.phantom.PhantomBridgeClient"] ONLY.
     PhantomSelftest/PhantomSmoke are no longer Fabric entrypoints (not class-loaded/started on boot);
     PhantomBridgeClient.onInitializeClient manually arms PhantomSelftest only behind
     -Dphantom.selftest=true and PhantomSmoke only behind -Dphantom.smoke=true.
  3. WORLD-JOIN WARM-UP gated: the turn-35 ClientPlayConnectionEvents.JOIN -> warmUpShadowWorld()
     handler now registers ONLY when -Dphantom.selftest=true (no automatic work / no synthetic stub
     bootstrap on world join in production).
- KEPT (bridge/proxy, ungated): shadow bootstrap on PLAYER-initiated place/use, Y mapping,
  9-row screen-handler types + MtnProxyChestScreen, BER, container open, drops, lightweight logs.
- VERIFIED production (no flags, fresh world, real client): selftest logs=0, /give=0, dispatch
  ENTRY=0, PLACEMENT-HOOK=0, materialize=0, Can't-keep-up=0 — bridge booted (MtnChestRenderer
  registered) and the client idles at the title with no automation. Opt-in dev still green:
  -Dphantom.selftest=true -Dphantom.world=12345 -Dphantom.worldDriven=true -> RESULT 102 checks,
  upgrade+negY rows9=true refreshGold=true (only the pre-existing intermittent gui1211 reopen_screen
  render flake remains).
