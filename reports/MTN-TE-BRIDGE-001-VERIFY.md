# MTN-TE-BRIDGE-001 — Verify: 1.7.10 ↔ 1.21.1 NBT / TileEntity bridge

First NBT/TileEntity bridge between a driven 1.7.10 runtime and the Fabric 1.21.1 host. All
results below are from real headless runs on this host (Xvfb `:99`, `ALSOFT_DRIVERS=null`), logs
saved under `/tmp/te-*.log`. fabric-api is a **REQUIRED dependency**; the with-fabric-api cell is
the only parity target (a fabric-less run is a degradation smoke only, see matrix).

## Deliverables (subtasks 1–6, each committed in order)

| # | commit | code | what |
|---|---|---|---|
| 1 | `e2bca49` | capture in `PhantomBridge` | per captured mod block record `hasTE` + TE class/registry id + inventory size |
| 2 | `ee6e6e6` | `MtnProxyBlock` + `MtnProxyBlockEntity` + `phantom:te_proxy` | proxy BE with inventory (size 9–54), registered BlockEntityType; `onUse` → `openContainer` |
| 3 | `fe89154` | `MtnTeChecks.persistence` | proxy BE survives a real chunk save → region `.mca` → reload |
| 4 | `c722b0f` | `MtnTeChecks.nbtRoundTrip` + `MtnNbtBridge` fixes | ItemStack/NBT conversion both ways + byte round-trip |
| 5 | `2e4b1fd` | `MtnTeImport` + snapshot capture | real IronChest TE `writeToNBT` import into proxy BE (world-driven) |
| 6 | `bb2f2f6` | `MtnTeChecks.container` | right-click → vanilla `GenericContainerScreenHandler` → close |

Working tree: clean (final state committed; see git log). `MTN-layer-1.7.10` untouched; jar
rebuilt via `remapJar` and copied to `MTN-dist/mods/`, `run/mods/`, and the launcher instance
`mods/`.

## Real-data evidence

- 1.7.10 capture (commit 1): `phantom.te: block ironchest:blockironchest hasTE=true
  class=cpw.mods.ironchest.TileEntityIronChest id=IronChest.IRON invSize=54`; `mtnexample:mychest_block
  hasTE=true class=com.mtn.example.MyChest id=mychest invSize=27`; `mtnexample:myblock hasTE=false`.
- Proxy registration (commit 2): `phantom:te_proxy` registered for 2 MtnProxyBlock(s); smoke 8/8,
  `registered=13 captured=13 failed=0`.
- On-disk proxy BE (commit 3), saved NBT from `region/r.-1.-1.mca`:
  `block_entities[..] id=phantom:te_proxy x=-253 y=65 z=-90 keys=[MtnTeSource, keepPacked,
  MtnInvSize, x, y, Items, z, id]`; `Items[0]={Slot:0b,count:5,id:"minecraft:iron_ingot"}`,
  `Items[1]={Slot:1b,components:{"minecraft:custom_data":{owner:"MTN",tier:3}},count:2,id:
  "minecraft:iron_ingot"}`. Fresh `BlockEntity.createFromNbt` from that compound reloads the same
  inventory (size 54, slot0 = 5 iron, slot1 tagged).
- Real TE snapshot (commit 5, world-driven `-Dphantom.world=12345`):
  `phantom.te.snapshot: block=ironchest:blockironchest items=1 normalizedIds=1 host=
  {Items:[{Count:5b,Damage:0s,Slot:0b,id:"minecraft:iron_ingot"}],facing:0b,id:"IronChest.IRON",
  x:3,y:65,z:9}`; import put `minecraft:iron_ingot x5` in slot 0 and
  `stackTo1710` returned size 5 / `minecraft:iron_ingot`.
- Container (commit 6): `phantom.te.open: opened ... rows=6 size=54 teSource=IronChest.IRON|... at
  (-253,65,-90)`; handler rows=6, `getInventory()==be`, slot0 = 5 iron; `closeHandledScreen` reverted
  to the player screen handler.

## RED → GREEN proofs (break hook → RED, restore → GREEN)

