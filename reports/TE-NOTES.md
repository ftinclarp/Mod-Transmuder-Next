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
