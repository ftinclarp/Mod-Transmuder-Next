# COVERAGE-EXPAND — MTN-COVERAGE-003 (tile-entity + NBT round-trip)

Goal: add real, non-tautological coverage of 1.7.10 TileEntity / NBT / block-placement paths that
no prior scenario reached (prior world runs only spawned entities and ran commands — no TileEntity
was ever created in a run).

## Scenario (host-side, world-driven; structure intact)

Added to `PhantomBridge.exercisePhantomServerActions` (runs only when `-Dphantom.world` is set):

1. `World.setBlock(3,65,3, Blocks.chest, 0, 3)` — real block placement bookkeeping.
2. `World.getTileEntity(3,65,3)` must be a `TileEntityChest` instance (TE registration + lookup).
3. `TileEntityChest.setInventorySlotContents(0, new ItemStack(Items.diamond, 3))` — inventory slot.
4. `writeToNBT(tag)` → `tag.getTagList("Items",10).tagCount() >= 1` — NBT serialisation of the inventory.
5. Fresh `TileEntityChest().readFromNBT(tag)` → `getStackInSlot(0)` is the **same** `Items.diamond`
   instance with `stackSize == 3` — full NBT write→read round-trip preserved the ItemStack.

All reflection against the relocated 1.7.10 classes (MCP names); no declarations modified.

Also added two more vanilla commands to the existing set (10 → 12): `give @p minecraft:diamond 1`,
`xp 5 @p` (registry/item + experience command paths).

## Non-tautology proof

Break: `Blocks.bookshelf` (a non-TE block) substituted for `Blocks.chest` for one run →
the assertion reported, then exited:

```
tile.place: FAIL placed=true te=null -> no TileEntityChest at the placed chest (placement or TE registration broken)
```

Reverted the substitute → the assertion passed:

```
tile: PASS chest TE + NBT round-trip
```

i.e. the assertion genuinely fails when TE registration/placement is broken and passes otherwise —
not a constant-true tautology.

## Result

- selftest unchanged: 23/23 PASS.
- world run: 12 commands executed, `tile: PASS`, clean save + stop (decoded: no strays).
- layer LINE 23.9% → 24.0%, METHOD 28.9% → 29.1%, BRANCH 13.0% → 13.1%; the tile/NBT class area
  (TileEntityChest 0 → 22.2% lines, NBTTagCompound 23.7%, NBTTagList 16.5%, ItemStack 24.1%) is
  now exercised end-to-end (see COVERAGE.md).