| hook | RED evidence (check(s) that FAIL, log) | GREEN |
|---|---|---|
| `-Dphantom.breakTePersist=true` | `te.persist.contents_on_disk` (Items.size=0) + `te.persist.reload_from_saved_nbt` (slots EMPTY) — `/tmp/te-selftest3-red.log` | `/tmp/te-selftest3.log` (35/35) |
| `-Dphantom.breakNbtRoundtrip=true` | `te.roundtrip.stack_to_1211` + `te.roundtrip.stack_to_1710` (custom lost owner/tier/MtnDmg) — `/tmp/te-selftest4-red.log` | `/tmp/te-selftest4.log` (40/40) |
| `-Dphantom.breakTeImport=true` (world-driven) | `te.import.into_be` + `te.import.reverse_sanity` (imported=0) — `/tmp/te-selftest5-red.log` | `/tmp/te-selftest5-w.log` (44/44) |
| `-Dphantom.breakTeOpen=true` | `te.open.on_use_handler` (handler stays PlayerScreenHandler) — `/tmp/te-selftest6-red.log` | `/tmp/te-selftest6.log` (44/44) |

## Full matrix (final state)

| cell | command | result |
|---|---|---|
| Selftest (primary, fabric-api) | `scripts/run-headless.sh -Dphantom.runtimeOnly=true -Dphantom.selftest=true` | **44/44 PASS, exit 0** |
| World-driven selftest | `... -Dphantom.world=12345 -Dphantom.worldDriven=true -Dphantom.selftest=true` | **44/44 PASS, exit 0** (real TE import runs) |
| Smoke (primary) | `scripts/run-headless.sh -Dphantom.smoke=true` | **8/8 PASS**, `registered=13 captured=13 failed=0`, exit 0 |
| Launcher parity (primary, REQUIRED) | `FABRIC_API=1 scripts/launcher-parity-smoke.sh` | **GREEN 13/13, title, tabs**, exit 0 |
| Smoke, fabric-less (degradation) | `./gradlew runClient -PnoFabricApi -Dphantom.smoke=true` | 8/8 PASS, `registered=13 failed=0` (degraded cell, no crash) |
| Launcher parity, fabric-less (degradation) | `FABRIC_API=0 scripts/launcher-parity-smoke.sh` | GREEN as degradation cell: no crash, 0 failed, clear fabric-api-required warning; **no 13/13 parity assertion** |

Notes:
- fabric-api is a **REQUIRED dependency** for the supported primary cell. The fabric-less runs are
  kept only as a degradation smoke (must not crash + must warn) and are NOT a 13/13 parity target.
- The no-fabric defrost/refreeze fallback (COMPAT-003) predates this task and is retained as a
  fallback only; no work is budgeted to make it a parity target.
- The `FABRIC_API=0` parity cell is intentionally lenient: without fabric-api, per-item
  `phantom.proxy: registered` log lines can be dropped by concurrent raw `System.out` interleaving
  (phantom Forge version-check), but the items themselves are registered (their BlockItem models
  load). This does not affect the required fabric-api cell (13/13 asserted).

## Honest scope / gaps

- The `te.open.*` (container/GUI) headless checks drive the **server-side** open, handler wiring
  and close, plus packet sync to the client. The actual **windowed client screen rendering and
  mouse interaction** are NOT automated headlessly — that remains a windowed-only manual check
  (open the instance, place IronChest, right-click, verify the container renders and is usable).
- `mtnexample:mychest_block`'s own `func_145841_b` writes only Slot/Count + CustomName and rebuilds
  `my_item`, so its TE NBT is not generically importable the way IronChest's is (documented in
  `TE-NOTES.md`). The real-data import path therefore targets IronChest.
- 1.7.10 `NBTTagLongArray` cannot be represented on the 1.7.10 layer (no class) —
  `MtnNbtBridge.to1710` throws loudly rather than dropping data.

## Where to look

- Code: `src/main/java/example/phantom/PhantomBridge.java`, `MtnProxyBlock*.java`,
  `MtnNbtBridge.java`, `MtnTeImport.java`, `MtnTeChecks.java`, `PhantomSelftest.java`.
- Design/decisions/signatures: `reports/TE-NOTES.md`.
- Test inventory: `reports/TESTS.md`.
